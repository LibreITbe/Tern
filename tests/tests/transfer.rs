//! Import / export against the real Stalwart: a 3-message mbox is read with
//! `tern_core::mbox`, uploaded and `Email/import`ed into a temporary folder
//! (subjects, read/flagged state and received dates checked), exported back
//! (blobs → mboxrd) and compared, then the folder is deleted.

use serde_json::{Value, json};
use tern_core::mbox::{self, MailFlags, MboxReader};
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, ImportItem, Imported, JmapClient, Upload};

const MAIL: [&str; 2] = ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"];

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

/// Stalwart's management API (admin account from docker-compose).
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

/// A temporary user on tern.test (uploads count against a per-account
/// quota, so tests never use alice's); returns (admin id, client).
async fn temp_user(name: &str) -> (String, JmapClient) {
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
    let password = "transfer-test-pw";
    let r = admin(json!([["x:Account/set", {"create": {"u": {
        "@type": "User", "name": name, "domainId": domain,
        "credentials": {"0": {"@type": "Password", "secret": password}},
        "roles": {"@type": "User"}, "permissions": {"@type": "Inherit"}}}}, "0"]]))
    .await;
    let id = r["methodResponses"][0][1]["created"]["u"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("creating the user failed: {r}"))
        .to_owned();
    let c = JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: format!("{name}@tern.test"),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap();
    (id, c)
}

async fn remove_user(id: &str) {
    admin(json!([["x:Account/set", {"destroy": [id]}, "0"]])).await;
}

fn unique(s: &str) -> String {
    format!(
        "{s}{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis()
    )
}

/// Three messages as Thunderbird / mutt would store them: read (Status),
/// unread, read + flagged (X-Mozilla-Status); an escaped `>From ` body line;
/// CRLF in the second one.
fn sample(tag: &str) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(
        format!(
            "From carol@example.com Mon Mar  2 09:15:00 2026\n\
             From: Carol <carol@example.com>\n\
             To: alice@tern.test\n\
             Subject: {tag} one\n\
             Message-ID: <{tag}-1@example.com>\n\
             Date: Mon, 02 Mar 2026 10:15:00 +0100\n\
             Status: RO\n\
             \n\
             First body.\n\
             >From the archives.\n\
             \n"
        )
        .as_bytes(),
    );
    out.extend_from_slice(
        format!(
            "From dave@example.com Tue Mar  3 12:00:00 2026\r\n\
             From: dave@example.com\r\n\
             To: alice@tern.test\r\n\
             Subject: {tag} two\r\n\
             Message-ID: <{tag}-2@example.com>\r\n\
             Date: Tue, 03 Mar 2026 12:00:00 +0000\r\n\
             Status: O\r\n\
             \r\n\
             Second body.\r\n\
             \r\n"
        )
        .as_bytes(),
    );
    out.extend_from_slice(
        format!(
            "From - Wed Mar  4 08:30:00 2026\n\
             X-Mozilla-Status: 0005\n\
             X-Mozilla-Status2: 00000000\n\
             From: Erin <erin@example.com>\n\
             To: alice@tern.test\n\
             Subject: {tag} three\n\
             Message-ID: <{tag}-3@example.com>\n\
             Date: Wed, 04 Mar 2026 08:30:00 +0000\n\
             \n\
             Third body.\n"
        )
        .as_bytes(),
    );
    out
}

fn read(data: &[u8]) -> Vec<mbox::MboxMessage> {
    MboxReader::new(data, 1 << 20)
        .collect::<std::io::Result<Vec<_>>>()
        .unwrap()
}

