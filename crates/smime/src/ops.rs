//! CMS: detached signatures, signed messages, enveloped (encrypted) messages,
//! and checking a signer's certificate chain.

use cms::cert::CertificateChoices;
use cms::content_info::ContentInfo;
use cms::enveloped_data::{EnvelopedData, RecipientIdentifier, RecipientInfo};
use cms::signed_data::{EncapsulatedContentInfo, SignedData, SignerIdentifier};
use der::asn1::OctetString;
use der::oid::ObjectIdentifier;
use der::{Decode, Encode};
use rsa::Pkcs1v15Encrypt;
use spki::AlgorithmIdentifierOwned;

use crate::cert::{Certificate, Identity};
use crate::{Result, SmimeError, ber, malformed};

const ID_DATA: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.7.1");
const ID_SIGNED_DATA: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.7.2");
const ID_ENVELOPED_DATA: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.7.3");
const ID_MESSAGE_DIGEST: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.9.4");
const ID_SHA1: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.3.14.3.2.26");
const ID_SHA256: ObjectIdentifier = ObjectIdentifier::new_unwrap("2.16.840.1.101.3.4.2.1");
const ID_SHA384: ObjectIdentifier = ObjectIdentifier::new_unwrap("2.16.840.1.101.3.4.2.2");
const ID_SHA512: ObjectIdentifier = ObjectIdentifier::new_unwrap("2.16.840.1.101.3.4.2.3");
const RSA_ENCRYPTION: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.1.1");
const RSAES_OAEP: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.1.7");
const AES128_CBC: ObjectIdentifier = ObjectIdentifier::new_unwrap("2.16.840.1.101.3.4.1.2");
const AES192_CBC: ObjectIdentifier = ObjectIdentifier::new_unwrap("2.16.840.1.101.3.4.1.22");
const AES256_CBC: ObjectIdentifier = ObjectIdentifier::new_unwrap("2.16.840.1.101.3.4.1.42");
const DES_EDE3_CBC: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.3.7");
/// id-kp-emailProtection (1.3.6.1.5.5.7.3.4), as webpki wants it (contents only).
const EKU_EMAIL: &[u8] = &[0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x04];

fn failed(e: impl std::fmt::Display) -> SmimeError {
    SmimeError::Failed(e.to_string())
}

fn content_info(data: &[u8]) -> Result<ContentInfo> {
    let der = ber::to_der(data)?;
    ContentInfo::from_der(&der).map_err(malformed)
}

fn digest(alg: &ObjectIdentifier, data: &[u8]) -> Result<Vec<u8>> {
    use sha2::Digest;
    Ok(match *alg {
        ID_SHA1 => sha1::Sha1::digest(data).to_vec(),
        ID_SHA256 => sha2::Sha256::digest(data).to_vec(),
        ID_SHA384 => sha2::Sha384::digest(data).to_vec(),
        ID_SHA512 => sha2::Sha512::digest(data).to_vec(),
        other => return Err(SmimeError::Unsupported(format!("digest {other}"))),
    })
}

/// A detached signature (CMS SignedData, DER) over `content`, the exact bytes of
/// the signed MIME entity (canonical CRLF). The chain goes along.
pub fn sign(content: &[u8], id: &Identity) -> Result<Vec<u8>> {
    use cms::builder::{SignedDataBuilder, SignerInfoBuilder, create_signing_time_attribute};
    let message_digest = digest(&ID_SHA256, content)?;
    let encap = EncapsulatedContentInfo {
        econtent_type: ID_DATA,
        econtent: None,
    };
    let signer = rsa::pkcs1v15::SigningKey::<sha2::Sha256>::new(id.key.clone());
    let digest_alg = AlgorithmIdentifierOwned {
        oid: ID_SHA256,
        parameters: None,
    };
    let sid = SignerIdentifier::IssuerAndSerialNumber(id.certificate.issuer_and_serial());
    let mut info = SignerInfoBuilder::new(
        &signer,
        sid,
        digest_alg.clone(),
        &encap,
        Some(&message_digest),
    )
    .map_err(failed)?;
    info.add_signed_attribute(create_signing_time_attribute().map_err(failed)?)
        .map_err(failed)?;
    let mut builder = SignedDataBuilder::new(&encap);
    builder.add_digest_algorithm(digest_alg).map_err(failed)?;
    for c in std::iter::once(&id.certificate).chain(id.chain.iter()) {
        builder
            .add_certificate(CertificateChoices::Certificate(c.parsed.clone()))
            .map_err(failed)?;
    }
    builder
        .add_signer_info::<_, rsa::pkcs1v15::Signature>(info)
        .map_err(failed)?;
    builder.build().map_err(failed)?.to_der().map_err(failed)
}

