//! The MIME around S/MIME (RFC 8551 §3): multipart/signed with an
//! application/pkcs7-signature part, and application/pkcs7-mime for encrypted
//! (and opaque signed) messages.

use base64::Engine;

fn base64_lines(data: &[u8]) -> String {
    let b64 = base64::engine::general_purpose::STANDARD.encode(data);
    let mut out = String::with_capacity(b64.len() + b64.len() / 38);
    for chunk in b64.as_bytes().chunks(76) {
        out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
        out.push_str("\r\n");
    }
    out
}

fn boundary() -> String {
    use rand::Rng;
    let mut rng = rand::thread_rng();
    let n: u128 = rng.r#gen();
    format!("----tern-smime-{n:032x}")
}

/// multipart/signed around `entity` (exactly the bytes signed) with the
/// detached signature `signature` (CMS DER).
pub fn signed_entity(entity: &[u8], signature: &[u8]) -> Vec<u8> {
    let b = boundary();
    let mut out = format!(
        "Content-Type: multipart/signed; protocol=\"application/pkcs7-signature\";\r\n micalg=sha-256; boundary=\"{b}\"\r\n\r\n\
         This is a cryptographically signed message in MIME format.\r\n\r\n--{b}\r\n"
    )
    .into_bytes();
    out.extend_from_slice(entity);
    out.extend_from_slice(
        format!(
            "\r\n--{b}\r\nContent-Type: application/pkcs7-signature; name=\"smime.p7s\"\r\n\
             Content-Transfer-Encoding: base64\r\n\
             Content-Disposition: attachment; filename=\"smime.p7s\"\r\n\
             Content-Description: S/MIME Cryptographic Signature\r\n\r\n"
        )
        .as_bytes(),
    );
    out.extend_from_slice(base64_lines(signature).as_bytes());
    out.extend_from_slice(format!("\r\n--{b}--\r\n").as_bytes());
    out
}

/// application/pkcs7-mime holding an encrypted message (CMS EnvelopedData DER).
pub fn encrypted_entity(enveloped: &[u8]) -> Vec<u8> {
    let mut out = b"Content-Type: application/pkcs7-mime; smime-type=enveloped-data;\r\n name=\"smime.p7m\"\r\n\
        Content-Transfer-Encoding: base64\r\n\
        Content-Disposition: attachment; filename=\"smime.p7m\"\r\n\
        Content-Description: S/MIME Encrypted Message\r\n\r\n"
        .to_vec();
    out.extend_from_slice(base64_lines(enveloped).as_bytes());
    out
}

/// Kinds of S/MIME content types a message part may have.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    /// application/pkcs7-signature (the detached half of multipart/signed).
    Signature,
    /// application/pkcs7-mime with enveloped data (or unknown smime-type).
    Enveloped,
    /// application/pkcs7-mime with signed data (opaque signed).
    OpaqueSigned,
}

/// What an S/MIME content type (value, lower-cased, and its smime-type and
/// name parameters) is, if it is one.
pub fn kind(content_type: &str, smime_type: Option<&str>, name: Option<&str>) -> Option<Kind> {
    let ct = content_type.to_ascii_lowercase();
    let name = name.unwrap_or("").to_ascii_lowercase();
    match ct.as_str() {
        "application/pkcs7-signature" | "application/x-pkcs7-signature" => Some(Kind::Signature),
        "application/pkcs7-mime" | "application/x-pkcs7-mime" => {
            match smime_type.map(str::to_ascii_lowercase).as_deref() {
                Some("signed-data") => Some(Kind::OpaqueSigned),
                Some("certs-only") => None,
                _ => Some(Kind::Enveloped),
            }
        }
        // Some programs send it as a plain attachment.
        "application/octet-stream" if name.ends_with(".p7m") => Some(Kind::Enveloped),
        "application/octet-stream" if name.ends_with(".p7s") => Some(Kind::Signature),
        _ => None,
    }
}
