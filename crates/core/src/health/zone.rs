//! The DNS records Stalwart expects for a domain (`x:Domain` `dnsZoneFile`,
//! zone-file text) and their comparison with what DNS really has.

use serde::Serialize;

use super::Level;
use super::dns::{RecordType, host_data};
use super::mailauth::tags;

/// One expected record from the zone file.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ZoneRecord {
    /// Owner name without the trailing dot, lower case.
    pub name: String,
    pub rtype: RecordType,
    /// TXT: the strings joined (as a DNS panel wants it); others: the data,
    /// host names without the trailing dot.
    pub value: String,
}

/// Split zone-file text into records: comments (`;`) dropped, parentheses
/// join lines, quoted strings kept whole. Unknown types are skipped.
pub fn parse_zone(text: &str) -> Vec<ZoneRecord> {
    let mut out = Vec::new();
    let mut tokens: Vec<Token> = Vec::new();
    let mut depth = 0usize;
    for line in text.lines() {
        for t in tokenize(line) {
            match t {
                Token::Open => depth += 1,
                Token::Close => depth = depth.saturating_sub(1),
                t => tokens.push(t),
            }
        }
        if depth > 0 {
            continue;
        }
        if let Some(r) = record(&tokens) {
            out.push(r);
        }
        tokens.clear();
    }
    if let Some(r) = record(&tokens) {
        out.push(r);
    }
    out
}

#[derive(Debug, Clone, PartialEq)]
enum Token {
    Word(String),
    Quoted(String),
    Open,
    Close,
}

/// Tokens of one line (an unclosed quote ends with the line).
fn tokenize(line: &str) -> Vec<Token> {
    let mut out = Vec::new();
    let mut chars = line.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            ';' => break,
            '(' => out.push(Token::Open),
            ')' => out.push(Token::Close),
            '"' => {
                let mut s = String::new();
                while let Some(c) = chars.next() {
                    match c {
                        '\\' => {
                            if let Some(n) = chars.next() {
                                s.push(n);
                            }
                        }
                        '"' => break,
                        c => s.push(c),
                    }
                }
                out.push(Token::Quoted(s));
            }
            c if c.is_whitespace() => {}
            c => {
                let mut w = String::from(c);
                while let Some(&n) = chars.peek() {
                    if n.is_whitespace() || matches!(n, '(' | ')' | '"' | ';') {
                        break;
                    }
                    w.push(n);
                    chars.next();
                }
                out.push(Token::Word(w));
            }
        }
    }
    out
}

fn record(tokens: &[Token]) -> Option<ZoneRecord> {
    let mut it = tokens.iter();
    let Some(Token::Word(name)) = it.next() else {
        return None;
    };
    // [TTL] [class] type, in either order of TTL and class.
    let mut rtype = None;
    for t in it.by_ref() {
        let Token::Word(w) = t else { return None };
        if w.bytes().all(|b| b.is_ascii_digit()) || w.eq_ignore_ascii_case("IN") {
            continue;
        }
        rtype = Some(RecordType::parse(w)?);
        break;
    }
    let rtype = rtype?;
    let rest: Vec<&Token> = it.collect();
    let value = if rtype == RecordType::Txt {
        rest.iter()
            .map(|t| match t {
                Token::Quoted(s) | Token::Word(s) => s.as_str(),
                _ => "",
            })
            .collect::<String>()
    } else {
        host_data(
            &rest
                .iter()
                .filter_map(|t| match t {
                    Token::Word(s) | Token::Quoted(s) => Some(s.as_str()),
                    _ => None,
                })
                .collect::<Vec<_>>()
                .join(" "),
        )
    };
    Some(ZoneRecord {
        name: name.trim_end_matches('.').to_ascii_lowercase(),
        rtype,
        value,
    })
}

