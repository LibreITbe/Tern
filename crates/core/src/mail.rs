//! Mail domain types as the UI sees them.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Mailbox {
    pub id: String,
    pub name: String,
    pub parent_id: Option<String>,
    /// JMAP role in lower case (`inbox`, `sent`, `trash`, ...), if any.
    pub role: Option<String>,
    pub sort_order: u32,
    pub total_emails: u32,
    pub unread_emails: u32,
    pub total_threads: u32,
    pub unread_threads: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Address {
    pub name: Option<String>,
    pub email: String,
}

/// One row of the message list: the newest email of a thread in the mailbox.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EmailSummary {
    pub id: String,
    pub thread_id: String,
    pub mailbox_ids: Vec<String>,
    pub from: Vec<Address>,
    pub to: Vec<Address>,
    pub subject: String,
    pub preview: String,
    /// Unix timestamp (seconds).
    pub received_at: i64,
    pub seen: bool,
    pub flagged: bool,
    pub answered: bool,
    pub has_attachment: bool,
    /// Number of emails in the whole thread (all mailboxes).
    pub thread_size: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ThreadPage {
    pub position: u32,
    pub total: Option<u32>,
    pub items: Vec<EmailSummary>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Attachment {
    pub blob_id: String,
    pub name: Option<String>,
    pub mime_type: String,
    pub size: u64,
}

/// A fully rendered email for the reader.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EmailView {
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
    /// Sanitized, self-contained HTML document for a sandboxed iframe.
    pub body_document: String,
    pub remote_blocked: u32,
    /// The server cut the body short (very large message).
    pub truncated: bool,
    pub attachments: Vec<Attachment>,
}
