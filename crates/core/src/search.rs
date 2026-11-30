//! Search queries: one small syntax, used for both the server's `Email/query`
//! filters and the offline FTS5 index.
//!
//! `free text "exact phrase" from:carol to:bob subject:plan has:attachment
//!  is:unread is:read is:flagged before:2026-01-31 after:2025-12-01`

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchQuery {
    /// Words or quoted phrases that must all match somewhere.
    pub text: Vec<String>,
    pub from: Vec<String>,
    pub to: Vec<String>,
    pub subject: Vec<String>,
    pub has_attachment: bool,
    /// `Some(false)` = unread only, `Some(true)` = read only.
    pub seen: Option<bool>,
    pub flagged: bool,
    /// `label:`/`tag:` names as typed; `resolve_labels` turns them into keywords.
    pub labels: Vec<String>,
    /// `is:vip`: from any of the VIPs (`resolve_vips` fills `any_from`).
    pub vip: bool,
    /// From any of these addresses (one condition, OR).
    pub any_from: Vec<String>,
    /// `space:` names as typed; `resolve_spaces` fills `any_party`.
    pub space: Vec<String>,
    /// From, to or cc any of these addresses or domains (one condition, OR).
    pub any_party: Vec<String>,
    /// Unix seconds (UTC): received before / at-or-after.
    pub before: Option<i64>,
    pub after: Option<i64>,
}

impl SearchQuery {
    pub fn is_empty(&self) -> bool {
        self == &SearchQuery::default()
    }

    /// `is:vip` → the VIP addresses (an `is:vip` without VIPs matches nothing).
    pub fn resolve_vips(mut self, vips: &[String]) -> Self {
        if self.vip {
            self.any_from = if vips.is_empty() {
                vec!["\u{0}nobody".into()]
            } else {
                vips.to_vec()
            };
        }
        self
    }

    /// `space:` names (or ids) → the spaces' domains and addresses. An unknown
    /// space matches nothing.
    pub fn resolve_spaces(mut self, spaces: &[crate::Space]) -> Self {
        if !self.space.is_empty() {
            let mut terms: Vec<String> = Vec::new();
            for name in &self.space {
                if let Some(s) = spaces
                    .iter()
                    .find(|s| s.name.eq_ignore_ascii_case(name.trim()) || s.id == *name)
                {
                    terms.extend(s.domains.iter().chain(&s.addresses).cloned());
                }
            }
            if terms.is_empty() {
                terms.push("\u{0}nobody".into());
            }
            self.any_party = terms;
        }
        self
    }

    /// Label names → keywords (by the user's label definitions).
    pub fn resolve_labels(mut self, defs: &[crate::LabelDef]) -> Self {
        self.labels = self
            .labels
            .iter()
            .map(|n| crate::resolve_label(defs, n))
            .collect();
        self
    }
}

/// Split on whitespace, keeping `"quoted phrases"` (also after `key:`) together.
fn tokens(input: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut quoted = false;
    for c in input.chars() {
        match c {
            '"' => quoted = !quoted,
            c if c.is_whitespace() && !quoted => {
                if !cur.is_empty() {
                    out.push(std::mem::take(&mut cur));
                }
            }
            c => cur.push(c),
        }
    }
    if !cur.is_empty() {
        out.push(cur);
    }
    out
}

/// Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's algorithm).
pub(crate) fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// `YYYY-MM-DD` → Unix seconds at 00:00 UTC.
pub fn parse_date(s: &str) -> Option<i64> {
    let mut parts = s.splitn(3, '-');
    let y: i64 = parts.next()?.parse().ok()?;
    let m: i64 = parts.next()?.parse().ok()?;
    let d: i64 = parts.next()?.parse().ok()?;
    if !(1..=12).contains(&m) || !(1..=31).contains(&d) || !(1970..=9999).contains(&y) {
        return None;
    }
    Some(days_from_civil(y, m, d) * 86_400)
}

