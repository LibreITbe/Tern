//! OpenPGP on the real Stalwart, between two temporary users made through
//! the admin API (and removed at the end): PGP/MIME signed and encrypted
//! mail sent as a raw message (`Email/import` + `EmailSubmission/set`),
//! byte-identical on arrival; Autocrypt headers on ordinary sends; and
//! Stalwart's encryption at rest (switched on for one user, mail delivered
//! and decrypted, switched off).

use std::time::Duration;

use serde_json::{Value, json};
use tern_core::{Address, Secret, ServerUrl};
use tern_jmap::{Credentials, Hold, JmapClient, OutgoingMessage};
use tern_pgp::{KeyKind, SecretKey, SigCheck, mime};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn admin(calls: Value) -> Value {
    reqwest::Client::new()
        .post(format!("{}/jmap/", url()))
        .basic_auth("admin", Some("tern-admin-pw"))
        .json(&json!({"using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"], "methodCalls": calls}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap()
}

async fn create_user(name: &str, password: &str) -> String {
    let r = admin(json!([["x:Domain/query", {}, "0"], ["x:Domain/get",
        {"#ids": {"resultOf": "0", "name": "x:Domain/query", "path": "/ids"}}, "1"]]))
    .await;
    let domain = r["methodResponses"][1][1]["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|d| d["name"] == "tern.test")
        .unwrap()["id"]
        .clone();
    let r = admin(json!([["x:Account/set", {"create": {"u": {
        "@type": "User", "name": name, "domainId": domain,
        "credentials": {"0": {"@type": "Password", "secret": password}},
        "roles": {"@type": "User"}, "permissions": {"@type": "Inherit"}}}}, "0"]]))
    .await;
    r["methodResponses"][0][1]["created"]["u"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("creating the user failed: {r}"))
        .to_owned()
}

async fn connect(user: &str, password: &str) -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: format!("{user}@tern.test"),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap()
}

/// The raw message (and email id) of the first email with this subject outside Sent.
async fn arrived(c: &JmapClient, subject: &str) -> (String, Vec<u8>) {
    let account = c.account("x").jmap_account_id;
    for _ in 0..60 {
        let r = c
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![
                    ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
                    (
                        "Email/get",
                        json!({"accountId": account, "properties": ["blobId", "subject", "keywords"],
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                    ),
                ],
            )
            .await
            .unwrap();
        if let Some(e) = r[1]["list"]
            .as_array()
            .and_then(|l| l.iter().find(|e| e["subject"] == subject))
        {
            let raw = c.download(e["blobId"].as_str().unwrap()).await.unwrap();
            return (e["id"].as_str().unwrap().to_owned(), raw);
        }
        tokio::time::sleep(Duration::from_millis(500)).await;
    }
    panic!("{subject} never arrived");
}

fn body_of(raw: &[u8]) -> &[u8] {
    let at = raw.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
    &raw[at..]
}

fn envelope(from: &str, to: &str, subject: &str) -> mime::Envelope {
    mime::Envelope {
        from: Some(Address {
            name: Some("Tester".into()),
            email: from.into(),
        }),
        to: vec![Address {
            name: None,
            email: to.into(),
        }],
        cc: vec![],
        subject: subject.into(),
        message_id: format!(
            "{}.{}@tern.test",
            subject.replace(' ', "-"),
            std::process::id()
        ),
        in_reply_to: vec![],
        references: vec![],
        date: 1_795_694_400,
        extra: vec![],
    }
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn pgp_mail_between_two_users_and_encryption_at_rest() {
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis();
    let (na, nb) = (format!("pgpa{stamp}"), format!("pgpb{stamp}"));
    let (ua, ub) = (
        create_user(&na, "pgp-a-test-pw").await,
        create_user(&nb, "pgp-b-test-pw").await,
    );
    // The users go again even when an assertion fails.
    let run = tokio::spawn(scenario(na, nb, stamp)).await;
    admin(json!([["x:Account/set", {"destroy": [ua, ub]}, "0"]])).await;
    if let Err(e) = run {
        std::panic::resume_unwind(e.into_panic());
    }
}

async fn scenario(na: String, nb: String, stamp: u128) {
    let (ea, eb) = (format!("{na}@tern.test"), format!("{nb}@tern.test"));
    let (a, b) = (
        connect(&na, "pgp-a-test-pw").await,
        connect(&nb, "pgp-b-test-pw").await,
    );
    let a_id = a.identities().await.unwrap().remove(0);
    let ka =
        SecretKey::generate("A", &ea, KeyKind::Curve25519, Some(&Secret::new("pass-a"))).unwrap();
    let kb = SecretKey::generate("B", &eb, KeyKind::Curve25519, None).unwrap();
    let pass_a = Secret::new("pass-a");

    // 1. Signed and encrypted (to B and to A's own copy), with an attachment.
    let subject = format!("pgp encrypted {stamp}");
    let env = envelope(&ea, &eb, &subject);
    let entity = mime::content_entity(
        "Geheim: the plan",
        "<p>Geheim: <b>the plan</b></p>",
        &[],
        &[mime::Leaf {
            mime_type: "application/pdf".into(),
            name: Some("plan.pdf".into()),
            cid: None,
            data: b"%PDF-1.4 secret".to_vec(),
        }],
        Some(&env),
    );
    let armored = tern_pgp::encrypt(
        &entity,
        &[&kb.public(), &ka.public()],
        Some((&ka, Some(&pass_a))),
    )
    .unwrap();
    let raw = mime::message(&env, &mime::encrypted_entity(&armored));
    let sent = a
        .send_raw(
            raw.clone(),
            &ea,
            std::slice::from_ref(&eb),
            &a_id.id,
            None,
            Hold::Now,
            None,
        )
        .await
        .unwrap();
    assert!(!sent.email_id.is_empty() && !sent.submission_id.is_empty());

    let (_, got) = arrived(&b, &subject).await;
    assert_eq!(
        body_of(&got),
        body_of(&raw),
        "the PGP/MIME body arrives byte for byte"
    );
    let top = mime::Entity::parse(&got);
    let payload = mime::encrypted_payload(&top).unwrap();
    let out = tern_pgp::decrypt(&payload, &[(&kb, None)], &[&ka.public()]).unwrap();
    assert!(
        matches!(out.signature, Some(SigCheck::Good { ref fingerprint }) if *fingerprint == ka.fingerprint())
    );
    let content = mime::read_content(&out.data);
    assert_eq!(content.subject.as_deref(), Some(subject.as_str()));
    assert!(matches!(&content.body[0], mime::Piece::Html(h) if h.contains("<b>the plan</b>")));
    assert_eq!(content.parts[0].data, b"%PDF-1.4 secret");

    // A's copy in Sent opens with A's key.
    let (_, mine) = {
        let account = a.account("x").jmap_account_id;
        let r = a
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![("Email/get", json!({"accountId": account, "ids": [sent.email_id], "properties": ["blobId", "mailboxIds", "keywords"]}))],
            )
            .await
            .unwrap();
        let e = &r[0]["list"][0];
        assert!(
            e["keywords"].get("$draft").is_none(),
            "moved out of Drafts: {e}"
        );
        ((), a.download(e["blobId"].as_str().unwrap()).await.unwrap())
    };
    let payload = mime::encrypted_payload(&mime::Entity::parse(&mine)).unwrap();
    assert!(tern_pgp::decrypt(&payload, &[(&ka, Some(&pass_a))], &[]).is_ok());

    // 2. Signed only (multipart/signed), held for undo first.
    let subject = format!("pgp signed {stamp}");
    let env = envelope(&ea, &eb, &subject);
    let entity = mime::content_entity("Signed text\nFrom here.", "<p>Signed</p>", &[], &[], None);
    let sig = tern_pgp::sign_detached(&ka, Some(&pass_a), &entity).unwrap();
    let raw = mime::message(&env, &mime::signed_entity(&entity, &sig));
    a.send_raw(
        raw.clone(),
        &ea,
        std::slice::from_ref(&eb),
        &a_id.id,
        None,
        Hold::For(1),
        None,
    )
    .await
    .unwrap();
    let (_, got) = arrived(&b, &subject).await;
    assert_eq!(body_of(&got), body_of(&raw));
    let (signed, signature) = mime::signed_parts(&mime::Entity::parse(&got)).unwrap();
    assert!(matches!(
        tern_pgp::verify_detached(&signature, &signed, &[&ka.public()]),
        SigCheck::Good { .. }
    ));

    // 3. Autocrypt on an ordinary (server-built) send.
    let subject = format!("pgp autocrypt {stamp}");
    tern_jmap::set_send_headers(
        &ea,
        vec![(
            "Autocrypt".into(),
            tern_pgp::autocrypt::header(&ea, &ka.public(), false),
        )],
    );
    a.send(
        &OutgoingMessage {
            from: Address {
                name: None,
                email: ea.clone(),
            },
            to: vec![Address {
                name: None,
                email: eb.clone(),
            }],
            cc: vec![],
            bcc: vec![],
            reply_to: vec![],
            subject: subject.clone(),
            html: "<p>hi</p>".into(),
            text: "hi".into(),
            inline: vec![],
            attachments: vec![],
            in_reply_to: vec![],
            references: vec![],
            request_receipt: false,
            follow_up_at: None,
        },
        &a_id.id,
        None,
        Hold::Now,
    )
    .await
    .unwrap();
    tern_jmap::set_send_headers(&ea, vec![]);
    let (id, _) = arrived(&b, &subject).await;
    let thread = {
        let account = b.account("x").jmap_account_id;
        let r = b
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![(
                    "Email/get",
                    json!({"accountId": account, "ids": [id], "properties": ["threadId"]}),
                )],
            )
            .await
            .unwrap();
        r[0]["list"][0]["threadId"].as_str().unwrap().to_owned()
    };
    let full = b.thread_emails(&thread).await.unwrap().remove(0);
    let header = full.autocrypt.expect("Autocrypt header read back");
    let ac = tern_pgp::autocrypt::parse(&header).unwrap();
    assert_eq!(ac.addr, ea);
    assert_eq!(ac.key.fingerprint(), ka.fingerprint());

    // 4. Encryption at rest for B: mail arrives encrypted to B's key.
    assert_eq!(b.at_rest().await.unwrap().map(|r| r.enabled), Some(false));
    b.enable_at_rest(&kb.public().armored()).await.unwrap();
    let state = b.at_rest().await.unwrap().unwrap();
    assert!(state.enabled);
    assert_eq!(
        state.fingerprint.as_deref(),
        Some(kb.fingerprint().as_str())
    );
    let subject = format!("pgp at rest {stamp}");
    a.send(
        &OutgoingMessage {
            from: Address {
                name: None,
                email: ea.clone(),
            },
            to: vec![Address {
                name: None,
                email: eb.clone(),
            }],
            cc: vec![],
            bcc: vec![],
            reply_to: vec![],
            subject: subject.clone(),
            html: "<p>stored encrypted</p>".into(),
            text: "stored encrypted".into(),
            inline: vec![],
            attachments: vec![],
            in_reply_to: vec![],
            references: vec![],
            request_receipt: false,
            follow_up_at: None,
        },
        &a_id.id,
        None,
        Hold::Now,
    )
    .await
    .unwrap();
    let (_, got) = arrived(&b, &subject).await;
    let top = mime::Entity::parse(&got);
    assert!(String::from_utf8_lossy(top.body).contains("Automatically encrypted by Stalwart"));
    let payload = mime::encrypted_payload(&top).expect("stored as PGP/MIME");
    let out = tern_pgp::decrypt(&payload, &[(&kb, None)], &[]).unwrap();
    let content = mime::read_content(&out.data);
    assert!(
        content
            .body
            .iter()
            .any(|p| matches!(p, mime::Piece::Html(h) if h.contains("stored encrypted")))
    );
    b.disable_at_rest().await.unwrap();
    assert_eq!(b.at_rest().await.unwrap().map(|r| r.enabled), Some(false));
}
