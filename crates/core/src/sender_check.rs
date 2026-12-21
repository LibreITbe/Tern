//! Sender authentication (SPF / DKIM / DMARC) as the receiving server recorded
//! it in its `Authentication-Results` header (RFC 8601).
//!
//! Only the **topmost** header is used: Stalwart prepends its own to every
//! message that arrives over SMTP, so anything below it came from the sender
//! (and may be forged). Mail delivered locally has none (the server already
//! made the local user send as themselves).

use serde::{Deserialize, Serialize};

/// The outcome shown in the reader.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SenderVerdict {
    /// DMARC passed, or DKIM passed for the From domain.
    Verified,
    /// DMARC failed: the message claims a domain it can't prove.
    Failed,
    /// Some checks failed or were missing; nothing proves the sender.
    Unverified,
}

/// One method's result, e.g. `dkim=pass header.d=example.com`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CheckResult {
    /// "pass", "fail", "softfail", "none", "neutral", "temperror", …
    pub result: String,
    /// The domain the check was about (DKIM `header.d`, SPF `smtp.mailfrom`'s domain,
    /// DMARC `header.from`), if given.
    pub domain: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderCheck {
    pub verdict: SenderVerdict,
    pub spf: Option<CheckResult>,
    /// The best DKIM result (a pass for the From domain beats other signatures).
    pub dkim: Option<CheckResult>,
    pub dmarc: Option<CheckResult>,
    /// The From address's domain the verdict is about.
    pub from_domain: Option<String>,
}

impl SenderCheck {
    /// The From domain when DMARC passed for exactly that domain: the only
    /// mail a BIMI brand logo may be shown for (an aligned DKIM pass alone
    /// isn't enough; the logo lookup also requires an enforcing DMARC policy).
    pub fn brand_domain(&self) -> Option<String> {
        let from = self.from_domain.as_ref()?;
        let dmarc = self.dmarc.as_ref()?;
        (dmarc.result == "pass" && dmarc.domain.as_ref().is_none_or(|d| d == from))
            .then(|| from.clone())
    }
}

/// Remove RFC 5322 comments `( … )` (nested, with `\` escapes), keeping quoted strings.
fn strip_comments(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let (mut depth, mut quoted, mut escaped) = (0usize, false, false);
    for c in s.chars() {
        if escaped {
            escaped = false;
            if depth == 0 {
                out.push(c);
            }
            continue;
        }
        match c {
            '\\' if quoted || depth > 0 => {
                escaped = true;
                if depth == 0 {
                    out.push(c);
                }
            }
            '"' if depth == 0 => {
                quoted = !quoted;
                out.push(c);
            }
            '(' if !quoted => depth += 1,
            ')' if !quoted && depth > 0 => {
                depth -= 1;
                out.push(' ');
            }
            _ if depth == 0 => out.push(c),
            _ => {}
        }
    }
    out
}

/// Split on `;` outside quoted strings.
fn split_semicolons(s: &str) -> Vec<String> {
    let mut parts = vec![String::new()];
    let mut quoted = false;
    for c in s.chars() {
        match c {
            '"' => {
                quoted = !quoted;
                parts.last_mut().unwrap().push(c);
            }
            ';' if !quoted => parts.push(String::new()),
            _ => parts.last_mut().unwrap().push(c),
        }
    }
    parts
}

struct Res {
    method: String,
    result: String,
    props: Vec<(String, String)>,
}

impl Res {
    fn prop(&self, key: &str) -> Option<String> {
        self.props
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(key))
            .map(|(_, v)| v.clone())
    }
}

fn parse(header: &str) -> Vec<Res> {
    let clean = strip_comments(header);
    let mut parts = split_semicolons(&clean).into_iter();
    parts.next(); // authserv-id [version]
    parts
        .filter_map(|part| {
            let mut tokens = part.split_whitespace();
            let (method, result) = tokens.next()?.split_once('=')?;
            // "dkim/1=pass" carries a method version.
            let method = method.split('/').next()?.trim().to_ascii_lowercase();
            let props = tokens
                .filter_map(|t| t.split_once('='))
                .map(|(k, v)| (k.to_ascii_lowercase(), v.trim_matches('"').to_owned()))
                .collect();
            Some(Res {
                method,
                result: result.trim().to_ascii_lowercase(),
                props,
            })
        })
        .collect()
}

fn domain_of(v: &str) -> String {
    v.rsplit('@')
        .next()
        .unwrap_or(v)
        .trim()
        .to_ascii_lowercase()
}

/// `a` and `b` are the same domain or one is a subdomain of the other
/// (DMARC's relaxed alignment, without a public-suffix list).
fn aligned(a: &str, b: &str) -> bool {
    a == b || a.ends_with(&format!(".{b}")) || b.ends_with(&format!(".{a}"))
}

