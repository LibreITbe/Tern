//! The [`MailServer`] trait: everything the sync engine and reader need from a
//! JMAP server, so they can be tested against a fake. [`JmapClient`] is the
//! real implementation; each method is a single HTTP request, batched with
//! back-references where several JMAP calls are involved.

use std::future::Future;

use futures_util::{Stream, StreamExt};
use jmap_client::core::response::TaggedMethodResponse;
use jmap_client::email;
use jmap_client::event_source::PushNotification;
use jmap_client::thread;
use tern_core::{
    EmailOp, EmailSummary, FullEmail, Identity, Mailbox, MailboxTarget, SearchQuery, Thread,
};

type EmailFilter = jmap_client::core::query::Filter<email::query::Filter>;

/// The JMAP Email filter for a search: every part must match.
pub fn search_filter(q: &SearchQuery, mailbox: Option<&str>) -> EmailFilter {
    use email::query::Filter as F;
    use jmap_client::core::query::Filter as Q;
    let mut all: Vec<Q<F>> = Vec::new();
    let mut add = |f: F| all.push(f.into());
    q.text.iter().for_each(|t| add(F::text(t.clone())));
    q.from.iter().for_each(|t| add(F::from(t.clone())));
    q.to.iter().for_each(|t| add(F::to(t.clone())));
    q.subject.iter().for_each(|t| add(F::subject(t.clone())));
    if q.has_attachment {
        add(F::has_attachment(true));
    }
    match q.seen {
        Some(true) => add(F::has_keyword("$seen")),
        Some(false) => add(F::not_keyword("$seen")),
        None => {}
    }
    if q.flagged {
        add(F::has_keyword("$flagged"));
    }
    q.labels.iter().for_each(|k| add(F::has_keyword(k.clone())));
    if let Some(t) = q.before {
        add(F::before(t));
    }
    if let Some(t) = q.after {
        add(F::after(t));
    }
    if let Some(mb) = mailbox {
        add(F::in_mailbox(mb));
    }
    if !q.any_from.is_empty() {
        all.push(Q::or(
            q.any_from
                .iter()
                .map(|a| F::from(a.clone()))
                .collect::<Vec<_>>(),
        ));
    }
    if !q.any_party.is_empty() {
        all.push(Q::or(
            q.any_party
                .iter()
                .flat_map(|a| [F::from(a.clone()), F::to(a.clone()), F::cc(a.clone())])
                .collect::<Vec<_>>(),
        ));
    }
    Q::and(all)
}

use crate::{Hold, OutgoingMessage, Submitted};

use crate::mail::{convert_mailbox, convert_summary, list_properties};
use crate::{JmapClient, JmapError};

/// A full snapshot of some objects plus the state string it corresponds to.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Snapshot<T> {
    pub state: String,
    pub list: Vec<T>,
}

/// Result of `Foo/changes` with the created and updated objects already fetched.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Changes<T> {
    pub new_state: String,
    pub has_more: bool,
    /// Created and updated objects (both mean "upsert" for a cache).
    pub changed: Vec<T>,
    pub destroyed: Vec<String>,
}

/// Where a list page starts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PageStart {
    /// At this position of the server's list.
    Position(u32),
    /// Right after this email (anchor-based: robust against mail arriving at
    /// the top or being deleted above while the user pages).
    After(String),
}

/// One page of a mailbox's thread-collapsed list, with the states the data is valid for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueryPage {
    pub email_state: String,
    pub thread_state: String,
    pub position: u32,
    pub total: Option<u32>,
    /// The page itself: newest email per thread, newest first.
    /// `thread_size` is filled from `threads`.
    pub emails: Vec<EmailSummary>,
    /// Every email of the page's threads (in any mailbox), unordered.
    pub thread_emails: Vec<EmailSummary>,
    pub threads: Vec<Thread>,
}

