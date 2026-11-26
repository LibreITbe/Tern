//! Keys: generating, importing, exporting and describing them, and picking
//! the component key for a job (signing, encrypting) by its key flags.

use pgp::composed::{
    Deserializable, EncryptionCaps, KeyType, SecretKeyParamsBuilder, SignedPublicKey,
    SignedPublicSubKey, SignedSecretKey, SubkeyParamsBuilder,
};
use pgp::crypto::ecc_curve::ECCCurve;
use pgp::crypto::hash::HashAlgorithm;
use pgp::crypto::public_key::PublicKeyAlgorithm;
use pgp::crypto::sym::SymmetricKeyAlgorithm;
use pgp::ser::Serialize as _;
use pgp::types::{CompressionAlgorithm, KeyDetails, Password};
use serde::Serialize;
use tern_core::Secret;

use crate::{PgpError, Result};

/// Upper bound for anything parsed as a key (a key block with many
/// signatures is a few hundred KB at most).
pub const MAX_KEY_BYTES: usize = 1024 * 1024;

/// The kind of key pair to generate.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum KeyKind {
    /// Ed25519 (signing, certifying) + Cv25519 (encryption): small and fast,
    /// read by GnuPG 2.1+, Thunderbird, Proton, …
    Curve25519,
    /// RSA 4096 primary (sign, certify) + RSA 4096 encryption subkey, for
    /// correspondents with very old software.
    Rsa4096,
}

/// What the UI shows about a key.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct KeyInfo {
    /// Upper-case hex.
    pub fingerprint: String,
    pub user_ids: Vec<String>,
    /// Lower-cased addresses from the user ids.
    pub emails: Vec<String>,
    /// e.g. "Ed25519", "RSA 4096".
    pub algorithm: String,
    /// Unix seconds.
    pub created: i64,
    /// Unix seconds; None: never.
    pub expires: Option<i64>,
    pub revoked: bool,
    pub can_encrypt: bool,
    pub can_sign: bool,
}

