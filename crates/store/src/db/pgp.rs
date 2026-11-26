//! OpenPGP: correspondents' public keys (one per address, shared by all
//! accounts: a person's key doesn't depend on which account writes to them)
//! and the public halves of the account's own key pairs. Secret keys never
//! come here (OS keyring); neither does anything decrypted.
//!
//! Own keys are deliberately kept when an account is removed: the keyring
//! still holds their secret halves, and signing in again finds them (old
//! encrypted mail stays readable). They are deleted from Settings › Encryption.

use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};

use super::{Result, Store, from_json, json};

/// A correspondent's key as stored.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PgpKeyRow {
    /// Lower case.
    pub email: String,
    pub fingerprint: String,
    #[serde(skip)]
    pub key: Vec<u8>,
    /// The user compared the fingerprint with the owner's.
    pub verified: bool,
    /// "import", "autocrypt" or "wkd".
    pub source: String,
    /// Unix seconds.
    pub updated_at: i64,
    /// The key replaced another one for this address (a warning until dismissed).
    pub previous_fingerprint: Option<String>,
    /// Another key was offered for this verified address (not used until accepted).
    pub pending_fingerprint: Option<String>,
}

/// One of the account's own key pairs (public half; the secret is in the keyring).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PgpOwnKey {
    pub fingerprint: String,
    /// The sending address it was made or imported for (lower case).
    pub email: String,
    #[serde(skip)]
    pub public_key: Vec<u8>,
    /// The secret key needs a passphrase.
    pub protected: bool,
    /// Unix seconds.
    pub created_at: i64,
}

/// What [`Store::offer_pgp_key`] did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyOffer {
    Added,
    /// Same key (refreshed: it may carry new subkeys or expiry dates).
    Unchanged,
    /// A different key replaced an unverified one (warned about).
    Replaced,
    /// A different key for a verified address: kept aside for the user to accept.
    Pending,
}

/// Per-device OpenPGP preferences (the `setting` row `pgp`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct PgpPrefs {
    /// Put our key in an `Autocrypt` header on mail we send.
    pub autocrypt: bool,
    /// Sign new messages by default when the sender has a key.
    pub sign_by_default: bool,
}

impl Default for PgpPrefs {
    fn default() -> Self {
        Self {
            autocrypt: true,
            sign_by_default: false,
        }
    }
}

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<PgpKeyRow> {
    Ok(PgpKeyRow {
        email: r.get(0)?,
        fingerprint: r.get(1)?,
        key: r.get(2)?,
        verified: r.get(3)?,
        source: r.get(4)?,
        updated_at: r.get(5)?,
        previous_fingerprint: r.get(6)?,
        pending_fingerprint: r.get(7)?,
    })
}

const KEY_COLUMNS: &str = "email, fingerprint, key, verified, source, updated_at, \
     previous_fingerprint, pending_fingerprint";

