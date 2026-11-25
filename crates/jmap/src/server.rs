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
use tern_core::{EmailSummary, FullEmail, Mailbox, Thread};

use crate::mail::{LIST_PROPERTIES, convert_mailbox, convert_summary};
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

/// One page of a mailbox's thread-collapsed list, with the states the data is valid for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueryPage {
    pub email_state: String,
    pub thread_state: String,
    pub position: u32,
    pub total: Option<u32>,
    /// Newest first. `thread_size` is filled from `threads`.
    pub emails: Vec<EmailSummary>,
    pub threads: Vec<Thread>,
}

/// Server-side state changes for the account (from push).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StateChange {
    pub mailbox: bool,
    pub email: bool,
    pub thread: bool,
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
        position: u32,
        limit: u32,
    ) -> impl Future<Output = Result<QueryPage, JmapError>> + Send;

    fn threads(
        &self,
        ids: &[String],
    ) -> impl Future<Output = Result<Snapshot<Thread>, JmapError>> + Send;

    fn thread_emails(
        &self,
        thread_id: &str,
    ) -> impl Future<Output = Result<Vec<FullEmail>, JmapError>> + Send;

    fn download(&self, blob_id: &str) -> impl Future<Output = Result<Vec<u8>, JmapError>> + Send;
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

        let mut r = expect_responses(send(req).await?, 3)?;
        let mut upd = r
            .pop()
            .unwrap()
            .unwrap_get_mailbox()
            .map_err(JmapError::from_client)?;
        let mut cre = r
            .pop()
            .unwrap()
            .unwrap_get_mailbox()
            .map_err(JmapError::from_client)?;
        let mut changes = r
            .pop()
            .unwrap()
            .unwrap_changes_mailbox()
            .map_err(JmapError::from_client)?;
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
            .properties(LIST_PROPERTIES);
        req.get_email()
            .account_id(account)
            .ids_ref(updated)
            .properties(LIST_PROPERTIES);

        let mut r = expect_responses(send(req).await?, 3)?;
        let mut upd = r
            .pop()
            .unwrap()
            .unwrap_get_email()
            .map_err(JmapError::from_client)?;
        let mut cre = r
            .pop()
            .unwrap()
            .unwrap_get_email()
            .map_err(JmapError::from_client)?;
        let mut changes = r
            .pop()
            .unwrap()
            .unwrap_changes_email()
            .map_err(JmapError::from_client)?;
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

        let mut r = expect_responses(send(req).await?, 3)?;
        let mut upd = r
            .pop()
            .unwrap()
            .unwrap_get_thread()
            .map_err(JmapError::from_client)?;
        let mut cre = r
            .pop()
            .unwrap()
            .unwrap_get_thread()
            .map_err(JmapError::from_client)?;
        let mut changes = r
            .pop()
            .unwrap()
            .unwrap_changes_thread()
            .map_err(JmapError::from_client)?;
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
        position: u32,
        limit: u32,
    ) -> Result<QueryPage, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();

        let query = req.query_email();
        query
            .account_id(account)
            .filter(email::query::Filter::in_mailbox(mailbox_id))
            .sort([email::query::Comparator::received_at().descending()])
            .position(position as i32)
            .limit(limit as usize)
            .calculate_total(true);
        query.arguments().collapse_threads(true);
        let ids_ref = query.result_reference();

        let get = req.get_email();
        get.account_id(account)
            .ids_ref(ids_ref)
            .properties(LIST_PROPERTIES);
        let thread_ref = get.result_reference(email::Property::ThreadId);
        req.get_thread()
            .account_id(account)
            .ids_ref(thread_ref)
            .properties([thread::Property::Id, thread::Property::EmailIds]);

        let mut r = expect_responses(send(req).await?, 3)?;
        let mut threads = r
            .pop()
            .unwrap()
            .unwrap_get_thread()
            .map_err(JmapError::from_client)?;
        let mut emails = r
            .pop()
            .unwrap()
            .unwrap_get_email()
            .map_err(JmapError::from_client)?;
        let mut query = r
            .pop()
            .unwrap()
            .unwrap_query_email()
            .map_err(JmapError::from_client)?;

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
        Ok(QueryPage {
            email_state,
            thread_state,
            position: query.position().max(0) as u32,
            total: query.total().map(|t| t as u32),
            emails: list,
            threads,
        })
    }

    async fn threads(&self, ids: &[String]) -> Result<Snapshot<Thread>, JmapError> {
        let mut req = self.inner.build();
        req.get_thread()
            .account_id(&self.mail_account_id)
            .ids(ids.iter().map(String::as_str));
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
    /// Subscribe to push notifications (EventSource) for mail-related types.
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
                Some([DataType::Mailbox, DataType::Email, DataType::Thread]),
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
                        };
                        (change.mailbox || change.email || change.thread).then_some(Ok(change))
                    })
                }
                Ok(_) => None,
                Err(e) => Some(Err(JmapError::from_client(e))),
            })
        }))
    }
}