/// Result of replaying one queued operation.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OpOutcome {
    /// Emails the server refused to change, with the reason.
    /// (Emails that no longer exist count as done, not as rejected.)
    pub rejected: Vec<(String, String)>,
}

/// Server-side state changes for the account (from push).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StateChange {
    pub mailbox: bool,
    pub email: bool,
    pub thread: bool,
    pub contacts: bool,
    pub files: bool,
    pub calendars: bool,
    /// Sending identities (signatures), e.g. edited in another app.
    pub identities: bool,
}

pub trait MailServer: Send + Sync {
    fn mailboxes(&self) -> impl Future<Output = Result<Snapshot<Mailbox>, JmapError>> + Send;

    fn mailbox_changes(
        &self,
        since: &str,
    ) -> impl Future<Output = Result<Changes<Mailbox>, JmapError>> + Send;

    fn email_changes(
        &self,
        since: &str,
        max: usize,
    ) -> impl Future<Output = Result<Changes<EmailSummary>, JmapError>> + Send;

    fn thread_changes(
        &self,
        since: &str,
        max: usize,
    ) -> impl Future<Output = Result<Changes<Thread>, JmapError>> + Send;

    fn query_mailbox(
        &self,
        mailbox_id: &str,
        start: &PageStart,
        limit: u32,
    ) -> impl Future<Output = Result<QueryPage, JmapError>> + Send;

    fn threads(
        &self,
        ids: &[String],
    ) -> impl Future<Output = Result<Snapshot<Thread>, JmapError>> + Send;

    /// Server-side search, newest first, one row per thread (`Email/query`).
    fn search(
        &self,
        query: &SearchQuery,
        mailbox: Option<&str>,
        position: u32,
        limit: u32,
    ) -> impl Future<Output = Result<QueryPage, JmapError>> + Send;

    fn thread_emails(
        &self,
        thread_id: &str,
    ) -> impl Future<Output = Result<Vec<FullEmail>, JmapError>> + Send;

    fn download(&self, blob_id: &str) -> impl Future<Output = Result<Vec<u8>, JmapError>> + Send;

    /// Replay a queued action with `Email/set`.
    fn apply_op(&self, op: &EmailOp) -> impl Future<Output = Result<OpOutcome, JmapError>> + Send;

    fn identities(&self) -> impl Future<Output = Result<Vec<Identity>, JmapError>> + Send;

    /// Save an identity's text and HTML signature.
    fn set_signature(
        &self,
        identity: &Identity,
    ) -> impl Future<Output = Result<(), JmapError>> + Send;

    // --- contacts (only called when `supports_contacts`) ---------------------------

    fn supports_contacts(&self) -> bool;

    fn address_books(
        &self,
    ) -> impl Future<Output = Result<Vec<tern_core::AddressBook>, JmapError>> + Send;

    fn all_cards(
        &self,
    ) -> impl Future<Output = Result<Snapshot<serde_json::Value>, JmapError>> + Send;

    fn card_changes(
        &self,
        since: &str,
    ) -> impl Future<Output = Result<Changes<serde_json::Value>, JmapError>> + Send;

    fn set_cards(
        &self,
        set: &crate::CardSet,
    ) -> impl Future<Output = Result<crate::CardSetResult, JmapError>> + Send;

    // --- files (only called when `supports_files`) --------------------------------

    fn supports_files(&self) -> bool;

    fn all_file_nodes(
        &self,
    ) -> impl Future<Output = Result<Snapshot<serde_json::Value>, JmapError>> + Send;

    fn file_node_changes(
        &self,
        since: &str,
    ) -> impl Future<Output = Result<Changes<serde_json::Value>, JmapError>> + Send;

    // --- calendars (only called when `supports_calendars`) ---------------------------

    fn supports_calendars(&self) -> bool;

    fn calendars(&self) -> impl Future<Output = Result<Vec<serde_json::Value>, JmapError>> + Send;

    fn all_events(
        &self,
    ) -> impl Future<Output = Result<Snapshot<serde_json::Value>, JmapError>> + Send;