impl Store {
    pub fn pgp_keys(&self) -> Result<Vec<PgpKeyRow>> {
        let mut stmt = self
            .conn
            .prepare(&format!("SELECT {KEY_COLUMNS} FROM pgp_key ORDER BY email"))?;
        let rows = stmt.query_map([], row)?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn pgp_key(&self, email: &str) -> Result<Option<PgpKeyRow>> {
        Ok(self
            .conn
            .query_row(
                &format!("SELECT {KEY_COLUMNS} FROM pgp_key WHERE email = ?1"),
                [email.to_lowercase()],
                row,
            )
            .optional()?)
    }

    /// Store a key for `email` as the trust model says: new addresses get
    /// it; the same key is refreshed; another key replaces an unverified
    /// one (remembering the old fingerprint) or waits beside a verified one.
    /// `replace_verified`: the user imported it explicitly (it replaces even
    /// a verified key, and isn't verified itself).
    pub fn offer_pgp_key(
        &self,
        email: &str,
        fingerprint: &str,
        key: &[u8],
        source: &str,
        now: i64,
        replace_verified: bool,
    ) -> Result<KeyOffer> {
        let email = email.to_lowercase();
        let Some(old) = self.pgp_key(&email)? else {
            self.conn.execute(
                "INSERT INTO pgp_key (email, fingerprint, key, verified, source, updated_at)
                 VALUES (?1, ?2, ?3, 0, ?4, ?5)",
                params![email, fingerprint, key, source, now],
            )?;
            return Ok(KeyOffer::Added);
        };
        if old.fingerprint.eq_ignore_ascii_case(fingerprint) {
            self.conn.execute(
                "UPDATE pgp_key SET key = ?2, updated_at = ?3 WHERE email = ?1",
                params![email, key, now],
            )?;
            return Ok(KeyOffer::Unchanged);
        }
        if old.verified && !replace_verified {
            if old
                .pending_fingerprint
                .as_deref()
                .is_some_and(|p| p.eq_ignore_ascii_case(fingerprint))
            {
                return Ok(KeyOffer::Pending);
            }
            self.conn.execute(
                "UPDATE pgp_key SET pending_key = ?2, pending_fingerprint = ?3 WHERE email = ?1",
                params![email, key, fingerprint],
            )?;
            return Ok(KeyOffer::Pending);
        }
        self.conn.execute(
            "UPDATE pgp_key SET fingerprint = ?2, key = ?3, verified = 0, source = ?4,
                 updated_at = ?5, previous_fingerprint = ?6,
                 pending_key = NULL, pending_fingerprint = NULL
             WHERE email = ?1",
            params![email, fingerprint, key, source, now, old.fingerprint],
        )?;
        Ok(KeyOffer::Replaced)
    }

    /// Use the key that was offered for a verified address instead (unverified).
    pub fn accept_pending_pgp_key(&self, email: &str, now: i64) -> Result<bool> {
        Ok(self.conn.execute(
            "UPDATE pgp_key SET previous_fingerprint = fingerprint,
                 fingerprint = pending_fingerprint, key = pending_key, verified = 0,
                 updated_at = ?2, pending_key = NULL, pending_fingerprint = NULL
             WHERE email = ?1 AND pending_key IS NOT NULL",
            params![email.to_lowercase(), now],
        )? > 0)
    }

    /// Keep the current key and drop the offered one / forget the change warning.
    pub fn dismiss_pgp_key_change(&self, email: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE pgp_key SET previous_fingerprint = NULL, pending_key = NULL,
                 pending_fingerprint = NULL WHERE email = ?1",
            [email.to_lowercase()],
        )?;
        Ok(())
    }

    /// Mark the key verified (only if it still has this fingerprint).
    pub fn set_pgp_key_verified(
        &self,
        email: &str,
        fingerprint: &str,
        verified: bool,
    ) -> Result<bool> {
        Ok(self.conn.execute(
            "UPDATE pgp_key SET verified = ?3, previous_fingerprint = NULL
             WHERE email = ?1 AND fingerprint = ?2",
            params![email.to_lowercase(), fingerprint, verified],
        )? > 0)
    }

