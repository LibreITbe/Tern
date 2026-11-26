//! The few fields of an X.509 certificate the health page shows (issuer,
//! subject, validity), read with a minimal DER walk. Nothing here verifies
//! anything: the TLS handshake already did.

use serde::Serialize;

use super::{Finding, Level, days_from_civil};

/// Warn this many days before the certificate expires.
pub const EXPIRY_WARNING_DAYS: i64 = 21;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CertInfo {
    /// Organisation and common name of the issuer, e.g. "Let's Encrypt (R11)".
    pub issuer: String,
    /// Common name of the certificate itself.
    pub subject: String,
    /// Unix seconds.
    pub not_before: i64,
    pub not_after: i64,
}

/// One DER element: (tag, contents, rest of the input).
fn element(input: &[u8]) -> Option<(u8, &[u8], &[u8])> {
    let (&tag, rest) = input.split_first()?;
    let (&first, rest) = rest.split_first()?;
    let (len, rest) = if first < 0x80 {
        (first as usize, rest)
    } else {
        let n = (first & 0x7f) as usize;
        if n == 0 || n > 4 || rest.len() < n {
            return None; // indefinite or absurd lengths don't occur in DER
        }
        let len = rest[..n]
            .iter()
            .fold(0usize, |acc, b| (acc << 8) | *b as usize);
        (len, &rest[n..])
    };
    (rest.len() >= len).then(|| (tag, &rest[..len], &rest[len..]))
}

const SEQUENCE: u8 = 0x30;
const SET: u8 = 0x31;
const OID: u8 = 0x06;
const OID_CN: &[u8] = &[0x55, 0x04, 0x03];
const OID_O: &[u8] = &[0x55, 0x04, 0x0a];

/// Parse a DER certificate (the leaf a TLS server presented).
pub fn parse_certificate(der: &[u8]) -> Option<CertInfo> {
    let (tag, cert, _) = element(der)?;
    if tag != SEQUENCE {
        return None;
    }
    let (tag, tbs, _) = element(cert)?;
    if tag != SEQUENCE {
        return None;
    }
    let mut rest = tbs;
    // Optional [0] version.
    let (tag, _, after) = element(rest)?;
    if tag == 0xa0 {
        rest = after;
    }
    let (_serial, rest) = skip(rest)?;
    let (_algorithm, rest) = skip(rest)?;
    let (tag, issuer, rest) = element(rest)?;
    if tag != SEQUENCE {
        return None;
    }
    let (tag, validity, rest) = element(rest)?;
    if tag != SEQUENCE {
        return None;
    }
    let (tag, subject, _) = element(rest)?;
    if tag != SEQUENCE {
        return None;
    }
    let (t1, from, after) = element(validity)?;
    let (t2, until, _) = element(after)?;
    let issuer_o = name_part(issuer, OID_O);
    let issuer_cn = name_part(issuer, OID_CN);
    Some(CertInfo {
        issuer: match (issuer_o, issuer_cn) {
            (Some(o), Some(cn)) if o != cn => format!("{o} ({cn})"),
            (Some(o), _) => o,
            (None, Some(cn)) => cn,
            (None, None) => String::new(),
        },
        subject: name_part(subject, OID_CN).unwrap_or_default(),
        not_before: time(t1, from)?,
        not_after: time(t2, until)?,
    })
}

fn skip(input: &[u8]) -> Option<((), &[u8])> {
    element(input).map(|(_, _, rest)| ((), rest))
}

/// The first value of an attribute (`oid`) in a Name (SEQUENCE OF SET OF
/// SEQUENCE { OID, value }).
fn name_part(mut name: &[u8], oid: &[u8]) -> Option<String> {
    while let Some((tag, set, rest)) = element(name) {
        name = rest;
        if tag != SET {
            continue;
        }
        let mut attrs = set;
        while let Some((_, attr, more)) = element(attrs) {
            attrs = more;
            let Some((OID, id, value)) = element(attr) else {
                continue;
            };
            if id != oid {
                continue;
            }
            let (vtag, v, _) = element(value)?;
            return Some(match vtag {
                // BMPString: UTF-16BE.
                0x1e => String::from_utf16_lossy(
                    &v.as_chunks::<2>()
                        .0
                        .iter()
                        .map(|c| u16::from_be_bytes(*c))
                        .collect::<Vec<_>>(),
                ),
                _ => String::from_utf8_lossy(v).into_owned(),
            });
        }
    }
    None
}