/// The check for a message, from its `Authentication-Results` headers in order
/// (topmost first) and its From address. `None` when the server recorded nothing.
pub fn sender_check(headers: &[String], from: Option<&str>) -> Option<SenderCheck> {
    let results = parse(headers.first()?);
    if results.is_empty() {
        return None;
    }
    let from_domain = from.map(domain_of).filter(|d| !d.is_empty());

    let check = |r: &Res, key: &str| CheckResult {
        result: r.result.clone(),
        domain: r.prop(key).map(|v| domain_of(&v)),
    };
    let dmarc = results
        .iter()
        .find(|r| r.method == "dmarc")
        .map(|r| check(r, "header.from"));
    // SPF on the envelope sender (the HELO check is less useful).
    let spf = results
        .iter()
        .filter(|r| r.method == "spf")
        .max_by_key(|r| r.prop("smtp.mailfrom").is_some())
        .map(|r| check(r, "smtp.mailfrom"));
    let dkims: Vec<CheckResult> = results
        .iter()
        .filter(|r| r.method == "dkim")
        .map(|r| check(r, "header.d"))
        .collect();
    let dkim_aligned = |c: &CheckResult| {
        c.result == "pass"
            && matches!((&c.domain, &from_domain), (Some(d), Some(f)) if aligned(d, f))
    };
    let dkim = dkims
        .iter()
        .find(|c| dkim_aligned(c))
        .or_else(|| dkims.iter().find(|c| c.result == "pass"))
        .or_else(|| dkims.first())
        .cloned();

    let verdict = match dmarc.as_ref().map(|d| d.result.as_str()) {
        Some("pass") => SenderVerdict::Verified,
        Some("fail") => SenderVerdict::Failed,
        _ if dkim.as_ref().is_some_and(dkim_aligned) => SenderVerdict::Verified,
        _ => SenderVerdict::Unverified,
    };
    Some(SenderCheck {
        verdict,
        spf,
        dkim,
        dmarc,
        from_domain,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const STALWART_FAIL: &str = "mx1; spf=none (mx1: no SPF records found for postmaster@mx.example.net) smtp.helo=mx.example.net; spf=softfail (mx1: domain of service@paypal.com reports soft fail for 10.89.0.2) smtp.mailfrom=service@paypal.com; iprev=pass policy.iprev=10.89.0.2; dmarc=fail (policy not aligned) header.from=paypal.com policy.dmarc=reject";

    #[test]
    fn only_the_topmost_header_counts() {
        let forged = "tern.test; dkim=pass header.d=paypal.com; spf=pass; dmarc=pass".to_owned();
        let c = sender_check(
            &[STALWART_FAIL.to_owned(), forged.clone()],
            Some("service@paypal.com"),
        )
        .unwrap();
        assert_eq!(c.verdict, SenderVerdict::Failed);
        assert_eq!(c.dmarc.unwrap().domain.as_deref(), Some("paypal.com"));
        let spf = c.spf.unwrap();
        assert_eq!(
            (spf.result.as_str(), spf.domain.as_deref()),
            ("softfail", Some("paypal.com")),
            "the envelope sender's SPF, not HELO"
        );
        assert!(c.dkim.is_none());
        // The same forged header on top would be believed: hence "topmost only".
        assert_eq!(
            sender_check(&[forged], Some("x@paypal.com"))
                .unwrap()
                .verdict,
            SenderVerdict::Verified
        );
    }

    #[test]
    fn verdicts() {
        let v = |h: &str, from: &str| sender_check(&[h.to_owned()], Some(from)).map(|c| c.verdict);
        assert_eq!(
            v(
                "mx; dkim=pass header.d=mail.example.com header.s=s1; spf=pass smtp.mailfrom=bounce@example.com",
                "a@example.com"
            ),
            Some(SenderVerdict::Verified),
            "aligned DKIM without a DMARC record"
        );
        assert_eq!(
            v(
                "mx; dkim=pass header.d=mailer.net; spf=pass smtp.mailfrom=x@mailer.net",
                "a@example.com"
            ),
            Some(SenderVerdict::Unverified),
            "someone else's signature proves nothing about example.com"
        );
        assert_eq!(
            v("mx; dkim/1=pass header.d=Example.COM", "a@example.com"),
            Some(SenderVerdict::Verified)
        );
        assert_eq!(
            v("mx; dmarc=none header.from=example.com", "a@example.com"),
            Some(SenderVerdict::Unverified)
        );
        assert_eq!(v("mx; none", "a@example.com"), None);
        assert_eq!(v("mx", "a@example.com"), None);
        assert!(sender_check(&[], Some("a@b")).is_none());
    }

    #[test]
    fn comments_and_quotes() {
        assert_eq!(
            strip_comments(r#"a (x (nested; y) \) z) b "q (kept); still" c"#)
                .split_whitespace()
                .collect::<Vec<_>>(),
            ["a", "b", r#""q"#, "(kept);", r#"still""#, "c"]
        );
        let c = sender_check(
            &[
                r#"mx (comment; with semicolon); dkim=pass (good; sig) header.d="example.com""#
                    .to_owned(),
            ],
            Some("a@example.com"),
        )
        .unwrap();
        assert_eq!(c.dkim.unwrap().domain.as_deref(), Some("example.com"));
    }
}
