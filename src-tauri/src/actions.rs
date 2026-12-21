//! User actions on threads, turned into queued email operations.
//!
//! Thread-level semantics (what most mail clients do):
//! - read: every email of the thread; unread: only the newest in this mailbox
//! - flag: the newest in this mailbox; unflag: every flagged email of the thread
//! - move / archive / delete: the thread's emails in this mailbox
//! - delete moves to Trash; in Trash it deletes permanently
//! - snooze: the thread's emails in this mailbox get a `$snoozed-<time>` keyword
//!   and move to Snoozed; any online Tern moves them back to the Inbox when due

use std::collections::{HashSet, VecDeque};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use serde::Deserialize;
use tern_core::{EmailOp, EmailSummary, MailboxTarget, QueuedOp};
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
    /// Until `until` (unix seconds).
    #[serde(rename_all = "camelCase")]
    Snooze {
        thread_ids: Vec<String>,
        mailbox_id: String,
        until: i64,
    },
    /// Dismiss the "Follow up" mark of a sent message that came back unanswered.
    #[serde(rename_all = "camelCase")]
    FollowUpDone {
        thread_ids: Vec<String>,
        mailbox_id: String,
    },
    /// Put a label (keyword) on the whole conversation, or take it off.
    #[serde(rename_all = "camelCase")]
    Label {
        thread_ids: Vec<String>,
        mailbox_id: String,
        keyword: String,
        value: bool,
    },
    /// Report as spam (to Junk, `$junk`) or as not spam (to the Inbox,
    /// `$notjunk`): the standard keywords spam filters learn from.
    #[serde(rename_all = "camelCase")]
    Spam {
        thread_ids: Vec<String>,
        mailbox_id: String,
        spam: bool,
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
            }
            | Action::Snooze {
                thread_ids,
                mailbox_id,
                ..
            }
            | Action::FollowUpDone {
                thread_ids,
                mailbox_id,
            }
            | Action::Label {
                thread_ids,
                mailbox_id,
                ..
            }
            | Action::Spam {
                thread_ids,
                mailbox_id,
                ..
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

/// Snoozing is two queued operations: mark (keyword), then move.
pub fn plan_all(
    action: &Action,
    in_thread: &[EmailSummary],
    in_mailbox: &[EmailSummary],
    role: Option<&str>,
) -> Vec<EmailOp> {
    match action {
        Action::Snooze {
            mailbox_id, until, ..
        } => {
            let email_ids = ids(in_mailbox.to_vec());
            if email_ids.is_empty() {
                return vec![];
            }
            let mut ops = vec![EmailOp::SetKeyword {
                email_ids: email_ids.clone(),
                keyword: tern_core::snooze_keyword(*until),
                value: true,
            }];
            if role != Some("snoozed") {
                ops.push(EmailOp::Move {
                    email_ids,
                    from: mailbox_id.clone(),
                    to: MailboxTarget::Role {
                        role: "snoozed".into(),
                        name: "Snoozed".into(),
                    },
                });
            }
            ops
        }
        Action::Spam {
            mailbox_id, spam, ..
        } => {
            let email_ids = ids(in_mailbox.to_vec());
            if email_ids.is_empty() {
                return vec![];
            }
            let (on, off, target, name) = if *spam {
                ("$junk", "$notjunk", "junk", "Junk")
            } else {
                ("$notjunk", "$junk", "inbox", "Inbox")
            };
            let mut ops = vec![
                EmailOp::SetKeyword {
                    email_ids: email_ids.clone(),
                    keyword: on.into(),
                    value: true,
                },
                EmailOp::SetKeyword {
                    email_ids: email_ids.clone(),
                    keyword: off.into(),
                    value: false,
                },
            ];
            if role != Some(target) {
                ops.push(EmailOp::Move {
                    email_ids,
                    from: mailbox_id.clone(),
                    to: MailboxTarget::Role {
                        role: target.into(),
                        name: name.into(),
                    },
                });
            }
            ops
        }
        _ => plan(action, in_thread, in_mailbox, role)
            .into_iter()
            .collect(),
    }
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
        Action::Snooze { .. } | Action::Spam { .. } => {
            plan_all(action, in_thread, in_mailbox, role).pop()
        }
        Action::Label {
            keyword: k, value, ..
        } => {
            let k = k.to_ascii_lowercase();
            let has = |e: &EmailSummary| e.labels.contains(&k);
            tern_core::is_cached_keyword(&k)
                .then(|| {
                    keyword(
                        &k,
                        *value,
                        ids(in_thread.iter().filter(|e| has(e) != *value).cloned()),
                    )
                })
                .flatten()
        }
        Action::FollowUpDone { .. } => keyword(
            tern_core::FOLLOW_UP,
            false,
            ids(in_thread.iter().filter(|e| e.follow_up).cloned()),
        ),
        Action::Delete { mailbox_id, .. } => move_to(
            mailbox_id,
            MailboxTarget::Role {
                role: "trash".into(),
                name: "Trash".into(),
            },
        ),
    }
}