/// What a signature check found.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Verified {
    /// The signature matches the content and the signer's certificate.
    pub good: bool,
    /// The signer's certificate (when the message carries it).
    pub signer: Option<Certificate>,
    /// Every certificate in the message (to build the chain, and to keep the
    /// sender's for encrypting to them later).
    pub certificates: Vec<Certificate>,
    /// The signed content of an opaque signed message (`smime-type=signed-data`).
    pub content: Option<Vec<u8>>,
}

fn signer_matches(sid: &SignerIdentifier, cert: &Certificate) -> bool {
    match sid {
        SignerIdentifier::IssuerAndSerialNumber(is) => {
            let mine = cert.issuer_and_serial();
            is.issuer == mine.issuer && is.serial_number == mine.serial_number
        }
        SignerIdentifier::SubjectKeyIdentifier(ski) => {
            cert.subject_key_id().as_deref() == Some(ski.0.as_bytes())
        }
    }
}

fn check_rsa(cert: &Certificate, digest_alg: &ObjectIdentifier, signed: &[u8], sig: &[u8]) -> bool {
    use rsa::signature::Verifier;
    let Ok(key) = cert.rsa_public_key() else {
        return false;
    };
    let Ok(sig) = rsa::pkcs1v15::Signature::try_from(sig) else {
        return false;
    };
    match *digest_alg {
        ID_SHA1 => rsa::pkcs1v15::VerifyingKey::<sha1::Sha1>::new(key)
            .verify(signed, &sig)
            .is_ok(),
        ID_SHA256 => rsa::pkcs1v15::VerifyingKey::<sha2::Sha256>::new(key)
            .verify(signed, &sig)
            .is_ok(),
        ID_SHA384 => rsa::pkcs1v15::VerifyingKey::<sha2::Sha384>::new(key)
            .verify(signed, &sig)
            .is_ok(),
        ID_SHA512 => rsa::pkcs1v15::VerifyingKey::<sha2::Sha512>::new(key)
            .verify(signed, &sig)
            .is_ok(),
        _ => false,
    }
}

/// Check a signature: `signature` is the CMS SignedData (a detached .p7s with
/// `content` = the signed entity's exact bytes, or an opaque .p7m with
/// `content` = None).
pub fn verify(signature: &[u8], content: Option<&[u8]>) -> Result<Verified> {
    let ci = content_info(signature)?;
    if ci.content_type != ID_SIGNED_DATA {
        return Err(SmimeError::Malformed("not a signed message".into()));
    }
    let sd: SignedData = ci.content.decode_as().map_err(malformed)?;
    let certificates: Vec<Certificate> = sd
        .certificates
        .iter()
        .flat_map(|set| set.0.iter())
        .filter_map(|c| match c {
            CertificateChoices::Certificate(c) => Certificate::from_parsed(c.clone()).ok(),
            _ => None,
        })
        .collect();
    let opaque = sd
        .encap_content_info
        .econtent
        .as_ref()
        .and_then(|any| OctetString::from_der(&any.to_der().ok()?).ok())
        .map(|o| o.as_bytes().to_vec());
    let data = match (content, &opaque) {
        (Some(c), _) => c.to_vec(),
        (None, Some(o)) => o.clone(),
        (None, None) => {
            return Err(SmimeError::Malformed(
                "the signed content is missing".into(),
            ));
        }
    };
    let info = sd
        .signer_infos
        .0
        .iter()
        .next()
        .ok_or_else(|| SmimeError::Malformed("no signer".into()))?;
    let signer = certificates
        .iter()
        .find(|c| signer_matches(&info.sid, c))
        .cloned();
    let digest_alg = info.digest_alg.oid;
    let good = match (&signer, &info.signed_attrs) {
        (Some(cert), Some(attrs)) => {
            let expected = digest(&digest_alg, &data)?;
            let stated = attrs
                .iter()
                .find(|a| a.oid == ID_MESSAGE_DIGEST)
                .and_then(|a| a.values.iter().next())
                .and_then(|v| OctetString::from_der(&v.to_der().ok()?).ok());
            let signed_attrs = attrs.to_der().map_err(malformed)?;
            stated.is_some_and(|s| s.as_bytes() == expected.as_slice())
                && check_rsa(cert, &digest_alg, &signed_attrs, info.signature.as_bytes())
        }
        // No signed attributes: the signature is over the content itself.
        (Some(cert), None) => check_rsa(cert, &digest_alg, &data, info.signature.as_bytes()),
        (None, _) => false,
    };
    Ok(Verified {
        good,
        signer,
        certificates,
        content: opaque,
    })
}

