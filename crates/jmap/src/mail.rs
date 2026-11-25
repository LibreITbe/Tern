//! Read-side JMAP Mail calls: mailboxes, thread-collapsed message lists,
//! full threads with body values, and blob downloads.

use jmap_client::email::{self, Email, EmailBodyPart};
use jmap_client::mailbox::Role;
use jmap_client::thread;
use tern_core::{Address, Attachment, EmailSummary, Mailbox, ThreadPage};

use crate::{JmapClient, JmapError};

/// Bodies larger than this are truncated by the server (flagged in [`FullEmail::truncated`]).
const MAX_BODY_VALUE_BYTES: usize = 2 * 1024 * 1024;

/// One piece of the displayable body, in order.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BodyPart {
    Html(String),
    Text(String),
    /// An image that is itself part of the body sequence.
    Image {
        blob_id: String,
        mime_type: String,
        size: u64,
    },
}

/// A non-body part with a Content-ID, potentially referenced as `cid:` from HTML.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InlinePart {
    /// Content-ID without angle brackets.
    pub cid: String,
    pub blob_id: String,
    pub mime_type: String,
    pub size: u64,
}

/// An email with everything the reader needs, before sanitizing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FullEmail {
    pub id: String,
    pub thread_id: String,
    pub from: Vec<Address>,
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub reply_to: Vec<Address>,
    pub subject: String,
    pub preview: String,
    pub received_at: i64,
    pub sent_at: Option<i64>,
    pub seen: bool,
    pub flagged: bool,
    pub body: Vec<BodyPart>,
    pub inline_parts: Vec<InlinePart>,
    /// All non-body parts, including inline ones (the app hides those it embedded).
    pub attachments: Vec<(Attachment, Option<String>)>,
    pub truncated: bool,
}

impl JmapClient {
    /// All mailboxes of the account, unordered (the UI builds the tree).
    pub async fn mailboxes(&self) -> Result<Vec<Mailbox>, JmapError> {
        let mut req = self.inner.build();
        req.get_mailbox().account_id(&self.mail_account_id);
        let mut res = req
            .send_single::<jmap_client::core::response::MailboxGetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        Ok(res.take_list().iter().map(convert_mailbox).collect())
    }

    /// One page of the mailbox's message list, newest first, one row per thread.
    /// Uses back-references so it's a single round trip:
    /// `Email/query` → `Email/get` (#ids) → `Thread/get` (#threadIds).
    pub async fn thread_page(
        &self,
        mailbox_id: &str,
        position: u32,
        limit: u32,
    ) -> Result<ThreadPage, JmapError> {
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
        get.account_id(account).ids_ref(ids_ref).properties([
            email::Property::Id,
            email::Property::ThreadId,
            email::Property::MailboxIds,
            email::Property::Keywords,
            email::Property::From,
            email::Property::To,
            email::Property::Subject,
            email::Property::Preview,
            email::Property::ReceivedAt,
            email::Property::HasAttachment,
        ]);
        let thread_ref = get.result_reference(email::Property::ThreadId);

        req.get_thread()
            .account_id(account)
            .ids_ref(thread_ref)
            .properties([thread::Property::Id, thread::Property::EmailIds]);

        let mut responses = req
            .send()
            .await
            .map_err(JmapError::from_client)?
            .unwrap_method_responses();
        if responses.len() != 3 {
            return Err(JmapError::Server(format!(
                "expected 3 method responses, got {}",
                responses.len()
            )));
        }
        let mut threads = responses
            .pop()
            .unwrap()
            .unwrap_get_thread()
            .map_err(JmapError::from_client)?;
        let mut emails = responses
            .pop()
            .unwrap()
            .unwrap_get_email()
            .map_err(JmapError::from_client)?;
        let mut query = responses
            .pop()
            .unwrap()
            .unwrap_query_email()
            .map_err(JmapError::from_client)?;

        let thread_sizes: std::collections::HashMap<String, u32> = threads
            .take_list()
            .iter()
            .map(|t| (t.id().to_owned(), t.email_ids().len() as u32))
            .collect();
        let mut by_id: std::collections::HashMap<String, Email> = emails
            .take_list()
            .into_iter()
            .filter_map(|e| Some((e.id()?.to_owned(), e)))
            .collect();

        // Email/get doesn't preserve order; follow the query's.
        let items = query
            .take_ids()
            .into_iter()
            .filter_map(|id| by_id.remove(&id))
            .map(|e| {
                let thread_id = e.thread_id().unwrap_or_default().to_owned();
                let size = thread_sizes.get(&thread_id).copied().unwrap_or(1);
                convert_summary(&e, size)
            })
            .collect();

        Ok(ThreadPage {
            position: query.position().max(0) as u32,
            total: query.total().map(|t| t as u32),
            items,
        })
    }

    /// All emails of a thread, oldest first, with body values.
    pub async fn thread_emails(&self, thread_id: &str) -> Result<Vec<FullEmail>, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();

        let get_thread = req.get_thread();
        get_thread.account_id(account).ids([thread_id]);
        let email_ids_ref = get_thread.result_reference(thread::Property::EmailIds);

        let get = req.get_email();
        get.account_id(account).ids_ref(email_ids_ref).properties([
            email::Property::Id,
            email::Property::ThreadId,
            email::Property::Keywords,
            email::Property::From,
            email::Property::To,
            email::Property::Cc,
            email::Property::ReplyTo,
            email::Property::Subject,
            email::Property::Preview,
            email::Property::ReceivedAt,
            email::Property::SentAt,
            email::Property::TextBody,
            email::Property::HtmlBody,
            email::Property::Attachments,
            email::Property::BodyValues,
        ]);
        get.arguments()
            .fetch_html_body_values(true)
            .fetch_text_body_values(true)
            .max_body_value_bytes(MAX_BODY_VALUE_BYTES);

