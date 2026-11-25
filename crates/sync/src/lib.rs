//! Sync engine for Tern: keeps the local SQLite cache in step with the JMAP
//! server using per-type state strings and `Foo/changes`, with a full resync
//! of a type when the server answers `cannotCalculateChanges`.
//!
//! Order matters: mailboxes, then emails, then threads. The initial email sync
//! pulls the newest [`SyncEngine::INITIAL_PAGE`] threads of every mailbox;
//! older mail is fetched on demand by [`SyncEngine::ensure_page`].
//!
//! The offline operation queue arrives in milestone 5.

mod session;

use std::sync::{Arc, Mutex};

use tern_jmap::{JmapError, MailServer};
use tern_store::{StateKind, Store, StoreError};

pub use session::{SessionEvent, run_session};

/// The cache, shared between the engine and the app's read commands.
pub type Db = Arc<Mutex<Store>>;

#[derive(Debug, thiserror::Error)]
pub enum SyncError {
    #[error(transparent)]
    Jmap(#[from] JmapError),
    #[error(transparent)]
    Store(#[from] StoreError),
    #[error("internal error: {0}")]
    Internal(String),
}

/// What changed in the cache during a sync, so the UI knows what to reload.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct SyncReport {
    pub mailboxes: bool,
    pub emails: bool,
    pub threads: bool,
}

impl SyncReport {
    pub fn any(&self) -> bool {
        self.mailboxes || self.emails || self.threads
    }
}

/// Run a closure against the store on the blocking pool.
pub async fn with_db<T, F>(db: &Db, f: F) -> Result<T, SyncError>
where
    T: Send + 'static,
    F: FnOnce(&mut Store) -> Result<T, StoreError> + Send + 'static,
{
    let db = db.clone();
    tokio::task::spawn_blocking(move || {
        let mut store = db
            .lock()
            .map_err(|_| SyncError::Internal("store lock poisoned".into()))?;
        f(&mut store).map_err(SyncError::from)
    })
    .await
    .map_err(|e| SyncError::Internal(e.to_string()))?
}

pub struct SyncEngine<S: MailServer> {
    server: Arc<S>,
    db: Db,
    account: String,
    /// Serialises syncs: concurrent ones would only redo the same work.
    lock: tokio::sync::Mutex<()>,
}

impl<S: MailServer + 'static> SyncEngine<S> {
    /// Threads fetched per mailbox on the first sync.
    pub const INITIAL_PAGE: u32 = 200;
    /// `maxChanges` for `Email/changes` and `Thread/changes` (stays below maxObjectsInGet).
    pub const MAX_CHANGES: usize = 250;
    /// Threads per `Thread/get` when refetching after a reset.
    const THREAD_CHUNK: usize = 250;

    pub fn new(server: Arc<S>, db: Db, account: impl Into<String>) -> Self {
        Self {
            server,
            db,
            account: account.into(),
            lock: tokio::sync::Mutex::new(()),
        }
    }

    pub fn server(&self) -> &Arc<S> {
        &self.server
    }

    /// Bring mailboxes, emails and threads up to date.
    pub async fn sync_all(&self) -> Result<SyncReport, SyncError> {
        let _guard = self.lock.lock().await;
        Ok(SyncReport {
            mailboxes: self.sync_mailboxes().await?,
            emails: self.sync_emails().await?,
            threads: self.sync_threads().await?,
        })
    }

    async fn state(&self, kind: StateKind) -> Result<Option<String>, SyncError> {
        let account = self.account.clone();
        with_db(&self.db, move |s| s.state(&account, kind)).await
    }

    async fn sync_mailboxes(&self) -> Result<bool, SyncError> {
        let Some(mut since) = self.state(StateKind::Mailbox).await? else {
            return self.full_mailboxes().await;
        };
        let mut changed = false;
        loop {
            let ch = match self.server.mailbox_changes(&since).await {
                Ok(ch) => ch,
                Err(JmapError::CannotCalculateChanges) => return self.full_mailboxes().await,
                Err(e) => return Err(e.into()),
            };
            changed |= !ch.changed.is_empty() || !ch.destroyed.is_empty();
            let account = self.account.clone();
            let (list, gone, state) = (ch.changed, ch.destroyed, ch.new_state.clone());
            with_db(&self.db, move |s| {
                s.apply_mailbox_changes(&account, &list, &gone, &state)
            })
            .await?;
            if !ch.has_more || ch.new_state == since {
                return Ok(changed);
            }
            since = ch.new_state;
        }
    }

