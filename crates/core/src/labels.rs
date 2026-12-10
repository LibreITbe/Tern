//! Labels (tags): JMAP keywords shown as coloured labels.
//!
//! Stored on the server as keywords on the email, so every device and other
//! clients see them. Compatible with Thunderbird: its five default tags are
//! `$label1`…`$label5`, and its own tags are keywords without a `$` (the tag
//! name, lower-cased). Keywords starting with `$` are system or client
//! keywords (`$seen`, `$followup-…`, Stalwart's `$hasnoattachment`, Apple's
//! `$MailFlagBit0`) and never labels, except `$label1`…`$label5`.

use serde::{Deserialize, Serialize};

/// A label's name and colour (synced preferences); the keyword is what the server stores.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LabelDef {
    pub keyword: String,
    pub name: String,
    /// `#rrggbb`.
    pub color: String,
}

/// Thunderbird's default tags.
pub fn default_labels() -> Vec<LabelDef> {
    [
        ("$label1", "Important", "#e5484d"),
        ("$label2", "Work", "#f59e0b"),
        ("$label3", "Personal", "#16a34a"),
        ("$label4", "To Do", "#2563eb"),
        ("$label5", "Later", "#9333ea"),
    ]
    .into_iter()
    .map(|(keyword, name, color)| LabelDef {
        keyword: keyword.into(),
        name: name.into(),
        color: color.into(),
    })
    .collect()
}

/// Whether a keyword on an email is a label.
pub fn is_label_keyword(keyword: &str) -> bool {
    let k = keyword.to_ascii_lowercase();
    match k.strip_prefix('$') {
        Some(rest) => matches!(rest, "label1" | "label2" | "label3" | "label4" | "label5"),
        None => !k.is_empty() && valid_keyword(&k),
    }
}

/// "Reply later": a conversation waiting for an answer (Tern's own keyword; cached
/// and filtered like labels, but not shown as one).
pub const REPLY_LATER: &str = "$replylater";
/// A muted conversation (RFC 8621 registered keyword): new mail in it is archived.
pub const MUTED: &str = "$muted";
/// A conversation pinned to the top of its folder's list (Tern's own keyword, on
/// every email of the conversation; cached like labels, never shown as one).
pub const PINNED: &str = "$tern-pinned";

/// Keywords the cache keeps in `email.labels`: labels plus [`REPLY_LATER`] and
/// [`MUTED`].
pub fn is_cached_keyword(keyword: &str) -> bool {
    is_label_keyword(keyword)
        || keyword.eq_ignore_ascii_case(REPLY_LATER)
        || keyword.eq_ignore_ascii_case(MUTED)
        || keyword.eq_ignore_ascii_case(PINNED)
        || keyword.eq_ignore_ascii_case(TEAM_NOTE)
        || keyword.to_ascii_lowercase().starts_with(ASSIGNED_PREFIX)
        || keyword.eq_ignore_ascii_case(PAID)
        || keyword.to_ascii_lowercase().starts_with(REPLYING_PREFIX)
}

/// Bills to pay: a bill (its conversation) marked as paid; any device sees it.
pub const PAID: &str = "$tern-paid";
/// Team inbox: someone is writing a reply, `$tern-replying:<unix>:<address>`
/// (set when they start, removed when they send or stop; stale after 30 min).
pub const REPLYING_PREFIX: &str = "$tern-replying:";

/// Team inbox: a conversation assigned to someone carries
/// `$assigned:<address>` (Stalwart v1.2 verified: accepted on shared folders,
/// seen by everyone with access). One assignee at a time.
pub const ASSIGNED_PREFIX: &str = "$assigned:";
/// An internal team note: a message Tern imported into the conversation.
pub const TEAM_NOTE: &str = "$tern-note";

/// The keyword assigning to `address`, if it can be one.
pub fn assigned_keyword(address: &str) -> Option<String> {
    let a = address.trim().to_lowercase();
    let k = format!("{ASSIGNED_PREFIX}{a}");
    (a.contains('@') && valid_keyword(&k)).then_some(k)
}

/// Who a conversation is assigned to (from its cached keywords).
pub fn assignee(keywords: &[String]) -> Option<String> {
    keywords.iter().find_map(|k| {
        k.to_ascii_lowercase()
            .strip_prefix(ASSIGNED_PREFIX)
            .map(str::to_owned)
    })
}

/// JMAP keywords: 1–255 ASCII characters %x21–%x7E without `( ) { ] % * " \`.
fn valid_keyword(k: &str) -> bool {
    k.len() <= 255
        && k.bytes()
            .all(|b| (0x21..=0x7e).contains(&b) && !b"(){]%*\"\\".contains(&b))
}

