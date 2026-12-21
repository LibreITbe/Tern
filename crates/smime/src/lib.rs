//! S/MIME (RFC 8551) for Tern, pure (no I/O): certificates, importing a
//! certificate with its private key from a .p12/.pfx file, and CMS (RFC 5652)
//! signing, verifying, encrypting and decrypting. The app keeps keys and
//! certificates, finds trust anchors, and builds the messages.
//!
//! Scope: RSA keys (what S/MIME certificate providers issue by default).
//! Signatures: RSA PKCS#1 v1.5 with SHA-256 (made), SHA-1/256/384/512 (checked).
//! Encryption: AES-256-CBC with RSA PKCS#1 v1.5 key transport (made: what every
//! mail program reads); AES-128/192/256-CBC and 3DES, PKCS#1 v1.5 and OAEP
//! (read). BER input (indefinite lengths, as Outlook sends) is read too.

mod ber;
mod cert;
pub mod mime;
mod ops;
#[cfg(test)]
mod tests;
pub mod vmc;

pub use cert::{Certificate, Identity, import_p12, parse_certificates};
pub use ops::{Trust, Verified, check_chain, decrypt, encrypt, sign, verify};

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum SmimeError {
    /// The .p12 password is wrong (or the file is damaged).
    #[error("wrong password, or not a certificate file")]
    BadPassword,
    /// The file or message can't be read.
    #[error("unreadable: {0}")]
    Malformed(String),
    /// Something S/MIME allows that Tern doesn't do (e.g. an EC key).
    #[error("not supported: {0}")]
    Unsupported(String),
    /// None of our certificates is a recipient of the message.
    #[error("not encrypted for this certificate")]
    NoKey,
    /// Encrypting, signing or decrypting failed.
    #[error("failed: {0}")]
    Failed(String),
}

pub type Result<T> = std::result::Result<T, SmimeError>;

fn malformed(e: impl std::fmt::Display) -> SmimeError {
    SmimeError::Malformed(e.to_string())
}

/// Base64 (standard), for keeping a key in the keyring.
pub fn to_base64(data: &[u8]) -> String {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD.encode(data)
}

pub fn from_base64(text: &str) -> Result<Vec<u8>> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(text.trim())
        .map_err(malformed)
}
