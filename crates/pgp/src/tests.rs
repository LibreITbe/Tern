use tern_core::{Address, Secret};

use crate::mime::{self, Entity, Envelope, Leaf, Piece};
use crate::*;

/// Keys from GnuPG 2.4 (ed25519 + cv25519); the secret one has passphrase
/// "test-pass". `gnu.msg.asc` is signed and encrypted to it by GnuPG.
const GNU_SEC: &str = include_str!("testdata/gnu.sec.asc");
const GNU_PUB: &str = include_str!("testdata/gnu.pub.asc");
const GNU_MSG: &str = include_str!("testdata/gnu.msg.asc");
const GNU_DETACHED_SIG: &str = include_str!("testdata/d.sig");
const GNU_DETACHED_DATA: &[u8] = include_bytes!("testdata/detached.txt");
const GNU_CLEARTEXT: &str = include_str!("testdata/clear.asc");
/// A message Stalwart v1.2 encrypted at rest for a test user (key `b.sec.asc`).
const STALWART_AT_REST: &[u8] = include_bytes!("testdata/atrest.eml");
const STALWART_USER_SEC: &str = include_str!("testdata/b.sec.asc");

fn pass(p: &str) -> Secret {
    Secret::new(p)
}

fn addr(email: &str) -> Address {
    Address {
        name: None,
        email: email.into(),
    }
}

#[test]
fn generated_keys_describe_themselves_and_round_trip() {
    let key = SecretKey::generate(
        "Alice Example",
        "alice@example.org",
        KeyKind::Curve25519,
        None,
    )
    .unwrap();
    let info = key.info();
    assert_eq!(info.user_ids, ["Alice Example <alice@example.org>"]);
    assert_eq!(info.emails, ["alice@example.org"]);
    assert_eq!(info.algorithm, "Ed25519");
    assert!(info.can_encrypt && info.can_sign && !info.revoked);
    assert_eq!(info.fingerprint.len(), 40);
    assert!(!key.is_protected());

    // Binary (keyring) and armored (backup) forms parse back to the same key.
    let again = SecretKey::parse(&key.to_bytes(), None).unwrap();
    assert_eq!(again.fingerprint(), key.fingerprint());
    let armored = key.armored();
    assert!(armored.expose().contains("PRIVATE KEY BLOCK"));
    assert_eq!(
        SecretKey::parse(armored.expose().as_bytes(), None)
            .unwrap()
            .fingerprint(),
        key.fingerprint()
    );

    // The public half exports and imports; secret keys aren't taken as public.
    let public = key.public();
    let exported = public.armored();
    assert!(exported.contains("PUBLIC KEY BLOCK"));
    let imported = parse_public_keys(exported.as_bytes()).unwrap();
    assert_eq!(imported[0].fingerprint(), key.fingerprint());
    assert!(imported[0].usable_for_encryption());
    assert!(parse_public_keys(armored.expose().as_bytes()).is_err());
    assert!(parse_public_keys(b"hello").is_err());
}

#[test]
fn passphrases_protect_generated_keys() {
    let key = SecretKey::generate(
        "",
        "bob@example.org",
        KeyKind::Curve25519,
        Some(&pass("s3cret")),
    )
    .unwrap();
    assert_eq!(key.info().user_ids, ["<bob@example.org>"]);
    assert!(key.is_protected());
    assert_eq!(
        key.check_passphrase(&pass("wrong")),
        Err(PgpError::BadPassphrase)
    );
    key.check_passphrase(&pass("s3cret")).unwrap();
    assert_eq!(
        SecretKey::parse(&key.to_bytes(), Some(&pass("nope"))).unwrap_err(),
        PgpError::BadPassphrase
    );

    // Signing and decrypting need it.
    let sig = sign_detached(&key, Some(&pass("s3cret")), b"data\r\n").unwrap();
    assert!(sign_detached(&key, Some(&pass("wrong")), b"data\r\n").is_err());
    let public = key.public();
    assert!(matches!(
        verify_detached(sig.as_bytes(), b"data\r\n", &[&public]),
        SigCheck::Good { .. }
    ));
}

#[test]
#[ignore = "RSA 4096 generation takes a while in debug builds"]
fn rsa_keys_work_too() {
    let key = SecretKey::generate("R", "r@example.org", KeyKind::Rsa4096, None).unwrap();
    assert_eq!(key.info().algorithm, "RSA 4096");
    let msg = encrypt(b"hi", &[&key.public()], Some((&key, None))).unwrap();
    let out = decrypt(msg.as_bytes(), &[(&key, None)], &[&key.public()]).unwrap();
    assert_eq!(out.data, b"hi");
}

