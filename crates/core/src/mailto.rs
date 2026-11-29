//! `mailto:` links (RFC 6068), e.g. from the browser when Tern is the
//! default mail app: `mailto:a@x.org,b@y.org?cc=c@z.org&subject=Hi&body=…`.
//!
//! Only what fills a new message is read: the addresses (path, `to`, `cc`,
//! `bcc`), `subject` and `body`. Everything else (`attach`, `from`,
//! `in-reply-to`, other headers) is ignored: a link must not attach local
//! files or pose as a reply. The link comes from anywhere (a web page, the
//! command line), so values are percent-decoded, control characters dropped
//! and everything is capped in size.

use serde::Serialize;

use crate::compose::{is_valid_email, parse_addresses, split_outside_quotes};
use crate::mail::Address;

/// Longest link read (bytes); longer ones are refused.
pub const MAX_MAILTO_LEN: usize = 64 * 1024;
/// Recipients kept per field.
const MAX_RECIPIENTS: usize = 100;
/// Characters kept of the subject and the body.
const MAX_SUBJECT: usize = 998;
const MAX_BODY: usize = 32 * 1024;

/// A new message as a `mailto:` link describes it.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Mailto {
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub bcc: Vec<Address>,
    pub subject: String,
    /// Plain text; lines separated by `\n`.
    pub body: String,
}

/// Parse a `mailto:` link (scheme case-insensitive). `None` if it isn't one,
/// or is too long. A link without any usable field still gives an empty
/// message (`mailto:` alone means "write a new message").
pub fn parse_mailto(link: &str) -> Option<Mailto> {
    let link = link.trim();
    if link.len() > MAX_MAILTO_LEN {
        return None;
    }
    let rest = link
        .get(..7)
        .filter(|s| s.eq_ignore_ascii_case("mailto:"))
        .map(|_| &link[7..])?;
    // Fragments aren't part of a mailto link; some pages add one anyway.
    let rest = rest.split('#').next().unwrap_or_default();
    // Not valid, but seen in the wild: `mailto://a@b.c`.
    let rest = rest.strip_prefix("//").unwrap_or(rest);
    let (path, query) = rest.split_once('?').unwrap_or((rest, ""));

    let mut m = Mailto::default();
    add_addresses(&mut m.to, path);
    for pair in query.split('&') {
        let (name, value) = pair.split_once('=').unwrap_or((pair, ""));
        match decode(name).trim().to_ascii_lowercase().as_str() {
            "to" => add_addresses(&mut m.to, value),
            "cc" => add_addresses(&mut m.cc, value),
            "bcc" => add_addresses(&mut m.bcc, value),
            "subject" if m.subject.is_empty() => {
                m.subject = one_line(&decode(value), MAX_SUBJECT);
            }
            "body" if m.body.is_empty() => m.body = text(&decode(value), MAX_BODY),
            // attach / attachment / from / in-reply-to / anything else.
            _ => {}
        }
    }
    Some(m)
}

/// The first `mailto:` link among command-line arguments (`tern mailto:…`,
/// or what the desktop passes for `%u` / `"%1"`).
pub fn mailto_from_args<I, S>(args: I) -> Option<Mailto>
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    args.into_iter().find_map(|a| {
        let a = a.as_ref().trim();
        a.get(..7)
            .is_some_and(|s| s.eq_ignore_ascii_case("mailto:"))
            .then(|| parse_mailto(a))
            .flatten()
    })
}

/// What another app hands Tern on Android: "Share" (text, a subject, sometimes
/// recipients) or a mail link with the same extras (MainActivity.kt). Unlike a
/// link these values aren't percent-encoded.
#[derive(Debug, Clone, Default, PartialEq, Eq, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Shared {
    pub mailto: Option<String>,
    pub to: Vec<String>,
    pub cc: Vec<String>,
    pub bcc: Vec<String>,
    pub subject: Option<String>,
    pub text: Option<String>,
}

