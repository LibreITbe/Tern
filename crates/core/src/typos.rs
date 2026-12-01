//! Typos in mail addresses ("gmial.com", "outlook.con"): the composer asks before
//! sending, and a bounce offers the fixed address. Only well-known mail domains
//! (`SHARED_MAIL_DOMAINS`) and top-level domains that don't exist are corrected;
//! company domains can't be guessed.

use crate::SHARED_MAIL_DOMAINS;

/// Endings that aren't top-level domains, and what was meant.
const TLD_FIXES: &[(&str, &str)] = &[
    ("con", "com"),
    ("cmo", "com"),
    ("ocm", "com"),
    ("vom", "com"),
    ("xom", "com"),
    ("cpm", "com"),
    ("comm", "com"),
    ("coom", "com"),
    ("nte", "net"),
    ("nett", "net"),
    ("ogr", "org"),
    ("orgg", "org"),
    ("nll", "nl"),
];

/// Edits (insert, delete, change, swap two neighbours) between two strings.
fn distance(a: &str, b: &str) -> usize {
    let a: Vec<char> = a.chars().collect();
    let b: Vec<char> = b.chars().collect();
    let mut d = vec![vec![0usize; b.len() + 1]; a.len() + 1];
    for (i, row) in d.iter_mut().enumerate() {
        row[0] = i;
    }
    for (j, cell) in d[0].iter_mut().enumerate() {
        *cell = j;
    }
    for i in 1..=a.len() {
        for j in 1..=b.len() {
            let cost = usize::from(a[i - 1] != b[j - 1]);
            let mut v = (d[i - 1][j] + 1)
                .min(d[i][j - 1] + 1)
                .min(d[i - 1][j - 1] + cost);
            if i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1] {
                v = v.min(d[i - 2][j - 2] + 1);
            }
            d[i][j] = v;
        }
    }
    d[a.len()][b.len()]
}

fn name_of(domain: &str) -> &str {
    domain.rsplit_once('.').map_or(domain, |(name, _)| name)
}

/// The domain that was probably meant, if `domain` looks like a slip of a
/// well-known one. Short domains (me.com, web.de) are too close to real
/// others to guess.
pub fn fix_domain(domain: &str) -> Option<String> {
    let domain = domain.trim().trim_end_matches('.').to_lowercase();
    if domain.is_empty() || SHARED_MAIL_DOMAINS.contains(&domain.as_str()) {
        return None;
    }
    // A top-level domain that doesn't exist.
    let fixed_tld = domain.rsplit_once('.').and_then(|(base, tld)| {
        TLD_FIXES
            .iter()
            .find(|(wrong, _)| *wrong == tld)
            .map(|(_, right)| format!("{base}.{right}"))
    });
    let base = fixed_tld.clone().unwrap_or_else(|| domain.clone());
    if SHARED_MAIL_DOMAINS.contains(&base.as_str()) {
        return Some(base);
    }
    let len = base.chars().count();
    if len >= 8 {
        let most = if len >= 11 { 2 } else { 1 };
        let best = SHARED_MAIL_DOMAINS
            .iter()
            .filter(|d| d.len() >= 8)
            // Only the country differs (hotmail.de, hotmail.it): real domains.
            .filter(|d| name_of(d) != name_of(&base))
            .map(|d| (distance(&base, d), *d))
            .filter(|(n, _)| *n > 0 && *n <= most)
            .min_by_key(|(n, _)| *n);
        if let Some((_, d)) = best {
            return Some(d.to_owned());
        }
    }
    fixed_tld
}

/// `address` with its domain fixed, if it has a likely typo.
pub fn fix_address(address: &str) -> Option<String> {
    let (local, domain) = address.trim().rsplit_once('@')?;
    if local.is_empty() {
        return None;
    }
    fix_domain(domain).map(|d| format!("{local}@{d}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn slips_of_known_domains() {
        assert_eq!(
            fix_address("jan@gmial.com").as_deref(),
            Some("jan@gmail.com")
        );
        assert_eq!(
            fix_address("jan@gmail.con").as_deref(),
            Some("jan@gmail.com")
        );
        assert_eq!(
            fix_address("jan@hotmal.com").as_deref(),
            Some("jan@hotmail.com")
        );
        assert_eq!(
            fix_address("jan@outlookcom").as_deref(),
            Some("jan@outlook.com")
        );
        assert_eq!(fix_address("Jan@Telenet.bee"), None);
        assert_eq!(
            fix_address("jan@telnet.be").as_deref(),
            Some("jan@telenet.be")
        );
        assert_eq!(
            fix_address("jan@protonmial.com").as_deref(),
            Some("jan@protonmail.com")
        );
    }

    #[test]
    fn real_domains_stay() {
        for a in [
            "jan@gmail.com",
            "jan@northwind.example",
            "jan@mail.com",
            "jan@gmx.de",
            "jan@me.com",
            "jan@libreit.be",
        ] {
            assert_eq!(fix_address(a), None, "{a}");
        }
        // Too short to guess.
        assert_eq!(fix_address("jan@mi.com"), None);
        // Company domains only get the top-level fix.
        assert_eq!(
            fix_address("jan@northwind.con").as_deref(),
            Some("jan@northwind.com")
        );
        assert_eq!(fix_address("not an address"), None);
        assert_eq!(fix_address("jan@hotmail.de"), None);
        assert_eq!(fix_address("jan@hotmail.it"), None);
    }
}