    fn event_changes(
        &self,
        since: &str,
    ) -> impl Future<Output = Result<Changes<serde_json::Value>, JmapError>> + Send;

    /// Upload bytes as a blob; returns the blob id.
    fn upload(
        &self,
        data: Vec<u8>,
        mime_type: &str,
    ) -> impl Future<Output = Result<String, JmapError>> + Send;

    /// Store a draft in Drafts, replacing `replace`; returns the new email id.
    fn save_draft(
        &self,
        msg: &OutgoingMessage,
        replace: Option<&str>,
    ) -> impl Future<Output = Result<String, JmapError>> + Send;

    /// Send (moving to Sent, or Scheduled when held until later), destroying
    /// the draft copy `replace`.
    fn send(
        &self,
        msg: &OutgoingMessage,
        identity_id: &str,
        replace: Option<&str>,
        hold: Hold,
    ) -> impl Future<Output = Result<Submitted, JmapError>> + Send;

    /// Does this account sync mail? (A shared account may hold only calendars.)
    fn supports_mail(&self) -> bool {
        true
    }

    /// Of `ids`, the ones the server no longer has. Shared accounts need it:
    /// Stalwart v1.2 (verified) leaves deletions out of a shared account's
    /// `Email/changes`.
    fn missing_emails(
        &self,
        _ids: &[String],
    ) -> impl Future<Output = Result<Vec<String>, JmapError>> + Send {
        async { Ok(Vec::new()) }
    }

    /// Whether this is someone else's account shared with the user.
    fn is_shared_account(&self) -> bool {
        false
    }

    /// Send a message built by Tern itself (PGP/MIME), see
    /// [`JmapClient::send_raw`]. Servers that can't do that refuse.
    #[allow(clippy::too_many_arguments)]
    fn send_raw(
        &self,
        _raw: Vec<u8>,
        _from: &str,
        _rcpt: &[String],
        _identity_id: &str,
        _replace: Option<&str>,
        _hold: Hold,
        _follow_up_at: Option<i64>,
    ) -> impl Future<Output = Result<Submitted, JmapError>> + Send {
        async { Err(JmapError::Rejected("can't send this message".into())) }
    }

    /// Move scheduled mail that went out to Sent and wake snoozed mail that is
    /// due. Returns how many messages moved.
    fn move_due_mail(&self, _now: i64) -> impl Future<Output = Result<u32, JmapError>> + Send {
        async { Ok(0) }
    }

    /// Sender addresses and arrival time of every email in a thread (to see
    /// whether a sent message was answered when the thread isn't fully cached).
    fn thread_senders(
        &self,
        thread_id: &str,
    ) -> impl Future<Output = Result<Vec<(Vec<String>, i64)>, JmapError>> + Send;

    /// Settle a due follow-up reminder: drop its `$followup-<time>` keywords
    /// and, when nobody replied, put the email back in the Inbox, unread,
    /// marked `$followup`. Returns false when there was nothing (left) to do.
    fn finish_follow_up(
        &self,
        email_id: &str,
        now: i64,
        back_to_inbox: bool,
    ) -> impl Future<Output = Result<bool, JmapError>> + Send;
}

fn expect_responses(
    responses: Vec<TaggedMethodResponse>,
    n: usize,
) -> Result<Vec<TaggedMethodResponse>, JmapError> {
    if responses.len() == n {
        Ok(responses)
    } else {
        Err(JmapError::Server(format!(
            "expected {n} method responses, got {}",
            responses.len()
        )))
    }
}

fn convert_thread(t: &jmap_client::thread::Thread) -> Thread {
    Thread {
        id: t.id().to_owned(),
        email_ids: t.email_ids().to_vec(),
    }
}

impl MailServer for JmapClient {
    async fn mailboxes(&self) -> Result<Snapshot<Mailbox>, JmapError> {
        let mut req = self.inner.build();
        req.get_mailbox().account_id(&self.mail_account_id);
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::MailboxGetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        Ok(Snapshot {
            state: res.take_state(),
            list: res.take_list().iter().map(convert_mailbox).collect(),
        })
    }

