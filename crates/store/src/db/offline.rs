//! Mail kept offline: which emails still need their contents fetched so that recent
//! conversations open without a connection, and how much is stored.
//!
//! A conversation opens from the cache only when every one of its emails has a body
//! (`load_thread`), so candidates are *all* cached emails of conversations with
//! recent mail outside Trash and Junk, also their older or deleted members.

use rusqlite::params;

use super::{Result, Store};

impl Store {
    /// Emails without a cached body in conversations that received mail outside
    /// Trash/Junk at or after `since` (unix seconds), newest first.
    pub fn offline_candidates(&self, account: &str, since: i64, limit: u32) -> Result<Vec<String>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.id FROM email e
             WHERE e.account = ?1
               AND e.thread_id IN (
                   SELECT m.thread_id FROM email_mailbox m
                   LEFT JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
                   WHERE m.account = ?1 AND m.received_at >= ?2
                     AND COALESCE(b.role, '') NOT IN ('trash', 'junk'))
               AND NOT EXISTS (SELECT 1 FROM body d WHERE d.account = e.account AND d.email_id = e.id)
             ORDER BY e.received_at DESC
             LIMIT ?3",
        )?;
        let rows = stmt
            .query_map(params![account, since, limit], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        Ok(rows)
    }

    /// What is stored offline over all accounts: (emails with contents, bytes of
    /// contents and cached images/attachments).
    pub fn offline_stats(&self) -> Result<(u64, u64)> {
        let (count, bodies): (i64, i64) = self.conn.query_row(
            "SELECT COUNT(*), COALESCE(SUM(LENGTH(data)), 0) FROM body",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        let blobs: i64 =
            self.conn
                .query_row("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM blob", [], |r| {
                    r.get(0)
                })?;
        Ok((count.max(0) as u64, (bodies + blobs).max(0) as u64))
    }
}