    async fn full_mailboxes(&self) -> Result<bool, SyncError> {
        let snap = self.server.mailboxes().await?;
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.replace_mailboxes(&account, &snap.list, &snap.state)
        })
        .await?;
        Ok(true)
    }

    async fn sync_emails(&self) -> Result<bool, SyncError> {
        let Some(mut since) = self.state(StateKind::Email).await? else {
            return self.initial_emails().await;
        };
        let mut changed = false;
        loop {
            let ch = match self.server.email_changes(&since, Self::MAX_CHANGES).await {
                Ok(ch) => ch,
                Err(JmapError::CannotCalculateChanges) => {
                    let account = self.account.clone();
                    with_db(&self.db, move |s| s.clear_emails(&account)).await?;
                    return self.initial_emails().await;
                }
                Err(e) => return Err(e.into()),
            };
            changed |= !ch.changed.is_empty() || !ch.destroyed.is_empty();
            let account = self.account.clone();
            let (list, gone, state) = (ch.changed, ch.destroyed, ch.new_state.clone());
            with_db(&self.db, move |s| {
                s.apply_email_changes(&account, &list, &gone, Some(&state))
            })
            .await?;
            if !ch.has_more || ch.new_state == since {
                return Ok(changed);
            }
            since = ch.new_state;
        }
    }

    /// First page of every mailbox. The Email state stored is the one from the
    /// first response, so anything that changes during the walk is replayed
    /// by the next `Email/changes` (upserts are idempotent).
    async fn initial_emails(&self) -> Result<bool, SyncError> {
        let account = self.account.clone();
        let mailboxes = with_db(&self.db, move |s| s.mailboxes(&account)).await?;
        let mut email_state: Option<String> = None;
        let mut thread_state: Option<String> = None;
        for mailbox in mailboxes {
            let page = self
                .server
                .query_mailbox(&mailbox.id, 0, Self::INITIAL_PAGE)
                .await?;
            email_state.get_or_insert(page.email_state.clone());
            thread_state.get_or_insert(page.thread_state.clone());
            self.store_page(page).await?;
        }
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            if let Some(state) = email_state {
                s.set_state(&account, StateKind::Email, &state)?;
            }
            if let Some(state) = thread_state
                && s.state(&account, StateKind::Thread)?.is_none()
            {
                s.set_state(&account, StateKind::Thread, &state)?;
            }
            Ok(())
        })
        .await?;
        Ok(true)
    }

    async fn store_page(&self, page: tern_jmap::QueryPage) -> Result<(), SyncError> {
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.apply_email_changes(&account, &page.emails, &[], None)?;
            s.apply_thread_changes(&account, &page.threads, &[], None)
        })
        .await
    }

    async fn sync_threads(&self) -> Result<bool, SyncError> {
        let Some(mut since) = self.state(StateKind::Thread).await? else {
            return self.refetch_threads().await;
        };
        let mut changed = false;
        loop {
            let ch = match self.server.thread_changes(&since, Self::MAX_CHANGES).await {
                Ok(ch) => ch,
                Err(JmapError::CannotCalculateChanges) => {
                    let account = self.account.clone();
                    with_db(&self.db, move |s| s.clear_threads(&account)).await?;
                    return self.refetch_threads().await;
                }
                Err(e) => return Err(e.into()),
            };
            changed |= !ch.changed.is_empty() || !ch.destroyed.is_empty();
            let account = self.account.clone();
            let (list, gone, state) = (ch.changed, ch.destroyed, ch.new_state.clone());
            with_db(&self.db, move |s| {
                s.apply_thread_changes(&account, &list, &gone, Some(&state))
            })
            .await?;
            if !ch.has_more || ch.new_state == since {
                return Ok(changed);
            }
            since = ch.new_state;
        }
    }

    /// Fetch every thread referenced by cached emails (after a Thread reset).
    async fn refetch_threads(&self) -> Result<bool, SyncError> {
        let account = self.account.clone();
        let ids = with_db(&self.db, move |s| s.referenced_thread_ids(&account)).await?;
        if ids.is_empty() {
            return Ok(false);
        }
        let mut state = None;
        for chunk in ids.chunks(Self::THREAD_CHUNK) {
            let snap = self.server.threads(chunk).await?;
            state.get_or_insert(snap.state);
            let account = self.account.clone();
            with_db(&self.db, move |s| {
                s.apply_thread_changes(&account, &snap.list, &[], None)
            })
            .await?;
        }
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.set_state(&account, StateKind::Thread, &state.unwrap_or_default())
        })
        .await?;
        Ok(true)
    }

    /// Make sure the cache can serve `offset..offset+limit` of the mailbox's
    /// list, fetching the next server page if it falls past what's cached.
    /// Returns whether anything was fetched.
    pub async fn ensure_page(
        &self,
        mailbox_id: &str,
        offset: u32,
        limit: u32,
    ) -> Result<bool, SyncError> {
        let (account, id) = (self.account.clone(), mailbox_id.to_owned());
        let (cached, total) = with_db(&self.db, move |s| {
            let cached = s.cached_thread_count(&account, &id)?;
            let total = s
                .mailbox(&account, &id)?
                .map(|m| m.total_threads)
                .unwrap_or(0);
            Ok((cached, total))
        })
        .await?;
        let wanted = offset.saturating_add(limit);
        if wanted <= cached || cached >= total {
            return Ok(false);
        }
        let page = self
            .server
            .query_mailbox(mailbox_id, cached, (wanted - cached).max(limit))
            .await?;
        let fetched = !page.emails.is_empty();
        self.store_page(page).await?;
        Ok(fetched)
    }
}

#[cfg(test)]
mod tests;
