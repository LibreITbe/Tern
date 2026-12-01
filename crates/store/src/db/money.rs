//! Bills to pay and contracts that renew: candidate mail (subject or an
//! attachment's name with an invoice / contract word) and its full text (the
//! body's search text plus the text of its attachments). The reading itself is
//! `tern_calendar::parse_bill` / `parse_renewal`.

use rusqlite::params;
use tern_core::Address;

use super::{Result, Store, from_json};

/// A message that may be a bill or a contract.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MoneyMail {
    pub id: String,
    pub thread_id: String,
    pub subject: String,
    pub from: Vec<Address>,
    pub received_at: i64,
    pub labels: Vec<String>,
    /// Its body is cached (so its text and attachments can be read).
    pub has_body: bool,
    pub has_attachment: bool,
}

impl Store {
    /// Mail since `since` whose subject or an attachment's name contains one of
    /// `words` (lower case), outside Sent / Drafts / Trash / Junk; newest first.
    pub fn money_candidates(
        &self,
        account: &str,
        since: i64,
        words: &[&str],
        limit: u32,
    ) -> Result<Vec<MoneyMail>> {
        if words.is_empty() {
            return Ok(Vec::new());
        }
        let subject: Vec<String> = (0..words.len())
            .map(|i| format!("instr(lower(e.subject), ?{}) > 0", i + 4))
            .collect();
        let names: Vec<String> = (0..words.len())
            .map(|i| format!("instr(lower(t.name), ?{}) > 0", i + 4))
            .collect();
        let sql = format!(
            "SELECT e.id, e.thread_id, e.subject, e.sender, e.received_at, e.labels,
                    EXISTS (SELECT 1 FROM body b WHERE b.account = e.account AND b.email_id = e.id),
                    e.has_attachment
             FROM email e
             WHERE e.account = ?1 AND e.received_at >= ?2
               AND (({}) OR EXISTS (SELECT 1 FROM attachment_text t
                                    WHERE t.account = e.account AND t.email_id = e.id AND t.name IS NOT NULL
                                      AND ({})))
               AND NOT EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox x
                                 ON x.account = m.account AND x.id = m.mailbox_id
                               WHERE m.account = e.account AND m.email_id = e.id
                                 AND x.role IN ('sent', 'drafts', 'trash', 'junk', 'scheduled'))
             ORDER BY e.received_at DESC LIMIT ?3",
            subject.join(" OR "),
            names.join(" OR ")
        );
        let mut args: Vec<Box<dyn rusqlite::ToSql>> = vec![
            Box::new(account.to_owned()),
            Box::new(since),
            Box::new(limit),
        ];
        args.extend(
            words
                .iter()
                .map(|w| Box::new(w.to_string()) as Box<dyn rusqlite::ToSql>),
        );
        let mut stmt = self.conn.prepare(&sql)?;
        let rows = stmt.query_map(
            rusqlite::params_from_iter(args.iter().map(|a| a.as_ref())),
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, String>(5)?,
                    r.get::<_, bool>(6)?,
                    r.get::<_, bool>(7)?,
                ))
            },
        )?;
        let mut out = Vec::new();
        for row in rows {
            let (id, thread_id, subject, sender, received_at, labels, has_body, has_attachment) =
                row?;
            out.push(MoneyMail {
                id,
                thread_id,
                subject,
                from: from_json(&sender).unwrap_or_default(),
                received_at,
                labels: from_json(&labels).unwrap_or_default(),
                has_body,
                has_attachment,
            });
        }
        Ok(out)
    }

    /// The text of a message for reading what it asks: its body's search text,
    /// then each attachment's text.
    pub fn email_full_text(&self, account: &str, email_id: &str) -> Result<String> {
        let body: Option<String> = self
            .conn
            .query_row(
                "SELECT f.body FROM email_fts f JOIN email e ON e.rowid = f.rowid
                 WHERE e.account = ?1 AND e.id = ?2",
                params![account, email_id],
                |r| r.get(0),
            )
            .ok()
            .flatten();
        let mut text = body.unwrap_or_default();
        let mut stmt = self.conn.prepare_cached(
            "SELECT text FROM attachment_fts WHERE account = ?1 AND email_id = ?2",
        )?;
        for t in stmt.query_map(params![account, email_id], |r| r.get::<_, String>(0))? {
            text.push_str("\n\n");
            text.push_str(&t?);
        }
        Ok(text)
    }
}
