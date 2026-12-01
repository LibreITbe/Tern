//! Searching inside attachments: the text of attachments of cached bodies
//! (`attachment_fts`), and which ones were read (`attachment_text`). The text is
//! extracted by the app (`tern-extract`); here it's stored, found and quoted.
//! Decrypted (OpenPGP / S/MIME) parts never get here: their bodies are cached
//! encrypted, so their attachments are the encrypted ones.

use rusqlite::params;
use serde::Serialize;
use tern_core::SearchQuery;

use super::search::fts_text_terms;
use super::{Result, Store};

/// An attachment of a cached body that hasn't been read yet.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AttachmentToRead {
    pub email_id: String,
    pub blob_id: String,
    pub name: Option<String>,
    pub mime_type: String,
    pub size: u64,
}

/// Where a search matched inside an attachment.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachmentHit {
    pub email_id: String,
    pub blob_id: String,
    pub name: Option<String>,
    /// Around the match; the matched words between \u{2} and \u{3}.
    pub snippet: String,
}

impl Store {
    /// Attachments of cached bodies not read yet, newest mail first.
    pub fn attachments_to_read(&self, account: &str, limit: u32) -> Result<Vec<AttachmentToRead>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT b.email_id,
                    json_extract(a.value, '$[0].blobId'),
                    json_extract(a.value, '$[0].name'),
                    json_extract(a.value, '$[0].mimeType'),
                    json_extract(a.value, '$[0].size')
             FROM body b
             JOIN email e ON e.account = b.account AND e.id = b.email_id
             JOIN json_each(b.data, '$.attachments') a
             WHERE b.account = ?1
               AND json_extract(a.value, '$[0].blobId') IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM attachment_text t
                               WHERE t.account = b.account AND t.email_id = b.email_id
                                 AND t.blob_id = json_extract(a.value, '$[0].blobId'))
             ORDER BY e.received_at DESC
             LIMIT ?2",
        )?;
        let rows = stmt
            .query_map(params![account, limit], |r| {
                Ok(AttachmentToRead {
                    email_id: r.get(0)?,
                    blob_id: r.get(1)?,
                    name: r.get(2)?,
                    mime_type: r.get::<_, Option<String>>(3)?.unwrap_or_default(),
                    size: r.get::<_, Option<i64>>(4)?.unwrap_or(0).max(0) as u64,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(rows)
    }

    /// Record an attachment as read: with its text (`Some`), or without
    /// (`status` "none" or "failed", so it isn't tried again).
    pub fn put_attachment_text(
        &mut self,
        account: &str,
        email_id: &str,
        blob_id: &str,
        name: Option<&str>,
        text: Option<&str>,
        status: &str,
    ) -> Result<()> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64);
        let tx = self.conn.transaction()?;
        tx.execute(
            "DELETE FROM attachment_fts WHERE account = ?1 AND email_id = ?2 AND blob_id = ?3",
            params![account, email_id, blob_id],
        )?;
        tx.execute(
            "INSERT INTO attachment_text (account, email_id, blob_id, name, status, indexed_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT (account, email_id, blob_id)
             DO UPDATE SET name = excluded.name, status = excluded.status, indexed_at = excluded.indexed_at",
            params![account, email_id, blob_id, name, status, now],
        )?;
        if let Some(text) = text {
            tx.execute(
                "INSERT INTO attachment_fts (name, text, account, email_id, blob_id)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
                params![name.unwrap_or(""), text, account, email_id, blob_id],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Whether these emails' attachments were read (any row): the ones not yet.
    pub fn attachments_unread(&self, account: &str, email_ids: &[String]) -> Result<Vec<String>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT EXISTS (SELECT 1 FROM attachment_text WHERE account = ?1 AND email_id = ?2)",
        )?;
        let mut out = Vec::new();
        for id in email_ids {
            if !stmt.query_row(params![account, id], |r| r.get::<_, bool>(0))? {
                out.push(id.clone());
            }
        }
        Ok(out)
    }

    /// The text read from an email's attachments: (blob id, text), each cut
    /// to `max_chars` characters.
    pub fn attachment_texts(
        &self,
        account: &str,
        email_id: &str,
        max_chars: usize,
    ) -> Result<Vec<(String, String)>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT blob_id, text FROM attachment_fts WHERE account = ?1 AND email_id = ?2",
        )?;
        let rows = stmt.query_map(params![account, email_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?;
        rows.map(|r| {
            let (blob, text) = r?;
            Ok((blob, text.chars().take(max_chars).collect()))
        })
        .collect()
    }

    /// Where the words of `q` occur in the attachments of these emails.
    pub fn attachment_hits(
        &self,
        account: &str,
        email_ids: &[String],
        q: &SearchQuery,
    ) -> Result<Vec<AttachmentHit>> {
        let Some(m) = fts_text_terms(q) else {
            return Ok(Vec::new());
        };
        let mut stmt = self.conn.prepare_cached(
            "SELECT email_id, blob_id, name,
                    snippet(attachment_fts, 1, char(2), char(3), '…', 14)
             FROM attachment_fts
             WHERE attachment_fts MATCH ?2 AND account = ?1 AND email_id = ?3
             ORDER BY rank LIMIT 3",
        )?;
        let mut out = Vec::new();
        for id in email_ids {
            let hits = stmt
                .query_map(params![account, m, id], |r| {
                    Ok(AttachmentHit {
                        email_id: r.get(0)?,
                        blob_id: r.get(1)?,
                        name: r.get::<_, Option<String>>(2)?.filter(|n| !n.is_empty()),
                        snippet: r.get(3)?,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            out.extend(hits);
        }
        Ok(out)
    }

    /// Attachments read and how many had text (Settings).
    pub fn attachment_text_stats(&self) -> Result<(u64, u64)> {
        Ok(self.conn.query_row(
            "SELECT COUNT(*), COALESCE(SUM(status = 'ok'), 0) FROM attachment_text",
            [],
            |r| Ok((r.get::<_, i64>(0)? as u64, r.get::<_, i64>(1)? as u64)),
        )?)
    }

    /// Forget what was read for emails no longer cached.
    pub fn prune_attachment_text(&mut self, account: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute(
            "DELETE FROM attachment_fts WHERE account = ?1
               AND email_id NOT IN (SELECT id FROM email WHERE account = ?1)",
            [account],
        )?;
        tx.execute(
            "DELETE FROM attachment_text WHERE account = ?1
               AND email_id NOT IN (SELECT id FROM email WHERE account = ?1)",
            [account],
        )?;
        tx.commit()?;
        Ok(())
    }
}