        let mut responses = req
            .send()
            .await
            .map_err(JmapError::from_client)?
            .unwrap_method_responses();
        if responses.len() != 2 {
            return Err(JmapError::Server(format!(
                "expected 2 method responses, got {}",
                responses.len()
            )));
        }
        let mut emails = responses
            .pop()
            .unwrap()
            .unwrap_get_email()
            .map_err(JmapError::from_client)?;
        let mut list: Vec<FullEmail> = emails.take_list().iter().map(convert_full).collect();
        list.sort_by_key(|e| e.received_at);
        Ok(list)
    }

    /// Download a blob of the mail account (attachment or inline part).
    pub async fn download(&self, blob_id: &str) -> Result<Vec<u8>, JmapError> {
        self.inner
            .download(blob_id)
            .await
            .map_err(JmapError::from_client)
    }
}

fn convert_mailbox(m: &jmap_client::mailbox::Mailbox) -> Mailbox {
    let role = match m.role() {
        Role::None => None,
        Role::Other(s) => Some(s.to_lowercase()),
        r => Some(format!("{r:?}").to_lowercase()),
    };
    Mailbox {
        id: m.id().unwrap_or_default().to_owned(),
        name: m.name().unwrap_or_default().to_owned(),
        parent_id: m.parent_id().map(str::to_owned),
        role,
        sort_order: m.sort_order(),
        total_emails: m.total_emails() as u32,
        unread_emails: m.unread_emails() as u32,
        total_threads: m.total_threads() as u32,
        unread_threads: m.unread_threads() as u32,
    }
}

fn addresses(list: Option<&[email::EmailAddress]>) -> Vec<Address> {
    list.unwrap_or_default()
        .iter()
        .map(|a| Address {
            name: a.name().map(str::to_owned).filter(|n| !n.trim().is_empty()),
            email: a.email().to_owned(),
        })
        .collect()
}

fn has_keyword(e: &Email, keyword: &str) -> bool {
    e.keywords().iter().any(|k| k.eq_ignore_ascii_case(keyword))
}

fn convert_summary(e: &Email, thread_size: u32) -> EmailSummary {
    EmailSummary {
        id: e.id().unwrap_or_default().to_owned(),
        thread_id: e.thread_id().unwrap_or_default().to_owned(),
        mailbox_ids: e.mailbox_ids().into_iter().map(str::to_owned).collect(),
        from: addresses(e.from()),
        to: addresses(e.to()),
        subject: e.subject().unwrap_or_default().to_owned(),
        preview: e.preview().unwrap_or_default().to_owned(),
        received_at: e.received_at().unwrap_or_default(),
        seen: has_keyword(e, "$seen"),
        flagged: has_keyword(e, "$flagged"),
        answered: has_keyword(e, "$answered"),
        has_attachment: e.has_attachment(),
        thread_size,
    }
}

fn mime(part: &EmailBodyPart) -> String {
    part.content_type()
        .unwrap_or("application/octet-stream")
        .to_ascii_lowercase()
}

fn convert_full(e: &Email) -> FullEmail {
    let html = e.html_body().unwrap_or_default();
    let text = e.text_body().unwrap_or_default();
    let use_html = html.iter().any(|p| mime(p) == "text/html");
    let parts = if use_html { html } else { text };

    let mut truncated = false;
    let mut body = Vec::new();
    for part in parts {
        let ty = mime(part);
        if ty.starts_with("text/") {
            let Some(value) = part.part_id().and_then(|id| e.body_value(id)) else {
                continue;
            };
            truncated |= value.is_truncated();
            body.push(if ty == "text/html" {
                BodyPart::Html(value.value().to_owned())
            } else {
                BodyPart::Text(value.value().to_owned())
            });
        } else if ty.starts_with("image/")
            && let Some(blob_id) = part.blob_id()
        {
            body.push(BodyPart::Image {
                blob_id: blob_id.to_owned(),
                mime_type: ty,
                size: part.size() as u64,
            });
        }
    }

    let mut inline_parts = Vec::new();
    let mut attachments = Vec::new();
    for part in e.attachments().unwrap_or_default() {
        let Some(blob_id) = part.blob_id() else {
            continue;
        };
        let cid = part
            .content_id()
            .map(|c| {
                c.trim()
                    .trim_start_matches('<')
                    .trim_end_matches('>')
                    .to_owned()
            })
            .filter(|c| !c.is_empty());
        if let Some(cid) = &cid {
            inline_parts.push(InlinePart {
                cid: cid.clone(),
                blob_id: blob_id.to_owned(),
                mime_type: mime(part),
                size: part.size() as u64,
            });
        }
        attachments.push((
            Attachment {
                blob_id: blob_id.to_owned(),
                name: part.name().map(str::to_owned),
                mime_type: mime(part),
                size: part.size() as u64,
            },
            cid,
        ));
    }

    FullEmail {
        id: e.id().unwrap_or_default().to_owned(),
        thread_id: e.thread_id().unwrap_or_default().to_owned(),
        from: addresses(e.from()),
        to: addresses(e.to()),
        cc: addresses(e.cc()),
        reply_to: addresses(e.reply_to()),
        subject: e.subject().unwrap_or_default().to_owned(),
        preview: e.preview().unwrap_or_default().to_owned(),
        received_at: e.received_at().unwrap_or_default(),
        sent_at: e.sent_at(),
        seen: has_keyword(e, "$seen"),
        flagged: has_keyword(e, "$flagged"),
        body,
        inline_parts,
        attachments,
        truncated,
    }
}
