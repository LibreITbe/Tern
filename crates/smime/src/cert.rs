//! Certificates (X.509) and an own identity (certificate + chain + RSA key).

use der::{Decode, Encode};
use rsa::{RsaPrivateKey, RsaPublicKey};
use sha2::{Digest, Sha256};
use x509_cert::ext::pkix::{SubjectAltName, name::GeneralName};

use crate::{Result, SmimeError, malformed};

const OID_EMAIL_ADDRESS: &str = "1.2.840.113549.1.9.1";
const OID_COMMON_NAME: &str = "2.5.4.3";
const OID_ORGANIZATION: &str = "2.5.4.10";
const OID_SAN: &str = "2.5.29.17";
const OID_SKI: &str = "2.5.29.14";
const OID_KEY_USAGE: &str = "2.5.29.15";
const OID_EXT_KEY_USAGE: &str = "2.5.29.37";
const OID_BASIC_CONSTRAINTS: &str = "2.5.29.19";
const OID_EMAIL_PROTECTION: &str = "1.3.6.1.5.5.7.3.4";
const OID_ANY_EKU: &str = "2.5.29.37.0";

/// One X.509 certificate, kept as DER with the parsed form beside it.
#[derive(Clone)]
pub struct Certificate {
    der: Vec<u8>,
    pub(crate) parsed: x509_cert::Certificate,
}

impl std::fmt::Debug for Certificate {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Certificate")
            .field("subject", &self.subject_name())
            .field("fingerprint", &self.fingerprint())
            .finish()
    }
}

impl PartialEq for Certificate {
    fn eq(&self, other: &Self) -> bool {
        self.der == other.der
    }
}
impl Eq for Certificate {}

/// The text of a directory string (UTF8String, PrintableString, IA5String, …).
fn text_of(value: &der::Any) -> Option<String> {
    String::from_utf8(value.value().to_vec())
        .ok()
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty())
}

fn name_part(name: &x509_cert::name::Name, oid: &str) -> Option<String> {
    name.0
        .iter()
        .flat_map(|rdn| rdn.0.iter())
        .find(|atv| atv.oid.to_string() == oid)
        .and_then(|atv| text_of(&atv.value))
}

impl Certificate {
    pub fn from_der(der: &[u8]) -> Result<Self> {
        let parsed = x509_cert::Certificate::from_der(der).map_err(malformed)?;
        Ok(Self {
            der: der.to_vec(),
            parsed,
        })
    }

    pub(crate) fn from_parsed(parsed: x509_cert::Certificate) -> Result<Self> {
        let der = parsed.to_der().map_err(malformed)?;
        Ok(Self { der, parsed })
    }

    pub fn der(&self) -> &[u8] {
        &self.der
    }

    /// SHA-256 of the DER, upper-case hex.
    pub fn fingerprint(&self) -> String {
        Sha256::digest(&self.der)
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect()
    }

    fn extension(&self, oid: &str) -> Option<&x509_cert::ext::Extension> {
        self.parsed
            .tbs_certificate
            .extensions
            .as_ref()?
            .iter()
            .find(|e| e.extn_id.to_string() == oid)
    }

