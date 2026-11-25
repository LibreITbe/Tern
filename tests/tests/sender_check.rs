//! SPF / DKIM / DMARC: mail arriving over SMTP (as from another server) carries
//! Stalwart's `Authentication-Results` on top; a forged copy below it is ignored.

use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;
use std::time::Duration;

use serde_json::json;
use tern_core::{Secret, SenderVerdict, ServerUrl};
use tern_jmap::{Credentials, JmapClient};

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

/// Deliver `message` to alice over SMTP (port 12525 = the container's 25).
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

async fn find(c: &JmapClient, subject: &str) -> Option<String> {
    let account = c.account("x").jmap_account_id;
    for _ in 0..20 {
        let r = c
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![
                    (
                        "Email/query",
                        json!({"accountId": account, "filter": {"subject": subject}}),
                    ),
                    (
                        "Email/get",
                        json!({"accountId": account, "properties": ["threadId"],
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                    ),
                ],
            )
            .await
            .unwrap();
        if let Some(t) = r[1]["list"][0]["threadId"].as_str() {
            return Some(t.to_owned());
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    None
}

async fn purge(c: &JmapClient, subject: &str) {
    let account = c.account("x").jmap_account_id;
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

#[tokio::test]
#[ignore = "needs local Stalwart (scripts/integration.sh)"]
async fn spoofed_sender_fails_dmarc_despite_a_forged_header() {
    let subject = "Sender check spoof";
    let message = format!(
        "From: Paypal <service@paypal.com>\nTo: alice@tern.test\nSubject: {subject}\n\
         Message-ID: <spoof-check@example.net>\nDate: Wed, 25 Nov 2026 22:00:00 +0000\n\
         Authentication-Results: tern.test; dkim=pass header.d=paypal.com; spf=pass; dmarc=pass\n\n\
         Please log in.\n"
    );
    smtp_deliver("service@paypal.com", &message);

    let a = alice().await;
    let thread = find(&a, subject).await.expect("delivered");
    let email = &a.thread_emails(&thread).await.unwrap()[0];
    let check = email
        .sender_check
        .as_ref()
        .expect("Stalwart recorded results");
    purge(&a, subject).await;

    assert_eq!(check.verdict, SenderVerdict::Failed);
    assert_eq!(check.from_domain.as_deref(), Some("paypal.com"));
    assert_eq!(check.dmarc.as_ref().unwrap().result, "fail");
    assert_ne!(check.spf.as_ref().unwrap().result, "pass");
    assert!(check.dkim.is_none(), "the forged dkim=pass is not used");
}

#[tokio::test]
#[ignore = "needs local Stalwart (scripts/integration.sh)"]
async fn seeded_mail_has_no_check() {
    let a = alice().await;
    let thread = find(&a, "Plain hello").await.expect("seeded");
    let email = &a.thread_emails(&thread).await.unwrap()[0];
    assert!(email.sender_check.is_none());
}