/// Actions that can be taken back with Undo (they move mail out of sight).
/// Deleting from Trash is permanent (and confirmed), so it never is.
fn undoable(action: &Action, ops: &[EmailOp]) -> bool {
    matches!(
        action,
        Action::Archive { .. }
            | Action::Delete { .. }
            | Action::Move { .. }
            | Action::Snooze { .. }
            | Action::Spam { .. }
    ) && !ops.is_empty()
        && !ops.iter().any(|op| matches!(op, EmailOp::Destroy { .. }))
}

/// One step of undoing an action.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UndoStep {
    /// Queue this (compensating) operation.
    Enqueue(EmailOp),
    /// Take the still-queued operation back (only when its target mailbox
    /// isn't known yet, e.g. the first archive before Archive exists).
    Cancel(i64),
}

/// How to undo the queued operations of one action (applied in order):
/// last operation first, each one compensated by its inverse so the server
/// sees "do, then undo" even if the original is on its way right now.
/// `target`: the cached mailbox id a move target resolves to; `queued`:
/// whether the operation is still waiting in the queue.
pub fn undo_plan(
    steps: &[QueuedOp],
    target: impl Fn(&MailboxTarget) -> Option<String>,
    queued: impl Fn(i64) -> bool,
) -> Option<Vec<UndoStep>> {
    let mut out = Vec::new();
    for step in steps.iter().rev() {
        let to = match &step.op {
            EmailOp::Move { to, .. } => target(to),
            _ => None,
        };
        match step.op.inverse(&step.snapshot, to.as_deref()) {
            Some(ops) => out.extend(ops.into_iter().map(UndoStep::Enqueue)),
            None if matches!(step.op, EmailOp::Move { .. }) && queued(step.id) => {
                out.push(UndoStep::Cancel(step.id))
            }
            None => return None,
        }
    }
    Some(out)
}

struct Undo {
    token: u64,
    account: String,
    steps: Vec<QueuedOp>,
}

/// Recent undoable actions (the UI offers Undo for a few seconds).
static UNDO: Mutex<VecDeque<Undo>> = Mutex::new(VecDeque::new());
static NEXT_UNDO: AtomicU64 = AtomicU64::new(1);
const KEEP_UNDO: usize = 20;

fn remember_undo(account: &str, steps: Vec<QueuedOp>) -> u64 {
    let token = NEXT_UNDO.fetch_add(1, Ordering::Relaxed);
    let mut list = UNDO.lock().unwrap_or_else(|e| e.into_inner());
    list.push_back(Undo {
        token,
        account: account.to_owned(),
        steps,
    });
    while list.len() > KEEP_UNDO {
        list.pop_front();
    }
    token
}

