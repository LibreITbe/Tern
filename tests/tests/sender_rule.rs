//! "Always move mail from {sender} to…" (a rule made from a message) against
//! the real Stalwart: the rule files bob's next mail, and the sender's mail
//! already in the Inbox is found for "also apply to existing mail".
//!
//! Alice's filters may be in use (demo data): they are read first and put
//! back exactly (scripts, their contents and which one is active, the
//! out-of-office setting). Delivered mail is deleted again.

use std::time::Duration;

use serde_json::{Value, json};
use tern_core::{Address, FilterAction, Secret, ServerUrl, sender_rule};
use tern_jmap::{Credentials, JmapClient, OutgoingMessage};

const CORE: &str = "urn:ietf:params:jmap:core";
const MAIL: &str = "urn:ietf:params:jmap:mail";
const SIEVE: &str = "urn:ietf:params:jmap:sieve";
const VACATION: &str = "urn:ietf:params:jmap:vacationresponse";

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

/// The test server's admin (test-only credential from docker-compose.yml).
async fn admin(calls: Value) -> Value {
    let r = reqwest::Client::new()
        .post(format!("{}/jmap/", url()))
        .basic_auth("admin", Some("tern-admin-pw"))
        .json(&json!({"using": [CORE, MAIL, "urn:stalwart:jmap"], "methodCalls": calls}))
        .send()
        .await
        .unwrap();
    r.json().await.unwrap()
}

/// Bob's account id (for the admin), via the admin API.
async fn bob_account() -> String {
    let r = admin(json!([["x:Account/query", {"filter": {"name": "bob"}}, "0"]])).await;
    r["methodResponses"][0][1]["ids"][0]
        .as_str()
        .unwrap()
        .to_owned()
}

/// Bob has 2FA: his password for JMAP is `BOB_APP_PASSWORD`, or a temporary
/// app password (returned with its id, to be removed again).
async fn bob_password(bob_id: &str) -> (String, Option<String>) {
    if let Ok(pw) = std::env::var("BOB_APP_PASSWORD") {
        return (pw, None);
    }
    let r = admin(json!([["x:AppPassword/set",
        {"accountId": bob_id, "create": {"p": {"description": "tern-tests (sender_rule)"}}}, "0"]]))
    .await;
    let created = &r["methodResponses"][0][1]["created"]["p"];
    (
        created["secret"].as_str().unwrap().to_owned(),
        Some(created["id"].as_str().unwrap().to_owned()),
    )
}

fn unique(s: &str) -> String {
    format!(
        "{s}-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    )
}

async fn send(from: &JmapClient, to: &str, subject: &str) {
    let msg = OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: Address {
            name: Some("Bob".into()),
            email: "bob@tern.test".into(),
        },
        to: vec![Address {
            name: None,
            email: to.into(),
        }],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.into(),
        html: "<p>hello</p>".into(),
        text: "hello".into(),
        inline: vec![],
        attachments: vec![],
        in_reply_to: vec![],
        references: vec![],
    };
    let identity = from.identities().await.unwrap()[0].id.clone();
    from.send(&msg, &identity, None, tern_jmap::Hold::Now)
        .await
        .unwrap();
}