    async fn mailbox_changes(&self, since: &str) -> Result<Changes<Mailbox>, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();
        let ch = req.changes_mailbox(since);
        ch.account_id(account);
        let (created, updated) = (ch.created_reference(), ch.updated_reference());
        req.get_mailbox().account_id(account).ids_ref(created);
        req.get_mailbox().account_id(account).ids_ref(updated);

        let _permit = self.permit().await;
        let mut r = expect_responses(send(req).await?, 3)?;
        let (upd, cre, changes) = (r.pop().unwrap(), r.pop().unwrap(), r.pop().unwrap());
        // `cannotCalculateChanges` first (the gets built on it only say
        // `invalidResultReference`): the engine resyncs on that one.
        let mut changes = changes
            .unwrap_changes_mailbox()
            .map_err(JmapError::from_client)?;
        let mut cre = cre.unwrap_get_mailbox().map_err(JmapError::from_client)?;
        let mut upd = upd.unwrap_get_mailbox().map_err(JmapError::from_client)?;
        let mut changed: Vec<Mailbox> = cre.take_list().iter().map(convert_mailbox).collect();
        changed.extend(upd.take_list().iter().map(convert_mailbox));
        Ok(Changes {
            new_state: changes.take_new_state(),
            has_more: changes.has_more_changes(),
            changed,
            destroyed: changes.take_destroyed(),
        })
    }

    async fn email_changes(
        &self,
        since: &str,
        max: usize,
    ) -> Result<Changes<EmailSummary>, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();
        let ch = req.changes_email(since);
        ch.account_id(account).max_changes(max);
        let (created, updated) = (ch.created_reference(), ch.updated_reference());
        req.get_email()
            .account_id(account)
            .ids_ref(created)
            .properties(list_properties());
        req.get_email()
            .account_id(account)
            .ids_ref(updated)
            .properties(list_properties());

        let _permit = self.permit().await;
        let mut r = expect_responses(send(req).await?, 3)?;
        let (upd, cre, changes) = (r.pop().unwrap(), r.pop().unwrap(), r.pop().unwrap());
        // `cannotCalculateChanges` first (the gets built on it only say
        // `invalidResultReference`): the engine resyncs on that one.
        let mut changes = changes
            .unwrap_changes_email()
            .map_err(JmapError::from_client)?;
        let mut cre = cre.unwrap_get_email().map_err(JmapError::from_client)?;
        let mut upd = upd.unwrap_get_email().map_err(JmapError::from_client)?;
        let mut changed: Vec<EmailSummary> = cre
            .take_list()
            .iter()
            .map(|e| convert_summary(e, 0))
            .collect();
        changed.extend(upd.take_list().iter().map(|e| convert_summary(e, 0)));
        Ok(Changes {
            new_state: changes.take_new_state(),
            has_more: changes.has_more_changes(),
            changed,
            destroyed: changes.take_destroyed(),
        })
    }

    async fn thread_changes(&self, since: &str, max: usize) -> Result<Changes<Thread>, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();
        let ch = req.changes_thread(since);
        ch.account_id(account).max_changes(max);
        let (created, updated) = (ch.created_reference(), ch.updated_reference());
        req.get_thread().account_id(account).ids_ref(created);
        req.get_thread().account_id(account).ids_ref(updated);

        let _permit = self.permit().await;
        let mut r = expect_responses(send(req).await?, 3)?;
        let (upd, cre, changes) = (r.pop().unwrap(), r.pop().unwrap(), r.pop().unwrap());
        // `cannotCalculateChanges` first (the gets built on it only say
        // `invalidResultReference`): the engine resyncs on that one.
        let mut changes = changes
            .unwrap_changes_thread()
            .map_err(JmapError::from_client)?;
        let mut cre = cre.unwrap_get_thread().map_err(JmapError::from_client)?;
        let mut upd = upd.unwrap_get_thread().map_err(JmapError::from_client)?;
        let mut changed: Vec<Thread> = cre.take_list().iter().map(convert_thread).collect();
        changed.extend(upd.take_list().iter().map(convert_thread));
        Ok(Changes {
            new_state: changes.take_new_state(),
            has_more: changes.has_more_changes(),
            changed,
            destroyed: changes.take_destroyed(),
        })
    }

    async fn query_mailbox(
        &self,
        mailbox_id: &str,
        start: &PageStart,
        limit: u32,
    ) -> Result<QueryPage, JmapError> {
        self.query_filtered(
            email::query::Filter::in_mailbox(mailbox_id).into(),
            start,
            limit,
        )
        .await
    }

    async fn search(
        &self,
        query: &SearchQuery,
        mailbox: Option<&str>,
        position: u32,
        limit: u32,
    ) -> Result<QueryPage, JmapError> {
        self.query_filtered(
            search_filter(query, mailbox),
            &PageStart::Position(position),
            limit,
        )
        .await
    }

    async fn threads(&self, ids: &[String]) -> Result<Snapshot<Thread>, JmapError> {
        let mut req = self.inner.build();
        req.get_thread()
            .account_id(&self.mail_account_id)
            .ids(ids.iter().map(String::as_str));
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::ThreadGetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        Ok(Snapshot {
            state: res.take_state(),
            list: res.take_list().iter().map(convert_thread).collect(),
        })
    }

    async fn thread_emails(&self, thread_id: &str) -> Result<Vec<FullEmail>, JmapError> {
        JmapClient::thread_emails(self, thread_id).await
    }

    async fn download(&self, blob_id: &str) -> Result<Vec<u8>, JmapError> {
        JmapClient::download(self, blob_id).await
    }

    async fn identities(&self) -> Result<Vec<Identity>, JmapError> {
        JmapClient::identities(self).await
    }

    async fn set_signature(&self, identity: &Identity) -> Result<(), JmapError> {
        JmapClient::set_signature(self, identity).await
    }

    fn supports_contacts(&self) -> bool {
        JmapClient::supports_contacts(self)
    }

    async fn address_books(&self) -> Result<Vec<tern_core::AddressBook>, JmapError> {
        JmapClient::address_books(self).await
    }

    async fn all_cards(&self) -> Result<Snapshot<serde_json::Value>, JmapError> {
        JmapClient::all_cards(self).await
    }

    async fn card_changes(&self, since: &str) -> Result<Changes<serde_json::Value>, JmapError> {
        JmapClient::card_changes(self, since).await
    }

    async fn set_cards(&self, set: &crate::CardSet) -> Result<crate::CardSetResult, JmapError> {
        JmapClient::set_cards(self, set).await
    }

    fn supports_files(&self) -> bool {
        JmapClient::supports_files(self)
    }

    async fn all_file_nodes(&self) -> Result<Snapshot<serde_json::Value>, JmapError> {
        JmapClient::all_file_nodes(self).await
    }

    async fn file_node_changes(
        &self,
        since: &str,
    ) -> Result<Changes<serde_json::Value>, JmapError> {
        JmapClient::file_node_changes(self, since).await
    }

    fn supports_calendars(&self) -> bool {
        JmapClient::supports_calendars(self)
    }

    async fn calendars(&self) -> Result<Vec<serde_json::Value>, JmapError> {
        JmapClient::calendars(self).await
    }

    async fn all_events(&self) -> Result<Snapshot<serde_json::Value>, JmapError> {
        JmapClient::all_events(self).await
    }

    async fn event_changes(&self, since: &str) -> Result<Changes<serde_json::Value>, JmapError> {
        JmapClient::event_changes(self, since).await
    }

    async fn upload(&self, data: Vec<u8>, mime_type: &str) -> Result<String, JmapError> {
        JmapClient::upload(self, data, mime_type).await
    }

    async fn save_draft(
        &self,
        msg: &OutgoingMessage,
        replace: Option<&str>,
    ) -> Result<String, JmapError> {
        JmapClient::save_draft(self, msg, replace).await
    }

    async fn send(
        &self,
        msg: &OutgoingMessage,
        identity_id: &str,
        replace: Option<&str>,
        hold: Hold,
    ) -> Result<Submitted, JmapError> {
        JmapClient::send(self, msg, identity_id, replace, hold).await
    }

    async fn move_due_mail(&self, now: i64) -> Result<u32, JmapError> {
        JmapClient::move_due_mail(self, now).await
    }

    async fn send_raw(
        &self,
        raw: Vec<u8>,
        from: &str,
        rcpt: &[String],
        identity_id: &str,
        replace: Option<&str>,
        hold: Hold,
        follow_up_at: Option<i64>,
    ) -> Result<Submitted, JmapError> {
        JmapClient::send_raw(
            self,
            raw,
            from,
            rcpt,
            identity_id,
            replace,
            hold,
            follow_up_at,
        )
        .await
    }

    async fn thread_senders(&self, thread_id: &str) -> Result<Vec<(Vec<String>, i64)>, JmapError> {
        JmapClient::thread_senders(self, thread_id).await
    }

    async fn finish_follow_up(
        &self,
        email_id: &str,
        now: i64,
        back_to_inbox: bool,
    ) -> Result<bool, JmapError> {
        JmapClient::finish_follow_up(self, email_id, now, back_to_inbox).await
    }

    fn supports_mail(&self) -> bool {
        JmapClient::supports_mail(self)
    }

    fn is_shared_account(&self) -> bool {
        self.is_shared()
    }

    async fn missing_emails(&self, ids: &[String]) -> Result<Vec<String>, JmapError> {
        let mut gone = Vec::new();
        for chunk in ids.chunks(500) {
            let r = self
                .raw_call(
                    &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                    vec![(
                        "Email/get",
                        serde_json::json!({"accountId": self.mail_account_id(), "ids": chunk, "properties": ["id"]}),
                    )],
                )
                .await?;
            gone.extend(
                r[0]["notFound"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|v| v.as_str().map(str::to_owned)),
            );
        }
        Ok(gone)
    }

    async fn apply_op(&self, op: &EmailOp) -> Result<OpOutcome, JmapError> {
        let target = match op {
            EmailOp::Move { to, .. } => Some(self.resolve_target(to).await?),
            _ => None,
        };
        let mut req = self.inner.build();
        let set = req.set_email();
        set.account_id(&self.mail_account_id);
        match op {
            EmailOp::SetKeyword {
                email_ids,
                keyword,
                value,
            } => {
                for id in email_ids {
                    set.update(id).keyword(keyword, *value);
                }
            }
            EmailOp::Move {
                email_ids, from, ..
            } => {
                let to = target.as_deref().unwrap_or_default();
                for id in email_ids {
                    let update = set.update(id);
                    if from != to {
                        update.mailbox_id(from, false);
                    }
                    update.mailbox_id(to, true);
                }
            }
            EmailOp::Destroy { email_ids } => {
                set.destroy(email_ids.iter().map(String::as_str));
            }
        }
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::EmailSetResponse>()
            .await
            .map_err(JmapError::from_client)?;

        let mut outcome = OpOutcome::default();
        for id in op.email_ids() {
            let result = match op {
                EmailOp::Destroy { .. } => res.destroyed(id),
                _ => res.updated(id).map(|_| ()),
            };
            match result {
                Ok(()) => {}
                Err(jmap_client::Error::Set(e))
                    if matches!(e.error(), jmap_client::core::set::SetErrorType::NotFound) => {}
                Err(jmap_client::Error::Set(e)) => outcome.rejected.push((
                    id.clone(),
                    e.description()
                        .map(str::to_owned)
                        .unwrap_or_else(|| format!("{:?}", e.error())),
                )),
                Err(other) => outcome.rejected.push((id.clone(), other.to_string())),
            }
        }
        Ok(outcome)
    }
}

