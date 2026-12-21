//! The app side of OpenPGP without a server: keys in the (memory) keyring,
//! passphrases, reading an encrypted message from the cache, and that
//! nothing decrypted lands in SQLite.

use std::sync::{Arc, Mutex};

use tern_auth::{MemoryStore, SecretStore};
use tern_core::{
    Account, AccountKey, Address, Attachment, FullEmail, PgpProblem, Secret, ServerUrl,
};
use tern_pgp::{KeyKind, SecretKey, mime};
use tern_store::Store;

use crate::accounts::AccountService;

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

fn encrypted_email(raw_blob: &str, from: &str) -> FullEmail {
    let att = |blob: &str, mime: &str, name: Option<&str>| {
        (
            Attachment {
                blob_id: blob.into(),
                name: name.map(str::to_owned),
                mime_type: mime.into(),
                size: 1,
            },
            None,
        )
    };
    FullEmail {
        id: "e1".into(),
        thread_id: "t1".into(),
        message_id: vec![],
        references: vec![],
        bcc: vec![],
        from: vec![Address {
            name: None,
            email: from.into(),
        }],
        to: vec![],
        cc: vec![],
        reply_to: vec![],
        subject: "...".into(),
        preview: String::new(),
        received_at: 0,
        sent_at: None,
        seen: true,
        flagged: false,
        body: vec![],
        inline_parts: vec![],
        attachments: vec![
            att("p1", "application/pgp-encrypted", None),
            att("p2", "application/octet-stream", Some("encrypted.asc")),
        ],
        truncated: false,
        sender_check: None,
        spam: None,
        receipt_to: vec![],
        mdn_sent: false,
        receipt_report: None,
        blob_id: Some(raw_blob.into()),
        autocrypt: None,
        poll: None,
        trusted_check: false,
    }
}

