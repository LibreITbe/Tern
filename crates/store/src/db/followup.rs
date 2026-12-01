//! Follow-up reminders: sent mail carrying `$followup-<time>` that is due.
//! The sync engine decides (was there a reply?) and the server is told; these
//! apply the outcome to the cache at once so the next sync doesn't redo it.

use rusqlite::params;
use tern_core::EmailSummary;

use super::queue::{add_membership, bump, bump_threads, load_emails, thread_in_mailbox};
use super::{Result, Store};

impl Store {
    /// Sent emails whose follow-up reminder is due (`follow_up_at <= now`).
    /// Only mail in the Sent mailbox counts: a draft put back after "Undo"
    /// keeps the keyword but isn't waiting for a reply.
    pub fn due_follow_ups(&self, account: &str, now: i64) -> Result<Vec<EmailSummary>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.id FROM email e
             WHERE e.account = ?1 AND e.follow_up_at IS NOT NULL AND e.follow_up_at <= ?2
               AND EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b
                             ON b.account = m.account AND b.id = m.mailbox_id
                           WHERE m.account = ?1 AND m.email_id = e.id AND b.role = 'sent')
             ORDER BY e.follow_up_at",
        )?;
        let ids: Vec<String> = stmt
            .query_map(params![account, now], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        load_emails(&self.conn, account, &ids)
    }

    /// Sent emails with a follow-up reminder in `[from, until)`, with its time
    /// (the calendar's due markers).
    pub fn follow_ups_between(
        &self,
        account: &str,
        from: i64,
        until: i64,
    ) -> Result<Vec<(EmailSummary, i64)>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.id, e.follow_up_at FROM email e
             WHERE e.account = ?1 AND e.follow_up_at IS NOT NULL AND e.follow_up_at >= ?2 AND e.follow_up_at < ?3
               AND EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b
                             ON b.account = m.account AND b.id = m.mailbox_id
                           WHERE m.account = ?1 AND m.email_id = e.id AND b.role = 'sent')
             ORDER BY e.follow_up_at",
        )?;
        let found: Vec<(String, i64)> = stmt
            .query_map(params![account, from, until], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })?
            .collect::<rusqlite::Result<_>>()?;
        let ids: Vec<String> = found.iter().map(|(id, _)| id.clone()).collect();
        Ok(load_emails(&self.conn, account, &ids)?
            .into_iter()
            .filter_map(|e| {
                let at = found.iter().find(|(id, _)| *id == e.id)?.1;
                Some((e, at))
            })
            .collect())
    }

    /// Record a handled reminder: the dated keyword is gone; without a reply the
    /// email is also back in the Inbox, unread, marked `$followup`.
    pub fn finish_follow_up(
        &mut self,
        account: &str,
        email_id: &str,
        back_to_inbox: bool,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        let Some(email) = load_emails(&tx, account, &[email_id.to_owned()])?.pop() else {
            return Ok(());
        };
        tx.execute(
            "UPDATE email SET follow_up_at = NULL WHERE account = ?1 AND id = ?2",
            params![account, email_id],
        )?;
        if back_to_inbox {
            tx.execute(
                "UPDATE email SET follow_up = 1, seen = 0 WHERE account = ?1 AND id = ?2",
                params![account, email_id],
            )?;
            if email.seen {
                for mb in &email.mailbox_ids {
                    bump(&tx, account, mb, 0, 1)?;
                }
            }
            let inbox: Option<String> = tx
                .query_row(
                    "SELECT id FROM mailbox WHERE account = ?1 AND role = 'inbox'",
                    [account],
                    |r| r.get(0),
                )
                .ok();
            if let Some(inbox) = inbox
                && !email.mailbox_ids.contains(&inbox)
            {
                if !thread_in_mailbox(&tx, account, &inbox, &email.thread_id)? {
                    bump_threads(&tx, account, &inbox, 1)?;
                }
                add_membership(&tx, account, &inbox, &email)?;
                bump(&tx, account, &inbox, 1, 1)?;
            }
        }
        tx.commit()?;
        Ok(())
    }
}
