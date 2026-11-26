//! The screener (like Hey's): mail from senders who aren't approved waits in
//! a "Screener" folder until the user lets them in or blocks them.
//!
//! Sieve can't look at contacts, so the script carries the approved senders:
//! the user's allow-list (stored in the filters JSON) plus the "known people"
//! Tern adds when saving (contacts, people written to, own addresses; *not*
//! stored in the JSON, recomputed on every save). Blocked senders (also in
//! the JSON) go to Trash, marked read, even with the screener off.

use serde::{Deserialize, Serialize};

use super::{Requires, quote, string_list};

/// Name of the folder screened mail waits in (created on demand).
pub const SCREENER_FOLDER: &str = "Screener";
/// Sieve variable set by rules that already filed (or forwarded away) the mail.
pub(super) const FILED_VAR: &str = "tern_filed";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Screener {
    pub enabled: bool,
    /// Approved senders: addresses (`ann@example.com`) or whole domains (`example.com`).
    pub allowed: Vec<String>,
    /// Blocked senders, same forms: their mail goes to Trash.
    pub blocked: Vec<String>,
    /// The Screener folder (by id; the name is a fallback). Filled in when saving.
    pub mailbox_id: String,
    pub mailbox_name: String,
}

/// An allow/block entry: an address or a domain.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SenderEntry {
    Address(String),
    Domain(String),
}

/// `ann@Example.com` → address, `example.com` / `@example.com` → domain
/// (lower-cased); anything else is not an entry.
pub fn sender_entry(s: &str) -> Option<SenderEntry> {
    let s = s.trim().to_lowercase();
    let ok_domain = |d: &str| {
        d.contains('.')
            && !d.starts_with('.')
            && !d.ends_with('.')
            && d.chars()
                .all(|c| c.is_alphanumeric() || c == '-' || c == '.')
    };
    if let Some(d) = s.strip_prefix('@') {
        return ok_domain(d).then(|| SenderEntry::Domain(d.to_owned()));
    }
    if s.contains('@') {
        return crate::is_valid_email(&s).then_some(SenderEntry::Address(s));
    }
    ok_domain(&s).then_some(SenderEntry::Domain(s))
}

/// Addresses and domains of a list (invalid entries dropped, duplicates removed).
fn split(list: &[String]) -> (Vec<String>, Vec<String>) {
    let (mut addresses, mut domains) = (Vec::new(), Vec::new());
    for e in list.iter().filter_map(|s| sender_entry(s)) {
        match e {
            SenderEntry::Address(a) if !addresses.contains(&a) => addresses.push(a),
            SenderEntry::Domain(d) if !domains.contains(&d) => domains.push(d),
            _ => {}
        }
    }
    (addresses, domains)
}

/// `address :all :is "from" [...]` / `address :domain :is "from" [...]`
/// (case-insensitive: the default comparator is i;ascii-casemap).
fn from_tests(addresses: &[String], domains: &[String]) -> Vec<String> {
    let mut tests = Vec::new();
    if !addresses.is_empty() {
        tests.push(format!(
            "address :all :is \"from\" {}",
            string_list(addresses)
        ));
    }
    if !domains.is_empty() {
        tests.push(format!(
            "address :domain :is \"from\" {}",
            string_list(domains)
        ));
    }
    tests
}

fn any(tests: &[String]) -> String {
    if tests.len() == 1 {
        tests[0].clone()
    } else {
        format!("anyof({})", tests.join(", "))
    }
}

impl Screener {
    /// Is a script needed for the screener (on, or someone blocked)?
    pub fn needs_script(&self) -> bool {
        self.enabled || !split(&self.blocked).0.is_empty() || !split(&self.blocked).1.is_empty()
    }

    /// Add `entry` to the allow-list (or the block-list), taking it off the other.
    pub fn decide(&mut self, entry: &str, allow: bool) {
        let Some(e) = sender_entry(entry) else { return };
        let norm = match e {
            SenderEntry::Address(a) | SenderEntry::Domain(a) => a,
        };
        let same = |s: &String| s.trim().to_lowercase().trim_start_matches('@') == norm;
        self.allowed.retain(|s| !same(s));
        self.blocked.retain(|s| !same(s));
        if allow {
            self.allowed.push(norm);
        } else {
            self.blocked.push(norm);
        }
    }
}

/// Blocked senders: Trash, marked read, nothing else runs.
pub(super) fn block_block(s: &Screener, req: &mut Requires) -> Option<String> {
    let (addresses, domains) = split(&s.blocked);
    let tests = from_tests(&addresses, &domains);
    if tests.is_empty() {
        return None;
    }
    req.fileinto = true;
    req.special_use = true;
    req.flags = true;
    Some(format!(
        "# Blocked senders\nif {} {{\n    addflag \"\\\\Seen\";\n    fileinto :specialuse \"\\\\Trash\" \"Trash\";\n    stop;\n}}",
        any(&tests)
    ))
}

/// Everyone not approved (and not filed by a rule, and not spam) waits in the
/// Screener folder. `known` and `own_addresses` count as approved.
pub(super) fn screen_block(
    s: &Screener,
    known: &[String],
    own_addresses: &[String],
    req: &mut Requires,
) -> Option<String> {
    if !s.enabled || s.mailbox_id.is_empty() {
        return None;
    }
    let mut approved = s.allowed.clone();
    approved.extend(own_addresses.iter().cloned());
    approved.extend(known.iter().cloned());
    let (addresses, domains) = split(&approved);
    let mut tests = vec![
        format!("string :is \"${{{FILED_VAR}}}\" \"\""),
        // Spam keeps going to Junk (Stalwart's verdict headers; verified).
        "not header :is \"x-spam-status\" \"Yes\"".to_owned(),
        "not header :contains \"x-spam-score\" \"spam,\"".to_owned(),
    ];
    let approved_tests = from_tests(&addresses, &domains);
    if !approved_tests.is_empty() {
        tests.push(format!("not {}", any(&approved_tests)));
    }
    req.variables = true;
    req.fileinto = true;
    req.mailboxid = true;
    let name = if s.mailbox_name.is_empty() {
        SCREENER_FOLDER
    } else {
        &s.mailbox_name
    };
    Some(format!(
        "# Screener: first-time senders wait in the Screener folder\nif allof({}) {{\n    fileinto :mailboxid {} {};\n    stop;\n}}",
        tests.join(", "),
        quote(&s.mailbox_id),
        quote(name)
    ))
}