fn role_from_str(role: &str) -> jmap_client::mailbox::Role {
    use jmap_client::mailbox::Role;
    match role {
        "archive" => Role::Archive,
        "drafts" => Role::Drafts,
        "important" => Role::Important,
        "inbox" => Role::Inbox,
        "junk" => Role::Junk,
        "sent" => Role::Sent,
        "trash" => Role::Trash,
        other => Role::Other(other.to_owned()),
    }
}

impl JmapClient {
    /// One thread-collapsed page for any Email filter: rows, every email of
    /// their threads, and the threads, in a single request.
    async fn query_filtered(
        &self,
        filter: EmailFilter,
        start: &PageStart,
        limit: u32,
    ) -> Result<QueryPage, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();

        let query = req.query_email();
        query
            .account_id(account)
            .filter(filter)
            .sort([email::query::Comparator::received_at().descending()])
            .limit(limit as usize)
            .calculate_total(true);
        match start {
            PageStart::Position(p) => {
                query.position(*p as i32);
            }
            PageStart::After(id) => {
                query.anchor(id.clone()).anchor_offset(1);
            }
        }
        query.arguments().collapse_threads(true);
        let ids_ref = query.result_reference();

        let get = req.get_email();
        get.account_id(account)
            .ids_ref(ids_ref)
            .properties(list_properties());
        let thread_ref = get.result_reference(email::Property::ThreadId);
        let get_thread = req.get_thread();
        get_thread
            .account_id(account)
            .ids_ref(thread_ref)
            .properties([thread::Property::Id, thread::Property::EmailIds]);
        // Every email of those threads (not just the newest per thread), so
        // thread-level actions in the app see the whole conversation.
        let members_ref = get_thread.result_reference(thread::Property::EmailIds);
        req.get_email()
            .account_id(account)
            .ids_ref(members_ref)
            .properties(list_properties());