/// UTCTime (0x17, YYMMDDHHMMSSZ) or GeneralizedTime (0x18, YYYYMMDDHHMMSSZ)
/// as Unix seconds.
fn time(tag: u8, v: &[u8]) -> Option<i64> {
    let s = std::str::from_utf8(v).ok()?.strip_suffix('Z')?;
    let (year, rest) = match tag {
        0x17 => {
            let yy: i64 = s.get(..2)?.parse().ok()?;
            (if yy >= 50 { 1900 + yy } else { 2000 + yy }, s.get(2..)?)
        }
        0x18 => (s.get(..4)?.parse().ok()?, s.get(4..)?),
        _ => return None,
    };
    if rest.len() < 10 || !rest.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let n = |i: usize| rest[i..i + 2].parse::<i64>().ok();
    let (mo, d, h, mi) = (n(0)?, n(2)?, n(4)?, n(6)?);
    let sec = if rest.len() >= 10 { n(8)? } else { 0 };
    if !(1..=12).contains(&mo) || !(1..=31).contains(&d) {
        return None;
    }
    Some(days_from_civil(year, mo, d) * 86_400 + h * 3600 + mi * 60 + sec)
}

/// Whole days from `now` until `not_after` (negative: expired).
pub fn days_left(cert: &CertInfo, now: i64) -> i64 {
    (cert.not_after - now).div_euclid(86_400)
}

/// Judge a certificate's validity period.
pub fn check_certificate(cert: &CertInfo, now: i64) -> Finding {
    let days = days_left(cert, now);
    if cert.not_after <= now {
        Finding::new(Level::Problem, "certExpired")
    } else if cert.not_before > now {
        Finding::new(Level::Problem, "certNotYetValid")
    } else if days < EXPIRY_WARNING_DAYS {
        Finding::new(Level::Warning, "certExpiresSoon").with(days.to_string())
    } else {
        Finding::new(Level::Ok, "certValid").with(days.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Made with openssl: issuer "O=Tern Test CA, CN=Tern R1", subject
    // "CN=mail.example.org", valid from 2026-11-01T00:00:00Z until
    // 2027-01-30T12:00:00Z (UTCTime) / 2051-06-15T08:30:00Z (GeneralizedTime).
    const UTC: &[u8] = include_bytes!("testdata/utctime.der");
    const GENERALIZED: &[u8] = include_bytes!("testdata/generalized.der");

    #[test]
    fn reads_issuer_subject_and_validity() {
        let c = parse_certificate(UTC).unwrap();
        assert_eq!(c.issuer, "Tern Test CA (Tern R1)");
        assert_eq!(c.subject, "mail.example.org");
        assert_eq!(c.not_before, 1_793_491_200);
        assert_eq!(c.not_after, 1_801_310_400);
        let g = parse_certificate(GENERALIZED).unwrap();
        assert_eq!(g.not_after, 2_570_430_600, "GeneralizedTime after 2049");
    }

    #[test]
    fn garbage_is_refused() {
        assert_eq!(parse_certificate(b""), None);
        assert_eq!(
            parse_certificate(b"\x30\x05abc"),
            None,
            "length past the end"
        );
        assert_eq!(parse_certificate(&UTC[..UTC.len() / 3]), None, "truncated");
        assert_eq!(parse_certificate(b"\x04\x01x"), None, "not a sequence");
    }

    #[test]
    fn times() {
        assert_eq!(time(0x17, b"700101000000Z"), Some(0));
        assert_eq!(time(0x17, b"491231235959Z"), Some(2_524_607_999));
        assert_eq!(time(0x18, b"19700102000000Z"), Some(86_400));
        assert_eq!(time(0x17, b"701301000000Z"), None, "month 13");
        assert_eq!(time(0x17, b"7001010000Z"), None, "no seconds is not DER");
        assert_eq!(time(0x05, b"700101000000Z"), None);
    }

    #[test]
    fn expiry_levels() {
        let c = parse_certificate(UTC).unwrap();
        let day = 86_400;
        let ok = check_certificate(&c, c.not_after - 60 * day);
        assert_eq!((ok.level, ok.detail.as_deref()), (Level::Ok, Some("60")));
        let soon = check_certificate(&c, c.not_after - 5 * day - 10);
        assert_eq!(
            (soon.level, soon.code, soon.detail.as_deref()),
            (Level::Warning, "certExpiresSoon", Some("5"))
        );
        assert_eq!(check_certificate(&c, c.not_after + 1).code, "certExpired");
        assert_eq!(
            check_certificate(&c, c.not_before - 1).code,
            "certNotYetValid"
        );
    }
}
