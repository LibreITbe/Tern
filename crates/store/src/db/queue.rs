//! The offline operation queue: actions are applied to the cache at once
//! (optimistically) and replayed against the server in order. Each entry
//! keeps a snapshot of its emails so a rejected action can be rolled back.

use rusqlite::{Transaction, params};
use tern_core::{EmailOp, EmailSummary, MailboxTarget, QueuedOp};

use super::{Result, Store, from_json, json};

impl Store {
    /// Cached emails of the given threads (optionally only those in `mailbox`),
    /// newest first.
    pub fn emails_for_threads(
        &self,
        account: &str,
        thread_ids: &[String],
        mailbox: Option<&str>,
    ) -> Result<Vec<EmailSummary>> {
        let mut out = Vec::new();
        for thread in thread_ids {
            let ids: Vec<String> = match mailbox {
                Some(mb) => {
                    let mut stmt = self.conn.prepare_cached(
                        "SELECT email_id FROM email_mailbox
                         WHERE account = ?1 AND thread_id = ?2 AND mailbox_id = ?3",
                    )?;
                    stmt.query_map(params![account, thread, mb], |r| r.get(0))?
                        .collect::<rusqlite::Result<_>>()?
                }
                None => {
                    let mut stmt = self.conn.prepare_cached(
                        "SELECT id FROM email WHERE account = ?1 AND thread_id = ?2",
                    )?;
                    stmt.query_map(params![account, thread], |r| r.get(0))?
                        .collect::<rusqlite::Result<_>>()?
                }
            };
            out.extend(load_emails(&self.conn, account, &ids)?);
        }
        out.sort_by(|a, b| b.received_at.cmp(&a.received_at).then(b.id.cmp(&a.id)));
        Ok(out)
    }

