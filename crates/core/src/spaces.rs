//! Spaces: a page per client or project. A space is defined by the people in it
//! (email domains and/or single addresses); Tern gathers everything about them
//! from the cache: conversations, meetings, contacts, attachments, notes, tasks,
//! and an optional linked folder in Files. The definitions are a synced setting
//! (`Settings::spaces`), so every device has the same spaces.

use serde::{Deserialize, Serialize};

/// A linked folder in Files (the space's documents).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SpaceFolder {
    pub account: String,
    pub id: String,
    /// Shown while the tree isn't loaded (the folder may also have been renamed).
    pub name: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Space {
    pub id: String,
    pub name: String,
    /// `#rrggbb`, or empty for the default.
    pub color: String,
    /// Email domains ("libreit.be"), lower case, without "@".
    pub domains: Vec<String>,
    /// Single addresses (people at a free-mail domain), lower case.
    pub addresses: Vec<String>,
    pub folder: Option<SpaceFolder>,
    /// Unix seconds.
    pub created: i64,
    /// Keep in touch: Today says so when there's been no mail with them for this
    /// many days (0 = off).
    pub cadence_days: u32,
}

/// Domains that are never a client's own (many unrelated people use them):
/// suggested spaces skip them, and the editor asks for addresses instead.
pub const SHARED_MAIL_DOMAINS: &[&str] = &[
    "gmail.com",
    "googlemail.com",
    "outlook.com",
    "hotmail.com",
    "hotmail.be",
    "hotmail.nl",
    "live.com",
    "live.be",
    "live.nl",
    "msn.com",
    "yahoo.com",
    "yahoo.fr",
    "icloud.com",
    "me.com",
    "mac.com",
    "proton.me",
    "protonmail.com",
    "pm.me",
    "gmx.com",
    "gmx.de",
    "gmx.net",
    "web.de",
    "aol.com",
    "mail.com",
    "zoho.com",
    "telenet.be",
    "skynet.be",
    "proximus.be",
    "scarlet.be",
    "ziggo.nl",
    "kpnmail.nl",
    "planet.nl",
    "home.nl",
    "xs4all.nl",
    "orange.fr",
    "free.fr",
    "laposte.net",
    "tutanota.com",
    "tuta.io",
    "fastmail.com",
    "hey.com",
];

/// A domain as typed ("@LibreIT.be ", "https://www.libreit.be/") → "libreit.be".
pub fn clean_domain(input: &str) -> Option<String> {
    let mut d = input.trim().to_lowercase();
    for prefix in ["https://", "http://", "mailto:", "@", "www."] {
        if let Some(rest) = d.strip_prefix(prefix) {
            d = rest.to_owned();
        }
    }
    if let Some((_, host)) = d.rsplit_once('@') {
        d = host.to_owned();
    }
    let d = d
        .split(['/', '?', '#', ' '])
        .next()
        .unwrap_or("")
        .trim_end_matches('.')
        .to_owned();
    let ok = d.contains('.')
        && d.len() <= 253
        && d.split('.').all(|l| {
            !l.is_empty()
                && l.len() <= 63
                && l.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
        });
    ok.then_some(d)
}

impl Space {
    /// Does this address belong to the space?
    pub fn matches(&self, address: &str) -> bool {
        let a = address.trim().to_lowercase();
        if self.addresses.contains(&a) {
            return true;
        }
        let Some((_, host)) = a.rsplit_once('@') else {
            return false;
        };
        self.domains
            .iter()
            .any(|d| host == d || host.ends_with(&format!(".{d}")))
    }

    /// Cleaned: trimmed name, valid domains and addresses (deduplicated, at most 20
    /// each), a valid colour. `None` when nothing identifies it.
    pub fn normalized(mut self) -> Option<Space> {
        self.id = self.id.trim().chars().take(64).collect();
        self.name = self.name.trim().chars().take(80).collect();
        self.cadence_days = self.cadence_days.min(365);
        if !is_hex_colour(&self.color) {
            self.color = String::new();
        }
        let mut domains: Vec<String> = self
            .domains
            .iter()
            .filter_map(|d| clean_domain(d))
            .collect();
        domains.sort();
        domains.dedup();
        domains.truncate(20);
        self.domains = domains;
        let mut addresses: Vec<String> = self
            .addresses
            .iter()
            .map(|a| a.trim().trim_start_matches("mailto:").to_lowercase())
            .filter(|a| {
                a.contains('@')
                    && !a.starts_with('@')
                    && a.len() <= 254
                    && !a.contains(char::is_whitespace)
            })
            .collect();
        addresses.sort();
        addresses.dedup();
        addresses.truncate(20);
        self.addresses = addresses;
        if let Some(f) = &self.folder
            && (f.account.is_empty() || f.id.is_empty())
        {
            self.folder = None;
        }
        (!self.id.is_empty()
            && !self.name.is_empty()
            && (!self.domains.is_empty() || !self.addresses.is_empty()))
        .then_some(self)
    }
}

