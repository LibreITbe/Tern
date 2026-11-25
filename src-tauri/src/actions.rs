//! User actions on threads, turned into queued email operations.
//!
//! Thread-level semantics (what most mail clients do):
//! - read: every email of the thread; unread: only the newest in this mailbox
//! - flag: the newest in this mailbox; unflag: every flagged email of the thread
//! - move / archive / delete: the thread's emails in this mailbox
//! - delete moves to Trash; in Trash it deletes permanently

use std::collections::HashSet;

use serde::Deserialize;
use tern_core::{EmailOp, EmailSummary, MailboxTarget};
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::CommandError;

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Action {
    #[serde(rename_all = "camelCase")]
    MarkRead {
        thread_ids: Vec<String>,
        mailbox_id: String,
        seen: bool,
    },
    #[serde(rename_all = "camelCase")]
    Flag {
        thread_ids: Vec<String>,
        mailbox_id: String,
        flagged: bool,
    },
    #[serde(rename_all = "camelCase")]
    Move {
        thread_ids: Vec<String>,
        mailbox_id: String,
        to_mailbox_id: String,
    },
    #[serde(rename_all = "camelCase")]
    Archive {
        thread_ids: Vec<String>,
        mailbox_id: String,
    },
    #[serde(rename_all = "camelCase")]
    Delete {
        thread_ids: Vec<String>,
        mailbox_id: String,
    },
}

impl Action {
    fn scope(&self) -> (&[String], &str) {
        match self {
            Action::MarkRead {
                thread_ids,
                mailbox_id,
                ..
            }
            | Action::Flag {
                thread_ids,
                mailbox_id,
                ..
            }
            | Action::Move {
                thread_ids,
                mailbox_id,
                ..
            }
            | Action::Archive {
                thread_ids,
                mailbox_id,
            }
            | Action::Delete {
                thread_ids,
                mailbox_id,
            } => (thread_ids, mailbox_id),
        }
    }
}

fn ids(emails: impl IntoIterator<Item = EmailSummary>) -> Vec<String> {
    emails.into_iter().map(|e| e.id).collect()
}

/// Newest email of each thread (input is newest first).
fn newest_per_thread(emails: &[EmailSummary]) -> Vec<EmailSummary> {
    let mut seen = HashSet::new();
    emails
        .iter()
        .filter(|e| seen.insert(e.thread_id.clone()))
        .cloned()
        .collect()
}

/// Plan the operations for an action.
/// `in_thread`: all cached emails of the threads; `in_mailbox`: those in the
/// current mailbox (both newest first); `role`: the current mailbox's role.
pub fn plan(
    action: &Action,
    in_thread: &[EmailSummary],
    in_mailbox: &[EmailSummary],
    role: Option<&str>,
) -> Option<EmailOp> {
    let keyword = |keyword: &str, value: bool, email_ids: Vec<String>| {
        (!email_ids.is_empty()).then(|| EmailOp::SetKeyword {
            email_ids,
            keyword: keyword.into(),
            value,
        })
    };
    let move_to = |from: &str, to: MailboxTarget| {
        let email_ids = ids(in_mailbox.to_vec());
        (!email_ids.is_empty()).then(|| EmailOp::Move {
            email_ids,
            from: from.into(),
            to,
        })
    };
    match action {
        Action::MarkRead { seen: true, .. } => keyword(
            "$seen",
            true,
            ids(in_thread.iter().filter(|e| !e.seen).cloned()),
        ),
        Action::MarkRead { seen: false, .. } => keyword(
            "$seen",
            false,
            ids(newest_per_thread(in_mailbox).into_iter().filter(|e| e.seen)),
        ),
        Action::Flag { flagged: true, .. } => keyword(
            "$flagged",
            true,
            ids(newest_per_thread(in_mailbox)
                .into_iter()
                .filter(|e| !e.flagged)),
        ),
        Action::Flag { flagged: false, .. } => keyword(
            "$flagged",
            false,
            ids(in_thread.iter().filter(|e| e.flagged).cloned()),
        ),
        Action::Move {
            mailbox_id,
            to_mailbox_id,
            ..
        } => (mailbox_id != to_mailbox_id)
            .then(|| {
                move_to(
                    mailbox_id,
                    MailboxTarget::Id {
                        id: to_mailbox_id.clone(),
                    },
                )
            })
            .flatten(),
        Action::Archive { mailbox_id, .. } => (role != Some("archive"))
            .then(|| {
                move_to(
                    mailbox_id,
                    MailboxTarget::Role {
                        role: "archive".into(),
                        name: "Archive".into(),
                    },
                )
            })
            .flatten(),
        Action::Delete { .. } if role == Some("trash") => {
            let email_ids = ids(in_mailbox.to_vec());
            (!email_ids.is_empty()).then_some(EmailOp::Destroy { email_ids })
        }
        Action::Delete { mailbox_id, .. } => move_to(
            mailbox_id,
            MailboxTarget::Role {
                role: "trash".into(),
                name: "Trash".into(),
            },
        ),
    }
}

