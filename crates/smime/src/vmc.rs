//! BIMI brand logos (Brand Indicators for Message Identification), pure: the
//! DNS records, the domain's DMARC policy, and the Verified Mark Certificate
//! (VMC, or Common Mark Certificate) that proves a logo belongs to the domain.
//!
//! The logo shown is the one **inside the certificate** (RFC 3709 logotype
//! extension, a gzipped SVG as a `data:` URI), so the `l=` URL of the record is
//! never fetched. Certificates are checked against Tern's own copy of the
//! mark verifying authorities' roots (`vmc_roots/`), never against a root the
//! domain sends along. Revocation (CRL) isn't checked.

use std::io::Read;

use base64::Engine;
use rustls_pki_types::{CertificateDer, ServerName, UnixTime};

/// id-kp-BrandIndicatorforMessageIdentification (1.3.6.1.5.5.7.3.31), as webpki wants it.
const EKU_BIMI: &[u8] = &[0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x1f];
/// The largest logo accepted, uncompressed (SVG Tiny PS logos are a few KB).
const MAX_SVG: usize = 512 * 1024;
const SVG_PREFIX: &[u8] = b"data:image/svg+xml;base64,";

/// Roots of the mark verifying authorities (PEM; see `vmc_roots/README.md`).
const ROOTS: &[&str] = &[
    include_str!("vmc_roots/digicert-verified-mark-root-ca.pem"),
    include_str!("vmc_roots/globalsign-verified-mark-root-r42.pem"),
    include_str!("vmc_roots/godaddy-vmcr1.pem"),
    include_str!("vmc_roots/ssl.com-vmc-root-2024-rsa.pem"),
    include_str!("vmc_roots/ssl.com-vmc-root-2024-ecc.pem"),
    include_str!("vmc_roots/sectigo-public-bimi-root-r49.pem"),
];

/// A `v=BIMI1` record: where the logo and the certificate are.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BimiRecord {
    /// `l=`: the logo's https URL (not used: the certificate carries the logo).
    pub logo: Option<String>,
    /// `a=`: the certificate's https URL. Without one there is nothing to show.
    pub authority: Option<String>,
}

fn tags(record: &str) -> Vec<(String, String)> {
    record
        .split(';')
        .filter_map(|p| {
            let (k, v) = p.split_once('=')?;
            Some((k.trim().to_ascii_lowercase(), v.trim().to_owned()))
        })
        .collect()
}

fn https(v: Option<&String>) -> Option<String> {
    v.filter(|u| u.len() > 8 && u[..8].eq_ignore_ascii_case("https://"))
        .cloned()
}

/// The BIMI record among a name's TXT records (exactly one `v=BIMI1`, as the
/// draft requires; several = none).
pub fn bimi_record(txts: &[String]) -> Option<BimiRecord> {
    let mut found = txts.iter().filter(|t| {
        t.trim_start()
            .get(..7)
            .is_some_and(|v| v.eq_ignore_ascii_case("v=BIMI1"))
    });
    let record = found.next()?;
    if found.next().is_some() {
        return None;
    }
    let tags = tags(record);
    let get = |name: &str| tags.iter().find(|(k, _)| k == name).map(|(_, v)| v);
    if get("v").is_none_or(|v| !v.eq_ignore_ascii_case("BIMI1")) {
        return None;
    }
    Some(BimiRecord {
        logo: https(get("l")),
        authority: https(get("a")),
    })
}

