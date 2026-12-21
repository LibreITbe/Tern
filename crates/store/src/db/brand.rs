//! BIMI brand logos per domain (fetched and checked by the app), and whether a
//! domain may show one at all.

use std::collections::HashMap;

use rusqlite::params;

use super::{Result, Store};

/// What the cache knows about a domain's logo.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CachedBrand {
    /// The checked SVG, or `None` when the domain has no (usable) logo.
    pub svg: Option<Vec<u8>>,
    /// When it was last looked up (unix seconds).
    pub checked_at: i64,
}

impl Store {
    /// Cached answers for these (lower-case) domains.
    pub fn brand_logos(&self, domains: &[String]) -> Result<HashMap<String, CachedBrand>> {
        let mut stmt = self
            .conn
            .prepare_cached("SELECT svg, checked_at FROM brand_logo WHERE domain = ?1")?;
        let mut out = HashMap::new();
        for d in domains {
            let mut rows = stmt.query([d])?;
            if let Some(r) = rows.next()? {
                out.insert(
                    d.clone(),
                    CachedBrand {
                        svg: r.get(0)?,
                        checked_at: r.get(1)?,
                    },
                );
            }
        }
        Ok(out)
    }

    /// Remember a lookup's answer (also "no logo").
    pub fn put_brand_logo(&self, domain: &str, svg: Option<&[u8]>, checked_at: i64) -> Result<()> {
        self.conn.execute(
            "INSERT INTO brand_logo (domain, svg, checked_at) VALUES (?1, ?2, ?3)
             ON CONFLICT (domain) DO UPDATE SET svg = excluded.svg, checked_at = excluded.checked_at",
            params![domain, svg, checked_at],
        )?;
        Ok(())
    }

    /// Forget every logo (the setting was switched off).
    pub fn clear_brand_logos(&self) -> Result<()> {
        self.conn.execute("DELETE FROM brand_logo", [])?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::super::Store;

    #[test]
    fn remembers_logos_and_absence() {
        let s = Store::open_in_memory().unwrap();
        let ds = vec!["paypal.com".to_owned(), "none.example".to_owned()];
        assert!(s.brand_logos(&ds).unwrap().is_empty());
        s.put_brand_logo("paypal.com", Some(b"<svg/>"), 10).unwrap();
        s.put_brand_logo("none.example", None, 11).unwrap();
        let got = s.brand_logos(&ds).unwrap();
        assert_eq!(got["paypal.com"].svg.as_deref(), Some(&b"<svg/>"[..]));
        assert_eq!(got["none.example"].svg, None);
        assert_eq!(got["none.example"].checked_at, 11);
        s.clear_brand_logos().unwrap();
        assert!(s.brand_logos(&ds).unwrap().is_empty());
    }
}
