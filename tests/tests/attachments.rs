//! The attachments view against a real Stalwart seeded by `tests/seed_mail.py`
//! (read-only: the "Rich newsletter" has an inline cid: logo and report.pdf).

use tern_core::{AttachmentKind, Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient, MailServer};

async fn alice() -> JmapClient {
    let url = std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into());
    JmapClient::connect(
        &ServerUrl::parse(&url).unwrap(),
        &Credentials::Basic {
            username: "alice@tern.test".into(),
            password: Secret::new("alice-test-pw"),
        },
    )
    .await
    .unwrap()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn lists_attachments_without_inline_logos() {
    let client = alice().await;
    let boxes = client.mailboxes().await.unwrap().list;
    let exclude: Vec<String> = boxes
        .iter()
        .filter(|m| matches!(m.role.as_deref(), Some("trash" | "junk")))
        .map(|m| m.id.clone())
        .collect();
    let page = client.attachment_page(&exclude, 0, 100).await.unwrap();
    assert!(!page.emails.is_empty());
    assert!(page.total.unwrap() as usize >= page.emails.len());
    // Newest first.
    assert!(page.emails.windows(2).all(|w| w[0].1 >= w[1].1));

    let report = page
        .items
        .iter()
        .find(|i| i.name.as_deref() == Some("report.pdf"))
        .expect("report.pdf is listed");
    assert_eq!(report.kind, AttachmentKind::Pdf);
    assert!(report.size > 0 && !report.blob_id.is_empty());
    assert!(report.from.is_some() && !report.thread_id.is_empty());
    assert!(!report.mailbox_ids.iter().any(|m| exclude.contains(m)));
    // The newsletter's inline cid: logo is not a file someone sent.
    assert!(
        !page
            .items
            .iter()
            .any(|i| i.email_id == report.email_id && i.kind == AttachmentKind::Image),
        "inline logo skipped"
    );
    // Every listed email is one of the page's emails.
    assert!(
        page.items
            .iter()
            .all(|i| page.emails.iter().any(|(id, _)| id == &i.email_id))
    );

    // Paging continues where the first page ended.
    let second = client.attachment_page(&exclude, 1, 1).await.unwrap();
    if page.emails.len() > 1 {
        assert_eq!(second.emails[0].0, page.emails[1].0);
    }
}
