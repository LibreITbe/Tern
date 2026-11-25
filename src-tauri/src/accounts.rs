//! Account lifecycle and the background session: sign in with basic auth,
//! start the sync/push session for the stored account, sign out.
//!
//! The UI reads from the local cache at all times; the session keeps it
//! fresh and reports its status through [`AppEvent`]s. The MVP supports a
//! single account.

use std::sync::{Arc, Mutex as StdMutex, RwLock};

use serde::Serialize;
use tern_auth::SecretStore;
use tern_core::{Account, Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};
use tern_store::AccountsFile;
use tern_sync::{Db, SessionEvent, SyncEngine, run_session, with_db};

use crate::error::{CommandError, ErrorKind};

/// Connection state shown in the UI.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "state", rename_all = "camelCase")]
pub enum ConnStatus {
    /// No session (signed out, or stopped after an auth failure).
    Stopped,
    Connecting,
    Online,
    #[serde(rename_all = "camelCase")]
    Offline {
        message: String,
        retry_in_secs: u64,
    },
}

/// Pushed to the UI (Tauri event `tern-event`).
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum AppEvent {
    Status {
        status: ConnStatus,
    },
    Synced {
        mailboxes: bool,
        emails: bool,
        threads: bool,
    },
    /// The server rejected the stored credentials; the session has stopped.
    AuthFailed {
        error: CommandError,
    },
    /// A queued action was refused by the server and has been undone locally.
    ActionFailed {
        message: String,
    },
}

/// Tell the UI what a sync changed and which actions failed.
fn emit_report(events: &EventSink, report: tern_sync::SyncReport) {
    for message in report.rejected.iter().cloned() {
        events(AppEvent::ActionFailed { message });
    }
    if report.any() {
        events(AppEvent::Synced {
            mailboxes: report.mailboxes,
            emails: report.emails,
            threads: report.threads,
        });
    }
}

pub type EventSink = Arc<dyn Fn(AppEvent) + Send + Sync>;

type Engine = Arc<SyncEngine<JmapClient>>;

struct Session {
    task: tokio::task::JoinHandle<()>,
    wake: Arc<tokio::sync::Notify>,
}

impl Drop for Session {
    fn drop(&mut self) {
        self.task.abort();
    }
}

pub struct AccountService {
    db: Db,
    secrets: Arc<dyn SecretStore>,
    events: EventSink,
    session: tokio::sync::Mutex<Option<Session>>,
    engine: Arc<RwLock<Option<Engine>>>,
    status: Arc<StdMutex<ConnStatus>>,
}

impl AccountService {
    pub fn new(db: Db, secrets: Arc<dyn SecretStore>, events: EventSink) -> Self {
        Self {
            db,
            secrets,
            events,
            session: tokio::sync::Mutex::new(None),
            engine: Arc::new(RwLock::new(None)),
            status: Arc::new(StdMutex::new(ConnStatus::Stopped)),
        }
    }

    pub fn db(&self) -> &Db {
        &self.db
    }

    /// The configured account, if any. Does not touch the network.
    pub async fn current(&self) -> Result<Option<Account>, CommandError> {
        Ok(with_db(&self.db, |s| s.accounts())
            .await?
            .into_iter()
            .next())
    }

    pub async fn require_account(&self) -> Result<Account, CommandError> {
        self.current()
            .await?
            .ok_or_else(|| CommandError::new(ErrorKind::NeedsLogin, "no account configured"))
    }

    /// The live sync engine (and through it the JMAP client), if connected.
    pub fn engine(&self) -> Option<Engine> {
        self.engine.read().unwrap().clone()
    }

    pub fn engine_or_offline(&self) -> Result<Engine, CommandError> {
        self.engine().ok_or_else(|| {
            CommandError::new(ErrorKind::NotConnected, "not connected to the mail server")
        })
    }

    pub fn status(&self) -> ConnStatus {
        self.status.lock().unwrap().clone()
    }

