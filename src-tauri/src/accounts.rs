//! Accounts and their background sessions: sign in (basic auth or OAuth),
//! one sync/push session per account, sign out.
//!
//! The UI reads from the local cache at all times; the sessions keep it
//! fresh and report through [`AppEvent`]s, each tagged with its account key.

use std::collections::HashMap;
use std::sync::{Arc, Mutex as StdMutex, RwLock};

use serde::Serialize;
use tern_auth::SecretStore;
use tern_auth::oauth::{self, OAuthError, Provider, Tokens};
use tern_core::AuthMethod;
use tern_core::{Account, Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};
use tern_store::AccountsFile;
use tern_sync::{Connection, Db, SessionEvent, SyncEngine, run_session, with_db};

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

/// Pushed to the UI (Tauri event `tern-event`); `account` is the account key.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum AppEvent {
    Status {
        account: String,
        status: ConnStatus,
    },
    Synced {
        account: String,
        mailboxes: bool,
        emails: bool,
        threads: bool,
        contacts: bool,
        files: bool,
        calendars: bool,
        /// Sending identities / signatures changed (the composer swaps the signature).
        identities: bool,
    },
    /// The server rejected the stored credentials; the session has stopped.
    /// The account and its cache stay: signing in again resumes it.
    AuthFailed {
        account: String,
        error: CommandError,
    },
    /// A queued action was refused by the server and has been undone locally.
    ActionFailed {
        account: String,
        message: String,
    },
    /// Accounts were added, removed, reordered or recoloured.
    AccountsChanged,
    /// New Gravatar pictures were fetched (or one went away).
    AvatarsChanged,
    /// Message bodies were cached and showed these emails' senders verified for
    /// their From domain (email id → domain): list rows may show a brand logo.
    BrandsKnown {
        account: String,
        brands: std::collections::HashMap<String, String>,
    },
    /// The attachments view's cache of this account was refreshed.
    AttachmentsChanged {
        account: String,
    },
    /// Preferences were taken from another device (settings sync): reload them.
    SettingsChanged,
    /// Conversation notes of this account changed (here or from another device).
    NotesChanged {
        account: String,
    },
    /// New order, parcel or booking data was found for this account.
    OrdersChanged {
        account: String,
    },
    /// The invoice collector filed invoices of this account in Files.
    InvoicesFiled {
        account: String,
        count: usize,
    },
}

/// Tell the UI what a sync changed and which actions failed.
fn emit_report(events: &EventSink, account: &str, report: tern_sync::SyncReport) {
    for message in report.rejected.iter().cloned() {
        events(AppEvent::ActionFailed {
            account: account.to_owned(),
            message,
        });
    }
    if report.any() {
        events(AppEvent::Synced {
            account: account.to_owned(),
            mailboxes: report.mailboxes,
            emails: report.emails,
            threads: report.threads,
            contacts: report.contacts,
            files: report.files,
            calendars: report.calendars,
            identities: report.identities,
        });
    }
}

/// Colours given to accounts in the order they're added (until the user picks one).
const ACCOUNT_COLORS: [&str; 6] = [
    "#4f46e5", "#0d9488", "#e11d48", "#d97706", "#2563eb", "#16a34a",
];

/// An account as the UI sees it: the stored data plus its sidebar colour.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AccountInfo {
    #[serde(flatten)]
    pub account: Account,
    pub color: String,
}

/// `BrandsKnown` for these freshly cached bodies, when any has a brand domain.
pub fn announce_brands(events: &EventSink, account: &str, emails: &[tern_core::FullEmail]) {
    let brands: std::collections::HashMap<String, String> = emails
        .iter()
        .filter_map(|e| {
            let d = e.sender_check.as_ref()?.brand_domain()?;
            Some((e.id.clone(), d))
        })
        .collect();
    if !brands.is_empty() {
        events(AppEvent::BrandsKnown {
            account: account.to_owned(),
            brands,
        });
    }
}

pub type EventSink = Arc<dyn Fn(AppEvent) + Send + Sync>;

pub(crate) type Engine = Arc<SyncEngine<JmapClient>>;

struct Session {
    task: tokio::task::JoinHandle<()>,
    wake: Arc<tokio::sync::Notify>,
}

/// How the session authenticates each (re)connection.
#[derive(Clone)]
enum SessionAuth {
    Basic(Credentials),
    OAuth(Arc<OAuthTokens>),
}