    pub fn delete_pgp_key(&self, email: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM pgp_key WHERE email = ?1",
            [email.to_lowercase()],
        )?;
        Ok(())
    }

    pub fn pgp_own_keys(&self, account: &str) -> Result<Vec<PgpOwnKey>> {
        let mut stmt = self.conn.prepare(
            "SELECT fingerprint, email, public_key, protected, created_at FROM pgp_own_key
             WHERE account = ?1 ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map([account], |r| {
            Ok(PgpOwnKey {
                fingerprint: r.get(0)?,
                email: r.get(1)?,
                public_key: r.get(2)?,
                protected: r.get(3)?,
                created_at: r.get(4)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn put_pgp_own_key(&self, account: &str, key: &PgpOwnKey) -> Result<()> {
        self.conn.execute(
            "INSERT INTO pgp_own_key (account, fingerprint, email, public_key, protected, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT (account, fingerprint) DO UPDATE SET email = excluded.email,
                 public_key = excluded.public_key, protected = excluded.protected",
            params![
                account,
                key.fingerprint,
                key.email.to_lowercase(),
                key.public_key,
                key.protected,
                key.created_at
            ],
        )?;
        Ok(())
    }

    pub fn delete_pgp_own_key(&self, account: &str, fingerprint: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM pgp_own_key WHERE account = ?1 AND fingerprint = ?2",
            params![account, fingerprint],
        )?;
        Ok(())
    }

    pub fn pgp_prefs(&self) -> Result<PgpPrefs> {
        let value: Option<String> = self
            .conn
            .query_row("SELECT value FROM setting WHERE key = 'pgp'", [], |r| {
                r.get(0)
            })
            .optional()?;
        Ok(match value {
            Some(v) => from_json(&v).unwrap_or_default(),
            None => PgpPrefs::default(),
        })
    }

    pub fn set_pgp_prefs(&self, prefs: &PgpPrefs) -> Result<()> {
        self.conn.execute(
            "INSERT INTO setting (key, value) VALUES ('pgp', ?1)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            [json(prefs)],
        )?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_trust_model_for_correspondents_keys() {
        let s = Store::open_in_memory().unwrap();
        assert_eq!(
            s.offer_pgp_key("Bob@X.org", "AAAA", b"k1", "autocrypt", 1, false)
                .unwrap(),
            KeyOffer::Added
        );
        let k = s.pgp_key("bob@x.org").unwrap().unwrap();
        assert_eq!(
            (k.fingerprint.as_str(), k.verified, k.key.as_slice()),
            ("AAAA", false, &b"k1"[..])
        );
        // The same key again (maybe with a new subkey): refreshed.
        assert_eq!(
            s.offer_pgp_key("bob@x.org", "aaaa", b"k1b", "autocrypt", 2, false)
                .unwrap(),
            KeyOffer::Unchanged
        );
        assert_eq!(s.pgp_key("bob@x.org").unwrap().unwrap().key, b"k1b");
        // Another key replaces an unverified one, with a warning.
        assert_eq!(
            s.offer_pgp_key("bob@x.org", "BBBB", b"k2", "autocrypt", 3, false)
                .unwrap(),
            KeyOffer::Replaced
        );
        let k = s.pgp_key("bob@x.org").unwrap().unwrap();
        assert_eq!(
            (k.fingerprint.as_str(), k.previous_fingerprint.as_deref()),
            ("BBBB", Some("AAAA"))
        );
        // Verifying clears the warning; then a new key only waits beside it.
        assert!(s.set_pgp_key_verified("bob@x.org", "BBBB", true).unwrap());
        assert!(
            !s.set_pgp_key_verified("bob@x.org", "AAAA", true).unwrap(),
            "stale fingerprint"
        );
        assert_eq!(
            s.offer_pgp_key("bob@x.org", "CCCC", b"k3", "autocrypt", 4, false)
                .unwrap(),
            KeyOffer::Pending
        );
        let k = s.pgp_key("bob@x.org").unwrap().unwrap();
        assert_eq!((k.fingerprint.as_str(), k.verified), ("BBBB", true));
        assert_eq!(k.pending_fingerprint.as_deref(), Some("CCCC"));
        // The user accepts it: it's in use, unverified.
        assert!(s.accept_pending_pgp_key("bob@x.org", 5).unwrap());
        let k = s.pgp_key("bob@x.org").unwrap().unwrap();
        assert_eq!(
            (k.fingerprint.as_str(), k.verified, k.key.as_slice()),
            ("CCCC", false, &b"k3"[..])
        );
        // An explicit import replaces even a verified key.
        s.set_pgp_key_verified("bob@x.org", "CCCC", true).unwrap();
        assert_eq!(
            s.offer_pgp_key("bob@x.org", "DDDD", b"k4", "import", 6, true)
                .unwrap(),
            KeyOffer::Replaced
        );
        s.dismiss_pgp_key_change("bob@x.org").unwrap();
        assert_eq!(
            s.pgp_key("bob@x.org")
                .unwrap()
                .unwrap()
                .previous_fingerprint,
            None
        );
        s.delete_pgp_key("BOB@x.org").unwrap();
        assert!(s.pgp_keys().unwrap().is_empty());
    }

    #[test]
    fn own_keys_and_prefs() {
        let s = Store::open_in_memory().unwrap();
        let key = |fp: &str, at| PgpOwnKey {
            fingerprint: fp.into(),
            email: "Me@X.org".into(),
            public_key: vec![1, 2],
            protected: true,
            created_at: at,
        };
        s.put_pgp_own_key("acct", &key("F1", 1)).unwrap();
        s.put_pgp_own_key("acct", &key("F2", 2)).unwrap();
        let mine = s.pgp_own_keys("acct").unwrap();
        assert_eq!(
            mine.iter()
                .map(|k| k.fingerprint.as_str())
                .collect::<Vec<_>>(),
            ["F2", "F1"]
        );
        assert_eq!(mine[0].email, "me@x.org");
        assert!(s.pgp_own_keys("other").unwrap().is_empty());
        s.delete_pgp_own_key("acct", "F2").unwrap();
        assert_eq!(s.pgp_own_keys("acct").unwrap().len(), 1);

        assert!(s.pgp_prefs().unwrap().autocrypt);
        s.set_pgp_prefs(&PgpPrefs {
            autocrypt: false,
            sign_by_default: true,
        })
        .unwrap();
        assert_eq!(
            s.pgp_prefs().unwrap(),
            PgpPrefs {
                autocrypt: false,
                sign_by_default: true
            }
        );
    }
}
