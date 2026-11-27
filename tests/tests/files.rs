//! File storage (FileNode, draft spec) against the real Stalwart, including
//! reusing blobs between files and mail. Cleans up after itself.

use serde_json::json;
use tern_core::{FileNode, Secret, ServerUrl};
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

fn unique(s: &str) -> String {
    format!(
        "{s}-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    )
}

async fn nodes(c: &JmapClient) -> Vec<FileNode> {
    c.all_file_nodes()
        .await
        .unwrap()
        .list
        .iter()
        .filter_map(FileNode::from_json)
        .collect()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn folders_and_files_round_trip() {
    let c = alice().await;
    assert!(c.supports_files());
    let start = c.all_file_nodes().await.unwrap().state;
    let top = unique("Tern test");
    let folder = c.create_folder(None, &top).await.unwrap();
    let sub = c.create_folder(Some(&folder), "Sub").await.unwrap();

    // Upload, then the same name again: numbered.
    let blob = c
        .upload(b"hello files\n".to_vec(), "text/plain")
        .await
        .unwrap();
    let (f1, n1) = c
        .create_file_unique(Some(&folder), "notes.txt", &blob, "text/plain")
        .await
        .unwrap();
    let (f2, n2) = c
        .create_file_unique(Some(&folder), "notes.txt", &blob, "text/plain")
        .await
        .unwrap();
    assert_eq!((n1.as_str(), n2.as_str()), ("notes.txt", "notes (2).txt"));
    assert!(
        c.create_file(Some(&folder), "notes.txt", &blob, "text/plain")
            .await
            .is_err(),
        "plain create refuses clashes"
    );

    // Rename and move.
    c.update_file_node(&f2, Some("renamed.txt"), Some(Some(&sub)))
        .await
        .unwrap();
    let all = nodes(&c).await;
    let moved = all.iter().find(|n| n.id == f2).unwrap();
    assert_eq!(
        (moved.name.as_str(), moved.parent_id.as_deref()),
        ("renamed.txt", Some(sub.as_str()))
    );
    let file = all.iter().find(|n| n.id == f1).unwrap();
    assert!(!file.is_folder && file.size == 12);
    assert_eq!(
        c.download(file.blob_id.as_ref().unwrap()).await.unwrap(),
        b"hello files\n"
    );

    // Changes since the start include all of it.
    let ch = c.file_node_changes(&start).await.unwrap();
    for id in [&folder, &sub, &f1, &f2] {
        assert!(ch.changed.iter().any(|n| n["id"] == id.as_str()), "{id}");
    }

    // A non-empty folder needs the recursive delete.
    assert!(
        c.destroy_file_nodes(std::slice::from_ref(&folder), false)
            .await
            .is_err()
    );
    c.destroy_file_nodes(std::slice::from_ref(&folder), true)
        .await
        .unwrap();
    let after = c.file_node_changes(&ch.new_state).await.unwrap();
    assert!(after.destroyed.contains(&folder) && after.destroyed.contains(&f1));
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn blobs_move_between_mail_and_files() {
    let c = alice().await;
    let account = c.account("x").jmap_account_id;
    // The seeded newsletter's PDF attachment.
    let r = c
        .raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
            vec![
                ("Email/query", json!({"accountId": account, "filter": {"subject": "Rich newsletter"}})),
                ("Email/get", json!({"accountId": account, "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                                     "properties": ["attachments"]})),
            ],
        )
        .await
        .unwrap();
    let pdf = r[1]["list"][0]["attachments"]
        .as_array()
        .unwrap()
        .iter()
        .find(|a| a["type"] == "application/pdf")
        .unwrap()
        .clone();
    let name = unique("report") + ".pdf";
    // Save to Files: the attachment's blob is used as is.
    let (id, _) = c
        .create_file_unique(
            None,
            &name,
            pdf["blobId"].as_str().unwrap(),
            "application/pdf",
        )
        .await
        .unwrap();
    let saved = nodes(&c).await.into_iter().find(|n| n.id == id).unwrap();
    assert_eq!(saved.size, pdf["size"].as_u64().unwrap());
    let bytes = c.download(saved.blob_id.as_ref().unwrap()).await.unwrap();
    assert!(bytes.starts_with(b"%PDF"));

    // Attach from Files: the file's blob works as a mail attachment.
    let subject = unique("from files");
    let msg = tern_jmap::OutgoingMessage {
        request_receipt: false,
        follow_up_at: None,
        from: tern_core::Address {
            name: None,
            email: "alice@tern.test".into(),
        },
        to: vec![tern_core::Address {
            name: None,
            email: "alice@tern.test".into(),
        }],
        cc: vec![],
        bcc: vec![],
        reply_to: vec![],
        subject: subject.clone(),
        html: "<p>see attached</p>".into(),
        text: "see attached".into(),
        inline: vec![],
        attachments: vec![tern_jmap::OutgoingPart {
            name: Some(name.clone()),
            mime_type: "application/pdf".into(),
            cid: None,
            content: tern_jmap::PartContent::Blob(saved.blob_id.clone().unwrap()),
        }],
        in_reply_to: vec![],
        references: vec![],
    };
    let identity = c.identities().await.unwrap()[0].id.clone();
    c.send(&msg, &identity, None, tern_jmap::Hold::Now)
        .await
        .unwrap();
    let mut found = None;
    for _ in 0..50 {
        let r = c
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![
                    ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
                    ("Email/get", json!({"accountId": account, "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                                         "properties": ["attachments"]})),
                ],
            )
            .await
            .unwrap();
        if r[1]["list"].as_array().is_some_and(|l| l.len() >= 2) {
            found = Some(r[1]["list"].clone());
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    }
    let emails = found.expect("sent and received copies");
    for e in emails.as_array().unwrap() {
        assert_eq!(e["attachments"][0]["name"], name.as_str());
        assert_eq!(e["attachments"][0]["size"], pdf["size"]);
    }

    // Clean up (other tests count alice's mail).
    let ids: Vec<String> = emails
        .as_array()
        .unwrap()
        .iter()
        .map(|e| e["id"].as_str().unwrap().to_owned())
        .collect();
    c.raw_call(
        &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
        vec![("Email/set", json!({"accountId": account, "destroy": ids}))],
    )
    .await
    .unwrap();
    c.destroy_file_nodes(&[id], false).await.unwrap();
}
