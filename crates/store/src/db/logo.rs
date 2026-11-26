//! The mail server's logo shown as an account's icon (fetched by the app).

use rusqlite::{OptionalExtension, params};

use super::{Result, Store};

/// What the cache knows about an account's logo.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CachedLogo {
    /// `data:` URL, or `None` when the server has no (usable) logo.
    pub data_url: Option<String>,
    /// When the server was last asked (unix seconds).
    pub checked_at: i64,
}

impl Store {
    pub fn account_logo(&self, account: &str) -> Result<Option<CachedLogo>> {
        Ok(self
            .conn
            .query_row(
                "SELECT data_url, checked_at FROM account_logo WHERE account = ?1",
                [account],
                |r| {
                    Ok(CachedLogo {
                        data_url: r.get(0)?,
                        checked_at: r.get(1)?,
                    })
                },
            )
            .optional()?)
    }

    /// Remember the answer (also "no logo") and when it was asked.
    pub fn put_account_logo(
        &self,
        account: &str,
        data_url: Option<&str>,
        checked_at: i64,
    ) -> Result<()> {
        self.conn.execute(
            "INSERT INTO account_logo (account, data_url, checked_at) VALUES (?1, ?2, ?3)
             ON CONFLICT (account) DO UPDATE SET
                data_url = excluded.data_url, checked_at = excluded.checked_at",
            params![account, data_url, checked_at],
        )?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::super::Store;

    #[test]
    fn remembers_logo_and_absence() {
        let s = Store::open_in_memory().unwrap();
        assert_eq!(s.account_logo("a").unwrap(), None);
        s.put_account_logo("a", Some("data:image/png;base64,AA=="), 10)
            .unwrap();
        let hit = s.account_logo("a").unwrap().unwrap();
        assert_eq!(hit.data_url.as_deref(), Some("data:image/png;base64,AA=="));
        assert_eq!(hit.checked_at, 10);
        s.put_account_logo("a", None, 20).unwrap();
        let none = s.account_logo("a").unwrap().unwrap();
        assert_eq!((none.data_url, none.checked_at), (None, 20));
    }
}
