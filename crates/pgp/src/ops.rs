//! Signing, verifying, encrypting and decrypting OpenPGP data.

use std::io::BufReader;

use pgp::composed::{Deserializable, DetachedSignature, Esk, Message, MessageBuilder};
use pgp::crypto::hash::HashAlgorithm;
use pgp::crypto::sym::SymmetricKeyAlgorithm;
use pgp::packet::Signature;
use pgp::types::{KeyDetails, KeyId, Password};
use serde::Serialize;
use tern_core::Secret;

use crate::keys::{PublicKey, SecretKey, hex, password};
use crate::{PgpError, Result};

/// Upper bound for an OpenPGP message Tern decrypts or verifies (mail bodies
/// are capped by the server well below this).
pub const MAX_MESSAGE_BYTES: usize = 64 * 1024 * 1024;

/// The outcome of checking one signature.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "state", rename_all = "camelCase")]
pub enum SigCheck {
    /// Made by this key (primary fingerprint) and the content is unchanged.
    Good { fingerprint: String },
    /// A key we know made it, but the content doesn't match (or the
    /// signature is broken).
    Bad { fingerprint: String },
    /// Made by a key we don't have (issuer fingerprint or key id, hex).
    UnknownKey { issuer: Option<String> },
}

/// A decrypted message.
#[derive(Debug)]
pub struct Decrypted {
    pub data: Vec<u8>,
    /// Signatures inside the encrypted message (sign + encrypt in one, RFC 3156 §6.2).
    pub signature: Option<SigCheck>,
}

fn rng() -> rand::rngs::ThreadRng {
    rand::thread_rng()
}

fn failed(what: &str) -> impl Fn(pgp::errors::Error) -> PgpError + '_ {
    move |e| PgpError::Failed(format!("{what}: {e}"))
}

/// A detached, armored signature over `data` (RFC 3156 multipart/signed:
/// `data` is the canonical, CRLF-terminated first part).
pub fn sign_detached(key: &SecretKey, pass: Option<&Secret>, data: &[u8]) -> Result<String> {
    let pw = password(pass);
    let sig = if key.primary_signs() {
        DetachedSignature::sign_binary_data(
            rng(),
            &key.0.primary_key,
            &pw,
            HashAlgorithm::Sha256,
            data,
        )
    } else {
        let sub = signing_subkey(key)?;
        DetachedSignature::sign_binary_data(rng(), &sub.key, &pw, HashAlgorithm::Sha256, data)
    }
    .map_err(failed("signing failed"))?;
    sig.to_armored_string(Default::default())
        .map_err(failed("signing failed"))
}

fn signing_subkey(key: &SecretKey) -> Result<&pgp::composed::SignedSecretSubKey> {
    key.0
        .secret_subkeys
        .iter()
        .filter(|s| {
            s.signatures
                .iter()
                .max_by_key(|g| g.created())
                .is_some_and(|g| g.key_flags().sign())
        })
        .max_by_key(|s| s.key.created_at())
        .ok_or_else(|| PgpError::Invalid("this key can't sign".into()))
}

fn key_id_hex(id: &KeyId) -> String {
    id.as_ref().iter().map(|b| format!("{b:02X}")).collect()
}

/// The issuer of a signature: fingerprint if given, else the key id (hex).
fn issuer(sig: &Signature) -> Option<String> {
    sig.issuer_fingerprint()
        .first()
        .map(|f| hex(f))
        .or_else(|| sig.issuer_key_id().first().map(|k| key_id_hex(k)))
}

fn issued_by(sig: &Signature, key: &PublicKey) -> bool {
    let fps = sig.issuer_fingerprint();
    if !fps.is_empty() {
        return fps.iter().any(|f| key.has_fingerprint(&hex(f)));
    }
    sig.issuer_key_id().iter().any(|id| key.has_key_id(id))
}

