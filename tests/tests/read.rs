//! Reading mail from a real Stalwart seeded by `tests/seed_mail.py`.
//! Run with `scripts/integration.sh`.

use tern_core::{Secret, ServerUrl};
use tern_jmap::{BodyPart, Credentials, JmapClient, MailServer, PageStart};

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

async fn inbox_id(client: &JmapClient) -> String {
    let boxes = client.mailboxes().await.unwrap().list;
    boxes
        .iter()
        .find(|m| m.role.as_deref() == Some("inbox"))
        .unwrap()
        .id
        .clone()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn mailboxes_include_roles_and_subfolder() {
    let client = alice().await;
    let boxes = client.mailboxes().await.unwrap().list;
    let inbox = boxes
        .iter()
        .find(|m| m.role.as_deref() == Some("inbox"))
        .unwrap();
    for role in ["sent", "drafts", "trash", "junk"] {
        assert!(
            boxes.iter().any(|m| m.role.as_deref() == Some(role)),
            "{role}"
        );
    }
    let projects = boxes.iter().find(|m| m.name == "Projects").unwrap();
    assert_eq!(projects.parent_id.as_deref(), Some(inbox.id.as_str()));
    assert_eq!(projects.total_emails, 1);
    assert_eq!(inbox.total_emails, 4);
    assert_eq!(inbox.unread_emails, 1, "only the newsletter is unread");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn thread_page_is_newest_first_and_collapsed() {
    let client = alice().await;
    let page = client
        .query_mailbox(&inbox_id(&client).await, &PageStart::Position(0), 50)
        .await
        .unwrap();
    let subjects: Vec<&str> = page.emails.iter().map(|e| e.subject.as_str()).collect();
    assert_eq!(subjects, ["Re: Lunch?", "Rich newsletter", "Plain hello"]);
    assert_eq!(page.total, Some(3));

    let lunch = &page.emails[0];
    assert_eq!(lunch.thread_size, 2);
    assert!(lunch.seen && lunch.flagged);
    assert_eq!(lunch.from[0].email, "alice@tern.test");

    let news = &page.emails[1];
    assert!(!news.seen);
    assert!(news.has_attachment);
    assert_eq!(news.from[0].name.as_deref(), Some("News"));
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn thread_page_paginates() {
    let client = alice().await;
    let inbox = inbox_id(&client).await;
    let first = client
        .query_mailbox(&inbox, &PageStart::Position(0), 2)
        .await
        .unwrap();
    let second = client
        .query_mailbox(&inbox, &PageStart::Position(2), 2)
        .await
        .unwrap();
    assert_eq!(first.emails.len(), 2);
    assert_eq!(second.emails.len(), 1);
    assert_eq!(second.position, 2);
    assert_eq!(second.emails[0].subject, "Plain hello");

    // Anchored: right after the last row of the first page.
    let anchored = client
        .query_mailbox(&inbox, &PageStart::After(first.emails[1].id.clone()), 2)
        .await
        .unwrap();
    assert_eq!(anchored.emails.len(), 1);
    assert_eq!(anchored.emails[0].subject, "Plain hello");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn list_page_includes_every_email_of_its_threads() {
    let client = alice().await;
    let page = client
        .query_mailbox(&inbox_id(&client).await, &PageStart::Position(0), 1)
        .await
        .unwrap();
    assert_eq!(page.emails.len(), 1, "one row: Re: Lunch?");
    let mut subjects: Vec<&str> = page
        .thread_emails
        .iter()
        .map(|e| e.subject.as_str())
        .collect();
    subjects.sort();
    assert_eq!(subjects, ["Lunch?", "Re: Lunch?"]);
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn thread_emails_are_oldest_first_with_bodies() {
    let client = alice().await;
    let page = client
        .query_mailbox(&inbox_id(&client).await, &PageStart::Position(0), 50)
        .await
        .unwrap();
    let emails = client
        .thread_emails(&page.emails[0].thread_id)
        .await
        .unwrap();
    assert_eq!(emails.len(), 2);
    assert_eq!(emails[0].subject, "Lunch?");
    assert_eq!(emails[1].subject, "Re: Lunch?");
    assert!(matches!(&emails[0].body[..], [BodyPart::Text(t)] if t.contains("Lunch at noon?")));
    assert!(!emails[0].truncated);
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn html_email_exposes_inline_image_and_attachment() {
    let client = alice().await;
    let page = client
        .query_mailbox(&inbox_id(&client).await, &PageStart::Position(0), 50)
        .await
        .unwrap();
    let news = page
        .emails
        .iter()
        .find(|e| e.subject == "Rich newsletter")
        .unwrap();
    let email = &client.thread_emails(&news.thread_id).await.unwrap()[0];

    assert!(matches!(&email.body[..], [BodyPart::Html(h)] if h.contains("<script>")));
    assert_eq!(email.inline_parts.len(), 1);
    assert_eq!(email.inline_parts[0].mime_type, "image/png");

    let pdf = email
        .attachments
        .iter()
        .map(|(a, _)| a)
        .find(|a| a.mime_type == "application/pdf")
        .unwrap();
    assert_eq!(pdf.name.as_deref(), Some("report.pdf"));
    let bytes = client.download(&pdf.blob_id).await.unwrap();
    assert!(bytes.starts_with(b"%PDF-1.4"));

    let png = client
        .download(&email.inline_parts[0].blob_id)
        .await
        .unwrap();
    assert!(png.starts_with(b"\x89PNG"));
}
