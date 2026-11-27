//! Masked addresses: `you+tag@domain` per site or purpose (sub-addressing).
//! Mail to them reaches the normal inbox; one that gets spam is switched off
//! by a server-side rule (Sieve `envelope :detail`, Stalwart v1.2 verified:
//! delivery to `+tag`, and the test is case-insensitive). The list lives in
//! the filters JSON on the server, so every device sees it.

use serde::{Deserialize, Serialize};

use super::{Requires, string_list};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct MaskedAddress {
    /// The part after `+` (lower case: a-z, 0-9, `-`, `_`, `.`).
    pub tag: String,
    /// What it's for ("Webshop X"), shown in Tern only.
    pub note: String,
    /// Unix seconds.
    pub created: i64,
    /// Switched off: its mail goes to Trash, marked read.
    pub blocked: bool,
}

pub const MAX_TAG: usize = 40;

/// A tag as Tern stores it, or None when it can't be one.
pub fn masked_tag(tag: &str) -> Option<String> {
    let t = tag.trim().to_lowercase();
    let ok = !t.is_empty()
        && t.len() <= MAX_TAG
        && t.chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || "-_.".contains(c))
        && !t.starts_with('.')
        && !t.ends_with('.')
        && !t.contains("..");
    ok.then_some(t)
}

/// A tag from what the address is for: "Webshop X!" → "webshop-x", plus
/// `suffix` (a few random characters from the caller) so tags stay unique and
/// aren't guessed from the site's name alone.
pub fn tag_for(note: &str, suffix: &str) -> String {
    let mut slug = String::new();
    for c in note.trim().to_lowercase().chars() {
        let c = match c {
            'à' | 'á' | 'â' | 'ä' | 'ã' | 'å' => 'a',
            'è' | 'é' | 'ê' | 'ë' => 'e',
            'ì' | 'í' | 'î' | 'ï' => 'i',
            'ò' | 'ó' | 'ô' | 'ö' | 'õ' => 'o',
            'ù' | 'ú' | 'û' | 'ü' => 'u',
            'ç' => 'c',
            'ñ' => 'n',
            c => c,
        };
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            slug.push(c);
        } else if !slug.is_empty() && !slug.ends_with('-') {
            slug.push('-');
        }
        if slug.len() >= 24 {
            break;
        }
    }
    let slug = slug.trim_end_matches('-');
    let suffix: String = suffix
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| c.to_ascii_lowercase())
        .take(8)
        .collect();
    match (slug.is_empty(), suffix.is_empty()) {
        (true, true) => "tern".into(),
        (true, false) => suffix,
        (false, true) => slug.to_owned(),
        (false, false) => format!("{slug}-{suffix}"),
    }
}

/// `local+tag@domain` for an account address.
pub fn masked_address(base: &str, tag: &str) -> Option<String> {
    let (local, domain) = base.trim().rsplit_once('@')?;
    let local = local.split('+').next().unwrap_or(local);
    (!local.is_empty() && !domain.is_empty()).then(|| format!("{local}+{tag}@{domain}"))
}

/// The tag of `address` if it is one of `base`'s masked addresses.
pub fn tag_of(address: &str, base: &str) -> Option<String> {
    let (local, domain) = address.trim().rsplit_once('@')?;
    let (base_local, base_domain) = base.trim().rsplit_once('@')?;
    let (user, tag) = local.split_once('+')?;
    (user.eq_ignore_ascii_case(base_local) && domain.eq_ignore_ascii_case(base_domain))
        .then(|| tag.to_lowercase())
        .filter(|t| !t.is_empty())
}

/// The Sieve block sending mail for switched-off masked addresses to Trash.
pub(super) fn block(list: &[MaskedAddress], req: &mut Requires) -> Option<String> {
    let tags: Vec<String> = list
        .iter()
        .filter(|m| m.blocked)
        .filter_map(|m| masked_tag(&m.tag))
        .collect();
    if tags.is_empty() {
        return None;
    }
    req.envelope = true;
    req.subaddress = true;
    req.fileinto = true;
    req.special_use = true;
    req.flags = true;
    Some(format!(
        "# Masked addresses switched off\nif envelope :detail :is \"to\" {} {{\n    addflag \"\\\\Seen\";\n    fileinto :specialuse \"\\\\Trash\" \"Trash\";\n    stop;\n}}",
        string_list(&tags)
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::filters::{Filters, sieve_script, validate};

    #[test]
    fn tags_and_addresses() {
        assert_eq!(tag_for("Webshop Ünïcorn!", "K7x"), "webshop-unicorn-k7x");
        assert_eq!(tag_for("  ", "ab"), "ab");
        assert_eq!(tag_for("x".repeat(60).as_str(), "").len(), 24);
        assert_eq!(masked_tag(" Shop.2 "), Some("shop.2".into()));
        for bad in ["", "a b", "a+b", ".a", "a..b", "ä", &"x".repeat(41)] {
            assert_eq!(masked_tag(bad), None, "{bad}");
        }
        assert_eq!(
            masked_address("matija@libreit.be", "shop-k7x").as_deref(),
            Some("matija+shop-k7x@libreit.be")
        );
        assert_eq!(
            masked_address("m+old@x.be", "new").as_deref(),
            Some("m+new@x.be")
        );
        assert_eq!(
            tag_of("Matija+Shop@LibreIT.be", "matija@libreit.be").as_deref(),
            Some("shop")
        );
        assert_eq!(tag_of("matija@libreit.be", "matija@libreit.be"), None);
        assert_eq!(tag_of("other+shop@libreit.be", "matija@libreit.be"), None);
        assert_eq!(tag_of("matija+@libreit.be", "matija@libreit.be"), None);
    }

    #[test]
    fn switched_off_addresses_go_to_trash() {
        let mut f = Filters::default();
        f.masked.push(MaskedAddress {
            tag: "shop".into(),
            note: "Shop".into(),
            created: 1,
            blocked: false,
        });
        assert!(!f.needs_script(), "only switched-off ones need a script");
        assert!(!sieve_script(&f, &[]).contains("envelope"));
        f.masked.push(MaskedAddress {
            tag: "news-ab1".into(),
            blocked: true,
            ..Default::default()
        });
        assert!(f.needs_script());
        let s = sieve_script(&f, &[]);
        assert!(
            s.contains("\"envelope\"") && s.contains("\"subaddress\""),
            "{s}"
        );
        assert!(
            s.contains("if envelope :detail :is \"to\" [\"news-ab1\"] {"),
            "{s}"
        );
        // Back from the stored JSON.
        assert_eq!(crate::filters::filters_from_script(&s), Some(f.clone()));
        assert!(validate(&f).is_ok());
        f.masked.push(MaskedAddress {
            tag: "SHOP".into(),
            ..Default::default()
        });
        assert!(validate(&f).is_err(), "same tag twice");
    }
}
