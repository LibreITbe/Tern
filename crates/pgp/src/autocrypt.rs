//! Autocrypt headers (Autocrypt Level 1): `Autocrypt: addr=…;
//! [prefer-encrypt=mutual;] keydata=<base64 key>`.

use base64::Engine as _;

use crate::keys::PublicKey;

/// A parsed Autocrypt header.
#[derive(Debug, Clone, PartialEq)]
pub struct Autocrypt {
    /// Lower case.
    pub addr: String,
    pub prefer_encrypt: bool,
    pub key: PublicKey,
}

/// Parse an Autocrypt header value (folding whitespace allowed). None when
/// it is malformed, has an unknown critical attribute, or the key doesn't
/// carry `addr` in a user id.
pub fn parse(value: &str) -> Option<Autocrypt> {
    let (mut addr, mut prefer, mut keydata) = (None, false, None);
    for attr in value.split(';') {
        let (k, v) = attr.split_once('=')?;
        let (k, v) = (k.trim().to_lowercase(), v.trim());
        match k.as_str() {
            "addr" => addr = Some(v.trim_matches(['<', '>']).to_lowercase()),
            "prefer-encrypt" => prefer = v.eq_ignore_ascii_case("mutual"),
            "keydata" => keydata = Some(v),
            // Non-critical attributes start with an underscore; others make
            // the header invalid (the spec says ignore it).
            k if k.starts_with('_') => {}
            _ => return None,
        }
    }
    let addr = addr.filter(|a| a.contains('@'))?;
    let clean: String = keydata?.chars().filter(|c| !c.is_whitespace()).collect();
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(clean)
        .ok()?;
    let key = PublicKey::from_bytes(&bytes).ok()?;
    key.info().emails.contains(&addr).then_some(Autocrypt {
        addr,
        prefer_encrypt: prefer,
        key,
    })
}

/// Our header value for `addr` with `key`: keydata folded in lines of 76.
/// Starts with `addr=` (no leading space).
pub fn header(addr: &str, key: &PublicKey, prefer_encrypt: bool) -> String {
    let data = base64::engine::general_purpose::STANDARD.encode(key.to_bytes());
    let mut out = format!("addr={}; ", addr.trim().to_lowercase());
    if prefer_encrypt {
        out.push_str("prefer-encrypt=mutual; ");
    }
    out.push_str("keydata=");
    for chunk in data.as_bytes().chunks(76) {
        out.push_str("\r\n ");
        out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
    }
    out
}
