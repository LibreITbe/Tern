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

impl EmailOp {
    /// The operations that undo this one, given its emails as they were
    /// before it (`before`, the queue snapshot) and the mailbox id a move's
    /// target resolved to. `None` when it can't be undone: a permanent
    /// delete, or a move whose target mailbox isn't known yet.
    ///
    /// A move is undone per email: it leaves the target only if it wasn't
    /// there before, and goes back to `from` if it was there (labels the
    /// email has elsewhere are untouched). A keyword goes back to each
    /// email's previous value (keywords the cache doesn't keep, such as the
    /// snooze time, are assumed to have been absent).
    pub fn inverse(&self, before: &[EmailSummary], target: Option<&str>) -> Option<Vec<EmailOp>> {
        let find = |id: &str| before.iter().find(|e| e.id == id);
        match self {
            EmailOp::Destroy { .. } => None,
            EmailOp::SetKeyword {
                email_ids,
                keyword,
                value,
            } => {
                let had = |e: &EmailSummary| match keyword.as_str() {
                    "$seen" => Some(e.seen),
                    "$flagged" => Some(e.flagged),
                    "$answered" => Some(e.answered),
                    crate::FOLLOW_UP => Some(e.follow_up),
                    k if crate::is_cached_keyword(k) => {
                        Some(e.labels.iter().any(|l| l.eq_ignore_ascii_case(k)))
                    }
                    _ => None,
                };
                let changed: Vec<String> = email_ids
                    .iter()
                    .filter(|id| find(id).and_then(had) != Some(*value))
                    .cloned()
                    .collect();
                Some(if changed.is_empty() {
                    vec![]
                } else {
                    vec![EmailOp::SetKeyword {
                        email_ids: changed,
                        keyword: keyword.clone(),
                        value: !value,
                    }]
                })
            }
            EmailOp::Move {
                email_ids, from, ..
            } => {
                let to = target?;
                // Back out of the target and into `from` / only back into `from`.
                let (mut back, mut re_add) = (Vec::new(), Vec::new());
                for id in email_ids {
                    let (was_in_from, was_in_to) = match find(id) {
                        Some(e) => (
                            e.mailbox_ids.contains(from),
                            e.mailbox_ids.iter().any(|m| m == to),
                        ),
                        None => (true, false),
                    };
                    match (was_in_from, was_in_to) {
                        _ if from == to => {}
                        (true, false) => back.push(id.clone()),
                        (true, true) => re_add.push(id.clone()),
                        // Not in `from` before: the move only added it to the target.
                        // There is no "remove only" operation; leaving it is harmless.
                        (false, _) => {}
                    }
                }
                let mut ops = Vec::new();
                if !back.is_empty() {
                    ops.push(EmailOp::Move {
                        email_ids: back,
                        from: to.to_owned(),
                        to: MailboxTarget::Id { id: from.clone() },
                    });
                }
                if !re_add.is_empty() {
                    // from == to: only adds (see `apply_op` and `apply_locally`).
                    ops.push(EmailOp::Move {
                        email_ids: re_add,
                        from: from.clone(),
                        to: MailboxTarget::Id { id: from.clone() },
                    });
                }
                Some(ops)
            }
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

#[cfg(test)]
mod tests {
    use super::*;

    fn email(id: &str, boxes: &[&str], seen: bool) -> EmailSummary {
        EmailSummary {
            id: id.into(),
            thread_id: "t".into(),
            mailbox_ids: boxes.iter().map(|b| b.to_string()).collect(),
            seen,
            ..Default::default()
        }
    }

    fn ids(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn a_move_goes_back_per_email() {
        let op = EmailOp::Move {
            email_ids: ids(&["a", "b", "c"]),
            from: "inbox".into(),
            to: MailboxTarget::Role {
                role: "archive".into(),
                name: "Archive".into(),
            },
        };
        let before = [
            // Only in the inbox.
            email("a", &["inbox"], true),
            // Also labelled "work": the label stays as it is.
            email("b", &["inbox", "work"], false),
            // Already in the archive too: it stays there, only the inbox comes back.
            email("c", &["inbox", "arch"], true),
        ];
        assert_eq!(
            op.inverse(&before, Some("arch")).unwrap(),
            vec![
                EmailOp::Move {
                    email_ids: ids(&["a", "b"]),
                    from: "arch".into(),
                    to: MailboxTarget::Id { id: "inbox".into() },
                },
                EmailOp::Move {
                    email_ids: ids(&["c"]),
                    from: "inbox".into(),
                    to: MailboxTarget::Id { id: "inbox".into() },
                },
            ]
        );
        assert_eq!(op.inverse(&before, None), None, "target not known yet");
    }

    #[test]
    fn keywords_go_back_to_their_previous_values() {
        let op = EmailOp::SetKeyword {
            email_ids: ids(&["a", "b"]),
            keyword: "$seen".into(),
            value: true,
        };
        let before = [email("a", &["inbox"], false), email("b", &["inbox"], true)];
        assert_eq!(
            op.inverse(&before, None).unwrap(),
            vec![EmailOp::SetKeyword {
                email_ids: ids(&["a"]),
                keyword: "$seen".into(),
                value: false,
            }]
        );
        // Keywords the cache doesn't keep (the snooze time) are cleared.
        let snooze = EmailOp::SetKeyword {
            email_ids: ids(&["a", "b"]),
            keyword: "$snoozed-100".into(),
            value: true,
        };
        assert_eq!(
            snooze.inverse(&before, None).unwrap(),
            vec![EmailOp::SetKeyword {
                email_ids: ids(&["a", "b"]),
                keyword: "$snoozed-100".into(),
                value: false,
            }]
        );
    }

    #[test]
    fn permanent_delete_cannot_be_undone() {
        let op = EmailOp::Destroy {
            email_ids: ids(&["a"]),
        };
        assert_eq!(op.inverse(&[email("a", &["trash"], true)], None), None);
    }
}
