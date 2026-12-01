//! Bounces (RFC 3464 delivery status notifications): which recipients the
//! server couldn't reach, why, in plain words (a reason code the UI words), and
//! which message it was. Stalwart (verified, v1.2) sends `multipart/report`
//! with a text part ("<addr> (failed to lookup 'x': no MX record found.)"), a
//! `message/delivery-status` part (Final-Recipient, Action, Status; no
//! Diagnostic-Code for DNS failures) and the original as `message/rfc822`.

use serde::{Deserialize, Serialize};

/// Why a recipient wasn't reached.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum BounceReason {
    /// The address doesn't exist there.
    NoSuchUser,
    /// The domain has no mail server (doesn't exist, or a typo).
    NoSuchDomain,
    /// Their mailbox is full.
    MailboxFull,
    /// The message is too big for them.
    TooBig,
    /// Refused: spam filter or policy.
    Refused,
    /// Not delivered yet; the server keeps trying.
    Delayed,
    Other,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BouncedRecipient {
    pub address: String,
    pub reason: BounceReason,
    /// The server's own words (diagnostic or the report's line), ≤ 300 chars.
    pub detail: String,
    /// The address with a likely typo fixed (`fix_address`).
    pub suggestion: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct Bounce {
    pub recipients: Vec<BouncedRecipient>,
    /// The returned message's Message-ID (without <>), subject and date.
    pub original_message_id: Option<String>,
    pub original_subject: Option<String>,
    /// The original in this account, when the server found it.
    pub original_email_id: Option<String>,
    pub original_thread_id: Option<String>,
}

fn field<'a>(block: &'a str, name: &str) -> Option<&'a str> {
    block.lines().find_map(|l| {
        let (k, v) = l.split_once(':')?;
        k.trim().eq_ignore_ascii_case(name).then(|| v.trim())
    })
}

/// "rfc822;bob@x" → "bob@x".
fn address_of(v: &str) -> String {
    let v = v.split_once(';').map_or(v, |(_, a)| a);
    v.trim().trim_matches(['<', '>']).to_lowercase()
}

/// The reason from the status code first, then the words.
pub fn bounce_reason(action: &str, status: &str, words: &str) -> BounceReason {
    let w = words.to_lowercase();
    let has = |xs: &[&str]| xs.iter().any(|x| w.contains(x));
    if action.eq_ignore_ascii_case("delayed") {
        return BounceReason::Delayed;
    }
    match status.trim() {
        "5.1.1" | "5.1.0" | "5.1.6" => return BounceReason::NoSuchUser,
        "5.1.2" | "5.4.4" | "5.1.10" => return BounceReason::NoSuchDomain,
        "5.2.2" | "4.2.2" => return BounceReason::MailboxFull,
        "5.3.4" | "5.2.3" => return BounceReason::TooBig,
        _ => {}
    }
    if has(&[
        "no mx",
        "nxdomain",
        "domain not found",
        "host not found",
        "failed to lookup",
        "name or service not known",
        "no such domain",
    ]) {
        BounceReason::NoSuchDomain
    } else if has(&[
        "user unknown",
        "unknown user",
        "no such user",
        "does not exist",
        "doesn't exist",
        "mailbox not found",
        "mailbox unavailable",
        "invalid recipient",
        "recipient address rejected",
        "address rejected",
        "no mailbox",
        "not found",
    ]) {
        BounceReason::NoSuchUser
    } else if has(&[
        "quota",
        "mailbox full",
        "mailbox is full",
        "insufficient storage",
    ]) {
        BounceReason::MailboxFull
    } else if has(&["too large", "too big", "size limit", "exceeds"]) {
        BounceReason::TooBig
    } else if status.starts_with("5.7")
        || has(&[
            "spam",
            "blocked",
            "blacklist",
            "blocklist",
            "policy",
            "denied",
            "rejected",
        ])
    {
        BounceReason::Refused
    } else {
        BounceReason::Other
    }
}

