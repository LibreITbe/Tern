//! The app side of S/MIME without a server: importing a .p12 (key only in the
//! keyring), building a signed + encrypted message, reading it back from the
//! cache, collecting the sender's certificate, and that nothing decrypted
//! lands in SQLite. Fixtures: crates/smime/src/testdata (a throwaway test CA).

use std::sync::{Arc, Mutex};

use tern_auth::{MemoryStore, SecretStore};
use tern_core::{
    Account, AccountKey, Address, Attachment, FullEmail, Identity, PgpProblem, Secret, ServerUrl,
};
use tern_store::Store;

use crate::accounts::AccountService;

const P12: &[u8] = include_bytes!("../../../crates/smime/src/testdata/alice.p12");
const BOB: &[u8] = include_bytes!("../../../crates/smime/src/testdata/bob.pem");

fn service(user: &str) -> (AccountService, Arc<MemoryStore>, tern_sync::Db, String) {
    let db: tern_sync::Db = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let secrets = Arc::new(MemoryStore::default());
    let server = ServerUrl::parse("mail.example.org").unwrap();
    let key = AccountKey::new(&server, user);
    let account = Account {
        key: key.clone(),
        server,
        username: user.into(),
        display_name: user.into(),
        jmap_account_id: "a".into(),
        session_url: String::new(),
        api_url: String::new(),
        event_source_url: String::new(),
        upload_url: String::new(),
        download_url: String::new(),
        capabilities: vec![],
        auth: Default::default(),
        shared_from: None,
    };
    db.lock().unwrap().upsert_account(&account).unwrap();
    let svc = AccountService::new(db.clone(), secrets.clone(), Arc::new(|_| {}));
    (svc, secrets, db, key.as_str().to_owned())
}

fn address(e: &str) -> Address {
    Address {
        name: None,
        email: e.into(),
    }
}

fn message(text: &str) -> tern_jmap::OutgoingMessage {
    tern_jmap::OutgoingMessage {
        from: address("alice@tern.test"),
        to: vec![address("alice@tern.test")],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: "Quarterly numbers".into(),
        html: format!("<p>{text}</p>"),
        text: text.into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
        request_receipt: false,
        follow_up_at: None,
    }
}

fn identity() -> Identity {
    Identity {
        id: "i1".into(),
        name: "Alice".into(),
        email: "alice@tern.test".into(),
        text_signature: String::new(),
        html_signature: String::new(),
        reply_to: vec![],
        bcc: vec![],
        may_delete: true,
    }
}

/// The email as the server lists it: its S/MIME part as an attachment.
fn listed(id: &str, blob: &str, part: (&str, &str)) -> FullEmail {
    FullEmail {
        id: id.into(),
        thread_id: "t1".into(),
        message_id: vec![],
        references: vec![],
        bcc: vec![],
        from: vec![address("alice@tern.test")],
        to: vec![],
        cc: vec![],
        reply_to: vec![],
        subject: "Quarterly numbers".into(),
        preview: String::new(),
        received_at: 0,
        sent_at: None,
        seen: true,
        flagged: false,
        body: vec![tern_core::BodyPart::Text("server's view".into())],
        inline_parts: vec![],
        attachments: vec![(
            Attachment {
                blob_id: "part".into(),
                name: Some(part.1.into()),
                mime_type: part.0.into(),
                size: 1,
            },
            None,
        )],
        truncated: false,
        sender_check: None,
        spam: None,
        receipt_to: vec![],
        mdn_sent: false,
        receipt_report: None,
        blob_id: Some(blob.into()),
        autocrypt: None,
        poll: None,
        trusted_check: false,
    }
}