fn is_hex_colour(c: &str) -> bool {
    c.len() == 7 && c.starts_with('#') && c[1..].chars().all(|x| x.is_ascii_hexdigit())
}

/// Keep in touch with one person: Today says so after `days` without mail.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct KeepInTouch {
    /// Lower case.
    pub email: String,
    pub name: Option<String>,
    pub days: u32,
}

/// Valid entries (an address, 1–365 days), one per address, at most 100.
pub fn normalize_keep_in_touch(list: Vec<KeepInTouch>) -> Vec<KeepInTouch> {
    let mut out: Vec<KeepInTouch> = Vec::new();
    for mut k in list {
        k.email = k.email.trim().to_lowercase();
        k.name = k
            .name
            .map(|n| n.trim().chars().take(80).collect::<String>())
            .filter(|n| !n.is_empty());
        if !k.email.contains('@') || k.email.len() > 254 || k.days == 0 || k.days > 365 {
            continue;
        }
        if !out.iter().any(|x| x.email == k.email) {
            out.push(k);
        }
    }
    out.truncate(100);
    out
}

/// Every space normalized (invalid ones dropped, ids unique), at most 60.
pub fn normalize_spaces(spaces: Vec<Space>) -> Vec<Space> {
    let mut out: Vec<Space> = Vec::new();
    for s in spaces.into_iter().filter_map(Space::normalized) {
        if !out.iter().any(|x| x.id == s.id) {
            out.push(s);
        }
    }
    out.truncate(60);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn domains_are_cleaned() {
        assert_eq!(clean_domain(" @LibreIT.be ").as_deref(), Some("libreit.be"));
        assert_eq!(
            clean_domain("https://www.example.co.uk/contact").as_deref(),
            Some("example.co.uk")
        );
        assert_eq!(clean_domain("info@acme.com").as_deref(), Some("acme.com"));
        assert_eq!(clean_domain("localhost"), None);
        assert_eq!(clean_domain("bad domain.com"), None);
        assert_eq!(clean_domain("a..b"), None);
    }

    #[test]
    fn matching_takes_domains_subdomains_and_addresses() {
        let s = Space {
            id: "x".into(),
            name: "Acme".into(),
            domains: vec!["acme.com".into()],
            addresses: vec!["jan.peeters@gmail.com".into()],
            ..Default::default()
        };
        assert!(s.matches("Bob@ACME.com"));
        assert!(s.matches("ops@mail.acme.com"));
        assert!(s.matches("jan.peeters@gmail.com"));
        assert!(!s.matches("someone@gmail.com"));
        assert!(!s.matches("x@notacme.com"));
        assert!(!s.matches("x@acme.com.evil.org"));
    }

    #[test]
    fn normalizing_drops_what_identifies_nothing() {
        let s = Space {
            id: "1".into(),
            name: "  Acme  ".into(),
            color: "red".into(),
            domains: vec!["@Acme.com".into(), "acme.com".into(), "nope".into()],
            addresses: vec!["X@Y.be".into(), "@bad".into()],
            folder: Some(SpaceFolder::default()),
            ..Default::default()
        }
        .normalized()
        .unwrap();
        assert_eq!((s.name.as_str(), s.color.as_str()), ("Acme", ""));
        assert_eq!(s.domains, ["acme.com"]);
        assert_eq!(s.addresses, ["x@y.be"]);
        assert_eq!(s.folder, None);
        let empty = Space {
            id: "2".into(),
            name: "Nothing".into(),
            ..Default::default()
        };
        assert_eq!(empty.normalized(), None);
        let twice = normalize_spaces(vec![
            Space {
                id: "a".into(),
                name: "A".into(),
                domains: vec!["a.be".into()],
                ..Default::default()
            },
            Space {
                id: "a".into(),
                name: "B".into(),
                domains: vec!["b.be".into()],
                ..Default::default()
            },
        ]);
        assert_eq!(twice.len(), 1);
    }
}