/// Hex, upper case, no spaces.
pub(crate) fn hex(fp: &pgp::types::Fingerprint) -> String {
    format!("{fp:X}")
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

fn algorithm_name(alg: PublicKeyAlgorithm, params: &pgp::types::PublicParams) -> String {
    use pgp::types::PublicParams;
    match params {
        // The modulus is the first MPI: two bytes of bit length, then n.
        PublicParams::RSA(_) => match params.to_bytes().ok().as_deref() {
            Some([hi, lo, ..]) => format!("RSA {}", u16::from_be_bytes([*hi, *lo])),
            _ => "RSA".into(),
        },
        _ => match alg {
            PublicKeyAlgorithm::EdDSALegacy | PublicKeyAlgorithm::Ed25519 => "Ed25519".into(),
            PublicKeyAlgorithm::ECDH | PublicKeyAlgorithm::X25519 => "Cv25519".into(),
            PublicKeyAlgorithm::Ed448 => "Ed448".into(),
            PublicKeyAlgorithm::ECDSA => "ECDSA".into(),
            other => format!("{other:?}"),
        },
    }
}

/// `Name <addr>` → `addr` (lower case); a bare address is taken as is.
pub fn email_of_user_id(uid: &str) -> Option<String> {
    let addr = match (uid.rfind('<'), uid.rfind('>')) {
        (Some(a), Some(b)) if a < b => &uid[a + 1..b],
        _ => uid,
    };
    let addr = addr.trim();
    (addr.contains('@') && !addr.contains(char::is_whitespace)).then(|| addr.to_lowercase())
}

/// A correspondent's (or our own) public key.
#[derive(Debug, Clone, PartialEq)]
pub struct PublicKey(pub(crate) SignedPublicKey);

/// One of our own key pairs. The secret parts may be passphrase-protected.
#[derive(Debug, Clone, PartialEq)]
pub struct SecretKey(pub(crate) SignedSecretKey);

/// Parse every public key in `input` (armored, or binary). Secret key blocks
/// are refused here (import them with [`SecretKey::from_armored`]).
pub fn parse_public_keys(input: &[u8]) -> Result<Vec<PublicKey>> {
    if input.len() > MAX_KEY_BYTES {
        return Err(PgpError::Invalid("that key is too large".into()));
    }
    let text = std::str::from_utf8(input).ok();
    if text.is_some_and(|t| t.contains("PRIVATE KEY BLOCK")) {
        return Err(PgpError::Invalid(
            "this is a private key: import it as your own key".into(),
        ));
    }
    let keys: Vec<SignedPublicKey> = match text.filter(|t| t.contains("-----BEGIN PGP")) {
        Some(t) => SignedPublicKey::from_armor_many(t.as_bytes())
            .map_err(invalid)?
            .0
            .collect::<std::result::Result<_, _>>()
            .map_err(invalid)?,
        None => SignedPublicKey::from_bytes_many(input)
            .map_err(invalid)?
            .collect::<std::result::Result<_, _>>()
            .map_err(invalid)?,
    };
    let mut out = Vec::new();
    for k in keys {
        k.verify_bindings().map_err(invalid)?;
        out.push(PublicKey(k));
    }
    if out.is_empty() {
        return Err(PgpError::Invalid("no public key found".into()));
    }
    Ok(out)
}

fn invalid(e: pgp::errors::Error) -> PgpError {
    PgpError::Invalid(format!("not a usable OpenPGP key: {e}"))
}

impl PublicKey {
    pub fn from_bytes(data: &[u8]) -> Result<Self> {
        parse_public_keys(data)?
            .into_iter()
            .next()
            .ok_or_else(|| PgpError::Invalid("no public key found".into()))
    }

    pub fn fingerprint(&self) -> String {
        hex(&self.0.primary_key.fingerprint())
    }

    pub fn info(&self) -> KeyInfo {
        describe(&self.0, false)
    }

    /// ASCII-armored, for export.
    pub fn armored(&self) -> String {
        self.0
            .to_armored_string(Default::default())
            .unwrap_or_default()
    }

    /// The binary key (Autocrypt `keydata`, the store).
    pub fn to_bytes(&self) -> Vec<u8> {
        self.0.to_bytes().unwrap_or_default()
    }

    /// Does this key (primary or a subkey) have this fingerprint?
    pub fn has_fingerprint(&self, fp: &str) -> bool {
        self.fingerprint().eq_ignore_ascii_case(fp)
            || self
                .0
                .public_subkeys
                .iter()
                .any(|s| hex(&s.key.fingerprint()).eq_ignore_ascii_case(fp))
    }

    /// Key ids (last 8 bytes of the fingerprint, v4) of primary and subkeys.
    pub(crate) fn has_key_id(&self, id: &pgp::types::KeyId) -> bool {
        self.0.primary_key.legacy_key_id() == *id
            || self
                .0
                .public_subkeys
                .iter()
                .any(|s| s.key.legacy_key_id() == *id)
    }

    /// The subkeys (or the primary key) that may encrypt, valid now.
    pub(crate) fn encryption_keys(&self) -> Vec<&SignedPublicSubKey> {
        encryption_subkeys(&self.0.public_subkeys)
    }

    /// Can mail be encrypted to it (valid, not revoked, an encryption key)?
    pub fn usable_for_encryption(&self) -> bool {
        let info = self.info();
        !info.revoked && info.expires.is_none_or(|e| e > now()) && info.can_encrypt
    }
}

fn encryption_subkeys(subkeys: &[SignedPublicSubKey]) -> Vec<&SignedPublicSubKey> {
    let t = now();
    subkeys
        .iter()
        .filter(|s| {
            let Some(sig) = s.signatures.iter().max_by_key(|g| g.created()) else {
                return false;
            };
            let flags = sig.key_flags();
            let created = i64::from(s.key.created_at().as_secs());
            let alive = sig
                .key_expiration_time()
                .filter(|d| d.as_secs() > 0)
                .is_none_or(|d| created + i64::from(d.as_secs()) > t);
            (flags.encrypt_comms() || flags.encrypt_storage())
                && alive
                && s.key.algorithm().can_encrypt()
        })
        .collect()
}

/// Key flags and expiry of the primary key, from its newest user id self-signature.
fn primary_sig(details: &pgp::composed::SignedKeyDetails) -> Option<&pgp::packet::Signature> {
    details
        .users
        .iter()
        .flat_map(|u| u.signatures.iter())
        .chain(details.direct_signatures.iter())
        .max_by_key(|s| (s.is_primary(), s.created()))
}

fn describe(key: &SignedPublicKey, _secret: bool) -> KeyInfo {
    let primary = &key.primary_key;
    let user_ids: Vec<String> = key
        .details
        .users
        .iter()
        .map(|u| String::from_utf8_lossy(u.id.id()).into_owned())
        .collect();
    let mut emails: Vec<String> = user_ids
        .iter()
        .filter_map(|u| email_of_user_id(u))
        .collect();
    emails.dedup();
    let created = i64::from(primary.created_at().as_secs());
    let sig = primary_sig(&key.details);
    let expires = sig
        .and_then(|s| s.key_expiration_time())
        .filter(|d| d.as_secs() > 0)
        .map(|d| created + i64::from(d.as_secs()));
    let primary_flags = sig.map(|s| s.key_flags()).unwrap_or_default();
    let primary_can_encrypt = primary_flags.encrypt_comms() && primary.algorithm().can_encrypt();
    let signing_sub = key.public_subkeys.iter().any(|s| {
        s.signatures
            .iter()
            .max_by_key(|g| g.created())
            .is_some_and(|g| g.key_flags().sign())
    });
    KeyInfo {
        fingerprint: hex(&primary.fingerprint()),
        user_ids,
        emails,
        algorithm: algorithm_name(primary.algorithm(), primary.public_params()),
        created,
        expires,
        revoked: !key.details.revocation_signatures.is_empty(),
        can_encrypt: primary_can_encrypt || !encryption_subkeys(&key.public_subkeys).is_empty(),
        can_sign: primary_flags.sign() || signing_sub,
    }
}

impl SecretKey {
    /// Generate a key pair for `name <email>`, protected by `passphrase` if given.
    pub fn generate(
        name: &str,
        email: &str,
        kind: KeyKind,
        passphrase: Option<&Secret>,
    ) -> Result<Self> {
        let uid = if name.trim().is_empty() {
            format!("<{}>", email.trim())
        } else {
            format!("{} <{}>", name.trim().replace(['<', '>'], ""), email.trim())
        };
        let pass = passphrase
            .filter(|p| !p.is_empty())
            .map(|p| p.expose().to_owned());
        let (primary, encryption) = match kind {
            KeyKind::Curve25519 => (
                KeyType::Ed25519Legacy,
                KeyType::ECDH(ECCCurve::Curve25519Legacy),
            ),
            KeyKind::Rsa4096 => (KeyType::Rsa(4096), KeyType::Rsa(4096)),
        };
        let mut sub = SubkeyParamsBuilder::default();
        sub.key_type(encryption)
            .can_sign(false)
            .can_encrypt(EncryptionCaps::All)
            .passphrase(pass.clone());
        let mut params = SecretKeyParamsBuilder::default();
        params
            .key_type(primary)
            .can_certify(true)
            .can_sign(true)
            .primary_user_id(uid)
            .passphrase(pass)
            .preferred_symmetric_algorithms(
                [SymmetricKeyAlgorithm::AES256, SymmetricKeyAlgorithm::AES128]
                    .into_iter()
                    .collect(),
            )
            .preferred_hash_algorithms(
                [HashAlgorithm::Sha256, HashAlgorithm::Sha512]
                    .into_iter()
                    .collect(),
            )
            .preferred_compression_algorithms(
                [CompressionAlgorithm::ZLIB, CompressionAlgorithm::ZIP]
                    .into_iter()
                    .collect(),
            )
            .subkeys(vec![
                sub.build().map_err(|e| PgpError::Internal(e.to_string()))?,
            ]);
        let key = params
            .build()
            .map_err(|e| PgpError::Internal(e.to_string()))?
            .generate(rand::thread_rng())
            .map_err(|e| PgpError::Internal(format!("generating the key failed: {e}")))?;
        Ok(Self(key))
    }

    /// Parse an armored (or binary) private key. With `passphrase`, check
    /// that it unlocks the key (wrong passphrase → [`PgpError::BadPassphrase`]).
    pub fn parse(input: &[u8], passphrase: Option<&Secret>) -> Result<Self> {
        if input.len() > MAX_KEY_BYTES {
            return Err(PgpError::Invalid("that key is too large".into()));
        }
        let key = match std::str::from_utf8(input)
            .ok()
            .filter(|t| t.contains("-----BEGIN PGP"))
        {
            Some(t) => SignedSecretKey::from_string(t).map(|(k, _)| k),
            None => SignedSecretKey::from_bytes(input),
        }
        .map_err(|e| PgpError::Invalid(format!("not a usable OpenPGP private key: {e}")))?;
        key.verify_bindings().map_err(invalid)?;
        let key = Self(key);
        if key.is_protected()
            && let Some(p) = passphrase
        {
            key.check_passphrase(p)?;
        }
        Ok(key)
    }

    pub fn fingerprint(&self) -> String {
        hex(&self.0.primary_key.fingerprint())
    }

    pub fn public(&self) -> PublicKey {
        PublicKey(self.0.to_public_key())
    }

    pub fn info(&self) -> KeyInfo {
        describe(&self.0.to_public_key(), true)
    }

    /// Does any secret part need a passphrase?
    pub fn is_protected(&self) -> bool {
        use pgp::types::SecretParams;
        matches!(
            self.0.primary_key.secret_params(),
            SecretParams::Encrypted(_)
        ) || self
            .0
            .secret_subkeys
            .iter()
            .any(|s| matches!(s.key.secret_params(), SecretParams::Encrypted(_)))
    }

    /// Fails with [`PgpError::BadPassphrase`] unless `pass` unlocks the key.
    pub fn check_passphrase(&self, pass: &Secret) -> Result<()> {
        let pw = Password::from(pass.expose());
        let ok = self
            .0
            .primary_key
            .unlock(&pw, |_, _| Ok(()))
            .is_ok_and(|r| r.is_ok());
        if ok {
            Ok(())
        } else {
            Err(PgpError::BadPassphrase)
        }
    }

    /// The binary transferable secret key (what goes into the keyring).
    pub fn to_bytes(&self) -> Vec<u8> {
        self.0.to_bytes().unwrap_or_default()
    }

    /// The key as stored in the keyring: base64 of the binary key (still
    /// passphrase-protected if it is).
    pub fn to_storage(&self) -> Secret {
        use base64::Engine as _;
        Secret::new(base64::engine::general_purpose::STANDARD.encode(self.to_bytes()))
    }

    pub fn from_storage(stored: &Secret) -> Result<Self> {
        use base64::Engine as _;
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(stored.expose().trim())
            .map_err(|_| PgpError::Invalid("the stored key is damaged".into()))?;
        Self::parse(&bytes, None)
    }

    /// ASCII-armored private key (for a backup the user asked for).
    pub fn armored(&self) -> Secret {
        Secret::new(
            self.0
                .to_armored_string(Default::default())
                .unwrap_or_default(),
        )
    }

    /// Does the primary key carry the sign flag (else a signing subkey signs)?
    pub(crate) fn primary_signs(&self) -> bool {
        primary_sig(&self.0.details).is_some_and(|s| s.key_flags().sign())
    }
}

pub(crate) fn password(p: Option<&Secret>) -> Password {
    p.map(|s| Password::from(s.expose()))
        .unwrap_or_else(Password::empty)
}