/// The email with this subject (id, mailboxIds), polled until delivered.
async fn find(c: &JmapClient, subject: &str) -> (String, Value) {
    let account = c.account("x").jmap_account_id;
    for _ in 0..50 {
        let r = c
            .raw_call(
                &[CORE, MAIL],
                vec![
                    ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
                    (
                        "Email/get",
                        json!({"accountId": account, "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                               "properties": ["mailboxIds"]}),
                    ),
                ],
            )
            .await
            .unwrap();
        if let Some(e) = r[1]["list"].get(0) {
            return (
                e["id"].as_str().unwrap().to_owned(),
                e["mailboxIds"].clone(),
            );
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    panic!("no email with subject {subject:?}");
}

async fn purge(c: &JmapClient, subject: &str) {
    let account = c.account("x").jmap_account_id;
    c.raw_call(
        &[CORE, MAIL],
        vec![
            ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
            (
                "Email/set",
                json!({"accountId": account, "#destroy": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
            ),
        ],
    )
    .await
    .unwrap();
}

async fn mailbox(c: &JmapClient, pick: impl Fn(&Value) -> bool) -> String {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &[CORE, MAIL],
            vec![("Mailbox/get", json!({"accountId": account}))],
        )
        .await
        .unwrap();
    r[0]["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| pick(m))
        .unwrap()["id"]
        .as_str()
        .unwrap()
        .to_owned()
}

/// Alice's Sieve scripts (id, name, active, content) and out-of-office setting.
#[derive(Debug, PartialEq)]
struct FilterSnapshot {
    scripts: Vec<(String, String, bool, Vec<u8>)>,
    vacation: Value,
}

async fn snapshot(c: &JmapClient) -> FilterSnapshot {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &[CORE, SIEVE, VACATION],
            vec![
                ("SieveScript/get", json!({"accountId": account})),
                ("VacationResponse/get", json!({"accountId": account})),
            ],
        )
        .await
        .unwrap();
    let mut scripts = Vec::new();
    for s in r[0]["list"].as_array().unwrap() {
        let content = c.download(s["blobId"].as_str().unwrap()).await.unwrap();
        scripts.push((
            s["id"].as_str().unwrap().to_owned(),
            s["name"].as_str().unwrap().to_owned(),
            s["isActive"].as_bool().unwrap(),
            content,
        ));
    }
    scripts.sort();
    let mut vacation = r[1]["list"][0].clone();
    vacation.as_object_mut().unwrap().remove("id");
    FilterSnapshot { scripts, vacation }
}

async fn sieve_set(c: &JmapClient, args: Value) {
    let r = c
        .raw_call(&[CORE, SIEVE], vec![("SieveScript/set", args)])
        .await
        .unwrap();
    for f in ["notCreated", "notUpdated", "notDestroyed"] {
        assert!(r[0][f].is_null() || r[0][f] == json!({}), "{r:?}");
    }
}

/// Put alice's filters back as `before` had them.
async fn restore(c: &JmapClient, before: &FilterSnapshot) {
    let account = c.account("x").jmap_account_id;
    let now = snapshot(c).await;
    // Nothing active while scripts are replaced (an active one can't be deleted).
    if now.scripts.iter().any(|s| s.2) {
        sieve_set(
            c,
            json!({"accountId": account, "onSuccessDeactivateScript": true}),
        )
        .await;
    }
    for (id, ..) in now
        .scripts
        .iter()
        .filter(|s| !before.scripts.iter().any(|b| b.0 == s.0))
    {
        sieve_set(c, json!({"accountId": account, "destroy": [id]})).await;
    }
    for (id, name, _, content) in &before.scripts {
        let current = now.scripts.iter().find(|s| &s.0 == id);
        if current.is_some_and(|s| &s.3 == content && &s.1 == name) {
            continue;
        }
        let blob = c
            .upload(content.clone(), "application/sieve")
            .await
            .unwrap();
        sieve_set(
            c,
            json!({"accountId": account, "update": {id: {"name": name, "blobId": blob}}}),
        )
        .await;
    }
    if let Some((id, ..)) = before.scripts.iter().find(|s| s.2 && s.1 != "managed") {
        sieve_set(
            c,
            json!({"accountId": account, "onSuccessActivateScript": id}),
        )
        .await;
    }
    // The out-of-office setting, only if it changed: on Stalwart setting it
    // (even to "off") creates or (de)activates its "managed" script.
    if now.vacation != before.vacation {
        let r = c
            .raw_call(
                &[CORE, VACATION],
                vec![(
                    "VacationResponse/set",
                    json!({"accountId": account, "update": {"singleton": before.vacation}}),
                )],
            )
            .await
            .unwrap();
        assert!(
            r[0]["notUpdated"].is_null() || r[0]["notUpdated"] == json!({}),
            "{r:?}"
        );
    }
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn always_move_mail_from_a_sender() {
    let a = connect("alice@tern.test", "alice-test-pw").await;
    let before = snapshot(&a).await;
    let bob_id = bob_account().await;
    let (password, temp) = bob_password(&bob_id).await;
    let tag = unique("sender-rule");
    // In a task of its own, so alice's filters are restored and the mail
    // deleted even when it fails.
    let outcome = tokio::spawn(scenario(
        tag.clone(),
        password,
        "alice@tern.test",
        "alice-test-pw",
    ))
    .await;

    restore(&a, &before).await;
    purge(&a, &tag).await;
    let r = admin(json!([
        ["Email/query", {"accountId": bob_id, "filter": {"subject": tag}}, "0"],
        ["Email/set", {"accountId": bob_id,
            "#destroy": {"resultOf": "0", "name": "Email/query", "path": "/ids"}}, "1"],
    ]))
    .await;
    assert!(r["methodResponses"][1][0] == "Email/set", "{r}");
    if let Some(id) = temp {
        admin(json!([["x:AppPassword/set", {"accountId": bob_id, "destroy": [id]}, "0"]])).await;
    }
    if let Err(e) = outcome {
        std::panic::resume_unwind(e.into_panic());
    }
    assert_eq!(
        snapshot(&a).await,
        before,
        "alice's filters are as they were"
    );
}

async fn scenario(tag: String, bob_password: String, user: &'static str, password: &'static str) {
    let a = connect(user, password).await;
    let b = connect("bob@tern.test", &bob_password).await;

    // Already in the Inbox before the rule: "also apply to existing mail" finds it.
    let earlier = format!("Earlier {tag}");
    send(&b, user, &earlier).await;
    let inbox = mailbox(&a, |m| m["role"] == "inbox").await;
    let (earlier_id, boxes) = find(&a, &earlier).await;
    assert_eq!(boxes, json!({ inbox.clone(): true }));

    let projects = mailbox(&a, |m| m["name"] == "Projects").await;
    let rule = sender_rule(
        "Mail from Bob",
        "Bob@tern.test",
        FilterAction::Move {
            mailbox_id: projects.clone(),
            mailbox_name: "Projects".into(),
        },
    )
    .unwrap();
    let mut filters = a.load_filters().await.unwrap().filters;
    let kept = filters.clone();
    assert!(filters.add_rule_once(rule.clone()));
    a.save_filters_with(&filters, &[user.into()], &[])
        .await
        .unwrap();
    let saved = a.load_filters().await.unwrap().filters;
    assert_eq!(saved.rules.last(), Some(&rule), "read back from the script");
    assert_eq!(saved.rules.len(), kept.rules.len() + 1, "other rules kept");

    let existing = a
        .emails_from("bob@tern.test", Some(&inbox), false)
        .await
        .unwrap();
    assert!(existing.contains(&earlier_id), "{existing:?}");
    // An exact address match, not text: "ob@tern.test" isn't bob.
    let other = a
        .emails_from("ob@tern.test", Some(&inbox), false)
        .await
        .unwrap();
    assert!(!other.contains(&earlier_id));
    let unread = a.emails_from("bob@tern.test", None, true).await.unwrap();
    assert!(unread.contains(&earlier_id), "still unread");

    // The next mail from bob is filed by the rule on delivery.
    let next = format!("Next {tag}");
    send(&b, user, &next).await;
    let (_, boxes) = find(&a, &next).await;
    assert_eq!(
        boxes,
        json!({ projects.clone(): true }),
        "filed by the rule"
    );
}