/// The access token for an OAuth account: the one from sign-in first, then
/// refreshed on every reconnect. Rotated refresh tokens go to the keyring.
struct OAuthTokens {
    method: AuthMethod,
    refresh: tokio::sync::Mutex<Secret>,
    first: StdMutex<Option<Tokens>>,
    secrets: Arc<dyn SecretStore>,
    key: tern_core::AccountKey,
}

/// How often the storage quota is asked from the server.
const QUOTA_EVERY: std::time::Duration = std::time::Duration::from_secs(300);
/// How often mail sizes are added up when the server sets no quota.
const USAGE_EVERY: std::time::Duration = std::time::Duration::from_secs(1800);

/// Renew this long before the access token expires.
const RENEW_MARGIN_SECS: i64 = 120;

impl OAuthTokens {
    fn new(
        method: AuthMethod,
        refresh: Secret,
        first: Option<Tokens>,
        secrets: Arc<dyn SecretStore>,
        key: tern_core::AccountKey,
    ) -> Self {
        Self {
            method,
            refresh: tokio::sync::Mutex::new(refresh),
            first: StdMutex::new(first),
            secrets,
            key,
        }
    }

    /// An access token, and when to reconnect to renew it.
    async fn access(&self) -> Result<(Secret, Option<std::time::Duration>), tern_jmap::JmapError> {
        let first = self.first.lock().unwrap().take();
        let tokens = match first {
            Some(t) => t,
            None => {
                let mut refresh = self.refresh.lock().await;
                let t = oauth::refresh(&self.method, &refresh)
                    .await
                    .map_err(|e| match e {
                        // Revoked or expired: the user has to sign in again.
                        OAuthError::Expired => tern_jmap::JmapError::Unauthorized,
                        OAuthError::Refused(m) => tern_jmap::JmapError::Rejected(m),
                        other => tern_jmap::JmapError::Network(other.to_string()),
                    })?;
                if let Some(new) = &t.refresh {
                    *refresh = new.clone();
                    let (secrets, key, new) = (self.secrets.clone(), self.key.clone(), new.clone());
                    // Losing a rotated refresh token would force a new sign-in; keep it.
                    let _ = tokio::task::spawn_blocking(move || secrets.set(&key, &new)).await;
                }
                t
            }
        };
        let renew = tokens.expires_at.map(|at| {
            let secs = (at - now_secs() - RENEW_MARGIN_SECS).max(30);
            std::time::Duration::from_secs(secs as u64)
        });
        Ok((tokens.access, renew))
    }
}

fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

/// Where to sign in with OAuth (from the login form).
#[derive(Debug, Clone, serde::Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum OAuthProvider {
    /// The mail server's own OAuth (Stalwart).
    Stalwart,
    /// Another OpenID provider, e.g. Authentik.
    #[serde(rename_all = "camelCase")]
    Oidc { issuer: String, client_id: String },
}

fn oauth_error(e: OAuthError) -> CommandError {
    let kind = match e {
        OAuthError::Network(_) => ErrorKind::Network,
        OAuthError::Timeout | OAuthError::Denied => ErrorKind::Cancelled,
        _ => ErrorKind::Unauthorized,
    };
    CommandError::new(kind, e.to_string())
}

impl Drop for Session {
    fn drop(&mut self) {
        self.task.abort();
    }
}

type Engines = Arc<RwLock<HashMap<String, Engine>>>;
type Statuses = Arc<StdMutex<HashMap<String, ConnStatus>>>;

pub struct AccountService {
    db: Db,
    secrets: Arc<dyn SecretStore>,
    events: EventSink,
    sessions: tokio::sync::Mutex<HashMap<String, Session>>,
    engines: Engines,
    statuses: Statuses,
    /// Cancels the OAuth sign-in waiting for the browser, if any.
    pending_login: StdMutex<Option<tokio::sync::oneshot::Sender<()>>>,
    /// When background jobs keyed by name last ran (see [`Self::throttle`]).
    last_run: StdMutex<HashMap<String, std::time::Instant>>,
    /// Last known storage quota per account (None inside: no limit).
    quotas: StdMutex<HashMap<String, Option<tern_jmap::Quota>>>,
    /// Last added-up size of all mail per account, for accounts without a quota.
    mail_sizes: StdMutex<HashMap<String, u64>>,
    /// How each own account signs in, reused by the mail others share with it
    /// (one token holder per login: OAuth refresh tokens rotate).
    auths: StdMutex<HashMap<String, SessionAuth>>,
    /// Shared accounts seen when an account connects: (account key, list).
    discovered: tokio::sync::mpsc::UnboundedSender<Discovery>,
    discoveries: StdMutex<Option<tokio::sync::mpsc::UnboundedReceiver<Discovery>>>,
}