/// What a record is for (the UI explains each kind).
pub fn purpose(r: &ZoneRecord) -> &'static str {
    let v = r.value.to_ascii_lowercase();
    match r.rtype {
        RecordType::Mx => "mx",
        RecordType::Txt if r.name.contains("._domainkey.") => "dkim",
        RecordType::Txt if v.starts_with("v=spf1") => "spf",
        RecordType::Txt if v.starts_with("v=dmarc1") => "dmarc",
        RecordType::Txt if v.starts_with("v=stsv1") => "mtaSts",
        RecordType::Txt if v.starts_with("v=tlsrptv1") => "tlsRpt",
        RecordType::Srv => "srv",
        RecordType::Cname if r.name.starts_with("mta-sts.") => "mtaSts",
        RecordType::Cname | RecordType::Txt
            if r.name.starts_with("autoconfig.")
                || r.name.starts_with("autodiscover.")
                || r.name.contains("ua-auto-config.") =>
        {
            "autoconfig"
        }
        _ => "other",
    }
}

/// How much a missing or different record matters: delivery and
/// authentication records are problems, conveniences (SRV, autoconfig,
/// MTA-STS, TLS reports) warnings.
pub fn importance(r: &ZoneRecord) -> Level {
    match purpose(r) {
        "mx" | "spf" | "dkim" | "dmarc" => Level::Problem,
        _ => Level::Warning,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Match {
    /// DNS has the expected record.
    Same,
    /// DNS has a record of this kind, but with other data.
    Different,
    Missing,
}

/// Compare an expected record with the live records of its name and type.
pub fn compare(expected: &ZoneRecord, live: &[String]) -> Match {
    let kin: Vec<&String> = match expected.rtype {
        // Only the TXT records of the same kind (SPF next to site verifications…).
        RecordType::Txt => {
            let family = txt_family(&expected.value);
            live.iter().filter(|l| txt_family(l) == family).collect()
        }
        _ => live.iter().collect(),
    };
    if kin.is_empty() {
        return Match::Missing;
    }
    let want = normalize(expected.rtype, &expected.value);
    if kin.iter().any(|l| normalize(expected.rtype, l) == want) {
        Match::Same
    } else {
        Match::Different
    }
}

/// `v=spf1`, `v=dkim1`… (lower case), or "" for TXT records without a version.
fn txt_family(txt: &str) -> String {
    let first = txt.trim().split([';', ' ']).next().unwrap_or_default();
    if first.to_ascii_lowercase().starts_with("v=") {
        first.to_ascii_lowercase()
    } else if txt.contains("p=") && txt.contains("k=") {
        "v=dkim1".into() // DKIM keys may leave out v=
    } else {
        String::new()
    }
}

/// Comparable form: tag records as sorted tags, SPF as lower-case words,
/// MX by host (the priority is the admin's choice), SRV by port and target.
fn normalize(rtype: RecordType, value: &str) -> String {
    match rtype {
        RecordType::Txt => {
            let fam = txt_family(value);
            if fam == "v=spf1" {
                return value
                    .split_whitespace()
                    .map(str::to_ascii_lowercase)
                    .collect::<Vec<_>>()
                    .join(" ");
            }
            if fam.is_empty() {
                return value.trim().to_owned();
            }
            let mut t: Vec<String> = tags(value)
                .into_iter()
                // Spaces inside base64 keys don't matter.
                .map(|(k, v)| format!("{k}={}", v.split_whitespace().collect::<String>()))
                .collect();
            t.sort();
            t.join(";")
        }
        RecordType::Mx => host_data(value)
            .split_whitespace()
            .last()
            .unwrap_or_default()
            .to_owned(),
        RecordType::Srv => {
            let p: Vec<String> = host_data(value)
                .split_whitespace()
                .map(str::to_owned)
                .collect();
            p.iter().skip(2).cloned().collect::<Vec<_>>().join(" ")
        }
        _ => host_data(value),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Stalwart v1.2's dnsZoneFile for the test domain (shortened RSA key).
    const ZONE: &str = "v1-ed25519-20261126._domainkey.tern.test. IN TXT \"v=DKIM1; k=ed25519; h=sha256; p=sjma65miimjypoZ0rXUZY7Mxt2OjjbvIcoNlqxhn5dY=\"\n\
v1-rsa-20261126._domainkey.tern.test. IN TXT (\n    \"v=DKIM1; k=rsa; h=sha256; p=MIIBIjANBgkq\"\n    \"hkiG9w0BAQEF\"\n)\n\
tern.test. IN TXT \"v=spf1 mx -all\"\n\
tern.test. IN MX 10 754db126c761.\n\
_dmarc.tern.test. IN TXT \"v=DMARC1; p=reject; rua=mailto:postmaster@tern.test\"\n\
_jmap._tcp.tern.test. IN SRV 0 1 443 754db126c761.\n\
mta-sts.tern.test. IN CNAME 754db126c761.\n\
_mta-sts.tern.test. IN TXT \"v=STSv1; id=138449342089700316\"\n\
_smtp._tls.tern.test. IN TXT \"v=TLSRPTv1; rua=mailto:postmaster@tern.test\"\n\
autoconfig.tern.test. IN CNAME 754db126c761.\n";

    #[test]
    fn parses_stalwarts_zone_file() {
        let z = parse_zone(ZONE);
        assert_eq!(z.len(), 10);
        assert_eq!(z[1].name, "v1-rsa-20261126._domainkey.tern.test");
        assert_eq!(z[1].rtype, RecordType::Txt);
        assert_eq!(
            z[1].value,
            "v=DKIM1; k=rsa; h=sha256; p=MIIBIjANBgkqhkiG9w0BAQEF"
        );
        assert_eq!(z[3].value, "10 754db126c761");
        assert_eq!(z[5].value, "0 1 443 754db126c761");
        let kinds: Vec<&str> = z.iter().map(purpose).collect();
        assert_eq!(
            kinds,
            [
                "dkim",
                "dkim",
                "spf",
                "mx",
                "dmarc",
                "srv",
                "mtaSts",
                "mtaSts",
                "tlsRpt",
                "autoconfig"
            ]
        );
        assert_eq!(importance(&z[0]), Level::Problem);
        assert_eq!(importance(&z[5]), Level::Warning);
    }

    #[test]
    fn ttl_class_comments_and_junk() {
        let z = parse_zone(
            "a.example. 3600 IN TXT \"x; y\" ; comment\nb.example. IN NS ns.example.\n; only a comment\nc.example. MX 5 Mail.Example.",
        );
        assert_eq!(z.len(), 2, "NS is skipped");
        assert_eq!(z[0].value, "x; y", "semicolons inside quotes stay");
        assert_eq!(z[1].value, "5 mail.example");
    }

    fn rec(rtype: RecordType, value: &str) -> ZoneRecord {
        ZoneRecord {
            name: "example.org".into(),
            rtype,
            value: value.into(),
        }
    }

    fn s(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn compares_with_live_dns() {
        let spf = rec(RecordType::Txt, "v=spf1 mx -all");
        assert_eq!(
            compare(&spf, &s(&["google-site=1", "v=spf1 MX -all"])),
            Match::Same
        );
        assert_eq!(compare(&spf, &s(&["v=spf1 mx ~all"])), Match::Different);
        assert_eq!(compare(&spf, &s(&["google-site=1"])), Match::Missing);
        assert_eq!(compare(&spf, &[]), Match::Missing);

        let dkim = rec(RecordType::Txt, "v=DKIM1; k=rsa; h=sha256; p=MIIB AQAB");
        assert_eq!(
            compare(&dkim, &s(&["v=DKIM1;h=sha256;k=rsa;p=MIIBAQAB"])),
            Match::Same
        );
        assert_eq!(
            compare(&dkim, &s(&["v=DKIM1; k=rsa; h=sha256; p=OTHER"])),
            Match::Different
        );

        let mx = rec(RecordType::Mx, "10 mail.example.org");
        assert_eq!(
            compare(&mx, &s(&["20 mail.example.org"])),
            Match::Same,
            "priority is free"
        );
        assert_eq!(
            compare(&mx, &s(&["10 other.example.org"])),
            Match::Different
        );

        let srv = rec(RecordType::Srv, "0 1 443 mail.example.org");
        assert_eq!(
            compare(&srv, &s(&["10 5 443 mail.example.org"])),
            Match::Same
        );
        assert_eq!(
            compare(&srv, &s(&["0 1 8443 mail.example.org"])),
            Match::Different
        );

        let cname = rec(RecordType::Cname, "mail.example.org");
        assert_eq!(compare(&cname, &s(&["mail.example.org"])), Match::Same);
        assert_eq!(compare(&cname, &s(&["elsewhere.net"])), Match::Different);
    }
}