/// The recipients of a `message/delivery-status` part. `text` is the report's
/// human-readable part: its line naming an address explains it when the
/// status part has no Diagnostic-Code.
pub fn parse_bounce(delivery_status: &str, text: &str) -> Vec<BouncedRecipient> {
    let status = delivery_status.replace("\r\n", "\n");
    // Continuation lines belong to the field above.
    let status = status.replace("\n ", " ").replace("\n\t", " ");
    let text = text.replace("=\r\n", "").replace("=\n", "");
    let mut out: Vec<BouncedRecipient> = Vec::new();
    // The first block is about the message; each next one is a recipient.
    for block in status.split("\n\n").skip(1) {
        let Some(rcpt) =
            field(block, "Final-Recipient").or_else(|| field(block, "Original-Recipient"))
        else {
            continue;
        };
        let address = address_of(rcpt);
        let action = field(block, "Action").unwrap_or("failed");
        if action.eq_ignore_ascii_case("delivered")
            || action.eq_ignore_ascii_case("relayed")
            || action.eq_ignore_ascii_case("expanded")
        {
            continue;
        }
        let code = field(block, "Status")
            .unwrap_or("")
            .split_whitespace()
            .next()
            .unwrap_or("");
        let diagnostic = field(block, "Diagnostic-Code")
            .map(|d| d.split_once(';').map_or(d, |(_, x)| x).trim().to_owned());
        // "<bob@x> (failed to lookup 'x': no MX record found.)"
        let line = text
            .split("\n\n")
            .map(|p| p.split_whitespace().collect::<Vec<_>>().join(" "))
            .find(|p| p.to_lowercase().contains(&address));
        let detail = diagnostic
            .clone()
            .or_else(|| line.clone())
            .unwrap_or_default()
            .chars()
            .take(300)
            .collect::<String>();
        let words = format!(
            "{} {}",
            diagnostic.unwrap_or_default(),
            line.unwrap_or_default()
        );
        if out.iter().any(|r| r.address == address) {
            continue;
        }
        out.push(BouncedRecipient {
            reason: bounce_reason(action, code, &words),
            suggestion: crate::fix_address(&address),
            address,
            detail,
        });
    }
    out
}

/// Message-ID (without <>) and Subject of the returned message (its headers,
/// from `message/rfc822` or `text/rfc822-headers`).
pub fn returned_headers(raw: &str) -> (Option<String>, Option<String>) {
    let head = raw.replace("\r\n", "\n");
    let head = head
        .split("\n\n")
        .next()
        .unwrap_or("")
        .replace("\n ", " ")
        .replace("\n\t", " ");
    let id = field(&head, "Message-ID")
        .map(|v| {
            v.split_whitespace()
                .collect::<String>()
                .trim_matches(['<', '>'])
                .to_owned()
        })
        .filter(|v| !v.is_empty());
    let subject = field(&head, "Subject")
        .map(str::to_owned)
        .filter(|v| !v.is_empty());
    (id, subject)
}

#[cfg(test)]
mod tests {
    use super::*;

    // What Stalwart v1.2 sent for an unknown domain.
    const STATUS: &str = "Reporting-MTA: dns;0bc40d7e6b0f\r\nArrival-Date: Tue, 1 Dec 2026 09:01:42 +0000\r\n\r\n\
                          Final-Recipient: rfc822;nobody@nonexistent.invalid\r\nAction: failed\r\nStatus: 5.0.0\r\n\r\n";
    const TEXT: &str = "Your message could not be delivered to the following recipients:\n\n\
                        <nobody@nonexistent.invalid> (failed to lookup 'nonexistent.invalid': no MX=\n record found.)\n";

    #[test]
    fn stalwart_unknown_domain() {
        let r = parse_bounce(STATUS, TEXT);
        assert_eq!(r.len(), 1);
        assert_eq!(r[0].address, "nobody@nonexistent.invalid");
        assert_eq!(r[0].reason, BounceReason::NoSuchDomain);
        assert!(
            r[0].detail.contains("no MX record found"),
            "{}",
            r[0].detail
        );
    }

    #[test]
    fn diagnostic_codes() {
        let status = "Reporting-MTA: dns; mx.example\n\n\
                      Final-Recipient: rfc822; jan@gmial.com\nAction: failed\nStatus: 5.1.1\n\
                      Diagnostic-Code: smtp; 550 5.1.1 The email account that you tried to reach\n does not exist.\n\n\
                      Final-Recipient: rfc822; full@x.example\nAction: failed\nStatus: 5.2.2\n\n\
                      Final-Recipient: rfc822; slow@y.example\nAction: delayed\nStatus: 4.4.1\n\n\
                      Final-Recipient: rfc822; ok@z.example\nAction: delivered\nStatus: 2.0.0\n";
        let r = parse_bounce(status, "");
        assert_eq!(r.len(), 3);
        assert_eq!(r[0].reason, BounceReason::NoSuchUser);
        assert_eq!(r[0].suggestion.as_deref(), Some("jan@gmail.com"));
        assert!(r[0].detail.starts_with("550 5.1.1 The email account"));
        assert_eq!(r[1].reason, BounceReason::MailboxFull);
        assert_eq!(r[2].reason, BounceReason::Delayed);
        assert_eq!(
            bounce_reason("failed", "5.7.1", "Message rejected as spam"),
            BounceReason::Refused
        );
    }

    #[test]
    fn returned_message() {
        let raw = "From: <alice@tern.test>\r\nSubject: Probe\r\nMessage-ID: <18ed.a7@0bc4\r\n f>\r\n\r\nhello";
        let (id, subject) = returned_headers(raw);
        assert_eq!(id.as_deref(), Some("18ed.a7@0bc4f"));
        assert_eq!(subject.as_deref(), Some("Probe"));
    }
}