/// The mail accounts shared with an account's user, as its session found them.
pub type Discovery = (String, Vec<tern_jmap::SharedAccount>);

impl AccountService {
    pub fn new(db: Db, secrets: Arc<dyn SecretStore>, events: EventSink) -> Self {
        let (discovered, discoveries) = tokio::sync::mpsc::unbounded_channel();
        Self {
            auths: StdMutex::new(HashMap::new()),
            discovered,
            discoveries: StdMutex::new(Some(discoveries)),
            db,
            secrets,
            events,
            sessions: tokio::sync::Mutex::new(HashMap::new()),
            engines: Arc::new(RwLock::new(HashMap::new())),
            statuses: Arc::new(StdMutex::new(HashMap::new())),
            pending_login: StdMutex::new(None),
            last_run: StdMutex::new(HashMap::new()),
            quotas: StdMutex::new(HashMap::new()),
            mail_sizes: StdMutex::new(HashMap::new()),
        }
    }

    /// The account's storage quota: asked from the server at most every
    /// five minutes (when connected), otherwise the last known value. When
    /// the server says there's no limit: an estimate of what's used (all
    /// mail, added up at most every 30 minutes, plus the cached files) with
    /// `limit: None`.
    pub async fn quota(&self, key: &str) -> Option<tern_jmap::Quota> {
        let engine = self.engine(key);
        let job = format!("quota/{key}");
        if let Some(engine) = &engine
            && self.throttle(&job, QUOTA_EVERY)
        {
            match engine.server().quota().await {
                Ok(q) => {
                    self.quotas.lock().unwrap().insert(key.to_owned(), q);
                }
                // Typically right after start, while still connecting: ask again at the
                // next sync instead of showing nothing for five minutes.
                Err(_) => {
                    self.last_run.lock().unwrap().remove(&job);
                }
            }
        }
        match self.quotas.lock().unwrap().get(key).copied() {
            Some(Some(q)) => return Some(q),
            Some(None) => {}     // no limit: estimate below
            None => return None, // not known yet (offline, or the request failed)
        }
        let job = format!("usage/{key}");
        if let Some(engine) = &engine
            && self.throttle(&job, USAGE_EVERY)
        {
            match engine.server().mail_size().await {
                Ok(Some(bytes)) => {
                    self.mail_sizes
                        .lock()
                        .unwrap()
                        .insert(key.to_owned(), bytes);
                }
                Ok(None) => {}
                // Try again next time rather than in 30 minutes.
                Err(_) => {
                    self.last_run.lock().unwrap().remove(&job);
                }
            }
        }
        let mail = self.mail_sizes.lock().unwrap().get(key).copied()?;
        let k = key.to_owned();
        let files = with_db(&self.db, move |s| s.files_size(&k))
            .await
            .unwrap_or(0);
        Some(tern_jmap::Quota {
            used: mail + files,
            limit: None,
        })
    }

    /// True (and remember now) if `job` didn't run within `every`.
    pub fn throttle(&self, job: &str, every: std::time::Duration) -> bool {
        let mut last = self.last_run.lock().unwrap();
        let now = std::time::Instant::now();
        match last.get(job) {
            Some(at) if now.duration_since(*at) < every => false,
            _ => {
                last.insert(job.to_owned(), now);
                true
            }
        }
    }

    pub fn db(&self) -> &Db {
        &self.db
    }

    /// The OS keyring (also holds OpenPGP secret keys, see `pgp.rs`).
    pub fn secrets(&self) -> &Arc<dyn SecretStore> {
        &self.secrets
    }

    /// All accounts in sidebar order. Does not touch the network.
    #[cfg(test)]
    pub async fn accounts(&self) -> Result<Vec<Account>, CommandError> {
        Ok(with_db(&self.db, |s| s.accounts()).await?)
    }