    /// The addresses the certificate is for (subjectAltName, else the subject's
    /// emailAddress), lower-cased.
    pub fn emails(&self) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        if let Some(ext) = self.extension(OID_SAN)
            && let Ok(san) = SubjectAltName::from_der(ext.extn_value.as_bytes())
        {
            for n in san.0 {
                if let GeneralName::Rfc822Name(a) = n {
                    out.push(a.to_string().to_lowercase());
                }
            }
        }
        if out.is_empty()
            && let Some(e) = name_part(&self.parsed.tbs_certificate.subject, OID_EMAIL_ADDRESS)
        {
            out.push(e.to_lowercase());
        }
        out.dedup();
        out
    }

    /// The subject's common name (else its first address).
    pub fn subject_name(&self) -> String {
        name_part(&self.parsed.tbs_certificate.subject, OID_COMMON_NAME)
            .or_else(|| self.emails().into_iter().next())
            .unwrap_or_default()
    }

    /// Who issued it: the issuer's organization, else its common name.
    pub fn issuer_name(&self) -> String {
        let issuer = &self.parsed.tbs_certificate.issuer;
        name_part(issuer, OID_ORGANIZATION)
            .or_else(|| name_part(issuer, OID_COMMON_NAME))
            .unwrap_or_default()
    }

    /// Validity as unix seconds (not before, not after).
    pub fn validity(&self) -> (i64, i64) {
        let v = &self.parsed.tbs_certificate.validity;
        (
            v.not_before.to_unix_duration().as_secs() as i64,
            v.not_after.to_unix_duration().as_secs() as i64,
        )
    }

    pub fn is_ca(&self) -> bool {
        self.extension(OID_BASIC_CONSTRAINTS)
            .and_then(|e| {
                x509_cert::ext::pkix::BasicConstraints::from_der(e.extn_value.as_bytes()).ok()
            })
            .is_some_and(|b| b.ca)
    }

    /// Meant for mail: no extended key usage, or one listing email protection.
    pub fn for_email(&self) -> bool {
        match self.extension(OID_EXT_KEY_USAGE) {
            None => true,
            Some(e) => x509_cert::ext::pkix::ExtendedKeyUsage::from_der(e.extn_value.as_bytes())
                .map(|u| {
                    u.0.iter().any(|o| {
                        [OID_EMAIL_PROTECTION, OID_ANY_EKU].contains(&o.to_string().as_str())
                    })
                })
                .unwrap_or(false),
        }
    }

    /// Key usage bits allow (signing, encrypting); no extension allows both.
    pub fn usage(&self) -> (bool, bool) {
        use x509_cert::ext::pkix::KeyUsages;
        match self
            .extension(OID_KEY_USAGE)
            .and_then(|e| x509_cert::ext::pkix::KeyUsage::from_der(e.extn_value.as_bytes()).ok())
        {
            None => (true, true),
            Some(k) => (
                k.0.contains(KeyUsages::DigitalSignature)
                    || k.0.contains(KeyUsages::NonRepudiation),
                k.0.contains(KeyUsages::KeyEncipherment),
            ),
        }
    }

    pub(crate) fn subject_key_id(&self) -> Option<Vec<u8>> {
        let e = self.extension(OID_SKI)?;
        x509_cert::ext::pkix::SubjectKeyIdentifier::from_der(e.extn_value.as_bytes())
            .ok()
            .map(|s| s.0.as_bytes().to_vec())
    }

    pub(crate) fn rsa_public_key(&self) -> Result<RsaPublicKey> {
        use pkcs8::DecodePublicKey;
        let spki = &self.parsed.tbs_certificate.subject_public_key_info;
        if spki.algorithm.oid.to_string() != "1.2.840.113549.1.1.1" {
            return Err(SmimeError::Unsupported(
                "only RSA certificates are supported".into(),
            ));
        }
        let der = spki.to_der().map_err(malformed)?;
        RsaPublicKey::from_public_key_der(&der).map_err(malformed)
    }

    /// Issuer and serial number, as CMS identifies a certificate.
    pub(crate) fn issuer_and_serial(&self) -> cms::cert::IssuerAndSerialNumber {
        cms::cert::IssuerAndSerialNumber {
            issuer: self.parsed.tbs_certificate.issuer.clone(),
            serial_number: self.parsed.tbs_certificate.serial_number.clone(),
        }
    }

    /// PEM text (for export).
    pub fn to_pem(&self) -> String {
        use base64::Engine;
        let b64 = base64::engine::general_purpose::STANDARD.encode(&self.der);
        let mut out = String::from("-----BEGIN CERTIFICATE-----\n");
        for chunk in b64.as_bytes().chunks(64) {
            out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
            out.push('\n');
        }
        out.push_str("-----END CERTIFICATE-----\n");
        out
    }
}