        let _permit = self.permit().await;
        let mut r = expect_responses(send(req).await?, 4)?;
        let (members, threads, emails, query) = (
            r.pop().unwrap(),
            r.pop().unwrap(),
            r.pop().unwrap(),
            r.pop().unwrap(),
        );
        // The query's own error first: when it fails (e.g. `anchorNotFound`, the
        // page cursor's email is gone) the calls built on it only say
        // `invalidResultReference`, and the caller's fallback must see the cause.
        let mut query = query.unwrap_query_email().map_err(JmapError::from_client)?;
        let mut emails = emails.unwrap_get_email().map_err(JmapError::from_client)?;
        let mut threads = threads
            .unwrap_get_thread()
            .map_err(JmapError::from_client)?;
        let mut members = members.unwrap_get_email().map_err(JmapError::from_client)?;

        let thread_state = threads.take_state();
        let threads: Vec<Thread> = threads.take_list().iter().map(convert_thread).collect();
        let sizes: std::collections::HashMap<&str, u32> = threads
            .iter()
            .map(|t| (t.id.as_str(), t.email_ids.len() as u32))
            .collect();
        let email_state = emails.take_state();
        let mut by_id: std::collections::HashMap<String, jmap_client::email::Email> = emails
            .take_list()
            .into_iter()
            .filter_map(|e| Some((e.id()?.to_owned(), e)))
            .collect();
        // Email/get doesn't preserve order; follow the query's.
        let list = query
            .take_ids()
            .into_iter()
            .filter_map(|id| by_id.remove(&id))
            .map(|e| {
                let size = sizes
                    .get(e.thread_id().unwrap_or_default())
                    .copied()
                    .unwrap_or(1);
                convert_summary(&e, size)
            })
            .collect();
        let thread_emails = members
            .take_list()
            .iter()
            .map(|e| {
                let size = sizes
                    .get(e.thread_id().unwrap_or_default())
                    .copied()
                    .unwrap_or(1);
                convert_summary(e, size)
            })
            .collect();
        Ok(QueryPage {
            email_state,
            thread_state,
            position: query.position().max(0) as u32,
            total: query.total().map(|t| t as u32),
            emails: list,
            thread_emails,
            threads,
        })
    }

    /// The mailbox id for a move target; a missing role mailbox is created.
    pub(crate) async fn resolve_target(&self, target: &MailboxTarget) -> Result<String, JmapError> {
        let (role, name) = match target {
            MailboxTarget::Id { id } => return Ok(id.clone()),
            MailboxTarget::Role { role, name } => (role, name),
        };
        let boxes = MailServer::mailboxes(self).await?;
        if let Some(m) = boxes
            .list
            .iter()
            .find(|m| m.role.as_deref() == Some(role.as_str()))
        {
            return Ok(m.id.clone());
        }
        let mut req = self.inner.build();
        let set = req.set_mailbox();
        set.account_id(&self.mail_account_id);
        set.create_with_id("new")
            .name(name.clone())
            .role(role_from_str(role));
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::MailboxSetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        let created = res.created("new").map_err(|e| match e {
            jmap_client::Error::Set(e) => JmapError::Rejected(format!(
                "could not create a folder: {name}: {}",
                e.description().unwrap_or("refused")
            )),
            other => JmapError::from_client(other),
        })?;
        created
            .id()
            .map(str::to_owned)
            .ok_or_else(|| JmapError::Server("created mailbox has no id".into()))
    }
}

