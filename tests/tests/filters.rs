//! Filters and out-of-office against the real Stalwart, with real delivery:
//! bob sends to alice, and we look where it lands (and what bob gets back).
//! Each test restores alice's settings at the end.

use std::time::Duration;

use serde_json::{Value, json};
use tern_core::{
    Address, Condition, Field, FilterAction, Filters, Op, Rule, SCRIPT_NAME, Secret, ServerUrl,
    Vacation,
};
use tern_jmap::{Credentials, JmapClient, JmapError, OutgoingMessage};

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

async fn alice() -> JmapClient {
    connect("alice@tern.test", "alice-test-pw").await
}

async fn bob() -> JmapClient {
    let pw = std::env::var("BOB_APP_PASSWORD")
        .expect("BOB_APP_PASSWORD not set; run via scripts/integration.sh");
    connect("bob@tern.test", &pw).await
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

async fn send(from: &JmapClient, from_addr: &str, to: &str, subject: &str) {
    let msg = OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: Address {
            name: None,
            email: from_addr.into(),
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

/// Emails whose subject contains `subject` (mailboxIds, keywords, subject), polled.
async fn find(c: &JmapClient, subject: &str, n: usize) -> Vec<Value> {
    let account = c.account("x").jmap_account_id;
    for _ in 0..50 {
        let r = c
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![
                    ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
                    (
                        "Email/get",
                        json!({"accountId": account, "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                               "properties": ["subject", "mailboxIds", "keywords"]}),
                    ),
                ],
            )
            .await
            .unwrap();
        let list = r[1]["list"].as_array().cloned().unwrap_or_default();
        if list.len() >= n {
            return list;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    panic!("no {n} email(s) with subject {subject:?}");
}

async fn mailbox_id(c: &JmapClient, name: &str) -> String {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
            vec![("Mailbox/get", json!({"accountId": account}))],
        )
        .await
        .unwrap();
    r[0]["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["name"] == name)
        .unwrap()["id"]
        .as_str()
        .unwrap()
        .to_owned()
}

/// Delete every email whose subject contains one of `subjects` (other tests
/// count the seeded mail).
async fn purge(c: &JmapClient, subjects: &[&str]) {
    let account = c.account("x").jmap_account_id;
    for subject in subjects {
        c.raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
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
}

async fn reset(c: &JmapClient) {
    c.save_filters(&Filters::default(), &[]).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn out_of_office_without_filters_uses_the_standard_setting() {
    let (a, b) = (alice().await, bob().await);
    let away = Filters {
        vacation: Vacation {
            enabled: true,
            subject: "Alice is away".into(),
            text: "Back soon.".into(),
            ..Default::default()
        },
        ..Default::default()
    };
    a.save_filters(&away, &["alice@tern.test".into()])
        .await
        .unwrap();
    let state = a.load_filters().await.unwrap();
    assert!(state.filters_supported && state.vacation_supported);
    assert_eq!(state.filters.vacation, away.vacation);
    assert_eq!(state.other_active, None);

    // Delivery: bob gets the auto-reply.
    let subject = unique("ooo");
    send(&b, "bob@tern.test", "alice@tern.test", &subject).await;
    find(&a, &subject, 1).await;
    find(&b, "Alice is away", 1).await;

    reset(&a).await;
    assert!(!a.load_filters().await.unwrap().filters.vacation.enabled);
    purge(&a, &[&subject]).await;
    purge(&b, &[&subject, "Alice is away"]).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn rules_file_mail_and_keep_the_out_of_office_reply() {
    let (a, b) = (alice().await, bob().await);
    let projects = mailbox_id(&a, "Projects").await;
    let tag = unique("invoice");
    let filters = Filters {
        rules: vec![Rule {
            name: "Invoices".into(),
            conditions: vec![Condition {
                field: Field::Subject,
                op: Op::Contains,
                value: tag.clone(),
            }],
            actions: vec![
                FilterAction::Move {
                    mailbox_id: projects.clone(),
                    mailbox_name: "Projects".into(),
                },
                FilterAction::MarkRead,
            ],
            ..Default::default()
        }],
        vacation: Vacation {
            enabled: true,
            subject: "Filtered away".into(),
            text: "Gone fishing.".into(),
            ..Default::default()
        },
        ..Default::default()
    };
    a.save_filters(&filters, &["alice@tern.test".into()])
        .await
        .unwrap();
    // Read back from our script (the server's own setting now reads "off").
    let state = a.load_filters().await.unwrap();
    assert_eq!(state.filters, filters);

    let subject = format!("Your {tag}");
    send(&b, "bob@tern.test", "alice@tern.test", &subject).await;
    let got = find(&a, &subject, 1).await;
    assert_eq!(
        got[0]["mailboxIds"],
        json!({ projects.clone(): true }),
        "filed by the rule"
    );
    assert_eq!(got[0]["keywords"]["$seen"], true, "marked read");
    find(&b, "Filtered away", 1).await;

    // Rules switched off: the script stays (inactive) with the rule kept for editing.
    let mut off = filters.clone();
    off.rules[0].enabled = false;
    off.vacation.enabled = false;
    a.save_filters(&off, &[]).await.unwrap();
    let state = a.load_filters().await.unwrap();
    assert_eq!(state.filters.rules, off.rules);
    let subject2 = format!("Another {tag}");
    send(&b, "bob@tern.test", "alice@tern.test", &subject2).await;
    let got = find(&a, &subject2, 1).await;
    assert_ne!(
        got[0]["mailboxIds"],
        json!({ projects.clone(): true }),
        "not filed any more"
    );

    reset(&a).await;
    purge(&a, &[&tag]).await;
    purge(&b, &[&tag, "Filtered away"]).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn bad_sieve_is_refused_and_foreign_scripts_are_reported() {
    let a = alice().await;
    let bad = Filters {
        extra: "this is not sieve;".into(),
        ..Default::default()
    };
    let err = a.save_filters(&bad, &[]).await.unwrap_err();
    assert!(matches!(err, JmapError::Rejected(_)), "{err:?}");

    // Another app's active script.
    let account = a.account("x").jmap_account_id;
    let blob = a
        .upload(b"keep;".to_vec(), "application/sieve")
        .await
        .unwrap();
    let r = a
        .raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:sieve"],
            vec![(
                "SieveScript/set",
                json!({"accountId": account, "create": {"o": {"name": "other-app", "blobId": blob}}, "onSuccessActivateScript": "#o"}),
            )],
        )
        .await
        .unwrap();
    let other_id = r[0]["created"]["o"]["id"].as_str().unwrap().to_owned();
    assert_eq!(
        a.load_filters().await.unwrap().other_active.as_deref(),
        Some("other-app")
    );

    // Clean up: deactivate and delete it.
    a.raw_call(
        &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:sieve"],
        vec![(
            "SieveScript/set",
            json!({"accountId": account, "onSuccessDeactivateScript": true}),
        )],
    )
    .await
    .unwrap();
    a.raw_call(
        &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:sieve"],
        vec![(
            "SieveScript/set",
            json!({"accountId": account, "destroy": [other_id]}),
        )],
    )
    .await
    .unwrap();
    reset(&a).await;
    let _ = SCRIPT_NAME;
}
