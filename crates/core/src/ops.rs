//! User actions on emails, as stored in the offline operation queue.

use serde::{Deserialize, Serialize};

use crate::EmailSummary;

/// Where a move goes. A role target (e.g. archive) is resolved to a mailbox
/// when the operation is replayed, creating the mailbox if the server has none.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum MailboxTarget {
    Id { id: String },
    Role { role: String, name: String },
}

/// One queued change, replayed with `Email/set`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum EmailOp {
    /// Set or clear a keyword (`$seen`, `$flagged`, ...).
    #[serde(rename_all = "camelCase")]
    SetKeyword {
        email_ids: Vec<String>,
        keyword: String,
        value: bool,
    },
    /// Remove from `from` and add to `to`.
    #[serde(rename_all = "camelCase")]
    Move {
        email_ids: Vec<String>,
        from: String,
        to: MailboxTarget,
    },
    /// Delete permanently.
    #[serde(rename_all = "camelCase")]
    Destroy { email_ids: Vec<String> },
}

impl EmailOp {
    pub fn email_ids(&self) -> &[String] {
        match self {
            EmailOp::SetKeyword { email_ids, .. }
            | EmailOp::Move { email_ids, .. }
            | EmailOp::Destroy { email_ids } => email_ids,
        }
    }

    /// Short human description for error messages.
    pub fn describe(&self) -> String {
        let n = self.email_ids().len();
        let what = if n == 1 {
            "message".to_string()
        } else {
            format!("{n} messages")
        };
        match self {
            EmailOp::SetKeyword { keyword, value, .. } => match (keyword.as_str(), value) {
                ("$seen", true) => format!("mark {what} as read"),
                ("$seen", false) => format!("mark {what} as unread"),
                ("$flagged", true) => format!("flag {what}"),
                ("$flagged", false) => format!("unflag {what}"),
                (k, true) if k.starts_with(crate::SNOOZE_PREFIX) => format!("snooze {what}"),
                (k, true) => format!("set {k} on {what}"),
                (k, false) => format!("clear {k} on {what}"),
            },
            EmailOp::Move { to, .. } => match to {
                MailboxTarget::Role { name, .. } => format!("move {what} to {name}"),
                MailboxTarget::Id { .. } => format!("move {what}"),
            },
            EmailOp::Destroy { .. } => format!("delete {what} permanently"),
        }
    }
}

/// An operation waiting in the queue, with the state of its emails before it
/// was applied locally (restored if the server rejects it).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueuedOp {
    pub id: i64,
    pub op: EmailOp,
    pub snapshot: Vec<EmailSummary>,
    pub attempts: u32,
}
