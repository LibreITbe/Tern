//! Against fixtures made with OpenSSL 3 (`testdata/`, a throwaway test CA; see
//! its README): Tern reads what OpenSSL makes, and the other way round is
//! checked by reading our own output back here (and by hand with `openssl cms`).

use crate::*;

const CA: &[u8] = include_bytes!("testdata/ca.pem");
const ALICE: &[u8] = include_bytes!("testdata/alice.pem");
const BOB: &[u8] = include_bytes!("testdata/bob.pem");
const ALICE_P12: &[u8] = include_bytes!("testdata/alice.p12");
const ALICE_P12_LEGACY: &[u8] = include_bytes!("testdata/alice-legacy.p12");
const ENTITY: &[u8] = include_bytes!("testdata/entity.txt");

fn cert(pem: &[u8]) -> Certificate {
    parse_certificates(pem).unwrap().remove(0)
}

fn alice() -> Identity {
    import_p12(ALICE_P12, "test-pw").unwrap()
}

fn roots() -> Vec<Vec<u8>> {
    vec![cert(CA).der().to_vec()]
}

/// 2030-01-01: inside the fixtures' 20 years.
const NOW: i64 = 1_893_456_000;

#[test]
fn certificate_details() {
    let a = cert(ALICE);
    assert_eq!(a.emails(), ["alice@tern.test"]);
    assert_eq!(a.subject_name(), "Alice Test");
    assert_eq!(a.issuer_name(), "Tern Test CA");
    assert!(a.for_email());
    assert_eq!(a.usage(), (true, true));
    assert!(!a.is_ca());
    assert!(cert(CA).is_ca());
    assert_eq!(a.fingerprint().len(), 64);
    // PEM round trip.
    assert_eq!(cert(a.to_pem().as_bytes()), a);
}

#[test]
fn p12_import_modern_and_legacy() {
    let id = alice();
    assert_eq!(id.certificate, cert(ALICE));
    assert_eq!(id.chain, vec![cert(CA)]);
    let legacy = import_p12(ALICE_P12_LEGACY, "test-pw").unwrap();
    assert_eq!(legacy.certificate, cert(ALICE));
    assert_eq!(
        import_p12(ALICE_P12, "wrong").unwrap_err(),
        SmimeError::BadPassword
    );
    // Stored and restored (keyring form).
    let back = Identity::from_parts(
        id.certificate.der(),
        &[cert(CA).der().to_vec()],
        &id.key_pkcs8().unwrap(),
    )
    .unwrap();
    assert_eq!(back.certificate, id.certificate);
    // A key that isn't the certificate's is refused.
    assert!(Identity::from_parts(cert(BOB).der(), &[], &id.key_pkcs8().unwrap()).is_err());
}

#[test]
fn reads_openssl_signatures() {
    let detached = include_bytes!("testdata/signed-detached.p7s");
    let v = verify(detached, Some(ENTITY)).unwrap();
    assert!(v.good);
    assert_eq!(v.signer.as_ref().unwrap(), &cert(BOB));
    assert_eq!(v.certificates.len(), 2);
    assert_eq!(
        check_chain(v.signer.as_ref().unwrap(), &v.certificates, &roots(), NOW),
        Trust::Trusted
    );
    // One changed byte: bad.
    let mut changed = ENTITY.to_vec();
    changed[45] ^= 1;
    assert!(!verify(detached, Some(&changed)).unwrap().good);

    let opaque = include_bytes!("testdata/signed-opaque.p7m");
    let v = verify(opaque, None).unwrap();
    assert!(v.good);
    assert_eq!(v.content.as_deref(), Some(ENTITY));
}

#[test]
fn chain_needs_a_known_root_and_a_valid_time() {
    let bob = cert(BOB);
    assert!(matches!(
        check_chain(&bob, &[], &[], NOW),
        Trust::Unknown(_)
    ));
    assert_eq!(
        check_chain(&bob, &[], &roots(), 4_102_444_800 * 2),
        Trust::Expired
    );
    assert_eq!(check_chain(&bob, &[], &roots(), NOW), Trust::Trusted);
}

#[test]
fn reads_openssl_encryption() {
    let id = alice();
    for (name, data) in [
        ("aes", &include_bytes!("testdata/enc-aes.p7m")[..]),
        ("3des", &include_bytes!("testdata/enc-3des.p7m")[..]),
        ("oaep", &include_bytes!("testdata/enc-oaep.p7m")[..]),
        ("ber", &include_bytes!("testdata/enc-ber.p7m")[..]),
    ] {
        assert_eq!(decrypt(data, &id).unwrap(), ENTITY, "{name}");
    }
    assert_eq!(
        decrypt(include_bytes!("testdata/enc-bob.p7m"), &id).unwrap_err(),
        SmimeError::NoKey
    );
}

#[test]
fn own_signature_and_encryption_round_trip() {
    let id = alice();
    let sig = sign(ENTITY, &id).unwrap();
    let v = verify(&sig, Some(ENTITY)).unwrap();
    assert!(v.good);
    assert_eq!(v.signer.as_ref(), Some(&id.certificate));
    assert_eq!(
        check_chain(&id.certificate, &v.certificates, &roots(), NOW),
        Trust::Trusted
    );
    assert!(!verify(&sig, Some(b"other")).unwrap().good);

    let bob = cert(BOB);
    let enc = encrypt(ENTITY, &[&bob, &id.certificate]).unwrap();
    assert_eq!(decrypt(&enc, &id).unwrap(), ENTITY);
}

#[test]
fn smime_content_types() {
    use mime::{Kind, kind};
    assert_eq!(
        kind("application/pkcs7-signature", None, None),
        Some(Kind::Signature)
    );
    assert_eq!(
        kind("application/x-pkcs7-mime", Some("enveloped-data"), None),
        Some(Kind::Enveloped)
    );
    assert_eq!(
        kind("application/pkcs7-mime", Some("signed-data"), None),
        Some(Kind::OpaqueSigned)
    );
    assert_eq!(
        kind("application/octet-stream", None, Some("smime.p7m")),
        Some(Kind::Enveloped)
    );
    assert_eq!(
        kind("application/pkcs7-mime", Some("certs-only"), None),
        None
    );
    assert_eq!(kind("text/plain", None, None), None);
}

/// Writes our output for checking with OpenSSL by hand:
/// `TERN_SMIME_OUT=dir cargo test -p tern-smime -- --ignored export_for_openssl`
#[test]
#[ignore]
fn export_for_openssl() {
    let dir = std::env::var("TERN_SMIME_OUT").unwrap();
    let id = alice();
    let entity = b"Content-Type: text/plain; charset=utf-8\r\n\r\nHello from Tern.\r\n";
    std::fs::write(format!("{dir}/tern-entity.txt"), entity).unwrap();
    std::fs::write(format!("{dir}/tern-signed.p7s"), sign(entity, &id).unwrap()).unwrap();
    let bob = cert(BOB);
    std::fs::write(
        format!("{dir}/tern-enc.p7m"),
        encrypt(entity, &[&bob, &id.certificate]).unwrap(),
    )
    .unwrap();
    let msg = mime::signed_entity(entity, &sign(entity, &id).unwrap());
    std::fs::write(format!("{dir}/tern-signed.eml"), msg).unwrap();
}