/// Whether a DMARC record (`_dmarc.<domain>` TXT) enforces its policy, as BIMI
/// requires: `p=quarantine` or `reject` on all mail (`pct` absent or 100), and
/// for mail from a subdomain also `sp` (when given) not `none`.
pub fn dmarc_enforced(txts: &[String], subdomain: bool) -> bool {
    let records: Vec<&String> = txts
        .iter()
        .filter(|t| {
            t.trim_start()
                .get(..8)
                .is_some_and(|v| v.eq_ignore_ascii_case("v=DMARC1"))
        })
        .collect();
    let [record] = records.as_slice() else {
        return false;
    };
    let tags = tags(record);
    let get = |name: &str| {
        tags.iter()
            .find(|(k, _)| k == name)
            .map(|(_, v)| v.to_ascii_lowercase())
    };
    let strict = |p: Option<String>| matches!(p.as_deref(), Some("quarantine" | "reject"));
    let p = get("p");
    if !strict(p.clone()) {
        return false;
    }
    if get("pct").is_some_and(|v| v.trim() != "100") {
        return false;
    }
    if subdomain && let Some(sp) = get("sp") {
        return strict(Some(sp));
    }
    true
}

/// Why a certificate gives no logo.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VmcError {
    Unreadable(String),
    /// Not issued (through a valid chain) by a mark verifying authority, or not
    /// for brand indicators.
    Untrusted(String),
    Expired,
    /// Valid, but for other domains.
    WrongDomain,
    /// No (usable) SVG logo in it.
    NoLogo,
}

fn pem_blocks(data: &[u8]) -> Vec<Vec<u8>> {
    let text = String::from_utf8_lossy(data);
    text.split("-----BEGIN CERTIFICATE-----")
        .skip(1)
        .filter_map(|block| {
            let body = block.split("-----END CERTIFICATE-----").next()?;
            let b64: String = body.chars().filter(|c| !c.is_whitespace()).collect();
            base64::engine::general_purpose::STANDARD.decode(b64).ok()
        })
        .collect()
}

fn roots() -> Vec<Vec<u8>> {
    ROOTS
        .iter()
        .flat_map(|p| pem_blocks(p.as_bytes()))
        .collect()
}

/// Check a VMC/CMC file (PEM, the domain's certificate first) for mail whose
/// From domain is `domain` (BIMI also accepts its organisational domain `org`)
/// at `now` (unix seconds), and return its logo (SVG bytes).
pub fn verify_vmc(pem: &[u8], domain: &str, org: &str, now: i64) -> Result<Vec<u8>, VmcError> {
    let certs = pem_blocks(pem);
    let Some(leaf) = certs.first() else {
        return Err(VmcError::Unreadable("no certificate".into()));
    };
    let leaf_der = CertificateDer::from(leaf.as_slice());
    let ee = webpki::EndEntityCert::try_from(&leaf_der)
        .map_err(|e| VmcError::Unreadable(format!("{e:?}")))?;
    let root_ders = roots();
    let root_ders: Vec<CertificateDer<'_>> = root_ders
        .iter()
        .map(|r| CertificateDer::from(r.as_slice()))
        .collect();
    let anchors: Vec<_> = root_ders
        .iter()
        .filter_map(|d| webpki::anchor_from_trusted_cert(d).ok())
        .collect();
    // Whatever else came along may serve as an intermediate; a root sent by the
    // domain is never an anchor.
    let intermediates: Vec<CertificateDer<'_>> = certs[1..]
        .iter()
        .map(|c| CertificateDer::from(c.as_slice()))
        .collect();
    let time = UnixTime::since_unix_epoch(std::time::Duration::from_secs(now.max(0) as u64));
    match ee.verify_for_usage(
        webpki::ALL_VERIFICATION_ALGS,
        &anchors,
        &intermediates,
        time,
        webpki::KeyUsage::required(EKU_BIMI),
        None,
        None,
    ) {
        Ok(_) => {}
        Err(webpki::Error::CertExpired { .. } | webpki::Error::CertNotValidYet { .. }) => {
            return Err(VmcError::Expired);
        }
        Err(e) => return Err(VmcError::Untrusted(format!("{e:?}"))),
    }
    let names_ok = [domain, org].iter().any(|d| {
        ServerName::try_from(*d)
            .ok()
            .is_some_and(|n| ee.verify_is_valid_for_subject_name(&n).is_ok())
    });
    if !names_ok {
        return Err(VmcError::WrongDomain);
    }
    logotype_svg(leaf).ok_or(VmcError::NoLogo)
}