#[test]
fn encrypt_decrypt_and_signatures() {
    let alice = SecretKey::generate("A", "a@example.org", KeyKind::Curve25519, None).unwrap();
    let bob =
        SecretKey::generate("B", "b@example.org", KeyKind::Curve25519, Some(&pass("pw"))).unwrap();
    let (a_pub, b_pub) = (alice.public(), bob.public());

    let armored = encrypt("héllo".as_bytes(), &[&b_pub, &a_pub], Some((&alice, None))).unwrap();
    assert!(armored.starts_with("-----BEGIN PGP MESSAGE-----"));
    let ids = recipients(armored.as_bytes());
    assert_eq!(ids.len(), 2);
    assert!(is_recipient(&bob, &ids) && is_recipient(&alice, &ids));

    // Bob reads it and knows Alice's key: good signature.
    let out = decrypt(armored.as_bytes(), &[(&bob, Some(&pass("pw")))], &[&a_pub]).unwrap();
    assert_eq!(out.data, "héllo".as_bytes());
    assert_eq!(
        out.signature,
        Some(SigCheck::Good {
            fingerprint: alice.fingerprint()
        })
    );
    // Without Alice's key the signer is unknown.
    let out = decrypt(armored.as_bytes(), &[(&bob, Some(&pass("pw")))], &[]).unwrap();
    assert!(matches!(
        out.signature,
        Some(SigCheck::UnknownKey { issuer: Some(_) })
    ));
    // Alice (encrypted to self) can read her sent copy.
    assert_eq!(
        decrypt(armored.as_bytes(), &[(&alice, None)], &[&a_pub])
            .unwrap()
            .data,
        "héllo".as_bytes()
    );
    // Someone else can't.
    let carol = SecretKey::generate("C", "c@example.org", KeyKind::Curve25519, None).unwrap();
    assert_eq!(
        decrypt(armored.as_bytes(), &[(&carol, None)], &[]).unwrap_err(),
        PgpError::NoKey
    );
    assert!(!is_recipient(&carol, &ids));

    // Detached signatures: good, tampered, unknown.
    let sig = sign_detached(&alice, None, b"line one\r\nline two\r\n").unwrap();
    assert!(matches!(
        verify_detached(sig.as_bytes(), b"line one\r\nline two\r\n", &[&b_pub, &a_pub]),
        SigCheck::Good { fingerprint } if fingerprint == alice.fingerprint()
    ));
    assert!(matches!(
        verify_detached(sig.as_bytes(), b"line one\r\nline 2\r\n", &[&a_pub]),
        SigCheck::Bad { .. }
    ));
    assert!(matches!(
        verify_detached(sig.as_bytes(), b"x", &[&b_pub]),
        SigCheck::UnknownKey { .. }
    ));
}

#[test]
fn gnupg_keys_messages_and_signatures() {
    let sec = SecretKey::parse(GNU_SEC.as_bytes(), Some(&pass("test-pass"))).unwrap();
    assert!(sec.is_protected());
    assert_eq!(
        SecretKey::parse(GNU_SEC.as_bytes(), Some(&pass("bad"))).unwrap_err(),
        PgpError::BadPassphrase
    );
    let public = parse_public_keys(GNU_PUB.as_bytes()).unwrap().remove(0);
    assert_eq!(public.fingerprint(), sec.fingerprint());
    assert_eq!(public.info().emails, ["gnu@example.org"]);

    let out = decrypt(
        GNU_MSG.as_bytes(),
        &[(&sec, Some(&pass("test-pass")))],
        &[&public],
    )
    .unwrap();
    let content = mime::read_content(&out.data);
    assert_eq!(
        content.body,
        [Piece::Text("Hallo vanuit GnuPG €\r\n".into())]
    );
    assert!(matches!(out.signature, Some(SigCheck::Good { .. })));

    assert!(matches!(
        verify_detached(GNU_DETACHED_SIG.as_bytes(), GNU_DETACHED_DATA, &[&public]),
        SigCheck::Good { .. }
    ));
    let (text, check) = verify_cleartext(GNU_CLEARTEXT, &[&public]).unwrap();
    assert!(text.contains("Clear text here") && text.contains("- dashed line"));
    assert!(matches!(check, SigCheck::Good { .. }));
    let tampered = GNU_CLEARTEXT.replace("Clear text", "Clean text");
    assert!(matches!(
        verify_cleartext(&tampered, &[&public]).unwrap().1,
        SigCheck::Bad { .. }
    ));
}

