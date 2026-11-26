//! DNS-over-HTTPS (JSON API) for the health page's DNS checks. Only used
//! when the user asks ("Check DNS"): the resolver learns which domains are
//! looked up.

use serde::{Deserialize, Serialize};

/// The DoH resolvers the user can pick from.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Resolver {
    #[default]
    Cloudflare,
    Quad9,
    Google,
}

impl Resolver {
    /// The endpoint: JSON API (`?name=…&type=…`, `accept: application/dns-json`)
    /// or, see [`Self::wire_format`], RFC 8484 (`?dns=<base64url>`).
    pub fn endpoint(self) -> &'static str {
        match self {
            Resolver::Cloudflare => "https://cloudflare-dns.com/dns-query",
            Resolver::Quad9 => "https://dns.quad9.net/dns-query",
            Resolver::Google => "https://dns.google/resolve",
        }
    }

    /// Quad9 answers JSON only on port 5053 (often blocked), so it gets
    /// RFC 8484 DNS messages on 443 (`accept: application/dns-message`).
    pub fn wire_format(self) -> bool {
        self == Resolver::Quad9
    }
}

/// Record types the checks look up.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
pub enum RecordType {
    A,
    Aaaa,
    Cname,
    Mx,
    Txt,
    Srv,
}

impl RecordType {
    pub fn code(self) -> u64 {
        match self {
            RecordType::A => 1,
            RecordType::Cname => 5,
            RecordType::Mx => 15,
            RecordType::Txt => 16,
            RecordType::Aaaa => 28,
            RecordType::Srv => 33,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            RecordType::A => "A",
            RecordType::Aaaa => "AAAA",
            RecordType::Cname => "CNAME",
            RecordType::Mx => "MX",
            RecordType::Txt => "TXT",
            RecordType::Srv => "SRV",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        Some(match s.to_ascii_uppercase().as_str() {
            "A" => RecordType::A,
            "AAAA" => RecordType::Aaaa,
            "CNAME" => RecordType::Cname,
            "MX" => RecordType::Mx,
            "TXT" => RecordType::Txt,
            "SRV" => RecordType::Srv,
            _ => return None,
        })
    }
}

/// A lookup's records of the asked type (TXT: the strings joined; host
/// names: lower case without the trailing dot). Empty: none (or the name
/// doesn't exist).
pub type Records = Vec<String>;

#[derive(Deserialize)]
struct DohAnswer {
    #[serde(rename = "Status")]
    status: u32,
    #[serde(rename = "Answer", default)]
    answer: Vec<DohRecord>,
}

#[derive(Deserialize)]
struct DohRecord {
    #[serde(rename = "type")]
    rtype: u64,
    data: String,
}

/// Parse a DoH JSON answer. NXDOMAIN is an empty answer; other failures
/// (SERVFAIL, refused) are errors.
pub fn parse_doh(json: &[u8], rtype: RecordType) -> Result<Records, String> {
    let a: DohAnswer =
        serde_json::from_slice(json).map_err(|e| format!("unreadable DNS answer: {e}"))?;
    match a.status {
        0 | 3 => {}
        2 => return Err("DNS lookup failed: SERVFAIL".into()),
        5 => return Err("DNS lookup failed: REFUSED".into()),
        n => return Err(format!("DNS lookup failed: status {n}")),
    }
    Ok(a.answer
        .into_iter()
        // A TXT lookup of an alias also lists the CNAME on the way.
        .filter(|r| r.rtype == rtype.code())
        .map(|r| match rtype {
            RecordType::Txt => txt_data(&r.data),
            RecordType::Mx | RecordType::Srv | RecordType::Cname => host_data(&r.data),
            RecordType::A | RecordType::Aaaa => r.data.trim().to_owned(),
        })
        .collect())
}

/// TXT data as resolvers send it: `"part" "part"` (quoted, with `\"`, `\\`
/// and `\DDD` escapes; Cloudflare, Quad9) or the bare text (Google).
pub fn txt_data(data: &str) -> String {
    let data = data.trim();
    if !data.starts_with('"') {
        return data.to_owned();
    }
    let mut out = Vec::new();
    let mut chars = data.bytes().peekable();
    let mut quoted = false;
    while let Some(c) = chars.next() {
        match c {
            b'"' => quoted = !quoted,
            b'\\' if quoted => {
                let mut digits = Vec::new();
                while digits.len() < 3 && chars.peek().is_some_and(u8::is_ascii_digit) {
                    digits.push(chars.next().unwrap_or(b'0'));
                }
                if digits.len() == 3 {
                    let n = digits
                        .iter()
                        .fold(0u32, |a, d| a * 10 + u32::from(d - b'0'));
                    out.push(u8::try_from(n).unwrap_or(b'?'));
                } else if digits.is_empty() {
                    if let Some(next) = chars.next() {
                        out.push(next);
                    }
                } else {
                    out.extend(digits);
                }
            }
            _ if quoted => out.push(c),
            _ => {} // spaces between the strings
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// MX / SRV / CNAME data: lower case, host names without the trailing dot.
pub fn host_data(data: &str) -> String {
    data.split_whitespace()
        .map(|p| p.trim_end_matches('.').to_ascii_lowercase())
        .collect::<Vec<_>>()
        .join(" ")
}

/// An RFC 8484 GET query (`?dns=` value, base64url without padding) for
/// `name` (checked with [`valid_name`]): ID 0, recursion desired.
pub fn wire_query(name: &str, rtype: RecordType) -> String {
    let mut q = vec![0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0];
    for label in name.trim_end_matches('.').split('.') {
        q.push(label.len() as u8);
        q.extend_from_slice(label.as_bytes());
    }
    q.push(0);
    q.extend_from_slice(&(rtype.code() as u16).to_be_bytes());
    q.extend_from_slice(&[0, 1]); // class IN
    base64url(&q)
}

fn base64url(data: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(data.len() * 4 / 3 + 3);
    for chunk in data.chunks(3) {
        let n = chunk
            .iter()
            .enumerate()
            .fold(0u32, |n, (i, b)| n | u32::from(*b) << (16 - 8 * i));
        for i in 0..=chunk.len() {
            out.push(A[(n >> (18 - 6 * i) & 63) as usize] as char);
        }
    }
    out
}

/// Parse an RFC 8484 answer (a DNS message) into the same form as [`parse_doh`].
pub fn parse_wire(msg: &[u8], rtype: RecordType) -> Result<Records, String> {
    let bad = || "unreadable DNS answer".to_owned();
    let u16_at =
        |i: usize| -> Option<u16> { Some(u16::from_be_bytes([*msg.get(i)?, *msg.get(i + 1)?])) };
    let flags = u16_at(2).ok_or_else(bad)?;
    match flags & 0x0f {
        0 | 3 => {}
        2 => return Err("DNS lookup failed: SERVFAIL".into()),
        5 => return Err("DNS lookup failed: REFUSED".into()),
        n => return Err(format!("DNS lookup failed: status {n}")),
    }
    let questions = u16_at(4).ok_or_else(bad)?;
    let answers = u16_at(6).ok_or_else(bad)?;
    let mut pos = 12;
    for _ in 0..questions {
        pos = read_name(msg, pos).ok_or_else(bad)?.1 + 4;
    }
    let mut out = Vec::new();
    for _ in 0..answers {
        pos = read_name(msg, pos).ok_or_else(bad)?.1;
        let t = u16_at(pos).ok_or_else(bad)?;
        let len = u16_at(pos + 8).ok_or_else(bad)? as usize;
        let start = pos + 10;
        let data = msg.get(start..start + len).ok_or_else(bad)?;
        pos = start + len;
        if u64::from(t) != rtype.code() {
            continue;
        }
        let name_at = |i: usize| read_name(msg, start + i).map(|(n, _)| n).ok_or_else(bad);
        let field = |i: usize| u16_at(start + i).ok_or_else(bad);
        out.push(match rtype {
            RecordType::Txt => {
                let mut text = Vec::new();
                let mut i = 0;
                while i < data.len() {
                    let n = data[i] as usize;
                    text.extend_from_slice(data.get(i + 1..i + 1 + n).ok_or_else(bad)?);
                    i += 1 + n;
                }
                String::from_utf8_lossy(&text).into_owned()
            }
            RecordType::Mx => format!("{} {}", field(0)?, name_at(2)?),
            RecordType::Srv => format!("{} {} {} {}", field(0)?, field(2)?, field(4)?, name_at(6)?),
            RecordType::Cname => name_at(0)?,
            RecordType::A => data.iter().map(u8::to_string).collect::<Vec<_>>().join("."),
            RecordType::Aaaa => data
                .chunks(2)
                .map(|c| format!("{:x}", u16::from_be_bytes([c[0], *c.get(1).unwrap_or(&0)])))
                .collect::<Vec<_>>()
                .join(":"),
        });
    }
    Ok(out)
}

/// A (possibly compressed) name at `pos`: (lower case, no trailing dot;
/// position after it in the message).
fn read_name(msg: &[u8], mut pos: usize) -> Option<(String, usize)> {
    let mut labels: Vec<String> = Vec::new();
    let mut end = None;
    for _ in 0..128 {
        let len = *msg.get(pos)? as usize;
        if len == 0 {
            return Some((labels.join("."), end.unwrap_or(pos + 1)));
        }
        if len & 0xc0 == 0xc0 {
            let target = ((len & 0x3f) << 8) | *msg.get(pos + 1)? as usize;
            end.get_or_insert(pos + 2);
            pos = target;
            continue;
        }
        let label = msg.get(pos + 1..pos + 1 + len)?;
        labels.push(String::from_utf8_lossy(label).to_ascii_lowercase());
        pos += 1 + len;
    }
    None // a pointer loop
}

/// A DNS name Tern may send to a resolver: letters, digits, `-` and `_`
/// labels of up to 63 characters, at most 253 in all.
pub fn valid_name(name: &str) -> bool {
    let name = name.trim_end_matches('.');
    !name.is_empty()
        && name.len() <= 253
        && name.split('.').all(|l| {
            !l.is_empty()
                && l.len() <= 63
                && l.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    // Recorded answers (shape as Cloudflare / Google send them).
    const CLOUDFLARE_TXT: &[u8] = br#"{"Status":0,"TC":false,"RD":true,"RA":true,"AD":false,"CD":false,
        "Question":[{"name":"example.org","type":16}],
        "Answer":[{"name":"example.org","type":16,"TTL":300,"data":"\"v=spf1 mx -all\""},
                  {"name":"example.org","type":16,"TTL":300,"data":"\"google-site-verification=abc\""}]}"#;
    const SPLIT_TXT: &[u8] =
        br#"{"Status":0,"Answer":[{"name":"s._domainkey.example.org","type":16,"TTL":60,
        "data":"\"v=DKIM1; k=rsa; p=MIIBIjAN\" \"BgkqhkiG9w0B\""}]}"#;
    const GOOGLE_TXT: &[u8] =
        br#"{"Status":0,"TC":false,"Answer":[{"name":"_dmarc.example.org.","type":16,"TTL":3600,
        "data":"v=DMARC1; p=reject; rua=mailto:dmarc@example.org"}]}"#;
    const NXDOMAIN: &[u8] = br#"{"Status":3,"TC":false,"Question":[{"name":"nope.example.org","type":16}],
        "Authority":[{"name":"example.org","type":6,"TTL":1800,"data":"ns1.example.org. hostmaster.example.org. 1 2 3 4 5"}]}"#;
    const MX: &[u8] = br#"{"Status":0,"Answer":[{"name":"example.org","type":15,"TTL":300,"data":"10 Mail.Example.org."},
        {"name":"example.org","type":15,"TTL":300,"data":"20 backup.example.net."}]}"#;
    const CNAME_THEN_TXT: &[u8] = br#"{"Status":0,"Answer":[{"name":"_dmarc.example.org","type":5,"TTL":300,"data":"dmarc.provider.net."},
        {"name":"dmarc.provider.net","type":16,"TTL":300,"data":"\"v=DMARC1; p=none\""}]}"#;

    #[test]
    fn parses_txt_answers() {
        assert_eq!(
            parse_doh(CLOUDFLARE_TXT, RecordType::Txt).unwrap(),
            ["v=spf1 mx -all", "google-site-verification=abc"]
        );
        assert_eq!(
            parse_doh(SPLIT_TXT, RecordType::Txt).unwrap(),
            ["v=DKIM1; k=rsa; p=MIIBIjANBgkqhkiG9w0B"],
            "split strings are joined without a space"
        );
        assert_eq!(
            parse_doh(GOOGLE_TXT, RecordType::Txt).unwrap(),
            ["v=DMARC1; p=reject; rua=mailto:dmarc@example.org"]
        );
        assert_eq!(
            parse_doh(CNAME_THEN_TXT, RecordType::Txt).unwrap(),
            ["v=DMARC1; p=none"]
        );
        assert!(parse_doh(NXDOMAIN, RecordType::Txt).unwrap().is_empty());
    }

    #[test]
    fn parses_hosts_and_failures() {
        assert_eq!(
            parse_doh(MX, RecordType::Mx).unwrap(),
            ["10 mail.example.org", "20 backup.example.net"]
        );
        assert!(
            parse_doh(br#"{"Status":2}"#, RecordType::Mx)
                .unwrap_err()
                .contains("SERVFAIL")
        );
        assert!(parse_doh(b"<html>", RecordType::Mx).is_err());
    }

    // Recorded RFC 8484 answer (Quad9) for gmail.com MX, shortened to two
    // records; names use compression pointers.
    fn wire_mx() -> Vec<u8> {
        let mut m = vec![0, 0, 0x81, 0x80, 0, 1, 0, 2, 0, 0, 0, 0];
        m.extend_from_slice(b"\x05gmail\x03com\x00\x00\x0f\x00\x01");
        // answer 1: name -> offset 12, MX, IN, TTL, rdlength, pref 5, "gmail-smtp-in.l.google" + ptr to "com"
        m.extend_from_slice(&[0xc0, 12, 0, 15, 0, 1, 0, 0, 0x0e, 0x10]);
        let rdata: Vec<u8> = [
            &[0u8, 5][..],
            b"\x0dgmail-smtp-in\x01l\x06google",
            &[0xc0, 18],
        ]
        .concat();
        m.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
        let first = m.len() + 2; // where "gmail-smtp-in" starts
        m.extend_from_slice(&rdata);
        // answer 2: pref 10, "alt1" + ptr to "gmail-smtp-in.l.google.com"
        m.extend_from_slice(&[0xc0, 12, 0, 15, 0, 1, 0, 0, 0x0e, 0x10, 0, 9, 0, 10]);
        m.extend_from_slice(b"\x04alt1");
        m.extend_from_slice(&[0xc0, first as u8]);
        m
    }

    #[test]
    fn wire_format() {
        assert_eq!(
            parse_wire(&wire_mx(), RecordType::Mx).unwrap(),
            [
                "5 gmail-smtp-in.l.google.com",
                "10 alt1.gmail-smtp-in.l.google.com"
            ]
        );
        // TXT split into two strings, NXDOMAIN, SERVFAIL, truncated.
        let mut txt = vec![
            0, 0, 0x81, 0x80, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 16, 0, 1, 0, 0, 0, 60, 0, 9,
        ];
        txt.extend_from_slice(b"\x03v=s\x04pf1 ");
        assert_eq!(parse_wire(&txt, RecordType::Txt).unwrap(), ["v=spf1 "]);
        assert!(
            parse_wire(&[0, 0, 0x81, 0x83, 0, 0, 0, 0, 0, 0, 0, 0], RecordType::Txt)
                .unwrap()
                .is_empty()
        );
        assert!(parse_wire(&[0, 0, 0x81, 0x82, 0, 0, 0, 0, 0, 0, 0, 0], RecordType::Txt).is_err());
        assert!(parse_wire(&txt[..20], RecordType::Txt).is_err());
        // A pointer loop is refused.
        let looped = [0, 0, 0x81, 0x80, 0, 0, 0, 1, 0, 0, 0, 0, 0xc0, 12];
        assert!(parse_wire(&looped, RecordType::Txt).is_err());
    }

    #[test]
    fn wire_queries() {
        // dig-style query for example.org A, ID 0, RD.
        assert_eq!(
            wire_query("example.org", RecordType::A),
            "AAABAAABAAAAAAAAB2V4YW1wbGUDb3JnAAABAAE"
        );
        assert_eq!(base64url(b"\xfb\xff"), "-_8");
    }

    #[test]
    fn txt_escapes() {
        assert_eq!(txt_data(r#""a\"b" "c\\d""#), r#"a"bc\d"#);
        assert_eq!(txt_data(r#""semi\059colon""#), "semi;colon");
        assert_eq!(txt_data("bare text"), "bare text");
    }

    #[test]
    fn names() {
        assert!(valid_name("example.org"));
        assert!(valid_name("v1-rsa-20261126._domainkey.tern.test."));
        assert!(!valid_name("bad name.org"));
        assert!(!valid_name("a..b"));
        assert!(!valid_name("x.org&type=A"));
        assert!(!valid_name(""));
    }
}
