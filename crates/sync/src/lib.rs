//! Sync engine for Tern: keeps the local SQLite cache in step with the JMAP
//! server using per-type state strings and `Foo/changes`, with a full resync
//! of a type when the server answers `cannotCalculateChanges`.
//!
//! Order matters: mailboxes, then emails, then threads. The initial email sync
//! pulls the newest [`SyncEngine::INITIAL_PAGE`] threads of every mailbox;
//! older mail is fetched on demand by [`SyncEngine::ensure_page`].
//!
//! Local actions wait in the store's operation queue; every sync first
//! replays them (in order) and only then pulls server changes, so a pull never
//! overwrites an optimistic change that hasn't reached the server yet.

mod calendar_io;
mod calendars;
mod contacts;
mod drafts;
mod files;
mod followup;
mod session;

use std::sync::{Arc, Mutex};

use tern_core::EmailOp;
use tern_jmap::{JmapError, MailServer, PageStart};
use tern_store::{StateKind, Store, StoreError};

pub use calendar_io::import_ics;
pub use session::{Connection, SessionEvent, run_session};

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
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SyncReport {
    pub mailboxes: bool,
    pub emails: bool,
    pub threads: bool,
    pub contacts: bool,
    pub files: bool,
    pub calendars: bool,
    /// Sending identities (signatures) changed on the server, e.g. in another app.
    pub identities: bool,
    /// Queued actions the server refused (already rolled back locally).
    pub rejected: Vec<String>,
}