    /// All accounts with their colours (assigning one to accounts without).
    pub async fn account_infos(&self) -> Result<Vec<AccountInfo>, CommandError> {
        Ok(with_db(&self.db, |s| {
            let mut out = Vec::new();
            for (i, (account, color)) in s.accounts_with_color()?.into_iter().enumerate() {
                let color = if color.is_empty() {
                    let c = ACCOUNT_COLORS[i % ACCOUNT_COLORS.len()].to_owned();
                    s.set_account_color(account.key.as_str(), &c)?;
                    c
                } else {
                    color
                };
                out.push(AccountInfo { account, color });
            }
            Ok(out)
        })
        .await?)
    }

    pub async fn require(&self, key: &str) -> Result<Account, CommandError> {
        let k = key.to_owned();
        with_db(&self.db, move |s| s.account(&k))
            .await?
            .ok_or_else(|| {
                CommandError::new(ErrorKind::NeedsLogin, "unknown account; sign in again")
            })
    }

    /// The live sync engine (and through it the JMAP client), if connected.
    pub fn engine(&self, key: &str) -> Option<Engine> {
        self.engines.read().unwrap().get(key).cloned()
    }

    pub fn engine_or_offline(&self, key: &str) -> Result<Engine, CommandError> {
        self.engine(key).ok_or_else(|| {
            CommandError::new(ErrorKind::NotConnected, "not connected to the mail server")
        })
    }

    #[cfg(test)]
    pub fn status(&self, key: &str) -> ConnStatus {
        self.statuses
            .lock()
            .unwrap()
            .get(key)
            .cloned()
            .unwrap_or(ConnStatus::Stopped)
    }

    pub fn statuses(&self) -> HashMap<String, ConnStatus> {
        self.statuses.lock().unwrap().clone()
    }

    pub async fn set_color(&self, key: &str, color: &str) -> Result<(), CommandError> {
        let hex = color.trim_start_matches('#');
        if !(hex.len() == 6 && hex.chars().all(|c| c.is_ascii_hexdigit())) {
            return Err(CommandError::new(ErrorKind::InvalidInput, "not a colour"));
        }
        let (k, c) = (key.to_owned(), color.to_owned());
        with_db(&self.db, move |s| s.set_account_color(&k, &c)).await?;
        self.emit(AppEvent::AccountsChanged);
        Ok(())
    }

    pub async fn set_order(&self, keys: Vec<String>) -> Result<(), CommandError> {
        with_db(&self.db, move |s| s.set_account_order(&keys)).await?;
        self.emit(AppEvent::AccountsChanged);
        Ok(())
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
        // Signing in to an existing account (e.g. after its sign-in expired)
        // replaces its session.
        self.stop_session(account.key.as_str()).await;
        self.emit(AppEvent::AccountsChanged);

        self.start_session(
            account.clone(),
            SessionAuth::Basic(creds),
            Some(Connection {
                client,
                renew_after: None,
            }),
        )
        .await;
        Ok(account)
    }

