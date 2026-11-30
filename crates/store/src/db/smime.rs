//! S/MIME: correspondents' certificates (one per address, shared by all
//! accounts) and the accounts' own certificates. Private keys never come here
//! (OS keyring), nor does anything decrypted.
//!
//! Like OpenPGP's own keys, own certificates stay when an account is removed
//! (the keyring still holds their keys); they're deleted from Settings.

use rusqlite::{OptionalExtension, params};
use serde::Serialize;

use super::{Result, Store, from_json, json};

/// A correspondent's certificate as stored.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SmimeCertRow {
    /// Lower case.
    pub email: String,
    pub fingerprint: String,
    #[serde(skip)]
    pub cert: Vec<u8>,
    /// Unix seconds.
    pub not_after: i64,
    /// "mail" (from their signed mail) or "import".
    pub source: String,
    pub updated_at: i64,
}

/// One of an account's own certificates (the private key is in the keyring).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SmimeOwnRow {
    pub fingerprint: String,
    /// Lower case.
    pub emails: Vec<String>,
    #[serde(skip)]
    pub cert: Vec<u8>,
    /// Intermediate certificates (DER), sent along with signatures.
    #[serde(skip)]
    pub chain: Vec<Vec<u8>>,
    pub not_after: i64,
    pub created_at: i64,
}

/// What [`Store::offer_smime_cert`] did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CertOffer {
    Added,
    Unchanged,
    /// A newer certificate replaced the stored one (renewals are normal).
    Replaced,
    /// Older than the stored one: kept the stored one.
    Kept,
}

fn cert_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<SmimeCertRow> {
    Ok(SmimeCertRow {
        email: r.get(0)?,
        fingerprint: r.get(1)?,
        cert: r.get(2)?,
        not_after: r.get(3)?,
        source: r.get(4)?,
        updated_at: r.get(5)?,
    })
}

fn hex(data: &[u8]) -> String {
    data.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok())
        .collect()
}

impl Store {
    pub fn smime_certs(&self) -> Result<Vec<SmimeCertRow>> {
        let mut stmt = self.conn.prepare(
            "SELECT email, fingerprint, cert, not_after, source, updated_at FROM smime_cert ORDER BY email",
        )?;
        let rows = stmt
            .query_map([], cert_row)?
            .collect::<rusqlite::Result<_>>()?;
        Ok(rows)
    }

    pub fn smime_cert(&self, email: &str) -> Result<Option<SmimeCertRow>> {
        Ok(self
            .conn
            .query_row(
                "SELECT email, fingerprint, cert, not_after, source, updated_at FROM smime_cert WHERE email = ?1",
                [email.to_lowercase()],
                cert_row,
            )
            .optional()?)
    }

    /// Keep `cert` for `email`: a new address is added, the same certificate
    /// refreshed, a certificate valid for longer replaces the stored one (renewal),
    /// an older one is ignored. An import always replaces.
    pub fn offer_smime_cert(
        &self,
        email: &str,
        fingerprint: &str,
        cert: &[u8],
        not_after: i64,
        source: &str,
        now: i64,
    ) -> Result<CertOffer> {
        let email = email.to_lowercase();
        let current = self.smime_cert(&email)?;
        let outcome = match &current {
            None => CertOffer::Added,
            Some(c) if c.fingerprint == fingerprint => CertOffer::Unchanged,
            Some(c) if source == "import" || not_after > c.not_after => CertOffer::Replaced,
            Some(_) => return Ok(CertOffer::Kept),
        };
        self.conn.execute(
            "INSERT INTO smime_cert (email, fingerprint, cert, not_after, source, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(email) DO UPDATE SET fingerprint = excluded.fingerprint,
                cert = excluded.cert, not_after = excluded.not_after,
                source = CASE WHEN smime_cert.fingerprint = excluded.fingerprint
                              THEN smime_cert.source ELSE excluded.source END,
                updated_at = excluded.updated_at",
            params![email, fingerprint, cert, not_after, source, now],
        )?;
        Ok(outcome)
    }