    /// Ids of the cached unread emails in a mailbox (for "mark all as read").
    pub fn unread_in_mailbox(&self, account: &str, mailbox: &str) -> Result<Vec<String>> {
        let mut stmt = self.conn.prepare(
            "SELECT m.email_id FROM email_mailbox m
             JOIN email e ON e.account = m.account AND e.id = m.email_id
             WHERE m.account = ?1 AND m.mailbox_id = ?2 AND e.seen = 0
             ORDER BY m.received_at DESC, m.email_id",
        )?;
        let ids = stmt
            .query_map(params![account, mailbox], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        Ok(ids)
    }

    /// Apply `op` to the cache and queue it for the server, atomically.
    pub fn enqueue(&mut self, account: &str, op: &EmailOp) -> Result<i64> {
        let tx = self.conn.transaction()?;
        let snapshot = load_emails(&tx, account, op.email_ids())?;
        apply_locally(&tx, account, op, &snapshot)?;
        tx.execute(
            "INSERT INTO op_queue (account, op, snapshot) VALUES (?1, ?2, ?3)",
            params![account, json(op), json(&snapshot)],
        )?;
        let id = tx.last_insert_rowid();
        tx.commit()?;
        Ok(id)
    }

    /// Queued operations, oldest first.
    pub fn pending_ops(&self, account: &str) -> Result<Vec<QueuedOp>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, op, snapshot, attempts FROM op_queue WHERE account = ?1 ORDER BY id",
        )?;
        let rows = stmt.query_map([account], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, u32>(3)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, op, snapshot, attempts) = row?;
            out.push(QueuedOp {
                id,
                op: from_json(&op)?,
                snapshot: from_json(&snapshot)?,
                attempts,
            });
        }
        Ok(out)
    }

    pub fn pending_count(&self, account: &str) -> Result<u32> {
        Ok(self.conn.query_row(
            "SELECT COUNT(*) FROM op_queue WHERE account = ?1",
            [account],
            |r| r.get(0),
        )?)
    }

    /// The server accepted the operation.
    pub fn complete_op(&self, account: &str, id: i64) -> Result<()> {
        self.conn.execute(
            "DELETE FROM op_queue WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        Ok(())
    }

    /// The server rejected the operation for `email_ids`: restore their
    /// snapshot and drop the operation.
    pub fn reject_op(&mut self, account: &str, id: i64, email_ids: &[String]) -> Result<()> {
        let tx = self.conn.transaction()?;
        let snapshot: Option<String> = tx
            .query_row(
                "SELECT snapshot FROM op_queue WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .ok();
        if let Some(snapshot) = snapshot {
            let snapshot: Vec<EmailSummary> = from_json(&snapshot)?;
            for e in snapshot.iter().filter(|e| email_ids.contains(&e.id)) {
                let current = load_emails(&tx, account, std::slice::from_ref(&e.id))?;
                // Undo the counter changes, then restore the row and memberships.
                for c in &current {
                    for mb in &c.mailbox_ids {
                        bump(&tx, account, mb, -1, if c.seen { 0 } else { -1 })?;
                    }
                }
                for mb in &e.mailbox_ids {
                    bump(&tx, account, mb, 1, if e.seen { 0 } else { 1 })?;
                }
                upsert_email(&tx, account, e)?;
            }
        }
        tx.execute(
            "DELETE FROM op_queue WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// One queued operation, if it is still waiting (not yet confirmed by
    /// the server).
    pub fn queued_op(&self, account: &str, id: i64) -> Result<Option<QueuedOp>> {
        Ok(self.pending_ops(account)?.into_iter().find(|q| q.id == id))
    }

    /// Id of the cached mailbox with `role` (e.g. "archive"), if any.
    pub fn role_mailbox(&self, account: &str, role: &str) -> Result<Option<String>> {
        Ok(self
            .conn
            .query_row(
                "SELECT id FROM mailbox WHERE account = ?1 AND role = ?2",
                params![account, role],
                |r| r.get(0),
            )
            .ok())
    }

    /// Take a queued operation back before it reaches the server (undo):
    /// its emails return to their snapshot, counters included. Returns
    /// false when it was no longer queued.
    pub fn cancel_op(&mut self, account: &str, id: i64) -> Result<bool> {
        let tx = self.conn.transaction()?;
        let snapshot: Option<String> = tx
            .query_row(
                "SELECT snapshot FROM op_queue WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .ok();
        let Some(snapshot) = snapshot else {
            return Ok(false);
        };
        let snapshot: Vec<EmailSummary> = from_json(&snapshot)?;
        for e in &snapshot {
            for c in load_emails(&tx, account, std::slice::from_ref(&e.id))? {
                for mb in &c.mailbox_ids {
                    tx.execute(
                        "DELETE FROM email_mailbox WHERE account = ?1 AND email_id = ?2 AND mailbox_id = ?3",
                        params![account, c.id, mb],
                    )?;
                    bump(&tx, account, mb, -1, if c.seen { 0 } else { -1 })?;
                    if !thread_in_mailbox(&tx, account, mb, &c.thread_id)? {
                        bump_threads(&tx, account, mb, -1)?;
                    }
                }
            }
            for mb in &e.mailbox_ids {
                if !thread_in_mailbox(&tx, account, mb, &e.thread_id)? {
                    bump_threads(&tx, account, mb, 1)?;
                }
                bump(&tx, account, mb, 1, if e.seen { 0 } else { 1 })?;
            }
            upsert_email(&tx, account, e)?;
        }
        tx.execute(
            "DELETE FROM op_queue WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        tx.commit()?;
        Ok(true)
    }

    /// Remember a failed delivery attempt (network trouble); the op stays queued.
    pub fn note_attempt(&self, account: &str, id: i64, error: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE op_queue SET attempts = attempts + 1, last_error = ?3
             WHERE account = ?1 AND id = ?2",
            params![account, id, error],
        )?;
        Ok(())
    }
}

/// Full list rows (with mailbox ids) for the given email ids, in input order.
pub(super) fn load_emails(
    conn: &rusqlite::Connection,
    account: &str,
    ids: &[String],
) -> Result<Vec<EmailSummary>> {
    let mut out = Vec::with_capacity(ids.len());
    let mut stmt = conn.prepare_cached(
        "SELECT e.id, e.thread_id, e.received_at, e.subject, e.preview, e.sender, e.recipients,
                e.seen, e.flagged, e.answered, e.has_attachment,
                (SELECT json_group_array(mailbox_id) FROM email_mailbox m
                  WHERE m.account = ?1 AND m.email_id = e.id),
                e.follow_up, e.follow_up_at
         FROM email e WHERE e.account = ?1 AND e.id = ?2",
    )?;
    for id in ids {
        let row = stmt
            .query_row(params![account, id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, i64>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, String>(5)?,
                    r.get::<_, String>(6)?,
                    r.get::<_, bool>(7)?,
                    r.get::<_, bool>(8)?,
                    r.get::<_, bool>(9)?,
                    r.get::<_, bool>(10)?,
                    r.get::<_, String>(11)?,
                    r.get::<_, bool>(12)?,
                    r.get::<_, Option<i64>>(13)?,
                ))
            })
            .ok();
        if let Some((
            id,
            thread_id,
            received_at,
            subject,
            preview,
            from,
            to,
            seen,
            flagged,
            answered,
            has_attachment,
            boxes,
            follow_up,
            follow_up_at,
        )) = row
        {
            out.push(EmailSummary {
                id,
                thread_id,
                mailbox_ids: from_json(&boxes)?,
                from: from_json(&from)?,
                to: from_json(&to)?,
                subject,
                preview,
                received_at,
                seen,
                flagged,
                answered,
                has_attachment,
                thread_size: 1,
                follow_up,
                follow_up_at,
                ..Default::default()
            });
        }
    }
    super::split::fill_split(conn, account, &mut out)?;
    Ok(out)
}

fn upsert_email(tx: &Transaction<'_>, account: &str, e: &EmailSummary) -> Result<()> {
    tx.execute(
        "INSERT INTO email (account, id, thread_id, received_at, subject, preview, sender,
                            recipients, seen, flagged, answered, has_attachment,
                            follow_up, follow_up_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)
         ON CONFLICT (account, id) DO UPDATE SET
            seen = excluded.seen, flagged = excluded.flagged, answered = excluded.answered,
            follow_up = excluded.follow_up, follow_up_at = excluded.follow_up_at",
        params![
            account,
            e.id,
            e.thread_id,
            e.received_at,
            e.subject,
            e.preview,
            json(&e.from),
            json(&e.to),
            e.seen,
            e.flagged,
            e.answered,
            e.has_attachment,
            e.follow_up,
            e.follow_up_at
        ],
    )?;
    tx.execute(
        "UPDATE email SET labels = ?3 WHERE account = ?1 AND id = ?2",
        params![account, e.id, json(&e.labels)],
    )?;
    tx.execute(
        "DELETE FROM email_mailbox WHERE account = ?1 AND email_id = ?2",
        params![account, e.id],
    )?;
    for mb in &e.mailbox_ids {
        add_membership(tx, account, mb, e)?;
    }
    Ok(())
}

pub(super) fn add_membership(
    tx: &Transaction<'_>,
    account: &str,
    mailbox: &str,
    e: &EmailSummary,
) -> Result<()> {
    tx.execute(
        "INSERT OR IGNORE INTO email_mailbox (account, mailbox_id, email_id, thread_id, received_at)
         VALUES (?1, ?2, ?3, ?4, ?5)",
        params![account, mailbox, e.id, e.thread_id, e.received_at],
    )?;
    Ok(())
}

/// Adjust a mailbox's cached counters (never below zero). The server's
/// numbers replace these at the next `Mailbox/changes`.
pub(super) fn bump(
    tx: &Transaction<'_>,
    account: &str,
    mailbox: &str,
    total: i64,
    unread: i64,
) -> Result<()> {
    tx.execute(
        "UPDATE mailbox SET total_emails = MAX(0, total_emails + ?3),
                            unread_emails = MAX(0, unread_emails + ?4)
         WHERE account = ?1 AND id = ?2",
        params![account, mailbox, total, unread],
    )?;
    Ok(())
}

pub(super) fn thread_in_mailbox(
    tx: &Transaction<'_>,
    account: &str,
    mailbox: &str,
    thread: &str,
) -> Result<bool> {
    Ok(tx
        .query_row(
            "SELECT 1 FROM email_mailbox WHERE account = ?1 AND mailbox_id = ?2 AND thread_id = ?3 LIMIT 1",
            params![account, mailbox, thread],
            |_| Ok(()),
        )
        .is_ok())
}

/// Adjust `total_threads` when a thread fully left (-1) or newly entered (+1) a mailbox.
pub(super) fn bump_threads(
    tx: &Transaction<'_>,
    account: &str,
    mailbox: &str,
    delta: i64,
) -> Result<()> {
    tx.execute(
        "UPDATE mailbox SET total_threads = MAX(0, total_threads + ?3) WHERE account = ?1 AND id = ?2",
        params![account, mailbox, delta],
    )?;
    Ok(())
}

fn resolve_target(
    tx: &Transaction<'_>,
    account: &str,
    target: &MailboxTarget,
) -> Result<Option<String>> {
    Ok(match target {
        MailboxTarget::Id { id } => Some(id.clone()),
        MailboxTarget::Role { role, .. } => tx
            .query_row(
                "SELECT id FROM mailbox WHERE account = ?1 AND role = ?2",
                params![account, role],
                |r| r.get(0),
            )
            .ok(),
    })
}

fn apply_locally(
    tx: &Transaction<'_>,
    account: &str,
    op: &EmailOp,
    emails: &[EmailSummary],
) -> Result<()> {
    match op {
        EmailOp::SetKeyword { keyword, value, .. } if tern_core::is_cached_keyword(keyword) => {
            let keyword = keyword.to_ascii_lowercase();
            for e in emails {
                let mut labels = e.labels.clone();
                labels.retain(|l| *l != keyword);
                if *value {
                    labels.push(keyword.clone());
                    labels.sort();
                }
                tx.execute(
                    "UPDATE email SET labels = ?3 WHERE account = ?1 AND id = ?2",
                    params![account, e.id, json(&labels)],
                )?;
            }
        }
        EmailOp::SetKeyword { keyword, value, .. } => {
            let column = match keyword.as_str() {
                "$seen" => "seen",
                "$flagged" => "flagged",
                "$answered" => "answered",
                tern_core::FOLLOW_UP => "follow_up",
                _ => return Ok(()), // other keywords aren't cached
            };
            for e in emails {
                if keyword == "$seen" && e.seen != *value {
                    for mb in &e.mailbox_ids {
                        bump(tx, account, mb, 0, if *value { -1 } else { 1 })?;
                    }
                }
                tx.execute(
                    &format!("UPDATE email SET {column} = ?3 WHERE account = ?1 AND id = ?2"),
                    params![account, e.id, value],
                )?;
            }
        }
        EmailOp::Move { from, to, .. } => {
            let to = resolve_target(tx, account, to)?;
            for e in emails {
                let unread = if e.seen { 0 } else { 1 };
                if e.mailbox_ids.contains(from) {
                    tx.execute(
                        "DELETE FROM email_mailbox WHERE account = ?1 AND email_id = ?2 AND mailbox_id = ?3",
                        params![account, e.id, from],
                    )?;
                    bump(tx, account, from, -1, -unread)?;
                    if !thread_in_mailbox(tx, account, from, &e.thread_id)? {
                        bump_threads(tx, account, from, -1)?;
                    }
                }
                // An unknown role mailbox (e.g. no Archive yet) is created on replay;
                // until the next sync the email just leaves its folder.
                if let Some(to) = &to
                    && !e.mailbox_ids.contains(to)
                {
                    if !thread_in_mailbox(tx, account, to, &e.thread_id)? {
                        bump_threads(tx, account, to, 1)?;
                    }
                    add_membership(tx, account, to, e)?;
                    bump(tx, account, to, 1, unread)?;
                }
            }
        }
        EmailOp::Destroy { .. } => {
            for e in emails {
                for mb in &e.mailbox_ids {
                    bump(tx, account, mb, -1, if e.seen { 0 } else { -1 })?;
                }
                for (table, col) in [
                    ("email", "id"),
                    ("email_mailbox", "email_id"),
                    ("body", "email_id"),
                ] {
                    tx.execute(
                        &format!("DELETE FROM {table} WHERE account = ?1 AND {col} = ?2"),
                        params![account, e.id],
                    )?;
                }
                for mb in &e.mailbox_ids {
                    if !thread_in_mailbox(tx, account, mb, &e.thread_id)? {
                        bump_threads(tx, account, mb, -1)?;
                    }
                }
            }
        }
    }
    Ok(())
}
