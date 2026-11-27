//! Undo send, send later and snooze against the real Stalwart.

use std::time::Duration;

use serde_json::{Value, json};
use tern_core::{Address, Secret, ServerUrl, snooze_keyword};
use tern_jmap::{Credentials, Hold, JmapClient, OutgoingMessage};

const MAIL: [&str; 3] = [
    "urn:ietf:params:jmap:core",
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:submission",
];

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn alice() -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: "alice@tern.test".into(),
            password: Secret::new("alice-test-pw"),
        },
    )
    .await
    .unwrap()
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64
}

fn unique(s: &str) -> String {
    format!("{s}-{}-{}", std::process::id(), now())
}

fn message(subject: &str, to: &str) -> OutgoingMessage {
    let addr = |e: &str| Address {
        name: None,
        email: e.into(),
    };
    OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: addr("alice@tern.test"),
        to: vec![addr(to)],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.into(),
        html: "<p>later</p>".into(),
        text: "later".into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
    }
}

async fn call(c: &JmapClient, method: &str, args: Value) -> Value {
    let mut args = args;
    args["accountId"] = json!(c.account("x").jmap_account_id);
    c.raw_call(&MAIL, vec![(method, args)])
        .await
        .unwrap()
        .remove(0)
}

async fn role(c: &JmapClient, role: &str) -> Option<String> {
    call(c, "Mailbox/get", json!({})).await["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["role"] == role)
        .map(|m| m["id"].as_str().unwrap().to_owned())
}

async fn email(c: &JmapClient, id: &str) -> Value {
    call(
        c,
        "Email/get",
        json!({"ids": [id], "properties": ["mailboxIds", "keywords"]}),
    )
    .await["list"][0]
        .clone()
}

async fn destroy(c: &JmapClient, ids: &[&str]) {
    call(c, "Email/set", json!({ "destroy": ids })).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn undo_send_puts_the_message_back_in_drafts() {
    let c = alice().await;
    let identity = c.identities().await.unwrap()[0].id.clone();
    let subject = unique("undo");
    let sent = c
        .send(
            &message(&subject, "bob@tern.test"),
            &identity,
            None,
            Hold::For(30),
        )
        .await
        .unwrap();
    let pending = c.pending_submissions(&sent.email_id).await.unwrap();
    assert_eq!(pending.len(), 1);
    assert!((pending[0].1 - (now() + 30)).abs() < 10, "held ~30 s");
    let e = email(&c, &sent.email_id).await;
    let sent_box = role(&c, "sent").await.unwrap();
    assert_eq!(
        e["mailboxIds"],
        json!({ sent_box: true }),
        "in Sent meanwhile"
    );

    c.cancel_send(&sent.email_id, Some(&sent.submission_id))
        .await
        .unwrap();
    let e = email(&c, &sent.email_id).await;
    let drafts = role(&c, "drafts").await.unwrap();
    assert_eq!(e["mailboxIds"], json!({ drafts: true }));
    assert_eq!(e["keywords"]["$draft"], true);
    assert!(
        c.pending_submissions(&sent.email_id)
            .await
            .unwrap()
            .is_empty()
    );
    // Cancelling twice: it isn't pending any more.
    assert!(c.cancel_send(&sent.email_id, None).await.is_err());
    destroy(&c, &[&sent.email_id]).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn scheduled_mail_waits_then_moves_to_sent() {
    let c = alice().await;
    let identity = c.identities().await.unwrap()[0].id.clone();
    assert!(
        c.max_delayed_send().await.unwrap() >= 86_400,
        "Stalwart allows days ahead"
    );
    assert!(c.can_hold_until(now() + 86_400).await.unwrap());
    assert!(!c.can_hold_until(now() + 400 * 86_400).await.unwrap());

    // Scheduled for later, then cancelled from "another device" (no submission id).
    let later = c
        .send(
            &message(&unique("later"), "bob@tern.test"),
            &identity,
            None,
            Hold::Until(now() + 3600),
        )
        .await
        .unwrap();
    let scheduled = role(&c, "scheduled").await.expect("created on demand");
    assert_eq!(
        email(&c, &later.email_id).await["mailboxIds"],
        json!({ &scheduled: true })
    );
    let at = c.pending_submissions(&later.email_id).await.unwrap()[0].1;
    assert!((at - (now() + 3600)).abs() < 10);
    c.cancel_send(&later.email_id, None).await.unwrap();
    assert_eq!(email(&c, &later.email_id).await["keywords"]["$draft"], true);

    // Due in 2 s (to alice herself): once it has gone, it moves to Sent.
    let soon = c
        .send(
            &message(&unique("soon"), "alice@tern.test"),
            &identity,
            None,
            Hold::Until(now() + 2),
        )
        .await
        .unwrap();
    assert_eq!(c.move_due_mail(now()).await.unwrap(), 0, "still pending");
    for _ in 0..40 {
        if c.pending_submissions(&soon.email_id)
            .await
            .unwrap()
            .is_empty()
        {
            break;
        }
        tokio::time::sleep(Duration::from_millis(500)).await;
    }
    assert_eq!(c.move_due_mail(now()).await.unwrap(), 1);
    let sent_box = role(&c, "sent").await.unwrap();
    assert_eq!(
        email(&c, &soon.email_id).await["mailboxIds"],
        json!({ sent_box: true })
    );

    // Clean up (including the delivered copy in alice's inbox).
    let delivered = call(&c, "Email/query", json!({"filter": {"subject": "soon-"}})).await["ids"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    let mut all: Vec<&str> = delivered.iter().map(String::as_str).collect();
    all.extend([later.email_id.as_str(), soon.email_id.as_str()]);
    destroy(&c, &all).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn snoozed_mail_wakes_up_in_the_inbox_unread() {
    let c = alice().await;
    let identity = c.identities().await.unwrap()[0].id.clone();
    let subject = unique("snooze");
    let sent = c
        .send(
            &message(&subject, "alice@tern.test"),
            &identity,
            None,
            Hold::Now,
        )
        .await
        .unwrap();
    // The delivered copy in the inbox.
    let mut received = None;
    for _ in 0..40 {
        let ids = call(&c, "Email/query", json!({"filter": {"subject": subject}})).await["ids"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|v| v.as_str().map(str::to_owned))
            .find(|id| *id != sent.email_id);
        if ids.is_some() {
            received = ids;
            break;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    let received = received.expect("delivered");

    // Snooze it (what the app's queued ops do): keyword, then move.
    let snoozed = match role(&c, "snoozed").await {
        Some(id) => id,
        None => call(
            &c,
            "Mailbox/set",
            json!({"create": {"s": {"name": "Snoozed", "role": "snoozed"}}}),
        )
        .await["created"]["s"]["id"]
            .as_str()
            .unwrap()
            .to_owned(),
    };
    let future = snooze_keyword(now() + 3600);
    call(
        &c,
        "Email/set",
        json!({"update": {&received: {"mailboxIds": {&snoozed: true}, "keywords/$seen": true,
            format!("keywords/{future}"): true}}}),
    )
    .await;
    assert_eq!(c.move_due_mail(now()).await.unwrap(), 0, "not due yet");

    // Make it due.
    let past = snooze_keyword(now() - 5);
    call(
        &c,
        "Email/set",
        json!({"update": {&received: {format!("keywords/{future}"): null, format!("keywords/{past}"): true}}}),
    )
    .await;
    assert_eq!(c.move_due_mail(now()).await.unwrap(), 1);
    let e = email(&c, &received).await;
    let inbox = role(&c, "inbox").await.unwrap();
    assert_eq!(e["mailboxIds"], json!({ inbox: true }));
    let keywords = e["keywords"].as_object().cloned().unwrap_or_default();
    assert!(!keywords.contains_key("$seen"), "woken mail is unread");
    assert!(!keywords.keys().any(|k| k.starts_with("$snoozed")));
    destroy(&c, &[&received, &sent.email_id]).await;
}