    pub fn delete_smime_cert(&self, email: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM smime_cert WHERE email = ?1",
            [email.to_lowercase()],
        )?;
        Ok(())
    }

    pub fn smime_own(&self, account: &str) -> Result<Vec<SmimeOwnRow>> {
        let mut stmt = self.conn.prepare(
            "SELECT fingerprint, emails, cert, chain, not_after, created_at FROM smime_own
             WHERE account = ?1 ORDER BY created_at",
        )?;
        let rows = stmt
            .query_map([account], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Vec<u8>>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, i64>(5)?,
                ))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows
            .into_iter()
            .map(
                |(fingerprint, emails, cert, chain, not_after, created_at)| {
                    let chain: Vec<String> = from_json(&chain).unwrap_or_default();
                    SmimeOwnRow {
                        fingerprint,
                        emails: from_json(&emails).unwrap_or_default(),
                        cert,
                        chain: chain.iter().filter_map(|c| unhex(c)).collect(),
                        not_after,
                        created_at,
                    }
                },
            )
            .collect())
    }

    pub fn put_smime_own(&self, account: &str, row: &SmimeOwnRow) -> Result<()> {
        let chain: Vec<String> = row.chain.iter().map(|c| hex(c)).collect();
        self.conn.execute(
            "INSERT OR REPLACE INTO smime_own
               (account, fingerprint, emails, cert, chain, not_after, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![
                account,
                row.fingerprint,
                json(&row.emails),
                row.cert,
                json(&chain),
                row.not_after,
                row.created_at
            ],
        )?;
        Ok(())
    }

    pub fn delete_smime_own(&self, account: &str, fingerprint: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM smime_own WHERE account = ?1 AND fingerprint = ?2",
            params![account, fingerprint],
        )?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn certificates_are_kept_per_address_and_renewals_win() {
        let s = Store::open_in_memory().unwrap();
        assert_eq!(
            s.offer_smime_cert("Bob@x.test", "A", b"a", 100, "mail", 1)
                .unwrap(),
            CertOffer::Added
        );
        assert_eq!(
            s.offer_smime_cert("bob@x.test", "A", b"a", 100, "mail", 2)
                .unwrap(),
            CertOffer::Unchanged
        );
        // Older than the stored one: ignored.
        assert_eq!(
            s.offer_smime_cert("bob@x.test", "B", b"b", 50, "mail", 3)
                .unwrap(),
            CertOffer::Kept
        );
        assert_eq!(
            s.smime_cert("bob@x.test").unwrap().unwrap().fingerprint,
            "A"
        );
        // Renewed: replaces.
        assert_eq!(
            s.offer_smime_cert("bob@x.test", "C", b"c", 200, "mail", 4)
                .unwrap(),
            CertOffer::Replaced
        );
        // An import always replaces.
        assert_eq!(
            s.offer_smime_cert("bob@x.test", "D", b"d", 10, "import", 5)
                .unwrap(),
            CertOffer::Replaced
        );
        let row = s.smime_cert("BOB@x.test").unwrap().unwrap();
        assert_eq!(
            (row.fingerprint.as_str(), row.source.as_str()),
            ("D", "import")
        );
        s.delete_smime_cert("bob@x.test").unwrap();
        assert!(s.smime_certs().unwrap().is_empty());
    }

    #[test]
    fn own_certificates_round_trip() {
        let s = Store::open_in_memory().unwrap();
        let row = SmimeOwnRow {
            fingerprint: "F".into(),
            emails: vec!["alice@x.test".into()],
            cert: vec![1, 2],
            chain: vec![vec![3], vec![4, 5]],
            not_after: 9,
            created_at: 1,
        };
        s.put_smime_own("acc", &row).unwrap();
        assert_eq!(s.smime_own("acc").unwrap(), vec![row]);
        assert!(s.smime_own("other").unwrap().is_empty());
        s.delete_smime_own("acc", "F").unwrap();
        assert!(s.smime_own("acc").unwrap().is_empty());
    }
}