/// Parse the search box. Unknown `key:value` pairs and malformed values are
/// kept as plain text, so nothing the user typed is silently dropped.
pub fn parse_search(input: &str) -> SearchQuery {
    let mut q = SearchQuery::default();
    for token in tokens(input) {
        let (key, value) = match token.split_once(':') {
            Some((k, v)) if !v.is_empty() => (k.to_ascii_lowercase(), v.to_owned()),
            _ => {
                q.text.push(token);
                continue;
            }
        };
        let lower = value.to_ascii_lowercase();
        match (key.as_str(), lower.as_str()) {
            ("from", _) => q.from.push(value),
            ("to", _) => q.to.push(value),
            ("subject", _) => q.subject.push(value),
            ("has", "attachment" | "attachments") => q.has_attachment = true,
            ("is", "unread") => q.seen = Some(false),
            ("is", "read") => q.seen = Some(true),
            ("is", "flagged" | "starred") => q.flagged = true,
            ("is", "vip") => q.vip = true,
            ("label" | "tag", _) => q.labels.push(value),
            ("space", _) => q.space.push(value),
            ("before", _) if parse_date(&value).is_some() => q.before = parse_date(&value),
            ("after", _) if parse_date(&value).is_some() => q.after = parse_date(&value),
            _ => q.text.push(token),
        }
    }
    q
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spaces_resolve_to_their_people() {
        let acme = crate::Space {
            id: "1".into(),
            name: "Acme Corp".into(),
            domains: vec!["acme.com".into()],
            addresses: vec!["jan@gmail.com".into()],
            ..Default::default()
        };
        let q =
            parse_search(r#"space:"acme corp" offer"#).resolve_spaces(std::slice::from_ref(&acme));
        assert_eq!(q.any_party, ["acme.com", "jan@gmail.com"]);
        assert_eq!(q.text, ["offer"]);
        let none = parse_search("space:Nope").resolve_spaces(&[acme]);
        assert_eq!(none.any_party.len(), 1);
        assert!(none.any_party[0].starts_with('\u{0}'));
    }

    #[test]
    fn parses_terms_phrases_and_operators() {
        let q = parse_search(
            r#"lunch "at noon" from:carol TO:bob@x.org subject:"weekly plan" has:attachment is:unread is:flagged"#,
        );
        assert_eq!(q.text, ["lunch", "at noon"]);
        assert_eq!(q.from, ["carol"]);
        assert_eq!(q.to, ["bob@x.org"]);
        assert_eq!(q.subject, ["weekly plan"]);
        assert!(q.has_attachment && q.flagged);
        assert_eq!(q.seen, Some(false));
    }

    #[test]
    fn labels_in_the_search_box() {
        let q = parse_search(r#"label:Work tag:"Project X" invoice"#)
            .resolve_labels(&crate::default_labels());
        assert_eq!(q.labels, ["$label2", "project_x"]);
        assert_eq!(q.text, ["invoice"]);
    }

    #[test]
    fn dates_are_utc_midnight() {
        assert_eq!(parse_date("1970-01-01"), Some(0));
        assert_eq!(parse_date("2026-11-20"), Some(1_795_132_800));
        assert_eq!(parse_date("2024-02-29"), Some(1_709_164_800));
        let q = parse_search("before:2026-11-21 after:2026-11-20");
        assert_eq!(
            (q.after, q.before),
            (Some(1_795_132_800), Some(1_795_219_200))
        );
    }

    #[test]
    fn unknown_or_malformed_operators_stay_text() {
        let q = parse_search("before:soon in:inbox is:weird foo: https://x.org");
        assert_eq!(
            q.text,
            [
                "before:soon",
                "in:inbox",
                "is:weird",
                "foo:",
                "https://x.org"
            ]
        );
        assert_eq!(q.before, None);
    }

    #[test]
    fn empty_input_is_empty() {
        assert!(parse_search("   ").is_empty());
        assert!(!parse_search("is:read").is_empty());
    }
}