/// Revert an action `perform` returned `token` for: queue the inverse
/// operations (offline-capable, like the action itself).
pub async fn undo(svc: &AccountService, account: &str, token: u64) -> Result<(), CommandError> {
    let entry = {
        let mut list = UNDO.lock().unwrap_or_else(|e| e.into_inner());
        list.iter()
            .position(|u| u.token == token && u.account == account)
            .and_then(|i| list.remove(i))
    };
    let failed = || {
        CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "couldn't undo: it's too late",
        )
    };
    let entry = entry.ok_or_else(failed)?;
    let key = svc.require(account).await?.key.as_str().to_owned();
    let steps = entry.steps;
    let done = with_db(svc.db(), move |s| {
        let mut queued = HashSet::new();
        let mut targets = std::collections::HashMap::new();
        for step in &steps {
            if s.queued_op(&key, step.id)?.is_some() {
                queued.insert(step.id);
            }
            if let EmailOp::Move { to, .. } = &step.op {
                let id = match to {
                    MailboxTarget::Id { id } => Some(id.clone()),
                    MailboxTarget::Role { role, .. } => s.role_mailbox(&key, role)?,
                };
                targets.insert(step.id, id);
            }
        }
        let by_target = |t: &MailboxTarget| {
            steps
                .iter()
                .find(|q| matches!(&q.op, EmailOp::Move { to, .. } if to == t))
                .and_then(|q| targets.get(&q.id).cloned().flatten())
        };
        let Some(plan) = undo_plan(&steps, by_target, |id| queued.contains(&id)) else {
            return Ok(false);
        };
        for step in plan {
            match step {
                UndoStep::Enqueue(op) => {
                    s.enqueue(&key, &op)?;
                }
                UndoStep::Cancel(id) => {
                    s.cancel_op(&key, id)?;
                }
            }
        }
        Ok(true)
    })
    .await?;
    if !done {
        return Err(failed());
    }
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(())
}