    /// Sign in through the browser (OAuth / OpenID Connect): discover the
    /// provider, register with Stalwart if needed, open `authorize_url` via
    /// `open_browser`, wait for the redirect, then verify with JMAP and store
    /// the refresh token. Cancel with [`Self::cancel_login`].
    pub async fn login_oauth(
        &self,
        server: &str,
        provider: OAuthProvider,
        open_browser: impl FnOnce(&str) -> Result<(), String>,
    ) -> Result<Account, CommandError> {
        let server = ServerUrl::parse(server)?;
        let (provider, scopes) = match provider {
            OAuthProvider::Stalwart => (
                Provider::Stalwart {
                    server: server.clone(),
                },
                vec![oauth::MAIL_SCOPE.to_owned()],
            ),
            OAuthProvider::Oidc { issuer, client_id } => {
                if client_id.trim().is_empty() {
                    return Err(CommandError::new(
                        ErrorKind::InvalidInput,
                        "enter the client ID",
                    ));
                }
                (
                    Provider::Oidc {
                        issuer: issuer.trim().to_owned(),
                        client_id: client_id.trim().to_owned(),
                    },
                    ["openid", "email", "profile", "offline_access"]
                        .map(str::to_owned)
                        .to_vec(),
                )
            }
        };
        let metadata = oauth::discover(&provider).await.map_err(oauth_error)?;
        let client_id = match &provider {
            Provider::Stalwart { .. } => oauth::register(&metadata, "Tern")
                .await
                .map_err(oauth_error)?,
            Provider::Oidc { client_id, .. } => client_id.clone(),
        };
        let method = oauth::auth_method(&metadata, &client_id, &scopes);
        let pending = oauth::begin(&method).await.map_err(oauth_error)?;
        open_browser(&pending.authorize_url).map_err(|e| {
            CommandError::new(
                ErrorKind::Internal,
                format!("could not open the browser: {e}"),
            )
        })?;

        let (cancel_tx, cancel_rx) = tokio::sync::oneshot::channel();
        *self.pending_login.lock().unwrap() = Some(cancel_tx);
        let tokens = tokio::select! {
            r = pending.complete(oauth::SIGN_IN_TIMEOUT) => r.map_err(oauth_error),
            _ = cancel_rx => Err(CommandError::new(ErrorKind::Cancelled, "sign-in cancelled")),
        };
        self.pending_login.lock().unwrap().take();
        let tokens = tokens?;
        let refresh = tokens.refresh.clone().ok_or_else(|| {
            CommandError::new(
                ErrorKind::Unauthorized,
                "the provider didn't issue a refresh token (for Authentik, allow the offline_access scope)",
            )
        })?;

        let client =
            JmapClient::connect(&server, &Credentials::Bearer(tokens.access.clone())).await?;
        let mut account = client.account(&client.username());
        account.auth = method.clone();
        let (secrets, key, r) = (self.secrets.clone(), account.key.clone(), refresh.clone());
        tokio::task::spawn_blocking(move || secrets.set(&key, &r)).await??;
        let acc = account.clone();
        if let Err(e) = with_db(&self.db, move |s| s.upsert_account(&acc)).await {
            let (secrets, key) = (self.secrets.clone(), account.key.clone());
            let _ = tokio::task::spawn_blocking(move || secrets.delete(&key)).await;
            return Err(e.into());
        }
        let renew_after = tokens.expires_at.map(|at| {
            std::time::Duration::from_secs((at - now_secs() - RENEW_MARGIN_SECS).max(30) as u64)
        });
        let auth = SessionAuth::OAuth(Arc::new(OAuthTokens::new(
            method,
            refresh,
            None,
            self.secrets.clone(),
            account.key.clone(),
        )));
        self.stop_session(account.key.as_str()).await;
        self.emit(AppEvent::AccountsChanged);
        self.start_session(
            account.clone(),
            auth,
            Some(Connection {
                client,
                renew_after,
            }),
        )
        .await;
        Ok(account)
    }

    /// Drop the local copy of the mail and sync it again from the server.
    /// Drafts, queued actions and settings are kept.
    pub async fn reset_cache(&self, key: &str) -> Result<(), CommandError> {
        let account = self.require(key).await?;
        self.stop_session(key).await;
        let k = key.to_owned();
        with_db(&self.db, move |s| s.clear_cache(&k)).await?;
        self.emit(AppEvent::Synced {
            account: key.to_owned(),
            mailboxes: true,
            emails: true,
            threads: true,
            contacts: false,
            files: false,
            calendars: false,
            identities: false,
        });
        self.start(&account).await
    }

    /// Stop waiting for a browser sign-in.
    pub fn cancel_login(&self) {
        if let Some(tx) = self.pending_login.lock().unwrap().take() {
            let _ = tx.send(());
        }
    }

    /// Start (or keep) the sessions of all stored accounts. Returns at once;
    /// connecting and syncing happen in the background (see [`AppEvent`]).
    /// An account whose secret is gone gets `AuthFailed` instead.
    pub async fn start_all(&self) -> Result<Vec<AccountInfo>, CommandError> {
        let infos = self.account_infos().await?;
        // Own accounts first: shared ones sign in through them.
        let (own, shared): (Vec<&AccountInfo>, Vec<&AccountInfo>) =
            infos.iter().partition(|i| i.account.shared_from.is_none());
        for info in own.into_iter().chain(shared) {
            if let Err(error) = self.start(&info.account).await {
                self.set_status(info.account.key.as_str(), ConnStatus::Stopped);
                self.emit(AppEvent::AuthFailed {
                    account: info.account.key.as_str().to_owned(),
                    error,
                });
            }
        }
        Ok(infos)
    }

