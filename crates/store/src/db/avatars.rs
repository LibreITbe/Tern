//! Gravatar cache (opt-in, see `Settings::gravatar`) and who may be looked up.
//!
//! Keyed by the SHA-256 hash Gravatar uses (not by account: the picture is the
//! same whichever account shows it). A row without data is a negative entry
//! (Gravatar answered 404).

use std::collections::HashMap;

use rusqlite::params;

use super::{Result, Store};

/// Refresh a cached Gravatar answer (picture or "none") at most this often.
pub const GRAVATAR_MAX_AGE_SECS: i64 = 7 * 24 * 3600;

/// A cached Gravatar answer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CachedAvatar {
    /// Unix seconds.
    pub fetched_at: i64,
    /// `(mime type, bytes)`; None = Gravatar has no picture for this address.
    pub image: Option<(String, Vec<u8>)>,
}

impl CachedAvatar {
    /// Fetched less than a week ago (`now` in unix seconds).
    pub fn is_fresh(&self, now: i64) -> bool {
        now - self.fetched_at < GRAVATAR_MAX_AGE_SECS
    }
}

impl Store {
    /// Which of these (lower-cased) addresses may be looked up on Gravatar:
    /// only people written to (from this device or in cached Sent mail) and
    /// contacts. Never arbitrary senders: that would tell Gravatar about every
    /// newsletter and spam opened.
    pub fn gravatar_eligible(&self, addresses: &[String]) -> Result<Vec<String>> {
        let addresses: Vec<String> = addresses.iter().map(|a| a.trim().to_lowercase()).collect();
        let contacts = self.contacts_by_address(&addresses)?;
        let mut sent = self.conn.prepare_cached(
            "SELECT EXISTS (SELECT 1 FROM recipient WHERE address = ?1)
                 OR EXISTS (
                    SELECT 1 FROM email e
                    JOIN email_mailbox m ON m.account = e.account AND m.email_id = e.id
                    JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id AND b.role = 'sent',
                         json_each(e.recipients) r
                    WHERE instr(lower(e.recipients), ?1) > 0
                      AND lower(json_extract(r.value, '$.email')) = ?1)",
        )?;
        let mut out = Vec::new();
        for a in addresses {
            if a.is_empty() || out.contains(&a) {
                continue;
            }
            let is_contact = contacts.iter().any(|(_, c)| c.addresses().contains(&a));
            if is_contact || sent.query_row([&a], |r| r.get::<_, bool>(0))? {
                out.push(a);
            }
        }
        Ok(out)
    }

    /// Cached answers for these hashes (missing = never asked).
    pub fn gravatars(&self, hashes: &[String]) -> Result<HashMap<String, CachedAvatar>> {
        let mut stmt = self
            .conn
            .prepare_cached("SELECT fetched_at, mime, data FROM gravatar WHERE hash = ?1")?;
        let mut out = HashMap::new();
        for h in hashes {
            let mut rows = stmt.query([h])?;
            if let Some(r) = rows.next()? {
                let mime: Option<String> = r.get(1)?;
                let data: Option<Vec<u8>> = r.get(2)?;
                out.insert(
                    h.clone(),
                    CachedAvatar {
                        fetched_at: r.get(0)?,
                        image: mime.zip(data),
                    },
                );
            }
        }
        Ok(out)
    }

    /// Remember Gravatar's answer (None = no picture).
    pub fn put_gravatar(
        &self,
        hash: &str,
        fetched_at: i64,
        image: Option<(&str, &[u8])>,
    ) -> Result<()> {
        let (mime, data) = image.unzip();
        self.conn.execute(
            "INSERT INTO gravatar (hash, fetched_at, mime, data) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT (hash) DO UPDATE SET fetched_at = excluded.fetched_at,
                 mime = excluded.mime, data = excluded.data",
            params![hash, fetched_at, mime, data],
        )?;
        Ok(())
    }

    /// Forget every Gravatar answer (the setting was turned off).
    pub fn clear_gravatars(&self) -> Result<()> {
        self.conn.execute("DELETE FROM gravatar", [])?;
        Ok(())
    }
}