/// Whether a signer's certificate leads to a trusted root.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Trust {
    /// Valid now, for email, issued under one of the trust anchors.
    Trusted,
    /// Expired or not yet valid.
    Expired,
    /// Not under a known authority (self-made, or a chain we can't complete).
    Unknown(String),
}

/// Check `signer` against `roots` (DER trust anchors), with `others` as possible
/// intermediates, at `now` (unix seconds).
pub fn check_chain(
    signer: &Certificate,
    others: &[Certificate],
    roots: &[Vec<u8>],
    now: i64,
) -> Trust {
    use rustls_pki_types::{CertificateDer, UnixTime};
    let (from, until) = signer.validity();
    if now < from || now > until {
        return Trust::Expired;
    }
    let ders: Vec<CertificateDer<'_>> = roots
        .iter()
        .map(|r| CertificateDer::from(r.as_slice()))
        .collect();
    let anchors: Vec<_> = ders
        .iter()
        .filter_map(|d| webpki::anchor_from_trusted_cert(d).ok())
        .collect();
    let intermediates: Vec<CertificateDer<'_>> = others
        .iter()
        .filter(|c| c.der() != signer.der())
        .map(|c| CertificateDer::from(c.der()))
        .collect();
    let leaf = CertificateDer::from(signer.der());
    let ee = match webpki::EndEntityCert::try_from(&leaf) {
        Ok(e) => e,
        Err(e) => return Trust::Unknown(format!("{e:?}")),
    };
    let time = UnixTime::since_unix_epoch(std::time::Duration::from_secs(now.max(0) as u64));
    match ee.verify_for_usage(
        webpki::ALL_VERIFICATION_ALGS,
        &anchors,
        &intermediates,
        time,
        webpki::KeyUsage::required_if_present(EKU_EMAIL),
        None,
        None,
    ) {
        Ok(_) => Trust::Trusted,
        Err(webpki::Error::CertExpired { .. } | webpki::Error::CertNotValidYet { .. }) => {
            Trust::Expired
        }
        Err(e) => Trust::Unknown(format!("{e:?}")),
    }
}

/// Encrypt `content` (a MIME entity) for `recipients` (include your own
/// certificate to read it back): CMS EnvelopedData, DER.
pub fn encrypt(content: &[u8], recipients: &[&Certificate]) -> Result<Vec<u8>> {
    use cms::builder::{
        ContentEncryptionAlgorithm, EnvelopedDataBuilder, KeyEncryptionInfo,
        KeyTransRecipientInfoBuilder,
    };
    if recipients.is_empty() {
        return Err(SmimeError::Failed("no recipients".into()));
    }
    let mut rng = rand::rngs::OsRng;
    let keys = recipients
        .iter()
        .map(|c| Ok((c.issuer_and_serial(), c.rsa_public_key()?)))
        .collect::<Result<Vec<_>>>()?;
    let mut rngs: Vec<rand::rngs::OsRng> = keys.iter().map(|_| rand::rngs::OsRng).collect();
    let mut builder =
        EnvelopedDataBuilder::new(None, content, ContentEncryptionAlgorithm::Aes256Cbc, None)
            .map_err(failed)?;
    for ((ias, key), r) in keys.into_iter().zip(rngs.iter_mut()) {
        let ri = KeyTransRecipientInfoBuilder::new(
            RecipientIdentifier::IssuerAndSerialNumber(ias),
            KeyEncryptionInfo::Rsa(key),
            r,
        )
        .map_err(failed)?;
        builder.add_recipient_info(ri).map_err(failed)?;
    }
    let ed = builder.build_with_rng(&mut rng).map_err(failed)?;
    let ci = ContentInfo {
        content_type: ID_ENVELOPED_DATA,
        content: der::Any::encode_from(&ed).map_err(failed)?,
    };
    ci.to_der().map_err(failed)
}