/// A new message from what was shared: the link first, then the extras (they
/// add recipients and fill an empty subject or body). Cleaned like a link.
pub fn from_shared(shared: &Shared) -> Mailto {
    let mut m = shared
        .mailto
        .as_deref()
        .and_then(parse_mailto)
        .unwrap_or_default();
    for (list, extra) in [
        (&mut m.to, &shared.to),
        (&mut m.cc, &shared.cc),
        (&mut m.bcc, &shared.bcc),
    ] {
        for raw in extra.iter().take(MAX_RECIPIENTS) {
            add_plain_addresses(list, &one_line(raw, MAX_MAILTO_LEN));
        }
    }
    if m.subject.is_empty()
        && let Some(subject) = &shared.subject
    {
        m.subject = one_line(subject, MAX_SUBJECT);
    }
    if m.body.is_empty()
        && let Some(body) = &shared.text
    {
        m.body = text(body, MAX_BODY);
    }
    m
}

/// Decoded, valid addresses of `raw` (comma-separated, maybe with names),
/// added to `list` without duplicates; invalid ones are skipped.
fn add_addresses(list: &mut Vec<Address>, raw: &str) {
    add_plain_addresses(list, &one_line(&decode(raw), MAX_MAILTO_LEN));
}

fn add_plain_addresses(list: &mut Vec<Address>, decoded: &str) {
    for item in split_outside_quotes(decoded) {
        if list.len() >= MAX_RECIPIENTS {
            return;
        }
        let Ok(found) = parse_addresses(item) else {
            continue;
        };
        for a in found {
            let known = list.iter().any(|b| b.email.eq_ignore_ascii_case(&a.email));
            if is_valid_email(&a.email) && !known && list.len() < MAX_RECIPIENTS {
                list.push(a);
            }
        }
    }
}

