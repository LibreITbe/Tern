//! The screener against the real Stalwart, with real delivery: a temporary
//! user (created through the admin API, so alice has never heard of them)
//! writes to alice, and we look where it lands. Alice's filters, the Screener
//! folder and every delivered message are put back / removed at the end.

use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;
use std::time::Duration;

use serde_json::{Value, json};
use tern_core::{
    Address, Condition, Field, FilterAction, Filters, Op, Rule, SCRIPT_NAME, Screener, Secret,
    ServerUrl,
};
use tern_jmap::{Credentials, JmapClient, OutgoingMessage};

const CORE: &str = "urn:ietf:params:jmap:core";
const MAIL: &str = "urn:ietf:params:jmap:mail";
const SIEVE: &str = "urn:ietf:params:jmap:sieve";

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

/// Stalwart's management API (admin account from docker-compose).
async fn admin(calls: Value) -> Value {
    reqwest::Client::new()
        .post(format!("{}/jmap/", url()))
        .basic_auth("admin", Some("tern-admin-pw"))
        .json(&json!({"using": [CORE, "urn:stalwart:jmap"], "methodCalls": calls}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap()
}

/// A new user on tern.test (returns the admin id, for removing it).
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

async fn send(from: &JmapClient, from_addr: &str, subject: &str) {
    let msg = OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: Address {
            name: Some("A Stranger".into()),
            email: from_addr.into(),
        },
        to: vec![Address {
            name: None,
            email: "alice@tern.test".into(),
        }],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.into(),
        html: "<p>Hello Alice, we haven't met yet.</p>".into(),
        text: "Hello Alice, we haven't met yet.".into(),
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

/// Deliver `message` to alice over SMTP, as another server would (port 12525 = container 25).
fn smtp_deliver(from: &str, message: &str) {
    let addr = std::env::var("TERN_STALWART_SMTP").unwrap_or("127.0.0.1:12525".into());
    let stream = TcpStream::connect(addr).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(15)))
        .unwrap();
    let mut reader = BufReader::new(stream.try_clone().unwrap());
    let mut w = stream;
    let mut expect = |code: &str| loop {
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert!(
            line.starts_with(code),
            "SMTP: expected {code}, got {line:?}"
        );
        if line.as_bytes().get(3) != Some(&b'-') {
            break;
        }
    };
    expect("220");
    for (cmd, code) in [
        ("EHLO mx.example.net".to_owned(), "250"),
        (format!("MAIL FROM:<{from}>"), "250"),
        ("RCPT TO:<alice@tern.test>".to_owned(), "250"),
        ("DATA".to_owned(), "354"),
    ] {
        write!(w, "{cmd}\r\n").unwrap();
        expect(code);
    }
    write!(w, "{}\r\n.\r\n", message.replace('\n', "\r\n")).unwrap();
    expect("250");
    write!(w, "QUIT\r\n").unwrap();
}

/// The one email whose subject contains `subject`: (mailboxIds, keywords), polled.
async fn find(c: &JmapClient, subject: &str) -> (Value, Value) {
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
                               "properties": ["mailboxIds", "keywords"]}),
                    ),
                ],
            )
            .await
            .unwrap();
        if let Some(e) = r[1]["list"].get(0) {
            return (e["mailboxIds"].clone(), e["keywords"].clone());
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    panic!("no email with subject {subject:?}");
}

async fn mailboxes(c: &JmapClient) -> Vec<Value> {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &[CORE, MAIL],
            vec![("Mailbox/get", json!({"accountId": account}))],
        )
        .await
        .unwrap();
    r[0]["list"].as_array().unwrap().clone()
}

async fn role_id(c: &JmapClient, role: &str) -> String {
    mailboxes(c)
        .await
        .iter()
        .find(|m| m["role"] == role)
        .unwrap()["id"]
        .as_str()
        .unwrap()
        .to_owned()
}

/// Sieve scripts: (id, name).
async fn scripts(c: &JmapClient) -> Vec<(String, String)> {
    let account = c.account("x").jmap_account_id;
    let r = c
        .raw_call(
            &[CORE, SIEVE],
            vec![("SieveScript/get", json!({"accountId": account}))],
        )
        .await
        .unwrap();
    r[0]["list"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| {
            (
                s["id"].as_str().unwrap().to_owned(),
                s["name"].as_str().unwrap().to_owned(),
            )
        })
        .collect()
}

/// What the test saw, checked after cleaning up.
#[derive(Debug, Default)]
struct Seen {
    screener_id: String,
    first: Value,
    by_rule: Value,
    spam: Value,
    blocked: (Value, Value),
    let_in: Value,
}

