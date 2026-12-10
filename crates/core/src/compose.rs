//! Writing mail: identities, drafts and address parsing.

use serde::{Deserialize, Serialize};

use crate::Address;

/// A sending identity (JMAP `Identity`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Identity {
    pub id: String,
    pub name: String,
    pub email: String,
    pub text_signature: String,
    pub html_signature: String,
    /// Replies go here instead of `email` (the `Reply-To` header).
    #[serde(default)]
    pub reply_to: Vec<Address>,
    /// Always sent a blind copy of mail from this identity.
    #[serde(default)]
    pub bcc: Vec<Address>,
    /// The server lets the user delete it (Stalwart: identities the user made).
    #[serde(default = "yes")]
    pub may_delete: bool,
}

fn yes() -> bool {
    true
}

/// A file attached to a draft. Its bytes live in the local store until they
/// are uploaded; attachments forwarded from an existing email only have a `blob_id`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DraftAttachment {
    pub id: String,
    pub name: String,
    pub mime_type: String,
    pub size: u64,
    pub blob_id: Option<String>,
}

/// A message being written. Saved locally on every change; synced to the
/// server's Drafts mailbox when online.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Draft {
    pub id: String,
    pub identity_id: Option<String>,
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub bcc: Vec<Address>,
    pub subject: String,
    /// Sanitized HTML; inline images as `data:` URLs.
    pub html: String,
    /// Message-IDs (without `<>`) for replies.
    pub in_reply_to: Vec<String>,
    pub references: Vec<String>,
    pub attachments: Vec<DraftAttachment>,
    /// The draft's copy on the server, replaced on every sync.
    pub server_email_id: Option<String>,
    pub updated_at: i64,
    /// Ask the recipients for a read receipt (Disposition-Notification-To).
    #[serde(default)]
    pub request_receipt: bool,
    /// Remind me if nobody replies by then (unix seconds): the sent message
    /// gets `$followup-<time>` and comes back to the Inbox if still unanswered.
    #[serde(default)]
    pub follow_up_at: Option<i64>,
    /// Sign with the sender's OpenPGP key (PGP/MIME).
    #[serde(default)]
    pub pgp_sign: bool,
    /// Encrypt to every recipient and the sender (PGP/MIME). Such a draft
    /// stays on this device: it is never stored on the server in plain text.
    #[serde(default)]
    pub pgp_encrypt: bool,
    /// Sign / encrypt with S/MIME (the sender's certificate) instead of OpenPGP.
    #[serde(default)]
    pub smime: bool,
    /// Mail merge: every To recipient gets their own copy, with `{first
    /// name}` etc. filled in (Cc/Bcc aren't used then).
    #[serde(default)]
    pub merge: bool,
    /// A scheduling poll (`tern_calendar::encode_poll`): sent as the
    /// `X-Tern-Poll` header so Tern can count the replies.
    #[serde(default)]
    pub poll: Option<String>,
}

/// A reusable message body ("quick reply"), stored on the server as an email
/// in the "Templates" folder: subject = name, HTML body.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Template {
    /// The template's email id on the server.
    pub id: String,
    pub name: String,
    /// The body as stored (sanitized again before it reaches the composer).
    pub html: String,
}

/// What a reply or forward starts from.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ComposeKind {
    Reply,
    ReplyAll,
    Forward,
}

/// Prefilled fields for a reply/forward; the UI adds the attribution line.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ComposeContext {
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub subject: String,
    /// Sanitized HTML of the original message, ready to put in a blockquote.
    pub quoted_html: String,
    pub original_from: Vec<Address>,
    pub original_to: Vec<Address>,
    pub original_date: i64,
    pub original_subject: String,
    pub in_reply_to: Vec<String>,
    pub references: Vec<String>,
    /// Forward: the original's attachments, by blob id.
    pub attachments: Vec<DraftAttachment>,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[error("not a valid email address: {0}")]
pub struct AddressError(pub String);