/// Check `sig` over `content` with whichever of `keys` issued it.
fn check(
    sig: &Signature,
    keys: &[&PublicKey],
    verify: impl Fn(&dyn pgp::types::VerifyingKey) -> bool,
) -> SigCheck {
    let Some(key) = keys.iter().find(|k| issued_by(sig, k)) else {
        return SigCheck::UnknownKey {
            issuer: issuer(sig),
        };
    };
    let fingerprint = key.fingerprint();
    let primary_ok = verify(&key.0.primary_key);
    let ok = primary_ok
        || key
            .0
            .public_subkeys
            .iter()
            .filter(|s| {
                s.signatures
                    .iter()
                    .max_by_key(|g| g.created())
                    .is_some_and(|g| g.key_flags().sign())
            })
            .any(|s| verify(&s.key));
    if ok {
        SigCheck::Good { fingerprint }
    } else {
        SigCheck::Bad { fingerprint }
    }
}

/// Verify a detached signature (armored or binary) over `data`.
pub fn verify_detached(signature: &[u8], data: &[u8], keys: &[&PublicKey]) -> SigCheck {
    let parsed = match std::str::from_utf8(signature)
        .ok()
        .filter(|t| t.contains("-----BEGIN PGP"))
    {
        Some(t) => DetachedSignature::from_string(t).map(|(s, _)| s),
        None => DetachedSignature::from_bytes(signature),
    };
    let Ok(sig) = parsed else {
        return SigCheck::Bad {
            fingerprint: String::new(),
        };
    };
    check(&sig.signature, keys, |k| {
        sig.signature.verify(&KeyRef(k), data).is_ok()
    })
}

/// Encrypt `data` to every key in `to` (each key's newest valid encryption
/// subkey), optionally signed inside (one OpenPGP message, RFC 3156 §6.2).
/// Returns the armored message.
pub fn encrypt(
    data: &[u8],
    to: &[&PublicKey],
    signer: Option<(&SecretKey, Option<&Secret>)>,
) -> Result<String> {
    if to.is_empty() {
        return Err(PgpError::Invalid("no recipients to encrypt to".into()));
    }
    let mut builder = MessageBuilder::from_bytes("", data.to_vec())
        .seipd_v1(rng(), SymmetricKeyAlgorithm::AES256);
    for key in to {
        let subs = key.encryption_keys();
        match subs.iter().max_by_key(|s| s.key.created_at()) {
            Some(sub) => {
                builder
                    .encrypt_to_key(rng(), &sub.key)
                    .map_err(failed("encrypting failed"))?;
            }
            None if key.info().can_encrypt => {
                builder
                    .encrypt_to_key(rng(), &key.0.primary_key)
                    .map_err(failed("encrypting failed"))?;
            }
            None => {
                return Err(PgpError::Invalid(format!(
                    "this key can't encrypt: {}",
                    key.fingerprint()
                )));
            }
        }
    }
    if let Some((key, pass)) = signer {
        let pw: Password = password(pass);
        if key.primary_signs() {
            builder.sign(&key.0.primary_key, pw, HashAlgorithm::Sha256);
        } else {
            builder.sign(&signing_subkey(key)?.key, pw, HashAlgorithm::Sha256);
        }
    }
    builder
        .to_armored_string(rng(), Default::default())
        .map_err(failed("encrypting failed"))
}

/// The key ids (hex) a message is encrypted to; empty if it isn't encrypted
/// to a public key (or can't be read).
pub fn recipients(message: &[u8]) -> Vec<String> {
    let Ok((msg, _)) = Message::from_reader(BufReader::new(message)) else {
        return Vec::new();
    };
    match msg {
        Message::Encrypted { esk, .. } => esk
            .iter()
            .filter_map(|e| match e {
                Esk::PublicKeyEncryptedSessionKey(p) => p.id().ok().map(key_id_hex),
                _ => None,
            })
            .collect(),
        _ => Vec::new(),
    }
}

/// Is `key` (one of its component keys) among `ids` (from [`recipients`])?
pub fn is_recipient(key: &SecretKey, ids: &[String]) -> bool {
    let mine = std::iter::once(key.0.primary_key.legacy_key_id())
        .chain(key.0.secret_subkeys.iter().map(|s| s.key.legacy_key_id()));
    let mine: Vec<KeyId> = mine.collect();
    ids.iter()
        .any(|id| mine.iter().any(|m| key_id_hex(m).eq_ignore_ascii_case(id)))
}

