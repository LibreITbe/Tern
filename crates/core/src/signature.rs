//! Contact details from a mail's signature: phone numbers, job title and
//! company, read from the lines after the sender's name or a sign-off near
//! the end of their own text (quotes and forwarded parts left out). Offered
//! to add to the sender's contact; nothing is ever saved on its own.

use serde::{Deserialize, Serialize};

use crate::Label;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SignatureDetails {
    /// Numbers as written, with work / mobile labels.
    pub phones: Vec<(String, Label)>,
    pub title: Option<String>,
    pub organization: Option<String>,
}

impl SignatureDetails {
    pub fn is_empty(&self) -> bool {
        self.phones.is_empty() && self.title.is_none() && self.organization.is_none()
    }
}

/// The start of an older message (a reply's attribution, a forwarded header).
fn older_starts(line: &str) -> bool {
    let lower = line.trim().to_lowercase();
    lower.ends_with("wrote:")
        || lower.ends_with("schreef:")
        || lower.contains("original message")
        || lower.contains("oorspronkelijk bericht")
        || lower.contains("forwarded message")
        || lower.contains("doorgestuurd bericht")
        || ["from:", "van:", "sent:", "verzonden:"]
            .iter()
            .any(|p| lower.starts_with(p))
}

const SIGN_OFFS: &[&str] = &[
    "kind regards",
    "best regards",
    "regards",
    "best",
    "cheers",
    "thanks",
    "thank you",
    "sincerely",
    "met vriendelijke groet",
    "met vriendelijke groeten",
    "vriendelijke groet",
    "vriendelijke groeten",
    "groeten",
    "groet",
    "mvg",
    "met hartelijke groet",
    "hartelijke groet",
    "bedankt",
    "alvast bedankt",
];

fn sign_off(line: &str) -> bool {
    let l = line.trim().trim_end_matches([',', '.', '!']).to_lowercase();
    SIGN_OFFS.contains(&l.as_str())
}

/// A phone number in `line`, as written: + or 0 first, 8–15 digits, only
/// digits, spaces, dots, dashes, slashes and brackets (and "(0)").
fn phone_in(line: &str) -> Option<String> {
    let chars: Vec<char> = line.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        let starts = c == '+' || (c == '0' && (i == 0 || !chars[i - 1].is_ascii_digit()));
        if starts {
            let mut j = i + 1;
            while j < chars.len()
                && (chars[j].is_ascii_digit()
                    || matches!(chars[j], ' ' | '.' | '-' | '/' | '(' | ')'))
            {
                j += 1;
            }
            let text: String = chars[i..j].iter().collect();
            let text = text.trim_end_matches([' ', '.', '-', '/', '(']).to_owned();
            let digits = text.chars().filter(char::is_ascii_digit).count();
            if (8..=15).contains(&digits) && !text.contains("  ") {
                return Some(text);
            }
            i = j.max(i + 1);
        } else {
            i += 1;
        }
    }
    None
}

fn phone_label(line: &str) -> Label {
    let l = line.to_lowercase();
    let mobile = ["mobile", "mobiel", "gsm", "mob", "cell", "m:", "m.", "m "]
        .iter()
        .any(|k| l.trim_start().starts_with(k) || l.contains(&format!(" {k}")))
        || l.contains("mobile")
        || l.contains("gsm");
    if mobile { Label::Mobile } else { Label::Work }
}

/// A short line of words: a job title or a company name, not an address,
/// link, number or sentence.
fn wordy(line: &str) -> bool {
    let l = line.trim();
    let lower = l.to_lowercase();
    !l.is_empty()
        && l.chars().count() <= 60
        && l.split_whitespace().count() <= 7
        && !l.contains('@')
        && !lower.contains("http")
        && !lower.contains("www.")
        && !l.ends_with(['.', '?', '!', ':'])
        && l.chars().filter(char::is_ascii_digit).count() <= 2
        && l.chars().next().is_some_and(|c| c.is_alphabetic())
        && !sign_off(l)
}

/// "Title | Company", "Title - Company", "Title at Company", "Title bij Company".
fn split_pair(line: &str) -> Option<(String, String)> {
    for sep in [" | ", " - ", " – ", " · ", ", ", " at ", " bij ", " @ "] {
        if let Some((a, b)) = line.split_once(sep) {
            let (a, b) = (a.trim(), b.trim());
            if wordy(a) && wordy(b) {
                return Some((a.to_owned(), b.to_owned()));
            }
        }
    }
    None
}