/// The keyword for a new label named `name` (like Thunderbird: lower-cased;
/// characters a keyword can't hold become `_`).
pub fn keyword_for(name: &str) -> String {
    let k: String = name
        .trim()
        .to_lowercase()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '_'
            }
        })
        .collect();
    let k = k.trim_matches('_').to_owned();
    if k.is_empty() {
        "label".into()
    } else {
        k.chars().take(64).collect()
    }
}

/// `label:Work` → the keyword: a known label by name or keyword, else the name
/// as a keyword.
pub fn resolve_label(defs: &[LabelDef], name: &str) -> String {
    if name.eq_ignore_ascii_case(REPLY_LATER) {
        return REPLY_LATER.to_owned();
    }
    // Tern's own keywords as typed (`label:$assigned:me@example.com`).
    if name.to_ascii_lowercase().starts_with(ASSIGNED_PREFIX) && valid_keyword(name) {
        return name.to_ascii_lowercase();
    }
    defs.iter()
        .find(|d| d.name.eq_ignore_ascii_case(name) || d.keyword.eq_ignore_ascii_case(name))
        .map(|d| d.keyword.clone())
        .unwrap_or_else(|| keyword_for(name))
}

/// Valid definitions only (colour `#rrggbb`, a label keyword, a name; no duplicates).
pub fn normalize_labels(defs: Vec<LabelDef>) -> Vec<LabelDef> {
    let mut out: Vec<LabelDef> = Vec::new();
    for mut d in defs {
        d.name = d.name.trim().chars().take(40).collect();
        d.keyword = d.keyword.to_ascii_lowercase();
        let colour_ok = d.color.len() == 7
            && d.color.starts_with('#')
            && d.color[1..].chars().all(|c| c.is_ascii_hexdigit());
        if !d.name.is_empty()
            && colour_ok
            && is_label_keyword(&d.keyword)
            && !out.iter().any(|o| o.keyword == d.keyword)
        {
            out.push(d);
        }
    }
    out.truncate(50);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn which_keywords_are_labels() {
        for k in ["$label1", "$Label5", "work", "to_do", "project-x"] {
            assert!(is_label_keyword(k), "{k}");
        }
        for k in [
            "$seen",
            "$flagged",
            "$followup-123",
            "$hasnoattachment",
            "$MailFlagBit0",
            "$label6",
            "",
            "a(b",
        ] {
            assert!(!is_label_keyword(k), "{k}");
        }
    }

    #[test]
    fn keywords_for_new_labels() {
        assert_eq!(keyword_for("Project X"), "project_x");
        assert_eq!(keyword_for("Facturen 2026!"), "facturen_2026");
        assert_eq!(keyword_for("  "), "label");
        assert_eq!(keyword_for("Café"), "caf");
        assert!(is_label_keyword(&keyword_for("Ünïcode *stuff*")));
    }

    #[test]
    fn reply_later_is_cached_but_no_label() {
        assert!(
            is_cached_keyword("$replylater")
                && is_cached_keyword("$label1")
                && is_cached_keyword("work")
        );
        assert!(!is_label_keyword("$replylater") && !is_cached_keyword("$seen"));
        assert_eq!(resolve_label(&default_labels(), "$ReplyLater"), REPLY_LATER);
    }

    #[test]
    fn label_names_resolve_to_keywords() {
        let defs = default_labels();
        assert_eq!(resolve_label(&defs, "work"), "$label2");
        assert_eq!(resolve_label(&defs, "$label4"), "$label4");
        assert_eq!(resolve_label(&defs, "Project X"), "project_x");
    }

    #[test]
    fn normalizing_drops_bad_definitions() {
        let mut defs = default_labels();
        defs.push(LabelDef {
            keyword: "$seen".into(),
            name: "Seen".into(),
            color: "#000000".into(),
        });
        defs.push(LabelDef {
            keyword: "x".into(),
            name: "X".into(),
            color: "red".into(),
        });
        defs.push(LabelDef {
            keyword: "$label1".into(),
            name: "Dup".into(),
            color: "#000000".into(),
        });
        assert_eq!(normalize_labels(defs), default_labels());
    }
}

#[cfg(test)]
mod assigned_tests {
    use super::*;

    #[test]
    fn assignment_keywords() {
        assert_eq!(
            assigned_keyword(" Bob@Tern.Test ").as_deref(),
            Some("$assigned:bob@tern.test")
        );
        assert_eq!(assigned_keyword("not an address"), None);
        assert!(is_cached_keyword("$assigned:bob@tern.test"));
        assert!(is_cached_keyword(TEAM_NOTE));
        assert_eq!(
            assignee(&["$seen".into(), "$assigned:bob@tern.test".into()]).as_deref(),
            Some("bob@tern.test")
        );
        assert_eq!(
            resolve_label(&[], "$assigned:Bob@Tern.test"),
            "$assigned:bob@tern.test"
        );
    }
}