/// Decrypt an OpenPGP message (armored or binary) with any of `keys`
/// (passphrases already checked), verifying signatures inside against `verify`.
pub fn decrypt(
    message: &[u8],
    keys: &[(&SecretKey, Option<&Secret>)],
    verify: &[&PublicKey],
) -> Result<Decrypted> {
    if message.len() > MAX_MESSAGE_BYTES {
        return Err(PgpError::Invalid("the message is too large".into()));
    }
    let (msg, _) = Message::from_reader(BufReader::new(message))
        .map_err(|e| PgpError::Invalid(format!("not an OpenPGP message: {e}")))?;
    if !msg.is_encrypted() {
        return Err(PgpError::Invalid("the message isn't encrypted".into()));
    }
    let passwords: Vec<Password> = keys.iter().map(|(_, p)| password(*p)).collect();
    let msg = msg
        .decrypt_with_keys(
            passwords.iter().collect(),
            keys.iter().map(|(k, _)| &k.0).collect(),
        )
        .map_err(|e| match e {
            pgp::errors::Error::MissingKey => PgpError::NoKey,
            other => PgpError::Failed(format!("decrypting failed: {other}")),
        })?;
    read_literal(msg, verify)
}

/// Read a (decrypted) message to the end; check its signatures if signed.
fn read_literal(msg: Message<'_>, verify: &[&PublicKey]) -> Result<Decrypted> {
    let mut msg = if msg.is_compressed() {
        msg.decompress().map_err(failed("decompressing failed"))?
    } else {
        msg
    };
    let data = msg
        .as_data_vec()
        .map_err(|e| PgpError::Failed(format!("reading the message failed: {e}")))?;
    if data.len() > MAX_MESSAGE_BYTES {
        return Err(PgpError::Invalid("the message is too large".into()));
    }
    let signature = match &msg {
        Message::Signed { reader, .. } if reader.num_signatures() > 0 => {
            let mut best: Option<SigCheck> = None;
            for i in 0..reader.num_signatures() {
                let Some(sig) = reader.signature(i) else {
                    continue;
                };
                let result = check(sig, verify, |k| msg.verify_nested_explicit(i, k).is_ok());
                // A good signature wins; a bad one beats an unknown key.
                let rank = |c: &SigCheck| match c {
                    SigCheck::Good { .. } => 2,
                    SigCheck::Bad { .. } => 1,
                    SigCheck::UnknownKey { .. } => 0,
                };
                if best.as_ref().is_none_or(|b| rank(&result) > rank(b)) {
                    best = Some(result);
                }
            }
            best
        }
        _ => None,
    };
    Ok(Decrypted { data, signature })
}

/// A cleartext-signed text (`-----BEGIN PGP SIGNED MESSAGE-----`): the text
/// and its signature check. None if it isn't one.
pub fn verify_cleartext(armored: &str, keys: &[&PublicKey]) -> Option<(String, SigCheck)> {
    let (msg, _) = pgp::composed::CleartextSignedMessage::from_string(armored).ok()?;
    let text = msg.signed_text();
    let sig = msg.signatures().first()?;
    let result = check(sig, keys, |k| msg.verify(&KeyRef(k)).is_ok());
    Some((text, result))
}

/// rPGP's verify functions want a sized `impl VerifyingKey`; this lends a
/// `&dyn` one.
#[derive(Debug)]
struct KeyRef<'a>(&'a dyn pgp::types::VerifyingKey);

impl KeyDetails for KeyRef<'_> {
    fn version(&self) -> pgp::types::KeyVersion {
        self.0.version()
    }
    fn legacy_key_id(&self) -> KeyId {
        self.0.legacy_key_id()
    }
    fn fingerprint(&self) -> pgp::types::Fingerprint {
        self.0.fingerprint()
    }
    fn algorithm(&self) -> pgp::crypto::public_key::PublicKeyAlgorithm {
        self.0.algorithm()
    }
    fn created_at(&self) -> pgp::types::Timestamp {
        self.0.created_at()
    }
    fn legacy_v3_expiration_days(&self) -> Option<u16> {
        self.0.legacy_v3_expiration_days()
    }
    fn public_params(&self) -> &pgp::types::PublicParams {
        self.0.public_params()
    }
}

impl pgp::types::VerifyingKey for KeyRef<'_> {
    fn verify(
        &self,
        hash: HashAlgorithm,
        data: &[u8],
        sig: &pgp::types::SignatureBytes,
    ) -> pgp::errors::Result<()> {
        self.0.verify(hash, data, sig)
    }
}
