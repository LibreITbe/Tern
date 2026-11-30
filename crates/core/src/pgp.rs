//! What the reader shows about OpenPGP protection of a message (the
//! cryptography itself lives in `tern-pgp`).

use serde::{Deserialize, Serialize};

/// The reader's lock/shield badge for one message.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PgpView {
    /// The message was encrypted (PGP/MIME or inline).
    pub encrypted: bool,
    /// … and Tern opened it (the body shown is the decrypted one, kept in memory only).
    pub decrypted: bool,
    /// Why it couldn't be opened, if it wasn't.
    pub problem: Option<PgpProblem>,
    /// The signature, if the message is signed.
    pub signature: Option<PgpSignature>,
    /// Stalwart encrypted it on arrival (encryption at rest), not the sender.
    #[serde(default)]
    pub at_rest: bool,
    /// S/MIME (certificates) rather than OpenPGP.
    #[serde(default)]
    pub smime: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum PgpProblem {
    /// None of the account's keys is a recipient.
    NoKey,
    /// Our key needs its passphrase first.
    #[serde(rename_all = "camelCase")]
    Locked {
        fingerprint: String,
        user_id: String,
    },
    /// Decrypting failed (corrupt or unsupported message).
    Failed { message: String },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PgpSignature {
    /// "good", "bad" or "unknownKey".
    pub state: String,
    /// Primary fingerprint of the signing key (when known).
    pub fingerprint: Option<String>,
    /// The key's address (or user id) the signature belongs to.
    pub signer: Option<String>,
    /// The user compared the fingerprint and marked the key verified.
    pub verified: bool,
    /// The key belongs to the From address.
    pub matches_sender: bool,
    /// S/MIME: who issued the signer's certificate.
    #[serde(default)]
    pub issuer: Option<String>,
    /// S/MIME: "trusted" (a known authority vouches for it), "expired" or "unknown".
    #[serde(default)]
    pub trust: Option<String>,
}