async fn send(
    req: jmap_client::core::request::Request<'_>,
) -> Result<Vec<TaggedMethodResponse>, JmapError> {
    Ok(req
        .send()
        .await
        .map_err(JmapError::from_client)?
        .unwrap_method_responses())
}

impl JmapClient {
    /// Subscribe to push notifications (EventSource) for mail and contacts.
    /// The stream ends or errors when the connection drops; reconnect then.
    pub async fn push_events(
        &self,
        ping_seconds: u32,
    ) -> Result<impl Stream<Item = Result<StateChange, JmapError>> + Unpin + Send + use<>, JmapError>
    {
        use jmap_client::DataType;
        let account = self.mail_account_id.clone();
        let stream = self
            .inner
            .event_source(
                Some([
                    DataType::Mailbox,
                    DataType::Email,
                    DataType::Thread,
                    DataType::AddressBook,
                    DataType::ContactCard,
                    DataType::FileNode,
                    DataType::Calendar,
                    DataType::CalendarEvent,
                    // Signatures changed in another app (e.g. a webmail).
                    DataType::Identity,
                ]),
                false,
                Some(ping_seconds),
                None,
            )
            .await
            .map_err(JmapError::from_client)?;
        Ok(stream.filter_map(move |item| {
            futures_util::future::ready(match item {
                Ok(PushNotification::StateChange(changes)) => {
                    changes.changes(&account).and_then(|it| {
                        let types: Vec<DataType> = it.map(|(t, _)| t.clone()).collect();
                        let change = StateChange {
                            mailbox: types.contains(&DataType::Mailbox),
                            email: types.contains(&DataType::Email),
                            thread: types.contains(&DataType::Thread),
                            contacts: types.contains(&DataType::AddressBook)
                                || types.contains(&DataType::ContactCard),
                            files: types.contains(&DataType::FileNode),
                            calendars: types.contains(&DataType::Calendar)
                                || types.contains(&DataType::CalendarEvent),
                            identities: types.contains(&DataType::Identity),
                        };
                        (change.mailbox
                            || change.email
                            || change.thread
                            || change.contacts
                            || change.files
                            || change.calendars
                            || change.identities)
                            .then_some(Ok(change))
                    })
                }
                Ok(_) => None,
                Err(e) => Some(Err(JmapError::from_client(e))),
            })
        }))
    }
}
