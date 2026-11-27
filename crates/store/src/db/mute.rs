//! Muted conversations (`$muted`, RFC 8621's registered keyword): new mail in a
//! conversation that has a muted email is archived on arrival. The keyword is
//! cached in `email.labels` (`tern_core::is_cached_keyword`).

use rusqlite::params;

use super::{Result, Store};

impl Store {
    /// Inbox emails without `$muted` whose conversation has a muted email:
    /// (email id, inbox id).
    pub fn muted_arrivals(&self, account: &str) -> Result<Vec<(String, String)>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.id, b.id FROM email e
             JOIN email_mailbox m ON m.account = e.account AND m.email_id = e.id
             JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
             WHERE e.account = ?1 AND b.role = 'inbox' AND instr(e.labels, '\"$muted\"') = 0
               AND EXISTS (SELECT 1 FROM email o
                           WHERE o.account = e.account AND o.thread_id = e.thread_id
                             AND instr(o.labels, '\"$muted\"') > 0)",
        )?;
        let rows = stmt
            .query_map(params![account], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<_>>()?;
        Ok(rows)
    }
}
