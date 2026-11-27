//! Read receipts (MDN) between two real accounts: bob asks, alice answers,
//! bob reads the receipt.

use std::time::Duration;

use serde_json::{Value, json};
use tern_core::{Address, FullEmail, Secret, ServerUrl};
use tern_jmap::{Credentials, Hold, JmapClient, MailServer, OutgoingMessage};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn connect(user: &str, password: &str) -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: user.into(),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap()
}

async fn bob() -> JmapClient {
    let pw = std::env::var("BOB_APP_PASSWORD")
        .expect("BOB_APP_PASSWORD not set; run via scripts/integration.sh");
    connect("bob@tern.test", &pw).await
}

async fn query(c: &JmapClient, subject: &str) -> Vec<Value> {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
            vec![
                ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
                (
                    "Email/get",
                    json!({"accountId": account, "properties": ["threadId", "subject", "mailboxIds"],
                        "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                ),
            ],
        )
        .await
        .unwrap();
    r[1]["list"].as_array().cloned().unwrap_or_default()
}

/// The first message with exactly this subject outside Sent, as the reader gets it.
async fn received(c: &JmapClient, subject: &str) -> FullEmail {
    let sent = MailServer::mailboxes(c)
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|m| m.role.as_deref() == Some("sent"))
        .map(|m| m.id);
    for _ in 0..40 {
        if let Some(e) = query(c, subject).await.into_iter().find(|e| {
            e["subject"] == subject
                && !sent
                    .as_ref()
                    .is_some_and(|s| e["mailboxIds"][s.as_str()] == true)
        }) {
            let thread = e["threadId"].as_str().unwrap();
            let id = e["id"].as_str().unwrap();
            return c
                .thread_emails(thread)
                .await
                .unwrap()
                .into_iter()
                .find(|x| x.id == id)
                .unwrap();
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    panic!("{subject} never arrived");
}

async fn purge(c: &JmapClient, subject: &str) {
    let ids: Vec<Value> = query(c, subject)
        .await
        .into_iter()
        .map(|e| e["id"].clone())
        .collect();
    let account = c.account("x").jmap_account_id;
    c.raw_call(
        &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
        vec![("Email/set", json!({"accountId": account, "destroy": ids}))],
    )
    .await
    .unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn read_receipt_round_trip() {
    let (a, b) = (
        connect("alice@tern.test", "alice-test-pw").await,
        bob().await,
    );
    assert!(a.supports_mdn());
    let subject = format!("Receipt please {}", std::process::id());
    let addr = |e: &str| Address {
        name: None,
        email: e.into(),
    };
    let msg = OutgoingMessage {
        request_receipt: true,
        follow_up_at: None,
        from: addr("bob@tern.test"),
        to: vec![addr("alice@tern.test")],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.clone(),
        html: "<p>Did you read this?</p>".into(),
        text: "Did you read this?".into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
    };
    let identity = b.identities().await.unwrap()[0].id.clone();
    b.send(&msg, &identity, None, Hold::Now).await.unwrap();

    // Alice sees the request and answers it.
    let mail = received(&a, &subject).await;
    assert_eq!(mail.receipt_to.len(), 1);
    assert_eq!(mail.receipt_to[0].email, "bob@tern.test");
    assert!(!mail.mdn_sent);
    assert!(mail.receipt_report.is_none());
    let alice_identity = a.identities().await.unwrap()[0].id.clone();
    a.send_receipt(&mail.id, &alice_identity, &mail.subject)
        .await
        .unwrap();
    assert!(received(&a, &subject).await.mdn_sent, "not asked again");

    // Bob gets the receipt and can read it.
    let report = received(&b, &format!("Read: {subject}")).await;
    let blob = report.receipt_report.clone().expect("it is a receipt");
    let receipt = b.parse_receipt(&blob).await.unwrap().unwrap();
    assert_eq!(receipt.reader, "alice@tern.test");
    assert_eq!(receipt.kind, "displayed");
    assert_eq!(
        receipt.original_message_id.as_deref(),
        mail.message_id.first().map(String::as_str)
    );

    // Declining also stops the question.
    let other = format!("No receipt {}", std::process::id());
    b.send(
        &OutgoingMessage {
            subject: other.clone(),
            ..msg
        },
        &identity,
        None,
        Hold::Now,
    )
    .await
    .unwrap();
    let mail = received(&a, &other).await;
    a.decline_receipt(&mail.id).await.unwrap();
    assert!(received(&a, &other).await.mdn_sent);

    for s in [&subject, &other] {
        purge(&a, s).await;
        purge(&b, s).await;
    }
}
