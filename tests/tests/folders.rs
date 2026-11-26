//! Mail folder management (`Mailbox/set`) and "mark all as read" against the
//! real Stalwart. Cleans up after itself.

use serde_json::json;
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient, MailServer};

const MAIL: [&str; 2] = ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"];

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

fn unique(s: &str) -> String {
    format!(
        "{s}-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    )
}

/// Put an unread message into `mailbox` (Email/import); returns its id.
async fn import(c: &JmapClient, mailbox: &str, subject: &str) -> String {
    let raw = format!(
        "From: carol@example.com\r\nTo: alice@tern.test\r\nSubject: {subject}\r\n\
         Message-ID: <{subject}@tern.test>\r\nDate: Thu, 26 Nov 2026 10:00:00 +0000\r\n\r\nhello\r\n"
    );
    let blob = c.upload(raw.into_bytes(), "message/rfc822").await.unwrap();
    let r = c
        .raw_call(
            &MAIL,
            vec![(
                "Email/import",
                json!({ "accountId": c.mail_account_id(), "emails": { "m": {
                    "blobId": blob, "mailboxIds": { mailbox: true }, "keywords": {},
                } } }),
            )],
        )
        .await
        .unwrap();
    r[0]["created"]["m"]["id"].as_str().unwrap().to_owned()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn create_rename_mark_read_and_delete_folders() {
    let c = alice().await;
    let top_name = unique("Tern folder");
    let top = c.create_mailbox(None, &top_name).await.unwrap();
    let child = c.create_mailbox(Some(&top), "Child").await.unwrap();
    let grandchild = c.create_mailbox(Some(&child), "Grandchild").await.unwrap();

    let boxes = c.mailboxes().await.unwrap().list;
    let t = boxes.iter().find(|m| m.id == top).unwrap();
    assert_eq!(
        (t.name.as_str(), t.parent_id.as_deref()),
        (top_name.as_str(), None)
    );
    let rights = t.rights.expect("myRights is returned");
    assert!(
        rights.may_rename && rights.may_delete && rights.may_create_child && rights.may_set_seen
    );
    let g = boxes.iter().find(|m| m.id == grandchild).unwrap();
    assert_eq!(g.parent_id.as_deref(), Some(child.as_str()));

    // A sibling with the same name is refused.
    let clash = c.create_mailbox(Some(&top), "Child").await;
    println!("same-name create: {clash:?}");
    assert!(clash.is_err(), "duplicate sibling names are refused");

    c.rename_mailbox(&child, "Renamed").await.unwrap();
    let boxes = c.mailboxes().await.unwrap().list;
    assert_eq!(
        boxes.iter().find(|m| m.id == child).unwrap().name,
        "Renamed"
    );

    // Mail in the grandchild: mark all as read, server side.
    let e1 = import(&c, &grandchild, &unique("folder-test-1")).await;
    let e2 = import(&c, &grandchild, &unique("folder-test-2")).await;
    assert_eq!(c.mark_mailbox_read(&grandchild).await.unwrap(), 2);
    assert_eq!(c.mark_mailbox_read(&grandchild).await.unwrap(), 0);
    let boxes = c.mailboxes().await.unwrap().list;
    let g = boxes.iter().find(|m| m.id == grandchild).unwrap();
    assert_eq!((g.total_emails, g.unread_emails), (2, 0));

    // A folder with subfolders, or with mail unless asked to remove it, stays.
    let r = c.destroy_mailboxes(std::slice::from_ref(&top), true).await;
    println!("parent with children: {r:?}");
    assert!(r.is_err());
    let r = c
        .destroy_mailboxes(std::slice::from_ref(&grandchild), false)
        .await;
    println!("non-empty without onDestroyRemoveEmails: {r:?}");
    assert!(r.is_err());

    // The whole subtree, deepest first, in one call, mail included.
    c.destroy_mailboxes(&[grandchild.clone(), child.clone(), top.clone()], true)
        .await
        .unwrap();
    let boxes = c.mailboxes().await.unwrap().list;
    assert!(
        !boxes
            .iter()
            .any(|m| [&top, &child, &grandchild].contains(&&m.id)),
        "all three folders are gone"
    );
    let r = c
        .raw_call(
            &MAIL,
            vec![(
                "Email/get",
                json!({ "accountId": c.mail_account_id(), "ids": [e1, e2], "properties": ["id"] }),
            )],
        )
        .await
        .unwrap();
    assert_eq!(
        r[0]["notFound"].as_array().map_or(0, Vec::len),
        2,
        "the mail in the folder was deleted with it"
    );
}