/// The SVG in a certificate's logotype extension: an IA5String holding
/// `data:image/svg+xml;base64,<gzipped or plain SVG>`.
pub fn logotype_svg(der: &[u8]) -> Option<Vec<u8>> {
    let at = der
        .windows(SVG_PREFIX.len())
        .position(|w| w == SVG_PREFIX)?;
    // The string starts right at the prefix: its DER header (tag 0x16, length)
    // sits just before it and says where it ends.
    let len = [(2usize, 0usize), (3, 1), (4, 2)]
        .iter()
        .find_map(|&(back, extra)| {
            let head = der.get(at.checked_sub(back)?..at)?;
            if head[0] != 0x16 {
                return None;
            }
            match extra {
                0 if head[1] < 0x80 => Some(head[1] as usize),
                1 if head[1] == 0x81 && head[2] >= 0x80 => Some(head[2] as usize),
                2 if head[1] == 0x82 => Some(u16::from_be_bytes([head[2], head[3]]) as usize),
                _ => None,
            }
        })?;
    let text = der.get(at + SVG_PREFIX.len()..at + len)?;
    let b64: Vec<u8> = text
        .iter()
        .copied()
        .filter(|c| !c.is_ascii_whitespace())
        .collect();
    let raw = base64::engine::general_purpose::STANDARD.decode(b64).ok()?;
    let svg = if raw.starts_with(&[0x1f, 0x8b]) {
        let mut out = Vec::new();
        flate2::read::GzDecoder::new(raw.as_slice())
            .take(MAX_SVG as u64 + 1)
            .read_to_end(&mut out)
            .ok()?;
        out
    } else {
        raw
    };
    (svg.len() <= MAX_SVG && looks_like_svg(&svg)).then_some(svg)
}