/// One test: the decrypted-message cache and passphrases are process-wide.
#[tokio::test]
async fn keys_passphrases_and_reading_encrypted_mail() {
    keyring_chunks_and_autocrypt().await;
    let (svc, secrets, db, account) = service("me@example.org");

    // A key pair with a passphrase: the secret half only in the keyring.
    let mine = super::generate(
        &svc,
        &account,
        "Me",
        "me@example.org",
        KeyKind::Curve25519,
        Some(Secret::new("pass phrase")),
    )
    .await
    .unwrap();
    assert!(mine.protected && !mine.unlocked);
    let first = secrets
        .get(&AccountKey::pgp_secret(&account, &mine.fingerprint, 0))
        .unwrap()
        .expect("stored in the keyring");
    assert!(first.expose().starts_with("tern-pgp1:"));
    let overview = super::overview(&svc, &account).await.unwrap();
    assert_eq!(overview.own_keys.len(), 1);
    assert!(!overview.own_keys[0].missing);

    // A correspondent writes, signed and encrypted.
    let them = SecretKey::generate("T", "them@example.net", KeyKind::Curve25519, None).unwrap();
    super::import_public(&svc, &them.public().armored())
        .await
        .unwrap();
    let my_public = tern_pgp::PublicKey::from_bytes(
        &db.lock().unwrap().pgp_own_keys(&account).unwrap()[0].public_key,
    )
    .unwrap();
    let env = mime::Envelope {
        subject: "Top secret".into(),
        message_id: "m@example.net".into(),
        ..Default::default()
    };
    let entity = mime::content_entity(
        "the secret plan",
        "<p>the secret plan</p>",
        &[],
        &[mime::Leaf {
            mime_type: "text/plain".into(),
            name: Some("notes.txt".into()),
            cid: None,
            data: b"attached secret".to_vec(),
        }],
        Some(&env),
    );
    let armored = tern_pgp::encrypt(&entity, &[&my_public], Some((&them, None))).unwrap();
    let raw = mime::message(&env, &mime::encrypted_entity(&armored));
    db.lock()
        .unwrap()
        .put_blob(&account, "raw1", "message/rfc822", &raw)
        .unwrap();

    // Locked until the passphrase is given.
    let (_, view) = super::open(
        &svc,
        &account,
        &account,
        encrypted_email("raw1", "them@example.net"),
    )
    .await;
    let view = view.unwrap();
    assert!(view.encrypted && !view.decrypted);
    assert!(
        matches!(view.problem, Some(PgpProblem::Locked { ref fingerprint, .. }) if *fingerprint == mine.fingerprint)
    );
    assert!(
        super::unlock(
            &svc,
            &account,
            &mine.fingerprint,
            Secret::new("wrong"),
            true
        )
        .await
        .is_err()
    );
    super::unlock(
        &svc,
        &account,
        &mine.fingerprint,
        Secret::new("pass phrase"),
        false,
    )
    .await
    .unwrap();

    let (email, view) = super::open(
        &svc,
        &account,
        &account,
        encrypted_email("raw1", "them@example.net"),
    )
    .await;
    let view = view.unwrap();
    assert!(view.decrypted && view.problem.is_none());
    let sig = view.signature.unwrap();
    assert_eq!(
        (sig.state.as_str(), sig.matches_sender, sig.verified),
        ("good", true, false)
    );
    assert_eq!(email.subject, "Top secret", "protected subject");
    assert!(matches!(&email.body[0], tern_core::BodyPart::Html(h) if h.contains("secret plan")));
    let (att, _) = &email.attachments[0];
    assert!(super::is_pseudo(&att.blob_id));
    assert_eq!(
        super::memory_blob(&account, &att.blob_id).unwrap().1,
        b"attached secret"
    );
    assert!(super::decrypted(&account, "e1").is_some());

    // Nothing decrypted is in SQLite.
    {
        let s = db.lock().unwrap();
        assert!(s.blob(&account, &att.blob_id).unwrap().is_none());
        assert!(s.body(&account, "e1").unwrap().is_none());
    }
    // Rendering pulls the decrypted parts from memory, never the server.
    assert_eq!(
        crate::mail::cached_blob(&svc, &account, &account, &att.blob_id, "text/plain").await,
        Some(b"attached secret".to_vec())
    );

    // Verifying the signer's key is remembered (results are recomputed).
    super::set_verified(&svc, "them@example.net", &them.fingerprint(), true)
        .await
        .unwrap();
    let (_, view) = super::open(
        &svc,
        &account,
        &account,
        encrypted_email("raw1", "them@example.net"),
    )
    .await;
    assert!(view.unwrap().signature.unwrap().verified);

    // Forgetting passphrases closes it again; deleting the key empties the keyring.
    super::lock_all();
    let (_, view) = super::open(
        &svc,
        &account,
        &account,
        encrypted_email("raw1", "them@example.net"),
    )
    .await;
    assert!(matches!(
        view.unwrap().problem,
        Some(PgpProblem::Locked { .. })
    ));
    super::delete_own(&svc, &account, &mine.fingerprint)
        .await
        .unwrap();
    assert!(
        secrets
            .get(&AccountKey::pgp_secret(&account, &mine.fingerprint, 0))
            .unwrap()
            .is_none()
    );
    let (_, view) = super::open(
        &svc,
        &account,
        &account,
        encrypted_email("raw1", "them@example.net"),
    )
    .await;
    assert!(matches!(view.unwrap().problem, Some(PgpProblem::NoKey)));
}

async fn keyring_chunks_and_autocrypt() {
    let (svc, secrets, db, account) = service("other@example.org");
    // Stored in parts of at most CHUNK characters (Windows' limit).
    let key = SecretKey::generate("Me", "me@example.org", KeyKind::Curve25519, None).unwrap();
    super::store_secret(&svc, &account, &key).await.unwrap();
    let first = secrets
        .get(&AccountKey::pgp_secret(&account, &key.fingerprint(), 0))
        .unwrap()
        .unwrap();
    let n: usize = first.expose()["tern-pgp1:".len()..]
        .split_once(':')
        .unwrap()
        .0
        .parse()
        .unwrap();
    assert_eq!(n, key.to_storage().expose().len().div_ceil(super::CHUNK));
    super::memory().keys.clear();
    let back = super::load_secret(&svc, &account, &key.fingerprint())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(back.fingerprint(), key.fingerprint());

    // An Autocrypt header in a message from someone else: their key, unverified.
    let them = SecretKey::generate("T", "them@example.net", KeyKind::Curve25519, None).unwrap();
    let mut email = encrypted_email("none", "them@example.net");
    email.attachments.clear();
    email.body = vec![tern_core::BodyPart::Text("hello".into())];
    email.autocrypt = Some(
        tern_pgp::autocrypt::header("them@example.net", &them.public(), true).replace("\r\n", ""),
    );
    let (_, view) = super::open(&svc, &account, &account, email).await;
    assert!(view.is_none(), "plain mail has no badge");
    let row = db
        .lock()
        .unwrap()
        .pgp_key("them@example.net")
        .unwrap()
        .unwrap();
    assert_eq!(
        (row.fingerprint, row.verified, row.source.as_str()),
        (them.fingerprint(), false, "autocrypt")
    );
}