impl SyncReport {
    pub fn any(&self) -> bool {
        self.mailboxes
            || self.emails
            || self.threads
            || self.contacts
            || self.files
            || self.calendars
            || self.identities
            || !self.rejected.is_empty()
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
    initial_page: u32,
    /// When the last full sync finished (Unix seconds, 0: not yet).
    synced_at: std::sync::atomic::AtomicI64,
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
            initial_page: Self::INITIAL_PAGE,
            synced_at: std::sync::atomic::AtomicI64::new(0),
        }
    }

    /// Override the first-sync page size (tests use tiny pages).
    pub fn with_initial_page(mut self, threads: u32) -> Self {
        self.initial_page = threads.max(1);
        self
    }

    pub fn server(&self) -> &Arc<S> {
        &self.server
    }

    /// When the last [`Self::sync_all`] finished (Unix seconds), if one did.
    pub fn last_synced(&self) -> Option<i64> {
        let t = self.synced_at.load(std::sync::atomic::Ordering::Relaxed);
        (t > 0).then_some(t)
    }

    fn mark_synced(&self) {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64);
        self.synced_at
            .store(now, std::sync::atomic::Ordering::Relaxed);
    }

    /// Replay queued actions and push changed drafts, then bring mailboxes,
    /// emails and threads up to date.
    pub async fn sync_all(&self) -> Result<SyncReport, SyncError> {
        let _guard = self.lock.lock().await;
        if !self.server.supports_mail() {
            // A shared account holding only calendars.
            let calendars = self.sync_calendars().await?;
            self.mark_synced();
            return Ok(SyncReport {
                calendars,
                ..Default::default()
            });
        }
        let mut rejected = self.flush_queue().await?;
        let rolled_back = !rejected.is_empty();
        rejected.extend(self.sync_signatures().await?);
        let identities = self.sync_identities().await?;
        rejected.extend(self.sync_drafts().await?);
        // A rollback leaves the optimistic counters off: refetch them all.
        let mailboxes = if rolled_back {
            self.full_mailboxes().await?
        } else {
            self.sync_mailboxes().await?
        };
        let emails = self.sync_emails().await? || rolled_back;
        let threads = self.sync_threads().await?;
        let (contacts, refused) = self.sync_contacts().await?;
        rejected.extend(refused);
        let files = self.sync_files().await?;
        let calendars = self.sync_calendars().await?;
        self.move_due_mail().await?;
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64);
        let followed_up = self.settle_follow_ups(now).await?;
        let (muted, refused) = self.settle_muted().await?;
        rejected.extend(refused);
        let followed_up = followed_up || muted;
        self.mark_synced();
        Ok(SyncReport {
            mailboxes: mailboxes || followed_up,
            emails: emails || followed_up,
            threads,
            contacts,
            files,
            calendars,
            identities,
            rejected,
        })
    }

    /// New mail in a muted conversation: marked read and muted, then archived
    /// (queued like the user's own actions, sent at once).
    async fn settle_muted(&self) -> Result<(bool, Vec<String>), SyncError> {
        let account = self.account.clone();
        let found = with_db(&self.db, move |s| s.muted_arrivals(&account)).await?;
        if found.is_empty() {
            return Ok((false, Vec::new()));
        }
        let mut by_inbox: std::collections::BTreeMap<String, Vec<String>> = Default::default();
        for (id, inbox) in found {
            by_inbox.entry(inbox).or_default().push(id);
        }
        for (inbox, ids) in by_inbox {
            let ops = [
                EmailOp::SetKeyword {
                    email_ids: ids.clone(),
                    keyword: tern_core::MUTED.into(),
                    value: true,
                },
                EmailOp::SetKeyword {
                    email_ids: ids.clone(),
                    keyword: "$seen".into(),
                    value: true,
                },
                EmailOp::Move {
                    email_ids: ids,
                    from: inbox,
                    to: tern_core::MailboxTarget::Role {
                        role: "archive".into(),
                        name: "Archive".into(),
                    },
                },
            ];
            let account = self.account.clone();
            with_db(&self.db, move |s| {
                for op in &ops {
                    s.enqueue(&account, op)?;
                }
                Ok(())
            })
            .await?;
        }
        Ok((true, self.flush_queue().await?))
    }

    /// Scheduled mail that went out → Sent, snoozed mail that is due → Inbox.
    /// Asks the server only when the cache shows something waiting; the moves
    /// come back through push like any other change.
    async fn move_due_mail(&self) -> Result<(), SyncError> {
        let account = self.account.clone();
        let waiting = with_db(&self.db, move |s| s.mailboxes(&account))
            .await?
            .iter()
            .any(|m| {
                matches!(m.role.as_deref(), Some("scheduled" | "snoozed")) && m.total_emails > 0
            });
        if !waiting {
            return Ok(());
        }
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64);
        match self.server.move_due_mail(now).await {
            Ok(_) | Err(JmapError::Rejected(_)) => Ok(()),
            Err(e) => Err(e.into()),
        }
    }

    /// Send queued actions in order. Stops (keeping the rest queued) on
    /// network trouble; rolls back and reports actions the server refuses.
    async fn flush_queue(&self) -> Result<Vec<String>, SyncError> {
        let account = self.account.clone();
        let ops = with_db(&self.db, move |s| s.pending_ops(&account)).await?;
        let mut rejected = Vec::new();
        for queued in ops {
            let refused: Vec<(String, String)> = match self.server.apply_op(&queued.op).await {
                Ok(outcome) => outcome.rejected,
                Err(JmapError::Rejected(reason)) => queued
                    .op
                    .email_ids()
                    .iter()
                    .map(|id| (id.clone(), reason.clone()))
                    .collect(),
                Err(e) => {
                    let (account, id, msg) = (self.account.clone(), queued.id, e.to_string());
                    with_db(&self.db, move |s| s.note_attempt(&account, id, &msg)).await?;
                    return Err(e.into());
                }
            };
            let (account, id) = (self.account.clone(), queued.id);
            if refused.is_empty() {
                with_db(&self.db, move |s| s.complete_op(&account, id)).await?;
            } else {
                rejected.push(format!(
                    "Couldn't {}: {}",
                    queued.op.describe(),
                    refused[0].1
                ));
                let ids: Vec<String> = refused.into_iter().map(|(id, _)| id).collect();
                with_db(&self.db, move |s| s.reject_op(&account, id, &ids)).await?;
            }
        }
        Ok(rejected)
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
                // Shared accounts: Stalwart leaves deletions out of the
                // changes, so check that the cached emails still exist.
                if ch.new_state != since && self.server.is_shared_account() {
                    changed |= self.drop_missing_emails().await?;
                }
                return Ok(changed);
            }
            since = ch.new_state;
        }
    }

    /// Forget cached emails the server no longer has (see `sync_emails`).
    async fn drop_missing_emails(&self) -> Result<bool, SyncError> {
        let account = self.account.clone();
        let ids = with_db(&self.db, move |s| s.email_ids(&account)).await?;
        if ids.is_empty() {
            return Ok(false);
        }
        let gone = self.server.missing_emails(&ids).await?;
        if gone.is_empty() {
            return Ok(false);
        }
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.apply_email_changes(&account, &[], &gone, None)
        })
        .await?;
        Ok(true)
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
                .query_mailbox(&mailbox.id, &PageStart::Position(0), self.initial_page)
                .await?;
            email_state.get_or_insert(page.email_state.clone());
            thread_state.get_or_insert(page.thread_state.clone());
            self.store_page(&mailbox.id, 0, page).await?;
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

    /// Store a list page (rows + every email of their threads) and advance the
    /// mailbox's paging cursor past it. Returns the number of list rows.
    async fn store_page(
        &self,
        mailbox_id: &str,
        fetched_before: u32,
        page: tern_jmap::QueryPage,
    ) -> Result<u32, SyncError> {
        let (account, mailbox) = (self.account.clone(), mailbox_id.to_owned());
        with_db(&self.db, move |s| {
            s.apply_email_changes(&account, &page.thread_emails, &[], None)?;
            s.apply_email_changes(&account, &page.emails, &[], None)?;
            s.apply_thread_changes(&account, &page.threads, &[], None)?;
            let rows = page.emails.len() as u32;
            if let Some(last) = page.emails.last() {
                s.set_page_cursor(&account, &mailbox, &last.id, fetched_before + rows)?;
            }
            Ok(rows)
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
        let (cursor, total) = with_db(&self.db, move |s| {
            let cursor = s.page_cursor(&account, &id)?;
            let total = s
                .mailbox(&account, &id)?
                .map(|m| m.total_threads)
                .unwrap_or(0);
            Ok((cursor, total))
        })
        .await?;
        // Count rows fetched from the server, not rows cached: the cache also
        // holds thread members and changes that aren't part of this list's prefix.
        let fetched = cursor.as_ref().map_or(0, |c| c.1);
        let wanted = offset.saturating_add(limit);
        if wanted <= fetched || fetched >= total {
            return Ok(false);
        }
        let count = (wanted - fetched).max(limit);
        let start = match &cursor {
            Some((anchor, _)) => PageStart::After(anchor.clone()),
            None => PageStart::Position(0),
        };
        let page = match self.server.query_mailbox(mailbox_id, &start, count).await {
            Err(JmapError::AnchorNotFound) => {
                self.server
                    .query_mailbox(mailbox_id, &PageStart::Position(fetched), count)
                    .await?
            }
            other => other?,
        };
        Ok(self.store_page(mailbox_id, fetched, page).await? > 0)
    }
}

#[cfg(test)]
mod tests;