async fn run(token: String, stranger: String, password: String) -> Seen {
    let a = alice().await;
    let s = connect(&stranger, &password).await;
    let original = a.load_filters().await.unwrap().filters;
    let archive = role_id(&a, "archive").await;
    let own = vec!["alice@tern.test".to_owned()];
    let known = vec!["friend@tern.test".to_owned()];

    // Screener on, plus a rule that files mail with a keyword (it wins).
    let mut f = Filters {
        rules: vec![Rule {
            name: "Rule check".into(),
            conditions: vec![Condition {
                field: Field::Subject,
                op: Op::Contains,
                value: format!("rulecheck-{token}"),
            }],
            actions: vec![FilterAction::Move {
                mailbox_id: archive.clone(),
                mailbox_name: "Archive".into(),
            }],
            ..Default::default()
        }],
        screener: Screener {
            enabled: true,
            ..Default::default()
        },
        ..original.clone()
    };
    f = a.save_filters_with(&f, &own, &known).await.unwrap();
    let mut seen = Seen {
        screener_id: f.screener.mailbox_id.clone(),
        ..Default::default()
    };
    assert!(!seen.screener_id.is_empty(), "the Screener folder was made");
    assert_eq!(
        a.load_filters().await.unwrap().filters.screener,
        f.screener,
        "stored in the filters JSON"
    );

    send(&s, &stranger, &format!("first-{token}")).await;
    seen.first = find(&a, &format!("first-{token}")).await.0;
    send(&s, &stranger, &format!("rulecheck-{token}")).await;
    seen.by_rule = find(&a, &format!("rulecheck-{token}")).await.0;

    // Spam (fails DMARC) from an unknown sender keeps going to Junk.
    let spam = format!("spamcheck-{token}");
    smtp_deliver(
        "service@paypal.com",
        &format!(
            "From: Paypal <service@paypal.com>\nTo: alice@tern.test\nSubject: {spam}\n\
             Message-ID: <{spam}@example.net>\nDate: Wed, 25 Nov 2026 22:00:00 +0000\n\nPlease log in.\n"
        ),
    );
    seen.spam = find(&a, &spam).await.0;

    // Blocked: Trash, read.
    f.screener.decide(&stranger, false);
    f = a.save_filters_with(&f, &own, &known).await.unwrap();
    send(&s, &stranger, &format!("blocked-{token}")).await;
    seen.blocked = find(&a, &format!("blocked-{token}")).await;

    // Let in: the Inbox.
    f.screener.decide(&stranger.to_uppercase(), true);
    a.save_filters_with(&f, &own, &known).await.unwrap();
    send(&s, &stranger, &format!("letin-{token}")).await;
    seen.let_in = find(&a, &format!("letin-{token}")).await.0;
    seen
}

#[tokio::test]
#[ignore = "needs local Stalwart (scripts/integration.sh)"]
async fn first_time_senders_wait_in_the_screener() {
    let token = format!(
        "scr{}x{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis()
    );
    let name = format!("stranger-{token}");
    let stranger = format!("{name}@tern.test");
    let password = format!("pw-{token}-long-enough");

    // State to put back.
    let a = alice().await;
    let before = a.load_filters().await.unwrap().filters;
    let had_scripts: Vec<String> = scripts(&a).await.into_iter().map(|s| s.1).collect();
    let had_folder: Vec<String> = mailboxes(&a)
        .await
        .iter()
        .map(|m| m["id"].as_str().unwrap().to_owned())
        .collect();
    let user = create_user(&name, &password).await;

    // Run in a task so a failure still cleans up.
    let outcome = tokio::spawn(run(token.clone(), stranger.clone(), password)).await;

    // --- clean up --------------------------------------------------------------------
    let a = alice().await;
    let account = a.account("x").jmap_account_id;
    for prefix in ["first", "rulecheck", "spamcheck", "blocked", "letin"] {
        a.raw_call(
            &[CORE, MAIL],
            vec![
                ("Email/query", json!({"accountId": account, "filter": {"subject": format!("{prefix}-{token}")}})),
                ("Email/set", json!({"accountId": account,
                    "#destroy": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}})),
            ],
        )
        .await
        .unwrap();
    }
    a.save_filters(&before, &["alice@tern.test".to_owned()])
        .await
        .unwrap();
    // Saving makes "tern" and (switching the out-of-office reply off) Stalwart's
    // "managed" script: remove what wasn't there (all inactive now).
    let added: Vec<String> = scripts(&a)
        .await
        .into_iter()
        .filter(|(_, name)| !had_scripts.contains(name))
        .map(|(id, name)| {
            assert!(name == SCRIPT_NAME || name == "managed", "{name}");
            id
        })
        .collect();
    if !added.is_empty() {
        let r = a
            .raw_call(
                &[CORE, SIEVE],
                vec![(
                    "SieveScript/set",
                    json!({"accountId": account, "destroy": added}),
                )],
            )
            .await
            .unwrap();
        assert!(r[0]["destroyed"].is_array(), "{r:?}");
    }
    let new_folders: Vec<String> = mailboxes(&a)
        .await
        .iter()
        .map(|m| m["id"].as_str().unwrap().to_owned())
        .filter(|id| !had_folder.contains(id))
        .collect();
    if !new_folders.is_empty() {
        a.raw_call(
            &[CORE, MAIL],
            vec![(
                "Mailbox/set",
                json!({"accountId": account, "destroy": new_folders,
                "onDestroyRemoveEmails": true}),
            )],
        )
        .await
        .unwrap();
    }
    admin(json!([["x:Account/set", {"destroy": [user]}, "0"]])).await;
    assert_eq!(a.load_filters().await.unwrap().filters, before, "restored");

    // --- check -----------------------------------------------------------------------
    let seen = outcome.expect("the test body ran");
    let only = |mailboxes: &Value, id: &str| {
        mailboxes.as_object().map(|m| m.len()) == Some(1) && mailboxes[id] == true
    };
    assert!(only(&seen.first, &seen.screener_id), "screened: {seen:?}");
    let archive = role_id(&a, "archive").await;
    assert!(
        only(&seen.by_rule, &archive),
        "a filing rule wins: {seen:?}"
    );
    let junk = role_id(&a, "junk").await;
    assert!(only(&seen.spam, &junk), "spam stays in Junk: {seen:?}");
    let trash = role_id(&a, "trash").await;
    assert!(only(&seen.blocked.0, &trash), "blocked: {seen:?}");
    assert_eq!(seen.blocked.1["$seen"], true, "blocked mail is marked read");
    let inbox = role_id(&a, "inbox").await;
    assert!(only(&seen.let_in, &inbox), "let in: {seen:?}");
}