/// The details in a mail's text from `sender_name` / `sender_email`.
pub fn signature_details(
    text: &str,
    sender_name: Option<&str>,
    sender_email: &str,
) -> SignatureDetails {
    let lines: Vec<&str> = text
        .lines()
        .take_while(|l| !older_starts(l))
        .filter(|l| !l.trim_start().starts_with('>'))
        .collect();
    let mut out = SignatureDetails::default();
    if lines.is_empty() {
        return out;
    }
    let name = sender_name.unwrap_or("").trim().to_lowercase();
    let first = name.split_whitespace().next().unwrap_or("").to_owned();
    let is_name = |l: &str| {
        let l = l.trim().trim_end_matches(',').to_lowercase();
        !l.is_empty() && (l == name || (first.len() >= 2 && l == first))
    };
    // Where the signature starts: "-- ", the sender's name on its own line,
    // or a sign-off, in the last 25 lines; the last such line wins.
    let from = lines.len().saturating_sub(25);
    let mut start = None;
    let mut name_line = None;
    for (i, l) in lines.iter().enumerate().skip(from) {
        if l.trim_end() == "--" || l.starts_with("-- ") {
            start = Some(i + 1);
            name_line = None;
        } else if is_name(l) {
            start = Some(i + 1);
            name_line = Some(i);
        } else if sign_off(l) {
            start = Some(i + 1);
            name_line = None;
        }
    }
    let Some(start) = start else {
        return out;
    };
    let block: Vec<&str> = lines[start..]
        .iter()
        .map(|l| l.trim())
        .filter(|l| !l.is_empty())
        .take(12)
        .collect();
    // After a sign-off or "--", the name comes first: skip it.
    let mut rest: &[&str] = &block;
    if name_line.is_none() && rest.first().is_some_and(|l| is_name(l)) {
        rest = &rest[1..];
    }
    for l in rest {
        if out.phones.len() < 3
            && !l.to_lowercase().contains("fax")
            && let Some(p) = phone_in(l)
        {
            let digits: String = p.chars().filter(char::is_ascii_digit).collect();
            let dup = out
                .phones
                .iter()
                .any(|(q, _)| q.chars().filter(char::is_ascii_digit).collect::<String>() == digits);
            if !dup {
                out.phones.push((p, phone_label(l)));
            }
        }
    }
    // Title and company: the first wordy lines right after the name.
    let mut words = rest
        .iter()
        .take(3)
        .take_while(|l| wordy(l) || split_pair(l).is_some());
    if let Some(l) = words.next() {
        if let Some((t, o)) = split_pair(l) {
            out.title = Some(t);
            out.organization = Some(o);
        } else {
            out.title = Some(l.to_string());
            if let Some(o) = words.next() {
                out.organization = Some(o.to_string());
            }
        }
    }
    // A line that is the sender's domain name ("LibreIT" for libreit.be) is the company.
    let domain = sender_email
        .rsplit_once('@')
        .map(|(_, d)| d.split('.').next().unwrap_or("").to_lowercase())
        .unwrap_or_default();
    let squash = |s: &str| {
        s.chars()
            .filter(|c| c.is_alphanumeric())
            .collect::<String>()
            .to_lowercase()
    };
    if domain.len() >= 3
        && let Some(org) = rest.iter().find(|l| wordy(l) && squash(l) == domain)
    {
        if out.title.as_deref().is_some_and(|t| squash(t) == domain) {
            out.title = None;
        }
        out.organization = Some(org.to_string());
    }
    if out.title == out.organization {
        out.title = None;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_common_signatures() {
        let text = "Hi Alice,\n\nSee you Thursday.\n\nKind regards,\nMatija Terzic\nZaakvoerder | LibreIT\nT +32 3 369 61 69\nM +32 470 12 34 56\nwww.libreit.be\n";
        let d = signature_details(text, Some("Matija Terzic"), "matija@libreit.be");
        assert_eq!(d.title.as_deref(), Some("Zaakvoerder"));
        assert_eq!(d.organization.as_deref(), Some("LibreIT"));
        assert_eq!(
            d.phones,
            vec![
                ("+32 3 369 61 69".to_owned(), Label::Work),
                ("+32 470 12 34 56".to_owned(), Label::Mobile)
            ]
        );

        let nl = "Hoi,\n\nPrima!\n\nMet vriendelijke groet,\n\nEva Smit\nProjectleider\nNorthwind BV\nGSM: 0470/12.34.56\nFax: 03 123 45 67";
        let d = signature_details(nl, Some("Eva Smit"), "eva@northwind.example");
        assert_eq!(d.title.as_deref(), Some("Projectleider"));
        assert_eq!(d.organization.as_deref(), Some("Northwind BV"));
        assert_eq!(d.phones, vec![("0470/12.34.56".to_owned(), Label::Mobile)]);

        let dashes = "Thanks\n-- \nBob\nSales at Acme\n+1 (555) 010-2030";
        let d = signature_details(dashes, Some("Bob Jones"), "bob@acme.example");
        assert_eq!(d.title.as_deref(), Some("Sales"));
        assert_eq!(d.organization.as_deref(), Some("Acme"));
        assert_eq!(d.phones[0].0, "+1 (555) 010-2030");
    }

    #[test]
    fn ignores_quotes_and_plain_text() {
        let text = "Sure, call me.\n\nOn Thu, Bob wrote:\n> Bob\n> CEO\n> +32 470 12 34 56";
        assert!(signature_details(text, Some("Bob"), "bob@x.example").is_empty());
        let none = "Order 12345678 shipped on 2026-11-20.\nTracking 0012345678901.";
        assert!(signature_details(none, Some("Shop"), "shop@x.example").is_empty());
        // Numbers in running text before the signature don't count.
        let text = "My old number 0470 11 22 33 is gone.\n\nGroeten,\nAnn";
        assert!(signature_details(text, Some("Ann"), "ann@x.example").is_empty());
    }
}
