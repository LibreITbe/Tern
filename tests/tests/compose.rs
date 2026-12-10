//! Writing mail against a real Stalwart (milestone 6): drafts, sending with
//! inline images and attachments, reply threading. alice writes to herself.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use jmap_client::client::Client;
use jmap_client::email::Property;
use tern_core::{Address, Draft, DraftAttachment, Secret, ServerUrl};
use tern_jmap::{Credentials, Hold, JmapClient, OutgoingMessage};
use tern_store::Store;
use tern_sync::{Db, SyncEngine};

const ACC: &str = "alice@tern.test@compose";
const PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn client() -> JmapClient {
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

async fn raw() -> Client {
    Client::new()
        .credentials(("alice@tern.test", "alice-test-pw"))
        .follow_redirects(["127.0.0.1"])
        .connect(&url())
        .await
        .unwrap()
}

fn alice() -> Address {
    Address {
        name: Some("Alice".into()),
        email: "alice@tern.test".into(),
    }
}

fn unique(s: &str) -> String {
    format!("{s}-{}-{:?}", std::process::id(), std::time::Instant::now())
}

/// Emails with this exact subject, polled until `n` show up (delivery is async).
async fn by_subject(raw: &Client, subject: &str, n: usize) -> Vec<jmap_client::email::Email> {
    for _ in 0..50 {
        let mut req = raw.build();
        let q = req.query_email();
        q.filter(jmap_client::email::query::Filter::subject(subject));
        let ids_ref = q.result_reference();
        let get = req.get_email();
        get.ids_ref(ids_ref).properties([
            Property::Id,
            Property::ThreadId,
            Property::Subject,
            Property::MailboxIds,
            Property::Keywords,
            Property::MessageId,
            Property::InReplyTo,
            Property::TextBody,
            Property::HtmlBody,
            Property::Attachments,
            Property::BodyValues,
        ]);
        get.arguments().fetch_all_body_values(true);
        let mut r = req.send().await.unwrap().unwrap_method_responses();
        let list = r.pop().unwrap().unwrap_get_email().unwrap().take_list();
        let exact: Vec<_> = list
            .into_iter()
            .filter(|e| e.subject() == Some(subject))
            .collect();
        if exact.len() >= n {
            return exact;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    panic!("{n} email(s) with subject {subject:?} never showed up");
}

async fn role_id(raw: &Client, role: &str) -> String {
    let mut req = raw.build();
    req.get_mailbox();
    let mut res = req
        .send_single::<jmap_client::core::response::MailboxGetResponse>()
        .await
        .unwrap();
    res.take_list()
        .into_iter()
        .find(|m| format!("{:?}", m.role()).eq_ignore_ascii_case(role))
        .and_then(|m| m.id().map(str::to_owned))
        .unwrap()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn identities_are_listed() {
    let ids = client().await.identities().await.unwrap();
    assert!(ids.iter().any(|i| i.email == "alice@tern.test"), "{ids:?}");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn signatures_are_saved_on_the_identity() {
    let c = client().await;
    let mut identity = c.identities().await.unwrap().remove(0);
    let original = identity.clone();
    identity.html_signature = "<p>Cheers, <b>Alice</b></p>".into();
    identity.text_signature = "Cheers, Alice".into();
    c.set_signature(&identity).await.unwrap();
    let stored = c.identities().await.unwrap();
    let stored = stored.iter().find(|i| i.id == identity.id).unwrap();
    assert_eq!(stored.html_signature, identity.html_signature);
    assert_eq!(stored.text_signature, "Cheers, Alice");
    // Leave the seeded account as it was.
    c.set_signature(&original).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn drafts_are_saved_and_replaced() {
    let c = client().await;
    let raw = raw().await;
    let subject = unique("draft");
    let msg = OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: alice(),
        to: vec![alice()],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.clone(),
        html: "<p>v1</p>".into(),
        text: "v1".into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
    };
    let first = c.save_draft(&msg, None).await.unwrap();
    let second = c.save_draft(&msg, Some(&first)).await.unwrap();
    assert_ne!(first, second);

    let found = by_subject(&raw, &subject, 1).await;
    assert_eq!(found.len(), 1, "the first copy was replaced");
    let draft = &found[0];
    assert_eq!(draft.id(), Some(second.as_str()));
    assert!(draft.keywords().contains(&"$draft"));
    assert_eq!(
        draft.mailbox_ids(),
        [role_id(&raw, "drafts").await.as_str()]
    );
    raw.email_destroy(&second).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn send_rich_mail_with_inline_image_and_attachment() {
    let raw = raw().await;
    let db: Db = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let engine = SyncEngine::new(Arc::new(client().await), db.clone(), ACC);
    let subject = unique("rich");
    let draft = Draft {
        request_receipt: false,
        follow_up_at: None,
        pgp_sign: false,
        pgp_encrypt: false,
        smime: false,
        merge: false,
        poll: None,
        id: "dtest1".into(),
        identity_id: None,
        to: vec![alice()],
        cc: vec![],
        bcc: vec![],
        subject: subject.clone(),
        html: format!(
            "<p>Hello <b>you</b></p><ul><li>one</li></ul><img src=\"data:image/png;base64,{PNG_B64}\" alt=\"dot\">"
        ),
        in_reply_to: vec![],
        references: vec![],
        attachments: vec![DraftAttachment {
            id: "a1".into(),
            name: "notes.txt".into(),
            mime_type: "text/plain".into(),
            size: 5,
            blob_id: None,
        }],
        server_email_id: None,
        updated_at: 1,
    };
    {
        let s = db.lock().unwrap();
        s.save_draft(ACC, &draft).unwrap();
        s.put_draft_attachment(ACC, "dtest1", "a1", b"notes")
            .unwrap();
    }
    engine.send_draft("dtest1", Hold::Now).await.unwrap();
    assert_eq!(db.lock().unwrap().draft(ACC, "dtest1").unwrap(), None);

    // Sent copy + delivered copy.
    let both = by_subject(&raw, &subject, 2).await;
    let (sent_id, drafts_id, inbox_id) = (
        role_id(&raw, "sent").await,
        role_id(&raw, "drafts").await,
        role_id(&raw, "inbox").await,
    );
    let sent = both
        .iter()
        .find(|e| e.mailbox_ids().contains(&sent_id.as_str()))
        .expect("a copy in Sent");
    assert!(
        !sent.mailbox_ids().contains(&drafts_id.as_str()),
        "moved out of Drafts"
    );
    assert!(!sent.keywords().contains(&"$draft"));

    let received = both
        .iter()
        .find(|e| e.mailbox_ids().contains(&inbox_id.as_str()))
        .expect("delivered to the inbox");
    let html_part = &received.html_body().unwrap()[0];
    let html = received
        .body_value(html_part.part_id().unwrap())
        .unwrap()
        .value();
    let text_part = &received.text_body().unwrap()[0];
    let text = received
        .body_value(text_part.part_id().unwrap())
        .unwrap()
        .value();
    assert!(html.contains("<b>you</b>"), "{html}");
    assert!(html.contains("cid:img1.dtest1@tern"), "{html}");
    assert_eq!(text_part.content_type(), Some("text/plain"));
    assert!(
        text.contains("Hello you") && text.contains("- one"),
        "{text}"
    );

    let attachments = received.attachments().unwrap();
    let image = attachments
        .iter()
        .find(|a| a.content_type() == Some("image/png"))
        .expect("inline image part");
    assert_eq!(image.content_id(), Some("img1.dtest1@tern"));
    let file = attachments
        .iter()
        .find(|a| a.name() == Some("notes.txt"))
        .expect("attachment");
    assert_eq!(file.content_type(), Some("text/plain"));

    for e in &both {
        raw.email_destroy(e.id().unwrap()).await.unwrap();
    }
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn replies_thread_with_the_original() {
    let raw = raw().await;
    let c = client().await;
    let subject = unique("thread");
    let base = OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: alice(),
        to: vec![alice()],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.clone(),
        html: "<p>first</p>".into(),
        text: "first".into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
    };
    let identity = c.identities().await.unwrap()[0].id.clone();
    c.send(&base, &identity, None, Hold::Now).await.unwrap();
    let originals = by_subject(&raw, &subject, 2).await;
    let message_id = originals[0].message_id().unwrap()[0].clone();

    let reply_subject = format!("Re: {subject}");
    let reply = OutgoingMessage {
        subject: reply_subject.clone(),
        html: "<p>reply</p>".into(),
        text: "reply".into(),
        in_reply_to: vec![message_id.clone()],
        references: vec![message_id.clone()],
        ..base
    };
    c.send(&reply, &identity, None, Hold::Now).await.unwrap();
    let replies = by_subject(&raw, &reply_subject, 2).await;
    assert_eq!(replies[0].in_reply_to().unwrap(), [message_id]);
    assert_eq!(
        replies[0].thread_id(),
        originals[0].thread_id(),
        "the server threads the reply with the original"
    );
    for e in originals.iter().chain(&replies) {
        raw.email_destroy(e.id().unwrap()).await.unwrap();
    }
}