    /// Verify credentials against the server, store account and password, and
    /// start the session. Nothing is stored if the server rejects the login.
    pub async fn login_basic(
        &self,
        server: &str,
        username: &str,
        password: Secret,
    ) -> Result<Account, CommandError> {
        let server = ServerUrl::parse(server)?;
        let username = username.trim();
        if username.is_empty() {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                "enter a username",
            ));
        }
        if password.is_empty() {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                "enter a password",
            ));
        }
        if let Some(existing) = self.current().await? {
            return Err(CommandError::new(
                ErrorKind::AlreadySignedIn,
                format!("already signed in as {}; sign out first", existing.key),
            ));
        }

        let creds = Credentials::Basic {
            username: username.to_owned(),
            password: password.clone(),
        };
        let client = JmapClient::connect(&server, &creds).await?;
        let account = client.account(username);

        let secrets = self.secrets.clone();
        let (key, pw) = (account.key.clone(), password.clone());
        tokio::task::spawn_blocking(move || secrets.set(&key, &pw)).await??;
        let acc = account.clone();
        if let Err(e) = with_db(&self.db, move |s| s.upsert_account(&acc)).await {
            // Don't leave an orphaned secret behind.
            let (secrets, key) = (self.secrets.clone(), account.key.clone());
            let _ = tokio::task::spawn_blocking(move || secrets.delete(&key)).await;
            return Err(e.into());
        }

        self.start_session(account.clone(), creds, Some(client))
            .await;
        Ok(account)
    }

    /// Start (or keep) the session for the stored account. Returns at once;
    /// connecting and syncing happen in the background (see [`AppEvent`]).
    pub async fn start(&self) -> Result<Account, CommandError> {
        let account = self.require_account().await?;
        if self.session.lock().await.is_some() {
            return Ok(account);
        }
        let (secrets, key) = (self.secrets.clone(), account.key.clone());
        let password = tokio::task::spawn_blocking(move || secrets.get(&key))
            .await??
            .ok_or_else(|| {
                CommandError::new(
                    ErrorKind::NeedsLogin,
                    "the saved password is missing from the keyring; sign in again",
                )
            })?;
        let creds = Credentials::Basic {
            username: account.username.clone(),
            password,
        };
        self.start_session(account.clone(), creds, None).await;
        Ok(account)
    }

    async fn start_session(&self, account: Account, creds: Credentials, first: Option<JmapClient>) {
        let mut slot = self.session.lock().await;
        if slot.is_some() {
            return;
        }
        self.set_status(ConnStatus::Connecting);

        let first = Arc::new(StdMutex::new(first));
        let server = account.server.clone();
        let connect = move || {
            let (first, server, creds) = (first.clone(), server.clone(), creds.clone());
            async move {
                // Reuse the client from login for the first connection.
                if let Some(client) = first.lock().unwrap().take() {
                    return Ok(client);
                }
                JmapClient::connect(&server, &creds).await
            }
        };

        let (db, events, engine_slot, status) = (
            self.db.clone(),
            self.events.clone(),
            self.engine.clone(),
            self.status.clone(),
        );
        let key = account.key.as_str().to_owned();
        let username = account.username.clone();
        let wake = Arc::new(tokio::sync::Notify::new());
        let task = tokio::spawn(run_session(
            connect,
            db.clone(),
            key,
            wake.clone(),
            move |event| {
                let set_status = |s: ConnStatus| {
                    *status.lock().unwrap() = s.clone();
                    events(AppEvent::Status { status: s });
                };
                match event {
                    SessionEvent::Connected(engine) => {
                        // Session URLs and capabilities may change between connections.
                        let fresh = engine.server().account(&username);
                        if let Ok(store) = db.lock() {
                            let _ = store.upsert_account(&fresh);
                        }
                        *engine_slot.write().unwrap() = Some(engine);
                        set_status(ConnStatus::Online);
                    }
                    SessionEvent::Synced(report) => emit_report(&events, report),
                    SessionEvent::Offline { message, retry_in } => {
                        *engine_slot.write().unwrap() = None;
                        set_status(ConnStatus::Offline {
                            message,
                            retry_in_secs: retry_in.as_secs(),
                        });
                    }
                    SessionEvent::AuthFailed(e) => {
                        *engine_slot.write().unwrap() = None;
                        set_status(ConnStatus::Stopped);
                        events(AppEvent::AuthFailed { error: e.into() });
                    }
                }
            },
        ));
        *slot = Some(Session { task, wake });
    }

    pub fn emit(&self, event: AppEvent) {
        (self.events)(event);
    }

    /// Ask the session to deliver queued actions now (or, while offline, to
    /// try reconnecting now) instead of waiting for the next sync.
    pub async fn kick(&self) {
        if let Some(session) = self.session.lock().await.as_ref() {
            session.wake.notify_one();
        }
    }

    pub async fn pending_count(&self) -> Result<u32, CommandError> {
        let Some(account) = self.current().await? else {
            return Ok(0);
        };
        let key = account.key.as_str().to_owned();
        Ok(with_db(&self.db, move |s| s.pending_count(&key)).await?)
    }

    fn set_status(&self, s: ConnStatus) {
        *self.status.lock().unwrap() = s.clone();
        (self.events)(AppEvent::Status { status: s });
    }

    async fn stop_session(&self) {
        // Dropping the session aborts its task.
        self.session.lock().await.take();
        *self.engine.write().unwrap() = None;
        self.set_status(ConnStatus::Stopped);
    }

    /// Forget the account: stop the session, delete the secret and all cached data.
    pub async fn logout(&self) -> Result<(), CommandError> {
        self.stop_session().await;
        let Some(account) = self.current().await? else {
            return Ok(());
        };
        let (secrets, key) = (self.secrets.clone(), account.key.clone());
        tokio::task::spawn_blocking(move || secrets.delete(&key)).await??;
        let key = account.key.as_str().to_owned();
        with_db(&self.db, move |s| s.remove_account(&key)).await?;
        Ok(())
    }

    #[cfg(test)]
    pub async fn has_session(&self) -> bool {
        self.session.lock().await.is_some()
    }
}

/// One-time move of milestone-2 `accounts.json` into the database.
pub fn migrate_legacy_accounts(db: &Db, file: &AccountsFile) -> Result<(), CommandError> {
    if !file.path().exists() {
        return Ok(());
    }
    let accounts = file.load()?;
    let store = db
        .lock()
        .map_err(|_| CommandError::new(ErrorKind::Internal, "store lock poisoned"))?;
    for account in &accounts {
        store.upsert_account(account)?;
    }
    drop(store);
    std::fs::remove_file(file.path()).map_err(|e| {
        CommandError::new(
            ErrorKind::Storage,
            format!("could not remove {}: {e}", file.path().display()),
        )
    })
}

#[cfg(test)]
mod tests;