/// Apply the action locally (queued for the server) and start delivering it.
pub async fn perform(
    svc: &AccountService,
    account: &str,
    action: Action,
) -> Result<(), CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let queued = with_db(svc.db(), move |s| {
        let (threads, mailbox) = action.scope();
        let in_thread = s.emails_for_threads(&key, threads, None)?;
        let in_mailbox = s.emails_for_threads(&key, threads, Some(mailbox))?;
        let role = s.mailbox(&key, mailbox)?.and_then(|m| m.role);
        match plan(&action, &in_thread, &in_mailbox, role.as_deref()) {
            Some(op) => s.enqueue(&key, &op).map(|_| true),
            None => Ok(false),
        }
    })
    .await?;
    if queued {
        svc.emit(AppEvent::Synced {
            account: account.to_owned(),
            mailboxes: true,
            emails: true,
            threads: false,
            contacts: false,
            files: false,
            calendars: false,
        });
        svc.kick(account).await;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn email(id: &str, thread: &str, seen: bool, flagged: bool) -> EmailSummary {
        EmailSummary {
            id: id.into(),
            thread_id: thread.into(),
            mailbox_ids: vec!["inbox".into()],
            from: vec![],
            to: vec![],
            subject: String::new(),
            preview: String::new(),
            received_at: 0,
            seen,
            flagged,
            answered: false,
            has_attachment: false,
            thread_size: 1,
        }
    }

    fn threads() -> Vec<String> {
        vec!["t1".into(), "t2".into()]
    }

    /// Newest first: t1 = a2 (in inbox), a1 (in sent, not in mailbox); t2 = b1.
    fn data() -> (Vec<EmailSummary>, Vec<EmailSummary>) {
        let in_thread = vec![
            email("a2", "t1", false, false),
            email("b1", "t2", true, true),
            email("a1", "t1", false, true),
        ];
        let in_mailbox = vec![
            email("a2", "t1", false, false),
            email("b1", "t2", true, true),
        ];
        (in_thread, in_mailbox)
    }

    fn email_ids(op: &EmailOp) -> Vec<&str> {
        op.email_ids().iter().map(String::as_str).collect()
    }

    #[test]
    fn read_marks_every_unread_email_of_the_thread() {
        let (t, m) = data();
        let action = Action::MarkRead {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            seen: true,
        };
        let op = plan(&action, &t, &m, Some("inbox")).unwrap();
        assert_eq!(email_ids(&op), ["a2", "a1"]);
    }

    #[test]
    fn unread_marks_only_the_newest_in_the_mailbox() {
        let (t, m) = data();
        let action = Action::MarkRead {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            seen: false,
        };
        let op = plan(&action, &t, &m, None).unwrap();
        assert_eq!(email_ids(&op), ["b1"], "a2 is already unread");
    }

    #[test]
    fn flag_newest_unflag_all() {
        let (t, m) = data();
        let flag = Action::Flag {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            flagged: true,
        };
        assert_eq!(email_ids(&plan(&flag, &t, &m, None).unwrap()), ["a2"]);
        let unflag = Action::Flag {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            flagged: false,
        };
        assert_eq!(
            email_ids(&plan(&unflag, &t, &m, None).unwrap()),
            ["b1", "a1"]
        );
    }

    #[test]
    fn move_archive_delete_use_emails_in_this_mailbox() {
        let (t, m) = data();
        let mv = Action::Move {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            to_mailbox_id: "projects".into(),
        };
        let op = plan(&mv, &t, &m, None).unwrap();
        assert_eq!(email_ids(&op), ["a2", "b1"]);
        assert!(
            matches!(op, EmailOp::Move { ref from, to: MailboxTarget::Id { ref id }, .. } if from == "inbox" && id == "projects")
        );

        let same = Action::Move {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            to_mailbox_id: "inbox".into(),
        };
        assert_eq!(plan(&same, &t, &m, None), None);

        let archive = Action::Archive {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
        };
        assert!(matches!(
            plan(&archive, &t, &m, Some("inbox")),
            Some(EmailOp::Move { to: MailboxTarget::Role { ref role, .. }, .. }) if role == "archive"
        ));
        assert_eq!(
            plan(&archive, &t, &m, Some("archive")),
            None,
            "already archived"
        );
    }

    #[test]
    fn delete_moves_to_trash_or_destroys_in_trash() {
        let (t, m) = data();
        let delete = Action::Delete {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
        };
        assert!(matches!(
            plan(&delete, &t, &m, Some("inbox")),
            Some(EmailOp::Move { to: MailboxTarget::Role { ref role, .. }, .. }) if role == "trash"
        ));
        assert!(matches!(
            plan(&delete, &t, &m, Some("trash")),
            Some(EmailOp::Destroy { ref email_ids }) if email_ids.len() == 2
        ));
    }

    #[test]
    fn nothing_to_do_plans_nothing() {
        let action = Action::MarkRead {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            seen: true,
        };
        assert_eq!(plan(&action, &[], &[], None), None);
    }

    #[test]
    fn actions_deserialize_from_the_ui() {
        let a: Action = serde_json::from_str(
            r#"{"type":"move","threadIds":["t1"],"mailboxId":"inbox","toMailboxId":"x"}"#,
        )
        .unwrap();
        assert_eq!(
            a,
            Action::Move {
                thread_ids: vec!["t1".into()],
                mailbox_id: "inbox".into(),
                to_mailbox_id: "x".into()
            }
        );
    }
}