/// Parse a recipient field like `Alice <a@x.org>, "Doe, John" <j@d.org>, b@y.org`.
pub fn parse_addresses(input: &str) -> Result<Vec<Address>, AddressError> {
    let mut out = Vec::new();
    for item in split_outside_quotes(input) {
        let item = item.trim();
        if item.is_empty() {
            continue;
        }
        let (name, email) = match (item.rfind('<'), item.ends_with('>')) {
            (Some(lt), true) => {
                let name = item[..lt].trim().trim_matches('"').trim();
                (
                    (!name.is_empty()).then(|| name.to_owned()),
                    item[lt + 1..item.len() - 1].trim(),
                )
            }
            _ => (None, item),
        };
        if !is_valid_email(email) {
            return Err(AddressError(item.to_owned()));
        }
        out.push(Address {
            name,
            email: email.to_owned(),
        });
    }
    Ok(out)
}

pub(crate) fn split_outside_quotes(input: &str) -> Vec<&str> {
    let mut parts = Vec::new();
    let (mut start, mut quoted, mut angle) = (0, false, false);
    for (i, c) in input.char_indices() {
        match c {
            '"' => quoted = !quoted,
            '<' if !quoted => angle = true,
            '>' if !quoted => angle = false,
            ',' | ';' if !quoted && !angle => {
                parts.push(&input[start..i]);
                start = i + 1;
            }
            _ => {}
        }
    }
    parts.push(&input[start..]);
    parts
}

/// Pragmatic check: one `@`, non-empty local part, a dotted domain, no spaces or brackets.
pub fn is_valid_email(email: &str) -> bool {
    let Some((local, domain)) = email.split_once('@') else {
        return false;
    };
    !local.is_empty()
        && !domain.is_empty()
        && !domain.contains('@')
        && domain.contains('.')
        && !domain.starts_with('.')
        && !domain.ends_with('.')
        && !email
            .chars()
            .any(|c| c.is_whitespace() || matches!(c, '<' | '>' | ',' | ';' | '"' | '(' | ')'))
}

/// `Re: ` / `Fwd: ` prefix unless already present (case-insensitive).
pub fn prefixed_subject(prefix: &str, subject: &str) -> String {
    let trimmed = subject.trim();
    let lower = trimmed.to_lowercase();
    let p = prefix.to_lowercase();
    if lower.starts_with(&format!("{p}:")) || (p == "fwd" && lower.starts_with("fw:")) {
        trimmed.to_owned()
    } else {
        format!("{prefix}: {trimmed}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn emails(v: &[Address]) -> Vec<(Option<&str>, &str)> {
        v.iter()
            .map(|a| (a.name.as_deref(), a.email.as_str()))
            .collect()
    }

    #[test]
    fn parses_common_forms() {
        let a = parse_addresses(r#"Alice <a@x.org>, "Doe, John" <j@d.org>; b@y.org,  "#).unwrap();
        assert_eq!(
            emails(&a),
            [
                (Some("Alice"), "a@x.org"),
                (Some("Doe, John"), "j@d.org"),
                (None, "b@y.org")
            ]
        );
        assert!(parse_addresses("").unwrap().is_empty());
    }

    #[test]
    fn rejects_invalid_addresses() {
        for bad in [
            "alice",
            "a@b",
            "a@@b.org",
            "a b@c.org",
            "<>",
            "@x.org",
            "a@.org",
            "Al <a@x.org",
        ] {
            assert!(parse_addresses(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn subject_prefixes_are_not_doubled() {
        assert_eq!(prefixed_subject("Re", "Lunch?"), "Re: Lunch?");
        assert_eq!(prefixed_subject("Re", "RE: Lunch?"), "RE: Lunch?");
        assert_eq!(prefixed_subject("Fwd", "Fw: Plan"), "Fw: Plan");
        assert_eq!(prefixed_subject("Fwd", "Plan"), "Fwd: Plan");
    }
}