#[test]
fn stalwart_encryption_at_rest_is_readable() {
    let key = SecretKey::parse(STALWART_USER_SEC.as_bytes(), None).unwrap();
    let top = Entity::parse(STALWART_AT_REST);
    let payload = mime::encrypted_payload(&top).expect("multipart/encrypted");
    let out = decrypt(&payload, &[(&key, None)], &[]).unwrap();
    // Stalwart encrypts the original body (here a multipart/signed test message).
    let content = mime::read_content(&out.data);
    assert!(content.signed.is_some());
    match &content.body[0] {
        Piece::Text(t) => assert!(t.starts_with("Hello  \r\ntrailing space line")),
        other => panic!("unexpected {other:?}"),
    }
}

fn envelope() -> Envelope {
    Envelope {
        from: Some(Address {
            name: Some("Ålice Ex".into()),
            email: "alice@example.org".into(),
        }),
        to: vec![addr("bob@example.org"), addr("carol@example.org")],
        cc: vec![],
        subject: "Grüße, a test".into(),
        message_id: "m1@example.org".into(),
        in_reply_to: vec!["p@example.org".into()],
        references: vec!["p@example.org".into()],
        date: 1_795_694_400,
        extra: vec![("X-Test".into(), "yes".into())],
    }
}

#[test]
fn pgp_mime_signed_round_trip() {
    let alice = SecretKey::generate("A", "alice@example.org", KeyKind::Curve25519, None).unwrap();
    let text = "Hi Bob,\nFrom here on, -- dashes\n.\ntrailing space \nend";
    let entity = mime::content_entity(
        text,
        "<p>Hi <b>Bob</b></p><img src=\"cid:img1@x\">",
        &[Leaf {
            mime_type: "image/png".into(),
            name: None,
            cid: Some("img1@x".into()),
            data: vec![0x89, b'P', b'N', b'G', 0, 1, 2],
        }],
        &[Leaf {
            mime_type: "application/pdf".into(),
            name: Some("Überblick \"Q3\".pdf".into()),
            cid: None,
            data: (0..=255u8).collect(),
        }],
        None,
    );
    assert!(entity.is_ascii(), "7-bit only");
    let sig = sign_detached(&alice, None, &entity).unwrap();
    let raw = mime::message(&envelope(), &mime::signed_entity(&entity, &sig));
    let head =
        String::from_utf8_lossy(&raw[..raw.windows(4).position(|w| w == b"\r\n\r\n").unwrap()])
            .into_owned();
    assert!(head.contains("Subject: =?utf-8?B?"));
    assert!(head.contains("Date: Thu, 26 Nov 2026 12:00:00 +0000"));
    assert!(head.contains("Message-ID: <m1@example.org>"));
    assert!(head.contains("In-Reply-To: <p@example.org>"));
    assert!(head.contains("X-Test: yes"));

    let top = Entity::parse(&raw);
    assert_eq!(
        mime::decode_words(top.header("Subject").unwrap()),
        "Grüße, a test"
    );
    let (signed, signature) = mime::signed_parts(&top).unwrap();
    assert_eq!(signed, entity, "the signed bytes are found exactly");
    assert!(matches!(
        verify_detached(&signature, &signed, &[&alice.public()]),
        SigCheck::Good { .. }
    ));

    let content = mime::read_content(&raw);
    assert!(content.signed.is_some());
    assert_eq!(content.body.len(), 1);
    assert!(matches!(&content.body[0], Piece::Html(h) if h.contains("<b>Bob</b>")));
    let image = content
        .parts
        .iter()
        .find(|p| p.cid.as_deref() == Some("img1@x"))
        .unwrap();
    assert_eq!(image.data, [0x89, b'P', b'N', b'G', 0, 1, 2]);
    let pdf = content
        .parts
        .iter()
        .find(|p| p.mime_type == "application/pdf")
        .unwrap();
    assert_eq!(pdf.name.as_deref(), Some("Überblick \"Q3\".pdf"));
    assert_eq!(pdf.data, (0..=255u8).collect::<Vec<_>>());
    // The text alternative survives quoted-printable exactly.
    let alt = Entity::parse(&entity);
    let inner = alt.children();
    let alternative = inner[0].children()[0].children();
    assert_eq!(
        alternative[0].text(),
        format!("{}\r\n", text.replace('\n', "\r\n"))
    );
    let signature_part = &top.children()[1];
    assert_eq!(signature_part.file_name().as_deref(), Some("signature.asc"));
}