/// The message without status headers, CRLF → LF (the server may store either).
fn normalized(data: &[u8]) -> String {
    String::from_utf8_lossy(data)
        .replace("\r\n", "\n")
        .lines()
        .filter(|l| {
            !(l.starts_with("Status:")
                || l.starts_with("X-Status:")
                || l.starts_with("X-Mozilla-Status:"))
        })
        .collect::<Vec<_>>()
        .join("\n")
        .trim_end()
        .to_owned()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn import_an_mbox_and_export_it_back() {
    let (user, c) = temp_user(&unique("mboxtest")).await;
    let tag = unique("mbox");
    let folder = c.create_mailbox(None, &tag).await.unwrap();

    // Import.
    let original = sample(&tag);
    let messages = read(&original);
    assert_eq!(messages.len(), 3);
    let mut items = Vec::new();
    for m in &messages {
        let flags = MailFlags::from_headers(&m.data).unwrap();
        let blob = match c.upload_message(m.data.clone()).await.unwrap() {
            Upload::Blob(b) => b,
            Upload::Throttled(why) => {
                panic!("Stalwart's upload quota is used up ({why}); it frees up within the hour")
            }
        };
        items.push(ImportItem {
            blob_id: blob,
            keywords: flags.keywords().into_iter().map(str::to_owned).collect(),
            received_at: m.from_date,
        });
    }
    let outcomes = c.import_emails(&folder, &items).await.unwrap();
    assert!(
        outcomes.iter().all(|o| matches!(o, Imported::Created(_))),
        "{outcomes:?}"
    );

    // What the server has.
    let ids = c.mailbox_email_ids(&folder).await.unwrap();
    assert_eq!(ids.len(), 3);
    let info = c.export_info(&ids).await.unwrap();
    let subjects: Vec<&str> = info.iter().map(|e| e.subject.as_str()).collect();
    assert_eq!(
        subjects,
        [
            format!("{tag} one"),
            format!("{tag} two"),
            format!("{tag} three")
        ],
        "oldest first, by the From-line dates"
    );
    let seen: Vec<bool> = info
        .iter()
        .map(|e| e.keywords.iter().any(|k| k == "$seen"))
        .collect();
    assert_eq!(seen, [true, false, true]);
    assert!(info[2].keywords.iter().any(|k| k == "$flagged"));
    assert!(!info[0].keywords.iter().any(|k| k == "$flagged"));
    // receivedAt = the From line's date (UTC).
    assert_eq!(
        info.iter().map(|e| e.received_at).collect::<Vec<_>>(),
        messages
            .iter()
            .map(|m| m.from_date.unwrap())
            .collect::<Vec<_>>()
    );
    assert_eq!(info[0].sender.as_deref(), Some("carol@example.com"));

    // Export back to mbox and compare.
    let mut exported = Vec::new();
    for e in &info {
        let data = c.download_message(&e.blob_id, e.size).await.unwrap();
        mbox::write_message(
            &mut exported,
            e.sender.as_deref().unwrap_or(""),
            e.received_at,
            &data,
            MailFlags::from_keywords(e.keywords.iter().map(String::as_str)),
        )
        .unwrap();
    }
    let back = read(&exported);
    assert_eq!(back.len(), 3);
    for (got, want) in back.iter().zip(&messages) {
        assert_eq!(got.from_date, want.from_date);
        assert_eq!(normalized(&got.data), normalized(&want.data));
        let (g, w) = (
            MailFlags::from_headers(&got.data).unwrap(),
            MailFlags::from_headers(&want.data).unwrap(),
        );
        assert_eq!((g.seen, g.flagged), (w.seen, w.flagged));
    }
    assert!(
        String::from_utf8_lossy(&exported).contains("\n>From the archives.\n"),
        "escaped again on export"
    );

    // Importing the same blob again: Stalwart makes a second copy (no
    // duplicate detection), so the importer can't rely on `alreadyExists`.
    let again = c.import_emails(&folder, &items[..1]).await.unwrap();
    assert!(matches!(again[0], Imported::Created(_)), "{again:?}");

    // Clean up.
    c.raw_call(
        &MAIL,
        vec![(
            "Mailbox/set",
            json!({ "accountId": c.mail_account_id(), "destroy": [folder], "onDestroyRemoveEmails": true }),
        )],
    )
    .await
    .unwrap();
    remove_user(&user).await;
}

/// Stalwart's upload quota (1000 files or 50 MB per account) and whether
/// blobs stop counting once `Email/import` references them.
#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn upload_quota_and_imported_blobs() {
    let (user, c) = temp_user(&unique("quotatest")).await;
    let folder = c.create_mailbox(None, "Quota").await.unwrap();
    let message = |i: usize| {
        let mut m = format!("From: a@example.com\r\nSubject: big {i}\r\n\r\n").into_bytes();
        m.extend(std::iter::repeat_n(b'x', 9_000_000));
        m.extend_from_slice(b"\r\n");
        m
    };
    let mut blobs = Vec::new();
    let mut throttled = None;
    for i in 0..8 {
        match c.upload_message(message(i)).await.unwrap() {
            Upload::Blob(b) => blobs.push(b),
            Upload::Throttled(why) => {
                throttled = Some(why);
                break;
            }
        }
    }
    eprintln!("uploaded {} x 9 MB, then: {throttled:?}", blobs.len());
    assert!(throttled.is_some(), "the quota stops uploads past 50 MB");
    let items: Vec<ImportItem> = blobs
        .iter()
        .map(|b| ImportItem {
            blob_id: b.clone(),
            keywords: vec![],
            received_at: None,
        })
        .collect();
    let outcomes = c.import_emails(&folder, &items).await.unwrap();
    assert!(outcomes.iter().all(|o| matches!(o, Imported::Created(_))));
    let after = c.upload_message(message(99)).await.unwrap();
    eprintln!("after importing them: {after:?}");
    remove_user(&user).await;
    // Verified on v1.2: referenced blobs still count until they expire, so
    // importing doesn't make room; the importer has to wait.
    assert!(matches!(after, Upload::Throttled(_)), "{after:?}");
}