/// Starts (after a BOM, whitespace, an XML declaration, comments and a doctype)
/// with an `<svg` element.
fn looks_like_svg(data: &[u8]) -> bool {
    let mut s = data.strip_prefix(b"\xef\xbb\xbf").unwrap_or(data);
    loop {
        while let [c, rest @ ..] = s {
            if c.is_ascii_whitespace() {
                s = rest;
            } else {
                break;
            }
        }
        let skip = |s: &[u8], open: &[u8], close: &[u8]| -> Option<usize> {
            if !s.starts_with(open) {
                return None;
            }
            s.windows(close.len())
                .position(|w| w == close)
                .map(|p| p + close.len())
        };
        if let Some(n) = skip(s, b"<?", b"?>")
            .or_else(|| skip(s, b"<!--", b"-->"))
            .or_else(|| skip(s, b"<!DOCTYPE", b">"))
        {
            s = &s[n..];
            continue;
        }
        return s.starts_with(b"<svg") || s.starts_with(b"<svg:svg");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PAYPAL: &[u8] = include_bytes!("testdata/vmc/paypal.pem");
    const BOOKING: &[u8] = include_bytes!("testdata/vmc/booking.pem");
    /// 2026-12-21.
    const NOW: i64 = 1_797_811_200;

    #[test]
    fn reads_bimi_records() {
        let r = bimi_record(&[
            "v=spf1 -all".into(),
            "v=BIMI1; l=https://x.example/l.svg; a=https://x.example/a.pem;".into(),
        ])
        .unwrap();
        assert_eq!(r.logo.as_deref(), Some("https://x.example/l.svg"));
        assert_eq!(r.authority.as_deref(), Some("https://x.example/a.pem"));
        // Declined / no certificate / plain http.
        let r = bimi_record(&["v=BIMI1; l=; a=; lps=x".into()]).unwrap();
        assert_eq!((r.logo, r.authority), (None, None));
        let r = bimi_record(&["v=BIMI1;l=http://x/l.svg;a=http://x/a.pem".into()]).unwrap();
        assert_eq!(r.authority, None);
        // Two records: neither counts.
        assert!(
            bimi_record(&[
                "v=BIMI1; a=https://a/1".into(),
                "v=BIMI1; a=https://a/2".into()
            ])
            .is_none()
        );
        assert!(bimi_record(&[]).is_none());
    }

    #[test]
    fn dmarc_must_be_enforced() {
        let t = |s: &str| vec![s.to_owned()];
        assert!(dmarc_enforced(
            &t("v=DMARC1; p=reject; rua=mailto:x@y"),
            false
        ));
        assert!(dmarc_enforced(&t("v=DMARC1; p=Quarantine; pct=100"), false));
        assert!(!dmarc_enforced(&t("v=DMARC1; p=none"), false));
        assert!(!dmarc_enforced(&t("v=DMARC1; p=reject; pct=50"), false));
        assert!(!dmarc_enforced(&t("v=DMARC1; p=reject; sp=none"), true));
        assert!(dmarc_enforced(&t("v=DMARC1; p=reject; sp=none"), false));
        assert!(dmarc_enforced(&t("v=DMARC1; p=reject"), true));
        assert!(!dmarc_enforced(&[], false));
        assert!(!dmarc_enforced(
            &["v=DMARC1; p=reject".into(), "v=DMARC1; p=reject".into()],
            false
        ));
    }

    #[test]
    fn paypal_certificate_gives_its_logo() {
        let svg = verify_vmc(PAYPAL, "paypal.com", "paypal.com", NOW).unwrap();
        assert!(looks_like_svg(&svg));
        assert!(String::from_utf8_lossy(&svg).contains("<svg"));
        // Subdomain mail: the organisational domain is in the certificate.
        assert!(verify_vmc(PAYPAL, "mail.paypal.com", "paypal.com", NOW).is_ok());
    }

    #[test]
    fn certificate_for_another_domain_is_refused() {
        assert_eq!(
            verify_vmc(PAYPAL, "paypa1.com", "paypa1.com", NOW),
            Err(VmcError::WrongDomain)
        );
    }

    #[test]
    fn expired_certificate_is_refused() {
        assert_eq!(
            verify_vmc(BOOKING, "booking.com", "booking.com", NOW),
            Err(VmcError::Expired)
        );
        // While it was valid it was fine.
        assert!(verify_vmc(BOOKING, "booking.com", "booking.com", 1_760_000_000).is_ok());
    }

    #[test]
    fn every_root_parses() {
        assert_eq!(roots().len(), ROOTS.len());
        for r in roots() {
            let der = CertificateDer::from(r.as_slice());
            webpki::anchor_from_trusted_cert(&der).unwrap();
        }
    }

    #[test]
    fn chain_must_end_in_our_roots() {
        // Only the leaf, without the intermediate: no path to a root.
        let pem = String::from_utf8_lossy(PAYPAL);
        let leaf_only = pem
            .split("-----END CERTIFICATE-----")
            .next()
            .unwrap()
            .to_owned()
            + "-----END CERTIFICATE-----\n";
        assert!(matches!(
            verify_vmc(leaf_only.as_bytes(), "paypal.com", "paypal.com", NOW),
            Err(VmcError::Untrusted(_))
        ));
        assert!(matches!(
            verify_vmc(b"nothing", "paypal.com", "paypal.com", NOW),
            Err(VmcError::Unreadable(_))
        ));
    }

    #[test]
    fn svg_sniffing() {
        assert!(looks_like_svg(
            b"<?xml version=\"1.0\"?>\n<!-- x -->\n<svg xmlns=\"\"/>"
        ));
        assert!(looks_like_svg(b"\xef\xbb\xbf <svg/>"));
        assert!(!looks_like_svg(b"<html><svg/></html>"));
        assert!(!looks_like_svg(b"\x89PNG"));
    }
}