#[test]
fn pgp_mime_encrypted_round_trip_with_protected_subject() {
    let alice = SecretKey::generate("A", "alice@example.org", KeyKind::Curve25519, None).unwrap();
    let bob = SecretKey::generate("B", "bob@example.org", KeyKind::Curve25519, None).unwrap();
    let env = envelope();
    let entity = mime::content_entity("plain", "<p>secret</p>", &[], &[], Some(&env));
    let armored = encrypt(
        &entity,
        &[&bob.public(), &alice.public()],
        Some((&alice, None)),
    )
    .unwrap();
    let raw = mime::message(&env, &mime::encrypted_entity(&armored));
    let text = String::from_utf8_lossy(&raw);
    assert!(!text.contains("secret"));
    assert!(
        text.contains(
            "Content-Type: multipart/encrypted;\r\n protocol=\"application/pgp-encrypted\""
        )
    );

    let top = Entity::parse(&raw);
    let payload = mime::encrypted_payload(&top).unwrap();
    let out = decrypt(&payload, &[(&bob, None)], &[&alice.public()]).unwrap();
    assert!(matches!(out.signature, Some(SigCheck::Good { .. })));
    let content = mime::read_content(&out.data);
    assert_eq!(content.subject.as_deref(), Some("Grüße, a test"));
    assert_eq!(content.body, [Piece::Html("<p>secret</p>\r\n".into())]);
}

#[test]
fn mime_reader_handles_common_shapes() {
    let raw = b"Content-Type: multipart/mixed; boundary=\"XX\"\n\npreamble\n--XX\nContent-Type: text/plain; charset=iso-8859-1\nContent-Transfer-Encoding: quoted-printable\n\nCaf=E9 =\nau lait\n--XX\nContent-Type: application/octet-stream\nContent-Disposition: attachment; filename*=utf-8''%C3%A9t%C3%A9.txt\nContent-Transfer-Encoding: base64\n\naGVs\nbG8=\n--XX--\nepilogue\n";
    let c = mime::read_content(raw);
    assert_eq!(c.body, [Piece::Text("Café au lait".into())]);
    assert_eq!(c.parts.len(), 1);
    assert_eq!(c.parts[0].name.as_deref(), Some("été.txt"));
    assert_eq!(c.parts[0].data, b"hello");

    // A body without headers is plain text.
    assert_eq!(
        mime::read_content(b"\r\njust text").body,
        [Piece::Text("just text".into())]
    );
    assert_eq!(
        mime::decode_words("=?ISO-8859-1?Q?caf=E9_noir?= =?utf-8?B?w6k=?= x"),
        "café noiré x"
    );
    assert_eq!(mime::decode_charset(&[0x80, b'5'], "windows-1252"), "€5");
}

#[test]
fn quoted_printable_is_safe_for_signing() {
    let long = "x".repeat(200);
    let qp = mime::quoted_printable(&format!("From me\n-dash\n.\n{long}\nend  "));
    for line in qp.split("\r\n") {
        assert!(line.len() <= 76, "{line}");
        assert!(!line.starts_with("From ") && !line.starts_with('-') && !line.starts_with('.'));
        assert!(!line.ends_with(' '));
    }
    assert_eq!(
        String::from_utf8(mime::decode_quoted_printable(qp.as_bytes())).unwrap(),
        format!("From me\r\n-dash\r\n.\r\n{long}\r\nend  ")
    );
}

#[test]
fn autocrypt_headers() {
    let key = SecretKey::generate("A", "Alice@Example.org", KeyKind::Curve25519, None).unwrap();
    let value = autocrypt::header("Alice@Example.org", &key.public(), true);
    assert!(value.starts_with("addr=alice@example.org; prefer-encrypt=mutual; keydata=\r\n "));
    assert!(value.split("\r\n").all(|l| l.len() <= 78));
    // As Stalwart's `asText` gives it back: folding whitespace collapsed.
    let unfolded = value.replace("\r\n", "");
    let parsed = autocrypt::parse(&unfolded).unwrap();
    assert_eq!(parsed.addr, "alice@example.org");
    assert!(parsed.prefer_encrypt);
    assert_eq!(parsed.key.fingerprint(), key.fingerprint());

    // Unknown critical attribute, another address, or garbage: ignored.
    assert!(autocrypt::parse(&format!("{unfolded}; future=1")).is_none());
    assert!(autocrypt::parse(&format!("{unfolded}; _future=1")).is_some());
    assert!(autocrypt::parse(&unfolded.replace("addr=alice@", "addr=mallory@")).is_none());
    assert!(autocrypt::parse("addr=a@b.c; keydata=AAAA").is_none());
}

#[test]
fn user_id_addresses() {
    assert_eq!(
        email_of_user_id("A B <A@B.org>").as_deref(),
        Some("a@b.org")
    );
    assert_eq!(email_of_user_id("a@b.org").as_deref(), Some("a@b.org"));
    assert_eq!(email_of_user_id("Just a name"), None);
}