    /// The user changed the account's password on the server. When Tern signs in
    /// with that very password (not an app password or OAuth), keep the new one
    /// and reconnect, shared accounts included; otherwise nothing changes here.
    /// Returns whether Tern's own sign-in was updated.
    pub async fn password_changed(
        &self,
        key: &str,
        old: &Secret,
        new: &Secret,
    ) -> Result<bool, CommandError> {
        let account = self.require(key).await?;
        if !matches!(account.auth, AuthMethod::Basic) {
            return Ok(false);
        }
        let (secrets, k) = (self.secrets.clone(), account.key.clone());
        let stored = tokio::task::spawn_blocking(move || secrets.get(&k)).await??;
        if stored.is_none_or(|s| s.expose() != old.expose()) {
            return Ok(false);
        }
        let (secrets, k, pw) = (self.secrets.clone(), account.key.clone(), new.clone());
        tokio::task::spawn_blocking(move || secrets.set(&k, &pw)).await??;
        let all = with_db(&self.db, |s| s.accounts()).await?;
        let shared: Vec<Account> = all
            .into_iter()
            .filter(|a| a.shared_from.as_ref().is_some_and(|p| p.as_str() == key))
            .collect();
        for a in &shared {
            self.stop_session(a.key.as_str()).await;
        }
        self.stop_session(key).await;
        self.start(&account).await?;
        for a in &shared {
            let _ = self.start(a).await;
        }
        Ok(true)
    }

    /// Start (or keep) the session of one account.
    pub async fn start(&self, account: &Account) -> Result<(), CommandError> {
        let account = account.clone();
        if self
            .sessions
            .lock()
            .await
            .contains_key(account.key.as_str())
        {
            return Ok(());
        }
        if let Some(parent) = &account.shared_from {
            // Shared mail signs in as the account it was shared with.
            let auth = self.auths.lock().unwrap().get(parent.as_str()).cloned();
            match auth {
                Some(auth) => self.start_session(account, auth, None).await,
                None => self.set_status(account.key.as_str(), ConnStatus::Stopped),
            }
            return Ok(());
        }
        let (secrets, key) = (self.secrets.clone(), account.key.clone());
        let secret = tokio::task::spawn_blocking(move || secrets.get(&key))
            .await??
            .ok_or_else(|| {
                CommandError::new(
                    ErrorKind::NeedsLogin,
                    "the saved sign-in is missing from the keyring; sign in again",
                )
            })?;
        let auth = match &account.auth {
            AuthMethod::Basic => SessionAuth::Basic(Credentials::Basic {
                username: account.username.clone(),
                password: secret,
            }),
            method @ AuthMethod::OAuth { .. } => SessionAuth::OAuth(Arc::new(OAuthTokens::new(
                method.clone(),
                secret,
                None,
                self.secrets.clone(),
                account.key.clone(),
            ))),
        };
        self.start_session(account, auth, None).await;
        Ok(())
    }