#[tokio::test]
async fn import_send_and_read_back() {
    let (svc, secrets, db, account) = service("alice@tern.test");

    // A wrong password is refused; the right one keeps the key only in the keyring.
    let wrong = super::import_identity(&svc, &account, P12.to_vec(), Secret::new("nope")).await;
    assert_eq!(wrong.unwrap_err().message, "wrong password");
    let view = super::import_identity(&svc, &account, P12.to_vec(), Secret::new("test-pw"))
        .await
        .unwrap();
    assert_eq!(view.emails, ["alice@tern.test"]);
    // The test CA isn't one of the computer's roots.
    assert_eq!(view.trust, "unknown");
    let first = secrets
        .get(&AccountKey::smime_secret(&account, &view.fingerprint, 0))
        .unwrap()
        .expect("key in the keyring");
    assert!(first.expose().starts_with(super::PREFIX));
    // The key comes back from the keyring alone.
    super::identities().clear();
    let row = super::own_for(&svc, &account, "Alice@tern.test")
        .await
        .unwrap()
        .unwrap();
    let own = super::load_key(&svc, &account, &row)
        .await
        .unwrap()
        .unwrap();

    // Signed + encrypted to ourselves, as `send` builds it.
    let raw = super::build_message(
        &message("the secret plan"),
        &identity(),
        &own,
        true,
        true,
        std::slice::from_ref(&own.certificate),
    )
    .unwrap();
    let text = String::from_utf8_lossy(&raw);
    assert!(text.contains("application/pkcs7-mime; smime-type=enveloped-data"));
    assert!(
        !text.contains("secret plan"),
        "nothing readable on the wire"
    );
    db.lock()
        .unwrap()
        .put_blob(&account, "raw1", "message/rfc822", &raw)
        .unwrap();

    let email = listed("e1", "raw1", ("application/pkcs7-mime", "smime.p7m"));
    assert!(super::applies(&email));
    let (shown, view) = super::open(&svc, &account, &account, email).await;
    let view = view.unwrap();
    assert!(view.smime && view.encrypted && view.decrypted, "{view:?}");
    let sig = view.signature.unwrap();
    assert_eq!(sig.state, "good");
    assert!(sig.matches_sender);
    assert_eq!(sig.trust.as_deref(), Some("unknown"));
    assert!(!sig.verified, "not under a known root");
    assert_eq!(sig.issuer.as_deref(), Some("Tern Test CA"));
    assert!(
        matches!(&shown.body[0], tern_core::BodyPart::Html(h) if h.contains("the secret plan")),
        "{:?}",
        shown.body
    );
    assert!(
        shown.attachments.is_empty(),
        "no smime.p7m / smime.p7s left"
    );
    // Nothing decrypted in SQLite.
    {
        let s = db.lock().unwrap();
        assert!(s.body(&account, "e1").unwrap().is_none());
    }

    // Signed only: the server's parts stay, the signature is checked and the
    // sender's certificate is kept for encrypting to them later.
    let signed =
        super::build_message(&message("hello"), &identity(), &own, true, false, &[]).unwrap();
    assert!(String::from_utf8_lossy(&signed).contains("application/pkcs7-signature"));
    db.lock()
        .unwrap()
        .put_blob(&account, "raw2", "message/rfc822", &signed)
        .unwrap();
    let email = listed("e2", "raw2", ("application/pkcs7-signature", "smime.p7s"));
    let (shown, view) = super::open(&svc, &account, &account, email).await;
    let view = view.unwrap();
    assert!(!view.encrypted);
    assert_eq!(view.signature.unwrap().state, "good");
    assert!(matches!(&shown.body[0], tern_core::BodyPart::Text(t) if t == "server's view"));
    assert!(shown.attachments.is_empty());
    let kept = db
        .lock()
        .unwrap()
        .smime_cert("alice@tern.test")
        .unwrap()
        .unwrap();
    assert_eq!(
        (kept.fingerprint.as_str(), kept.source.as_str()),
        (row.fingerprint.as_str(), "mail")
    );

    // Encrypted for someone else only: no key.
    let bob = tern_smime::parse_certificates(BOB).unwrap().remove(0);
    let for_bob =
        super::build_message(&message("x"), &identity(), &own, false, true, &[bob]).unwrap();
    db.lock()
        .unwrap()
        .put_blob(&account, "raw3", "message/rfc822", &for_bob)
        .unwrap();
    let email = listed("e3", "raw3", ("application/pkcs7-mime", "smime.p7m"));
    let (_, view) = super::open(&svc, &account, &account, email).await;
    assert!(matches!(view.unwrap().problem, Some(PgpProblem::NoKey)));

    // Status for the composer: bob has no certificate here yet.
    let status = super::status(&svc, &account, "alice@tern.test", &["bob@tern.test".into()])
        .await
        .unwrap();
    assert!(status.own.is_some());
    assert_eq!(status.missing, ["bob@tern.test"]);
    // Writing to yourself needs no one else's certificate.
    let me = super::status(
        &svc,
        &account,
        "alice@tern.test",
        &["Alice@tern.test".into()],
    )
    .await
    .unwrap();
    assert!(me.missing.is_empty());
}
