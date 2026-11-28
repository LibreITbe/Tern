//! Follow-up reminders and templates against the real Stalwart. Alice writes
//! to herself (no second account needed) and everything created is removed.

use serde_json::{Value, json};
use tern_core::{Address, Secret, ServerUrl, follow_up_keyword};
use tern_jmap::{Credentials, Hold, JmapClient, OutgoingMessage, TEMPLATES_FOLDER};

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

fn addr(e: &str) -> Address {
    Address {
        name: None,
        email: e.into(),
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

async fn role(c: &JmapClient, role: &str) -> String {
    call(c, "Mailbox/get", json!({})).await["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["role"] == role)
        .map(|m| m["id"].as_str().unwrap().to_owned())
        .unwrap()
}

async fn email(c: &JmapClient, id: &str) -> Value {
    call(
        c,
        "Email/get",
        json!({"ids": [id], "properties": ["mailboxIds", "keywords", "threadId", "messageId"]}),
    )
    .await["list"][0]
        .clone()
}

/// Every email with this (unique) subject: sent copy, delivered copy, "Re:".
/// Looks through the newest mail instead of searching: Stalwart indexes new mail for search
/// a moment later, so a subject search right after creating the reply could miss it (and the
/// leftover reply then broke `read.rs`, which counts the inbox).
async fn by_subject(c: &JmapClient, subject: &str) -> Vec<String> {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &MAIL,
            vec![
                (
                    "Email/query",
                    json!({"accountId": account, "sort": [{"property": "receivedAt", "isAscending": false}], "limit": 100}),
                ),
                (
                    "Email/get",
                    json!({"accountId": account, "properties": ["subject"],
                        "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                ),
            ],
        )
        .await
        .unwrap();
    r[1]["list"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|e| e["subject"].as_str().is_some_and(|s| s.ends_with(subject)))
        .map(|e| e["id"].as_str().unwrap().to_owned())
        .collect()
}

/// Run a test body, then delete every email with its subject, even when it failed.
async fn cleaned_up<Fut>(subject: String, body: impl FnOnce(String) -> Fut)
where
    Fut: std::future::Future<Output = ()> + Send + 'static,
{
    let outcome = tokio::spawn(body(subject.clone())).await;
    let c = alice().await;
    destroy(&c, &by_subject(&c, &subject).await).await;
    if let Err(e) = outcome {
        std::panic::resume_unwind(e.into_panic());
    }
}

async fn destroy(c: &JmapClient, ids: &[String]) {
    if !ids.is_empty() {
        call(c, "Email/set", json!({ "destroy": ids })).await;
    }
}

/// Send to herself with a reminder that is already due.
async fn send_with_reminder(c: &JmapClient, subject: &str, due: i64) -> String {
    let identity = c.identities().await.unwrap()[0].id.clone();
    let msg = OutgoingMessage {
        request_receipt: false,
        follow_up_at: Some(due),
        from: addr("alice@tern.test"),
        to: vec![addr("alice@tern.test")],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.into(),
        html: "<p>any news?</p>".into(),
        text: "any news?".into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
    };
    c.send(&msg, &identity, None, Hold::Now)
        .await
        .unwrap()
        .email_id
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn unanswered_mail_comes_back_to_the_inbox() {
    cleaned_up(unique("follow-up"), unanswered).await;
}

async fn unanswered(subject: String) {
    let c = alice().await;
    let due = now() - 5;
    let id = send_with_reminder(&c, &subject, due).await;
    let sent_box = role(&c, "sent").await;
    let inbox = role(&c, "inbox").await;

    let e = email(&c, &id).await;
    assert_eq!(e["mailboxIds"], json!({ &sent_box: true }));
    assert_eq!(e["keywords"][follow_up_keyword(due)], true, "{e}");
    assert!(e["keywords"].get("$draft").is_none());

    // Only Alice wrote in this conversation (her delivered copy included).
    let thread = e["threadId"].as_str().unwrap();
    let senders = c.thread_senders(thread).await.unwrap();
    assert!(!senders.is_empty());
    assert!(
        senders.iter().all(|(from, _)| from == &["alice@tern.test"]),
        "{senders:?}"
    );

    assert!(
        !c.finish_follow_up(&id, due - 60, true).await.unwrap(),
        "not due yet then"
    );
    assert!(c.finish_follow_up(&id, now(), true).await.unwrap());
    let e = email(&c, &id).await;
    assert_eq!(e["mailboxIds"], json!({ &sent_box: true, &inbox: true }));
    assert_eq!(e["keywords"]["$followup"], true);
    assert!(e["keywords"].get("$seen").is_none(), "unread again: {e}");
    assert!(e["keywords"].get(follow_up_keyword(due)).is_none());
    // Done once: another device finds nothing left to do.
    assert!(!c.finish_follow_up(&id, now(), true).await.unwrap());
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn replies_are_seen_in_the_thread() {
    cleaned_up(unique("follow-up-reply"), answered).await;
}

async fn answered(subject: String) {
    let c = alice().await;
    let due = now() - 5;
    let id = send_with_reminder(&c, &subject, due).await;
    let e = email(&c, &id).await;
    let message_id = e["messageId"][0].as_str().unwrap().to_owned();
    let thread = e["threadId"].as_str().unwrap().to_owned();

    // Bob's answer, as it would arrive (filed directly: no second login needed).
    let inbox = role(&c, "inbox").await;
    let r = call(
        &c,
        "Email/set",
        json!({"create": {"r": {
            "mailboxIds": {&inbox: true},
            "from": [{"email": "bob@tern.test"}],
            "to": [{"email": "alice@tern.test"}],
            "subject": format!("Re: {subject}"),
            "inReplyTo": [&message_id],
            "references": [&message_id],
            "receivedAt": tern_core::format_utc(now() + 60),
            "textBody": [{"partId": "t", "type": "text/plain"}],
            "bodyValues": {"t": {"value": "yes!"}},
        }}}),
    )
    .await;
    assert!(r["created"]["r"]["id"].is_string(), "reply created: {r}");
    assert_eq!(r["created"]["r"]["threadId"], thread, "same conversation");

    let senders = c.thread_senders(&thread).await.unwrap();
    assert!(
        senders.iter().any(|(from, _)| from == &["bob@tern.test"]),
        "{senders:?}"
    );
    // Answered: only the reminder goes.
    assert!(c.finish_follow_up(&id, now(), false).await.unwrap());
    let e = email(&c, &id).await;
    assert_eq!(e["mailboxIds"], json!({ role(&c, "sent").await: true }));
    assert!(e["keywords"].get(follow_up_keyword(due)).is_none());
    assert!(e["keywords"].get("$followup").is_none());
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn templates_are_saved_listed_replaced_and_deleted() {
    let c = alice().await;
    let had_folder = c.templates_mailbox(false).await.unwrap();
    let before = c.templates().await.unwrap();
    let name = unique("Thanks");

    let first = c
        .save_template(&name, "<p>Thank you!</p>", &[])
        .await
        .unwrap();
    let folder = c.templates_mailbox(false).await.unwrap().expect("created");
    let boxes = call(&c, "Mailbox/get", json!({"ids": [&folder]})).await;
    assert_eq!(boxes["list"][0]["name"], TEMPLATES_FOLDER);
    assert!(boxes["list"][0]["parentId"].is_null());
    assert!(boxes["list"][0]["role"].is_null());

    let list = c.templates().await.unwrap();
    let found = list.iter().find(|t| t.name == name).expect("listed");
    assert_eq!(found.id, first.id);
    assert!(found.html.contains("Thank you!"), "{}", found.html);

    // Saving under the same name replaces it.
    let second = c
        .save_template(
            &name,
            "<p>Many thanks!</p>",
            std::slice::from_ref(&first.id),
        )
        .await
        .unwrap();
    let list = c.templates().await.unwrap();
    let same: Vec<_> = list.iter().filter(|t| t.name == name).collect();
    assert_eq!(same.len(), 1);
    assert_eq!(same[0].id, second.id);
    assert!(same[0].html.contains("Many thanks!"));

    c.delete_template(&second.id).await.unwrap();
    c.delete_template(&second.id).await.unwrap(); // already gone: fine
    assert_eq!(c.templates().await.unwrap(), before);

    if had_folder.is_none() {
        let r = call(&c, "Mailbox/set", json!({"destroy": [&folder]})).await;
        assert!(
            r["destroyed"].as_array().is_some_and(|d| !d.is_empty()),
            "{r}"
        );
    }
}