    async fn start_session(&self, account: Account, auth: SessionAuth, first: Option<Connection>) {
        let mut sessions = self.sessions.lock().await;
        if sessions.contains_key(account.key.as_str()) {
            return;
        }
        self.set_status(account.key.as_str(), ConnStatus::Connecting);
        if account.shared_from.is_none() {
            self.auths
                .lock()
                .unwrap()
                .insert(account.key.as_str().to_owned(), auth.clone());
        }

        let first = Arc::new(StdMutex::new(first));
        let server = account.server.clone();
        // A shared account: its id and what it holds (mail, calendars).
        let shared_id = account.shared_from.as_ref().map(|_| {
            let has = |c: &str| account.capabilities.iter().any(|x| x == c);
            (
                account.jmap_account_id.clone(),
                has(tern_jmap::CAP_MAIL),
                has("urn:ietf:params:jmap:calendars"),
            )
        });
        let connect = move || {
            let (first, server, auth, shared_id) = (
                first.clone(),
                server.clone(),
                auth.clone(),
                shared_id.clone(),
            );
            async move {
                // Reuse the connection from login for the first round.
                let reuse = first.lock().unwrap().take();
                if let Some(conn) = reuse {
                    return Ok(conn);
                }
                let (creds, renew_after) = match &auth {
                    SessionAuth::Basic(creds) => (creds.clone(), None),
                    SessionAuth::OAuth(tokens) => {
                        let (access, renew) = tokens.access().await?;
                        (Credentials::Bearer(access), renew)
                    }
                };
                let client = JmapClient::connect(&server, &creds).await?;
                Ok(Connection {
                    client: match &shared_id {
                        Some((id, mail, calendars)) => client.use_shared(id, *mail, *calendars)?,
                        None => client,
                    },
                    renew_after,
                })
            }
        };

        let (db, events, engines, statuses) = (
            self.db.clone(),
            self.events.clone(),
            self.engines.clone(),
            self.statuses.clone(),
        );
        let key = account.key.as_str().to_owned();
        let k = key.clone();
        let username = account.username.clone();
        let auth_method = account.auth.clone();
        let is_shared = account.shared_from.is_some();
        let discovered = self.discovered.clone();
        let wake = Arc::new(tokio::sync::Notify::new());
        let task = tokio::spawn(run_session(
            connect,
            db.clone(),
            key.clone(),
            wake.clone(),
            move |event| {
                let set_status = |s: ConnStatus| {
                    statuses.lock().unwrap().insert(k.clone(), s.clone());
                    events(AppEvent::Status {
                        account: k.clone(),
                        status: s,
                    });
                };
                match event {
                    SessionEvent::Connected(engine) => {
                        if !is_shared {
                            // Session URLs and capabilities may change between connections.
                            let mut fresh = engine.server().account(&username);
                            fresh.auth = auth_method.clone();
                            let changed = db.lock().ok().is_some_and(|store| {
                                let before = store.account(&k).ok().flatten();
                                let _ = store.upsert_account(&fresh);
                                before.as_ref() != Some(&fresh)
                            });
                            if changed {
                                events(AppEvent::AccountsChanged);
                            }
                            let _ = discovered.send((k.clone(), engine.server().shared_accounts()));
                        }
                        engines.write().unwrap().insert(k.clone(), engine);
                        set_status(ConnStatus::Online);
                    }
                    SessionEvent::Synced(report) => emit_report(&events, &k, report),
                    SessionEvent::Offline { message, retry_in } => {
                        engines.write().unwrap().remove(&k);
                        set_status(ConnStatus::Offline {
                            message,
                            retry_in_secs: retry_in.as_secs(),
                        });
                    }
                    SessionEvent::AuthFailed(e) => {
                        engines.write().unwrap().remove(&k);
                        set_status(ConnStatus::Stopped);
                        let mut error: CommandError = e.into();
                        if matches!(auth_method, AuthMethod::OAuth { .. }) {
                            error.message = "your sign-in has expired; please sign in again".into();
                        }
                        events(AppEvent::AuthFailed {
                            account: k.clone(),
                            error,
                        });
                    }
                }
            },
        ));
        sessions.insert(key, Session { task, wake });
    }

    pub fn event_sink(&self) -> EventSink {
        self.events.clone()
    }

    pub fn emit(&self, event: AppEvent) {
        (self.events)(event);
    }

    /// Ask the session to deliver queued actions now (or, while offline, to
    /// try reconnecting now) instead of waiting for the next sync.
    pub async fn kick(&self, key: &str) {
        if let Some(session) = self.sessions.lock().await.get(key) {
            session.wake.notify_one();
        }
    }

    /// `kick` for every account (the "Sync now" command).
    pub async fn kick_all(&self) {
        for session in self.sessions.lock().await.values() {
            session.wake.notify_one();
        }
    }

    /// Actions not yet confirmed by the server, per account.
    pub async fn pending_counts(&self) -> Result<HashMap<String, u32>, CommandError> {
        Ok(with_db(&self.db, |s| {
            let mut out = HashMap::new();
            for account in s.accounts()? {
                let key = account.key.as_str().to_owned();
                let n = s.pending_count(&key)?;
                out.insert(key, n);
            }
            Ok(out)
        })
        .await?)
    }

    fn set_status(&self, key: &str, s: ConnStatus) {
        self.statuses
            .lock()
            .unwrap()
            .insert(key.to_owned(), s.clone());
        (self.events)(AppEvent::Status {
            account: key.to_owned(),
            status: s,
        });
    }

    async fn stop_session(&self, key: &str) {
        // Dropping the session aborts its task.
        self.sessions.lock().await.remove(key);
        self.engines.write().unwrap().remove(key);
        self.set_status(key, ConnStatus::Stopped);
    }

    /// Look again at what's shared with each connected own account (sharing
    /// changes don't reach a running session otherwise).
    pub async fn rediscover_shared(&self) -> Result<(), CommandError> {
        let own: Vec<Account> = with_db(&self.db, |s| s.accounts())
            .await?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .collect();
        for account in own {
            let key = account.key.as_str().to_owned();
            let Some(engine) = self.engine(&key) else {
                continue;
            };
            if let Ok(found) = engine.server().current_shared_accounts().await {
                self.update_shared(&key, found).await?;
            }
        }
        Ok(())
    }