/// Certificates from a file: DER, or one or more PEM blocks.
pub fn parse_certificates(data: &[u8]) -> Result<Vec<Certificate>> {
    use base64::Engine;
    let text = String::from_utf8_lossy(data);
    if text.contains("-----BEGIN CERTIFICATE-----") {
        let mut out = Vec::new();
        for block in text.split("-----BEGIN CERTIFICATE-----").skip(1) {
            let body = block
                .split("-----END CERTIFICATE-----")
                .next()
                .unwrap_or("");
            let b64: String = body.chars().filter(|c| !c.is_whitespace()).collect();
            let der = base64::engine::general_purpose::STANDARD
                .decode(b64)
                .map_err(malformed)?;
            out.push(Certificate::from_der(&der)?);
        }
        return Ok(out);
    }
    Ok(vec![Certificate::from_der(data)?])
}

/// An own certificate with its private key and the chain that came with it.
#[derive(Clone)]
pub struct Identity {
    pub certificate: Certificate,
    /// Intermediate (and root) certificates, sent along with signatures.
    pub chain: Vec<Certificate>,
    pub(crate) key: RsaPrivateKey,
}

impl std::fmt::Debug for Identity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Identity")
            .field("certificate", &self.certificate)
            .field("chain", &self.chain.len())
            .finish_non_exhaustive()
    }
}

impl Identity {
    /// From the stored parts: certificate DER, chain DERs, PKCS#8 key DER.
    pub fn from_parts(cert: &[u8], chain: &[Vec<u8>], pkcs8: &[u8]) -> Result<Self> {
        use pkcs8::DecodePrivateKey;
        let certificate = Certificate::from_der(cert)?;
        let key = RsaPrivateKey::from_pkcs8_der(pkcs8).map_err(malformed)?;
        let chain = chain
            .iter()
            .map(|c| Certificate::from_der(c))
            .collect::<Result<Vec<_>>>()?;
        let id = Self {
            certificate,
            chain,
            key,
        };
        id.check_pair()?;
        Ok(id)
    }

    /// The private key as PKCS#8 DER (for the keyring).
    pub fn key_pkcs8(&self) -> Result<Vec<u8>> {
        use pkcs8::EncodePrivateKey;
        Ok(self
            .key
            .to_pkcs8_der()
            .map_err(|e| SmimeError::Failed(e.to_string()))?
            .as_bytes()
            .to_vec())
    }

    fn check_pair(&self) -> Result<()> {
        let public = self.certificate.rsa_public_key()?;
        if RsaPublicKey::from(&self.key) != public {
            return Err(SmimeError::Malformed(
                "the private key doesn't belong to the certificate".into(),
            ));
        }
        Ok(())
    }
}

/// Import a .p12 / .pfx file: the first certificate that has a private key, and
/// the rest of its chain.
pub fn import_p12(data: &[u8], password: &str) -> Result<Identity> {
    use pkcs8::DecodePrivateKey;
    let store = p12_keystore::KeyStore::from_pkcs12(data, password).map_err(|e| {
        let m = e.to_string().to_lowercase();
        if m.contains("mac") || m.contains("password") || m.contains("decrypt") {
            SmimeError::BadPassword
        } else {
            SmimeError::Malformed(e.to_string())
        }
    })?;
    let (_, chain) = store
        .private_key_chain()
        .ok_or_else(|| SmimeError::Malformed("the file holds no private key".into()))?;
    let key = RsaPrivateKey::from_pkcs8_der(chain.key())
        .map_err(|_| SmimeError::Unsupported("only RSA keys are supported".into()))?;
    let mut certs = chain
        .chain()
        .iter()
        .map(|c| Certificate::from_der(c.as_der()))
        .collect::<Result<Vec<_>>>()?;
    if certs.is_empty() {
        return Err(SmimeError::Malformed(
            "the file holds no certificate".into(),
        ));
    }
    // The certificate that matches the key goes first, whatever the file's order.
    let public = RsaPublicKey::from(&key);
    let at = certs
        .iter()
        .position(|c| c.rsa_public_key().is_ok_and(|p| p == public))
        .ok_or_else(|| {
            SmimeError::Malformed("no certificate in the file matches its key".into())
        })?;
    let certificate = certs.remove(at);
    Ok(Identity {
        certificate,
        chain: certs,
        key,
    })
}
