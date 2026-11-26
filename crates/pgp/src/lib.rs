//! OpenPGP for Tern, on rPGP (pure Rust): key pairs and correspondents'
//! keys ([`keys`]), signing / encrypting and their checks ([`ops`]), PGP/MIME
//! messages (RFC 3156) and the small MIME reader for decrypted content
//! ([`mime`]), Autocrypt headers ([`autocrypt`]) and Web Key Directory
//! addresses ([`wkd`]).
//!
//! Nothing here touches the network, the keyring or the disk: the app keeps
//! secret keys in the OS keyring and decides what to trust.

pub mod autocrypt;
pub mod keys;
pub mod mime;
pub mod ops;
pub mod wkd;

pub use keys::{KeyInfo, KeyKind, PublicKey, SecretKey, email_of_user_id, parse_public_keys};
pub use ops::{
    Decrypted, SigCheck, decrypt, encrypt, is_recipient, recipients, sign_detached,
    verify_cleartext, verify_detached,
};

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum PgpError {
    #[error("{0}")]
    Invalid(String),
    #[error("wrong passphrase")]
    BadPassphrase,
    #[error("none of your keys can open this message")]
    NoKey,
    #[error("{0}")]
    Failed(String),
    #[error("internal error: {0}")]
    Internal(String),
}

pub type Result<T> = std::result::Result<T, PgpError>;

#[cfg(test)]
mod tests;