/// Percent-decoding (UTF-8; invalid bytes become U+FFFD). Unlike form
/// encoding, `+` stays a plus (`a+tag@x.org`).
fn decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && let Some(hex) = s.get(i + 1..i + 3)
            && let Ok(b) = u8::from_str_radix(hex, 16)
        {
            out.push(b);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// One line: control characters (CR/LF too: no header injection) become
/// spaces, runs of spaces collapse, at most `max` characters.
fn one_line(s: &str, max: usize) -> String {
    let spaced: String = s
        .chars()
        .map(|c| {
            if is_unsafe(c) || c.is_whitespace() {
                ' '
            } else {
                c
            }
        })
        .collect();
    spaced
        .split(' ')
        .filter(|w| !w.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .take(max)
        .collect()
}

/// Body text: CRLF / CR become `\n`; tabs stay; other control characters go.
fn text(s: &str, max: usize) -> String {
    s.replace("\r\n", "\n")
        .replace('\r', "\n")
        .chars()
        .filter(|&c| c == '\n' || c == '\t' || !is_unsafe(c))
        .take(max)
        .collect()
}

/// Control and invisible direction-changing characters (they can make an
/// address or subject read differently than it is).
fn is_unsafe(c: char) -> bool {
    c.is_control()
        || matches!(c, '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{feff}')
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shared_text_and_files() {
        // A page shared from the browser: subject + link, no recipients.
        let m = from_shared(&Shared {
            subject: Some("Read\r\nthis".into()),
            text: Some("https://example.org/a%20b\r\nNice".into()),
            ..Shared::default()
        });
        assert_eq!(m.subject, "Read this");
        // Not percent-decoded: shared text is plain text.
        assert_eq!(m.body, "https://example.org/a%20b\nNice");
        assert!(m.to.is_empty());

        // A mail link with extras (Gmail-style SENDTO): the link wins, extras add.
        let m = from_shared(&Shared {
            mailto: Some("mailto:a@x.org?subject=Hi".into()),
            to: vec![
                "B <b@y.org>".into(),
                "not an address".into(),
                "a@x.org".into(),
            ],
            cc: vec!["c@z.org".into()],
            subject: Some("ignored".into()),
            text: Some("Body".into()),
            ..Shared::default()
        });
        assert_eq!(emails(&m.to), ["a@x.org", "b@y.org"]);
        assert_eq!(emails(&m.cc), ["c@z.org"]);
        assert_eq!(m.subject, "Hi");
        assert_eq!(m.body, "Body");

        // Direction overrides become spaces, as in links.
        let m = from_shared(&Shared {
            subject: Some("Pay\u{202e}gpj.exe".into()),
            ..Shared::default()
        });
        assert_eq!(m.subject, "Pay gpj.exe");
    }

    fn emails(list: &[Address]) -> Vec<&str> {
        list.iter().map(|a| a.email.as_str()).collect()
    }

    #[test]
    fn simple_address() {
        let m = parse_mailto("mailto:alice@example.org").unwrap();
        assert_eq!(emails(&m.to), ["alice@example.org"]);
        assert!(m.cc.is_empty() && m.bcc.is_empty());
        assert_eq!(m.subject, "");
        assert_eq!(m.body, "");
    }

    #[test]
    fn scheme_is_case_insensitive_and_empty_link_is_a_blank_message() {
        let m = parse_mailto("MAILTO:Bob@Example.org").unwrap();
        assert_eq!(emails(&m.to), ["Bob@Example.org"]);
        assert_eq!(parse_mailto("mailto:"), Some(Mailto::default()));
        assert_eq!(parse_mailto("https://example.org"), None);
        assert_eq!(parse_mailto("mail"), None);
        assert_eq!(parse_mailto(""), None);
    }

    #[test]
    fn all_fields_and_percent_decoding() {
        let m = parse_mailto(
            "mailto:a@x.org,b@y.org?cc=c@z.org&bcc=d@z.org&subject=Hello%20there%21\
             &body=Line%201%0D%0ALine%202%0D%0A%0D%0A%C3%A9t%C3%A9",
        )
        .unwrap();
        assert_eq!(emails(&m.to), ["a@x.org", "b@y.org"]);
        assert_eq!(emails(&m.cc), ["c@z.org"]);
        assert_eq!(emails(&m.bcc), ["d@z.org"]);
        assert_eq!(m.subject, "Hello there!");
        assert_eq!(m.body, "Line 1\nLine 2\n\nété");
    }

    #[test]
    fn hfield_names_are_case_insensitive_and_to_adds() {
        let m = parse_mailto("mailto:a@x.org?TO=b@y.org%2Cc@y.org&Subject=S&CC=d@y.org").unwrap();
        assert_eq!(emails(&m.to), ["a@x.org", "b@y.org", "c@y.org"]);
        assert_eq!(emails(&m.cc), ["d@y.org"]);
        assert_eq!(m.subject, "S");
    }

    #[test]
    fn only_to_in_query() {
        let m = parse_mailto("mailto:?to=a@x.org&subject=x").unwrap();
        assert_eq!(emails(&m.to), ["a@x.org"]);
    }

    #[test]
    fn plus_is_not_a_space() {
        let m = parse_mailto("mailto:me+tag@x.org?subject=1+1%3D2").unwrap();
        assert_eq!(emails(&m.to), ["me+tag@x.org"]);
        assert_eq!(m.subject, "1+1=2");
    }

    #[test]
    fn encoded_at_sign_and_display_names() {
        let m =
            parse_mailto("mailto:alice%40example.org,%22Doe%2C%20John%22%20%3Cj@d.org%3E").unwrap();
        assert_eq!(emails(&m.to), ["alice@example.org", "j@d.org"]);
        assert_eq!(m.to[1].name.as_deref(), Some("Doe, John"));
    }

    #[test]
    fn duplicates_and_invalid_addresses_are_dropped() {
        let m =
            parse_mailto("mailto:a@x.org,A@X.org,not-an-address,,@x.org,b@?to=a@x.org").unwrap();
        assert_eq!(emails(&m.to), ["a@x.org"]);
    }

    #[test]
    fn unsafe_and_unknown_hfields_are_ignored() {
        let m = parse_mailto(
            "mailto:a@x.org?attach=/etc/passwd&attachment=file:///home/me/.ssh/id_rsa\
             &from=boss@x.org&in-reply-to=%3Cid@x%3E&x-mailer=evil&subject=ok",
        )
        .unwrap();
        assert_eq!(emails(&m.to), ["a@x.org"]);
        assert_eq!(m.subject, "ok");
        assert_eq!(m.body, "");
    }

    #[test]
    fn header_injection_is_neutralised() {
        let m = parse_mailto(
            "mailto:a@x.org%0D%0ABcc:%20spy@evil.org?subject=Hi%0D%0ABcc:%20spy@evil.org",
        )
        .unwrap();
        // The address with an injected line is not one valid address.
        assert!(m.bcc.is_empty());
        assert!(!m.subject.contains('\n') && !m.subject.contains('\r'));
        assert_eq!(m.subject, "Hi Bcc: spy@evil.org");
        assert!(m.to.iter().all(|a| !a.email.contains(['\r', '\n'])));
    }

    #[test]
    fn control_and_bidi_characters_are_removed() {
        let m = parse_mailto("mailto:a@x.org?subject=Pay%E2%80%AEnow%00%07&body=a%00b%09c%1Bd")
            .unwrap();
        assert_eq!(m.subject, "Pay now");
        assert_eq!(m.body, "ab\tcd");
        let m = parse_mailto("mailto:%E2%80%AEa@x.org").unwrap();
        assert_eq!(emails(&m.to), ["a@x.org"]);
    }

    #[test]
    fn markup_stays_text() {
        // The body is plain text; the app escapes it before it becomes HTML.
        let m = parse_mailto("mailto:a@x.org?body=%3Cscript%3Ealert(1)%3C/script%3E").unwrap();
        assert_eq!(m.body, "<script>alert(1)</script>");
        let m = parse_mailto("mailto:%3Cscript%3E@x.org").unwrap();
        assert!(m.to.is_empty());
    }

    #[test]
    fn broken_percent_escapes_and_bad_utf8_do_not_panic() {
        let m = parse_mailto("mailto:a@x.org?subject=%&body=%G1%zz%C3%28%").unwrap();
        assert_eq!(m.subject, "%");
        assert_eq!(m.body, "%G1%zz\u{fffd}(%");
        assert!(parse_mailto("mailto:%%%%?&&&==&=").is_some());
        assert!(parse_mailto("mailto:é@ü.org?subject=日本").is_some());
    }

    #[test]
    fn sizes_are_capped() {
        assert_eq!(
            parse_mailto(&format!(
                "mailto:a@x.org?body={}",
                "a".repeat(MAX_MAILTO_LEN)
            )),
            None
        );
        let many: Vec<String> = (0..300).map(|i| format!("u{i}@x.org")).collect();
        let m = parse_mailto(&format!("mailto:{}", many.join(","))).unwrap();
        assert_eq!(m.to.len(), MAX_RECIPIENTS);
        let m = parse_mailto(&format!("mailto:?subject={}", "s".repeat(2000))).unwrap();
        assert_eq!(m.subject.chars().count(), MAX_SUBJECT);
        let m = parse_mailto(&format!("mailto:?body={}", "b".repeat(40_000))).unwrap();
        assert_eq!(m.body.chars().count(), MAX_BODY);
    }

    #[test]
    fn first_subject_and_body_win_and_fragments_are_dropped() {
        let m =
            parse_mailto("mailto:a@x.org?subject=one&subject=two&body=b1&body=b2#frag").unwrap();
        assert_eq!(m.subject, "one");
        assert_eq!(m.body, "b1");
        let m = parse_mailto("mailto://a@x.org").unwrap();
        assert_eq!(emails(&m.to), ["a@x.org"]);
    }

    #[test]
    fn found_among_arguments() {
        let m = mailto_from_args(["/usr/bin/tern", "--flag", "mailto:a@x.org"]).unwrap();
        assert_eq!(emails(&m.to), ["a@x.org"]);
        assert!(mailto_from_args(["tern", "https://x.org", "a@x.org"]).is_none());
        assert!(mailto_from_args(Vec::<String>::new()).is_none());
    }
}