/// Apply the action locally (queued for the server) and start delivering it.
/// `only`: act on these emails of the threads (single-message view), not the
/// whole conversation. Returns a token for [`undo`] when it can be undone.
pub async fn perform(
    svc: &AccountService,
    account: &str,
    action: Action,
    only: Option<Vec<String>>,
) -> Result<Option<u64>, CommandError> {
    let acc = svc.require(account).await?;
    let shared = acc.shared_from.is_some();
    if shared
        && matches!(
            action,
            Action::Archive { .. } | Action::Snooze { .. } | Action::Spam { .. }
        )
    {
        // They'd need the owner's Archive / Snoozed folder.
        return Err(CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "that isn't possible in a shared folder",
        ));
    }
    let key = acc.key.as_str().to_owned();
    let queued = with_db(svc.db(), move |s| {
        let (threads, mailbox) = action.scope();
        let keep = |list: Vec<EmailSummary>| match &only {
            Some(ids) => list.into_iter().filter(|e| ids.contains(&e.id)).collect(),
            None => list,
        };
        let in_thread = keep(s.emails_for_threads(&key, threads, None)?);
        let in_mailbox = keep(s.emails_for_threads(&key, threads, Some(mailbox))?);
        // Someone else's mail has no Trash of ours: deleting there is for good.
        let role = if shared && matches!(action, Action::Delete { .. }) {
            Some("trash".to_owned())
        } else {
            s.mailbox(&key, mailbox)?.and_then(|m| m.role)
        };
        let ops = plan_all(&action, &in_thread, &in_mailbox, role.as_deref());
        let mut steps = Vec::new();
        for op in &ops {
            let id = s.enqueue(&key, op)?;
            if let Some(q) = s.queued_op(&key, id)? {
                steps.push(q);
            }
        }
        let undo = (undoable(&action, &ops) && steps.len() == ops.len()).then_some(steps);
        Ok((!ops.is_empty(), undo))
    })
    .await?;
    let (queued, undo) = queued;
    if queued {
        svc.emit(AppEvent::Synced {
            account: account.to_owned(),
            mailboxes: true,
            emails: true,
            threads: false,
            contacts: false,
            files: false,
            calendars: false,
            identities: false,
        });
        svc.kick(account).await;
    }
    Ok(undo.map(|steps| remember_undo(account, steps)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn email(id: &str, thread: &str, seen: bool, flagged: bool) -> EmailSummary {
        EmailSummary {
            category: Default::default(),
            labels: vec![],
            code: None,
            unsubscribe: None,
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
            follow_up: false,
            follow_up_at: None,
            brand: None,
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
    fn snooze_marks_then_moves_the_emails_in_this_mailbox() {
        let (t, m) = data();
        let snooze = Action::Snooze {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            until: 1_800_000_000,
        };
        let ops = plan_all(&snooze, &t, &m, Some("inbox"));
        assert_eq!(ops.len(), 2);
        assert!(
            matches!(&ops[0], EmailOp::SetKeyword { keyword, value: true, .. }
            if keyword == "$snoozed-1800000000")
        );
        assert_eq!(email_ids(&ops[0]), ["a2", "b1"], "not a1 (in Sent)");
        assert!(
            matches!(&ops[1], EmailOp::Move { to: MailboxTarget::Role { role, .. }, .. }
            if role == "snoozed")
        );
        assert_eq!(ops[0].describe(), "snooze 2 messages");
        // Snoozing again from Snoozed only changes the time.
        assert_eq!(plan_all(&snooze, &t, &m, Some("snoozed")).len(), 1);
        assert!(plan_all(&snooze, &t, &[], Some("inbox")).is_empty());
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

    #[test]
    fn follow_up_done_clears_only_marked_emails() {
        let mut back = email("e1", "t1", false, false);
        back.follow_up = true;
        let other = email("e2", "t1", true, false);
        let action = Action::FollowUpDone {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
        };
        assert_eq!(
            plan(&action, &[back.clone(), other], &[back], Some("inbox")),
            Some(EmailOp::SetKeyword {
                email_ids: vec!["e1".into()],
                keyword: "$followup".into(),
                value: false,
            })
        );
    }

    fn queued(id: i64, op: EmailOp, snapshot: Vec<EmailSummary>) -> QueuedOp {
        QueuedOp {
            id,
            op,
            snapshot,
            attempts: 0,
        }
    }

    fn in_boxes(mut e: EmailSummary, boxes: &[&str]) -> EmailSummary {
        e.mailbox_ids = boxes.iter().map(|b| b.to_string()).collect();
        e
    }

    #[test]
    fn undoing_a_thread_archive_puts_each_email_back() {
        // t1: a2 in the inbox and labelled "work"; b1 in the inbox and already archived.
        let a2 = in_boxes(email("a2", "t1", false, false), &["inbox", "work"]);
        let b1 = in_boxes(email("b1", "t2", true, false), &["inbox", "arch"]);
        let archive = Action::Archive {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
        };
        let ops = plan_all(&archive, &[], &[a2.clone(), b1.clone()], Some("inbox"));
        assert!(undoable(&archive, &ops));
        let steps = vec![queued(7, ops[0].clone(), vec![a2, b1])];
        let plan = undo_plan(&steps, |_| Some("arch".into()), |_| false).unwrap();
        assert_eq!(
            plan,
            vec![
                UndoStep::Enqueue(EmailOp::Move {
                    email_ids: vec!["a2".into()],
                    from: "arch".into(),
                    to: MailboxTarget::Id { id: "inbox".into() },
                }),
                UndoStep::Enqueue(EmailOp::Move {
                    email_ids: vec!["b1".into()],
                    from: "inbox".into(),
                    to: MailboxTarget::Id { id: "inbox".into() },
                }),
            ]
        );
    }

    #[test]
    fn undoing_a_snooze_moves_back_then_clears_the_time() {
        let (t, m) = data();
        let snooze = Action::Snooze {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            until: 1_800_000_000,
        };
        let ops = plan_all(&snooze, &t, &m, Some("inbox"));
        let steps = vec![
            queued(1, ops[0].clone(), m.clone()),
            queued(2, ops[1].clone(), m.clone()),
        ];
        let plan = undo_plan(&steps, |_| Some("snz".into()), |_| false).unwrap();
        assert_eq!(
            plan,
            vec![
                UndoStep::Enqueue(EmailOp::Move {
                    email_ids: vec!["a2".into(), "b1".into()],
                    from: "snz".into(),
                    to: MailboxTarget::Id { id: "inbox".into() },
                }),
                UndoStep::Enqueue(EmailOp::SetKeyword {
                    email_ids: vec!["a2".into(), "b1".into()],
                    keyword: "$snoozed-1800000000".into(),
                    value: false,
                }),
            ]
        );
        // Snoozed doesn't exist yet: the queued move is taken back instead.
        let plan = undo_plan(&steps, |_| None, |id| id == 2).unwrap();
        assert_eq!(plan[0], UndoStep::Cancel(2));
        // ... and if it already went out, there is nothing safe to do.
        assert_eq!(undo_plan(&steps, |_| None, |_| false), None);
    }

    #[test]
    fn permanent_delete_and_flags_offer_no_undo() {
        let (t, m) = data();
        let delete = Action::Delete {
            thread_ids: threads(),
            mailbox_id: "trash".into(),
        };
        assert!(!undoable(
            &delete,
            &plan_all(&delete, &t, &m, Some("trash"))
        ));
        assert!(undoable(&delete, &plan_all(&delete, &t, &m, Some("inbox"))));
        let flag = Action::Flag {
            thread_ids: threads(),
            mailbox_id: "inbox".into(),
            flagged: true,
        };
        assert!(!undoable(&flag, &plan_all(&flag, &t, &m, None)));
    }

    #[test]
    fn labels_and_spam_plans() {
        let mut a = email("a", "t1", true, false);
        a.labels = vec!["$label2".into()];
        let b = email("b", "t1", true, false);
        let thread = vec![b.clone(), a.clone()];
        let label = |value| Action::Label {
            thread_ids: vec!["t1".into()],
            mailbox_id: "inbox".into(),
            keyword: "$Label2".into(),
            value,
        };
        // On: only the emails without it; off: only those with it.
        assert_eq!(
            plan(&label(true), &thread, &thread, Some("inbox")),
            Some(EmailOp::SetKeyword {
                email_ids: vec!["b".into()],
                keyword: "$label2".into(),
                value: true
            })
        );
        assert_eq!(
            plan(&label(false), &thread, &thread, Some("inbox")),
            Some(EmailOp::SetKeyword {
                email_ids: vec!["a".into()],
                keyword: "$label2".into(),
                value: false
            })
        );
        let not_a_label = Action::Label {
            thread_ids: vec!["t1".into()],
            mailbox_id: "inbox".into(),
            keyword: "$seen".into(),
            value: true,
        };
        assert_eq!(plan(&not_a_label, &thread, &thread, Some("inbox")), None);

        let spam = Action::Spam {
            thread_ids: vec!["t1".into()],
            mailbox_id: "inbox".into(),
            spam: true,
        };
        let ops = plan_all(&spam, &thread, &thread, Some("inbox"));
        assert_eq!(ops.len(), 3);
        assert!(
            matches!(&ops[0], EmailOp::SetKeyword { keyword, value: true, .. } if keyword == "$junk")
        );
        assert!(
            matches!(&ops[2], EmailOp::Move { to: MailboxTarget::Role { role, .. }, .. } if role == "junk")
        );
        // Already in Junk: only the keywords.
        assert_eq!(plan_all(&spam, &thread, &thread, Some("junk")).len(), 2);
        let ham = Action::Spam {
            thread_ids: vec!["t1".into()],
            mailbox_id: "junk".into(),
            spam: false,
        };
        let ops = plan_all(&ham, &thread, &thread, Some("junk"));
        assert!(
            matches!(&ops[2], EmailOp::Move { to: MailboxTarget::Role { role, .. }, .. } if role == "inbox")
        );
    }
}