    /// The receiver of shared-account discoveries (taken once, by the app).
    pub fn take_discoveries(&self) -> Option<tokio::sync::mpsc::UnboundedReceiver<Discovery>> {
        self.discoveries.lock().unwrap().take()
    }

    /// Bring the shared accounts of `parent` in line with what its session
    /// found: add (and start) new ones, forget those no longer shared.
    pub async fn update_shared(
        &self,
        parent: &str,
        found: Vec<tern_jmap::SharedAccount>,
    ) -> Result<(), CommandError> {
        let p = parent.to_owned();
        let Some(parent) = with_db(&self.db, move |s| s.account(&p)).await? else {
            return Ok(());
        };
        let existing: Vec<Account> = with_db(&self.db, |s| s.accounts())
            .await?
            .into_iter()
            .filter(|a| a.shared_from.as_ref() == Some(&parent.key))
            .collect();
        // What is really shared through each (Stalwart lists every capability).
        let mut found = found;
        if let Some(engine) = self.engine(parent.key.as_str()) {
            for shared in &mut found {
                if let Ok((mail, calendars)) = engine.server().probe_shared(&shared.id).await {
                    shared.mail = mail;
                    shared.calendars = calendars;
                }
            }
        }
        found.retain(|s| s.mail || s.calendars);
        let mut changed = false;
        for shared in &found {
            let account = JmapClient::shared_account(&parent, shared);
            let before = existing.iter().find(|a| a.key == account.key);
            if before != Some(&account) {
                // New, or what's shared through it changed (e.g. a calendar too).
                let restart = before.is_some();
                let stored = account.clone();
                with_db(&self.db, move |s| s.upsert_account(&stored)).await?;
                if restart {
                    self.stop_session(account.key.as_str()).await;
                }
                changed = true;
            }
            self.start(&account).await?;
        }
        for gone in existing
            .iter()
            .filter(|a| !found.iter().any(|f| f.id == a.jmap_account_id))
        {
            self.forget(gone).await?;
            changed = true;
        }
        if changed {
            self.emit(AppEvent::AccountsChanged);
        }
        Ok(())
    }

    /// Stop an account's session and delete its cached data (not its secret).
    async fn forget(&self, account: &Account) -> Result<(), CommandError> {
        let key = account.key.as_str().to_owned();
        self.stop_session(&key).await;
        self.statuses.lock().unwrap().remove(&key);
        with_db(&self.db, move |s| s.remove_account(&key)).await?;
        Ok(())
    }

    /// Forget the account: stop its session, delete its secret and all its cached data.
    /// Mail shared with it goes too; a shared account itself has no secret.
    pub async fn logout(&self, key: &str) -> Result<(), CommandError> {
        self.stop_session(key).await;
        self.statuses.lock().unwrap().remove(key);
        let k = key.to_owned();
        let Some(account) = with_db(&self.db, move |s| s.account(&k)).await? else {
            return Ok(());
        };
        if account.shared_from.is_some() {
            self.forget(&account).await?;
            self.emit(AppEvent::AccountsChanged);
            return Ok(());
        }
        for child in with_db(&self.db, |s| s.accounts())
            .await?
            .into_iter()
            .filter(|a| a.shared_from.as_ref() == Some(&account.key))
        {
            self.forget(&child).await?;
        }
        self.auths.lock().unwrap().remove(key);
        if let method @ AuthMethod::OAuth { .. } = &account.auth {
            // Revoke the refresh token so it can't be used again (best effort:
            // signing out must also work offline).
            let (secrets, key) = (self.secrets.clone(), account.key.clone());
            if let Ok(Ok(Some(refresh))) =
                tokio::task::spawn_blocking(move || secrets.get(&key)).await
            {
                let _ = tokio::time::timeout(
                    std::time::Duration::from_secs(5),
                    oauth::revoke(method, &refresh),
                )
                .await;
            }
        }
        let (secrets, key) = (self.secrets.clone(), account.key.clone());
        tokio::task::spawn_blocking(move || secrets.delete(&key)).await??;
        let key = account.key.as_str().to_owned();
        with_db(&self.db, move |s| s.remove_account(&key)).await?;
        self.emit(AppEvent::AccountsChanged);
        Ok(())
    }

    #[cfg(test)]
    pub async fn has_session(&self, key: &str) -> bool {
        self.sessions.lock().await.contains_key(key)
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