fn recipient_is(rid: &RecipientIdentifier, cert: &Certificate) -> bool {
    match rid {
        RecipientIdentifier::IssuerAndSerialNumber(is) => {
            let mine = cert.issuer_and_serial();
            is.issuer == mine.issuer && is.serial_number == mine.serial_number
        }
        RecipientIdentifier::SubjectKeyIdentifier(ski) => {
            cert.subject_key_id().as_deref() == Some(ski.0.as_bytes())
        }
    }
}

/// The content-encryption key, unwrapped with our RSA key.
fn unwrap_key(id: &Identity, alg: &AlgorithmIdentifierOwned, encrypted: &[u8]) -> Result<Vec<u8>> {
    match alg.oid {
        RSA_ENCRYPTION => id.key.decrypt(Pkcs1v15Encrypt, encrypted).map_err(failed),
        RSAES_OAEP => {
            // Parameters name the hash (default SHA-1); MGF1 uses the same here.
            let params = alg
                .parameters
                .as_ref()
                .map(|p| p.to_der())
                .transpose()
                .map_err(malformed)?;
            let sha256 = params.is_some_and(|p| {
                let needle = ID_SHA256.as_bytes();
                p.windows(needle.len()).any(|w| w == needle)
            });
            if sha256 {
                id.key
                    .decrypt(rsa::Oaep::new::<sha2::Sha256>(), encrypted)
                    .map_err(failed)
            } else {
                id.key
                    .decrypt(rsa::Oaep::new::<sha1::Sha1>(), encrypted)
                    .map_err(failed)
            }
        }
        other => Err(SmimeError::Unsupported(format!("key transport {other}"))),
    }
}

fn decrypt_content(alg: &AlgorithmIdentifierOwned, key: &[u8], data: &[u8]) -> Result<Vec<u8>> {
    use cbc::cipher::{BlockDecryptMut, KeyIvInit, block_padding::Pkcs7};
    let iv = alg
        .parameters
        .as_ref()
        .and_then(|p| OctetString::from_der(&p.to_der().ok()?).ok())
        .ok_or_else(|| SmimeError::Malformed("missing IV".into()))?;
    let iv = iv.as_bytes();
    let bad = |_| SmimeError::Failed("wrong key or damaged message".into());
    macro_rules! run {
        ($cipher:ty) => {
            cbc::Decryptor::<$cipher>::new_from_slices(key, iv)
                .map_err(|e| SmimeError::Malformed(e.to_string()))?
                .decrypt_padded_vec_mut::<Pkcs7>(data)
                .map_err(bad)
        };
    }
    match alg.oid {
        AES128_CBC => run!(aes::Aes128),
        AES192_CBC => run!(aes::Aes192),
        AES256_CBC => run!(aes::Aes256),
        DES_EDE3_CBC => run!(des::TdesEde3),
        other => Err(SmimeError::Unsupported(format!("cipher {other}"))),
    }
}

/// Decrypt a CMS EnvelopedData (DER or BER) with our identity: the inner MIME entity.
pub fn decrypt(message: &[u8], id: &Identity) -> Result<Vec<u8>> {
    let ci = content_info(message)?;
    if ci.content_type != ID_ENVELOPED_DATA {
        return Err(SmimeError::Malformed("not an encrypted message".into()));
    }
    let ed: EnvelopedData = ci.content.decode_as().map_err(malformed)?;
    let ktris: Vec<_> = ed
        .recip_infos
        .0
        .iter()
        .filter_map(|r| match r {
            RecipientInfo::Ktri(k) => Some(k),
            _ => None,
        })
        .collect();
    let ours: Vec<_> = ktris
        .iter()
        .filter(|k| recipient_is(&k.rid, &id.certificate))
        .collect();
    if ours.is_empty() {
        return Err(SmimeError::NoKey);
    }
    let eci = &ed.encrypted_content;
    let data = eci
        .encrypted_content
        .as_ref()
        .ok_or_else(|| SmimeError::Malformed("no encrypted content".into()))?;
    let mut last = SmimeError::NoKey;
    for k in ours {
        match unwrap_key(id, &k.key_enc_alg, k.enc_key.as_bytes())
            .and_then(|key| decrypt_content(&eci.content_enc_alg, &key, data.as_bytes()))
        {
            Ok(plain) => return Ok(plain),
            Err(e) => last = e,
        }
    }
    Err(last)
}
