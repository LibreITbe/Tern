//! Server-side search against the seeded Stalwart (milestone 7). Filters are
//! narrow enough not to be disturbed by other tests adding mail in parallel.

use tern_core::{Secret, ServerUrl, parse_search};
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

async fn subjects(client: &JmapClient, query: &str, mailbox: Option<&str>) -> Vec<String> {
    let page = client
        .search(&parse_search(query), mailbox, 0, 50)
        .await
        .unwrap();
    page.emails.into_iter().map(|e| e.subject).collect()
}

async fn inbox(client: &JmapClient) -> String {
    client
        .mailboxes()
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|m| m.role.as_deref() == Some("inbox"))
        .unwrap()
        .id
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn text_and_sender_search() {
    let c = alice().await;
    assert_eq!(subjects(&c, "from:carol", None).await, ["Lunch?"]);
    assert_eq!(subjects(&c, "noon from:carol", None).await, ["Lunch?"]);
    assert_eq!(subjects(&c, "docs from:bob", None).await, ["Plain hello"]);
    assert!(subjects(&c, "from:nobody-at-all", None).await.is_empty());
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn structured_filters_and_mailbox_scope() {
    let c = alice().await;
    let inbox = inbox(&c).await;
    assert_eq!(
        subjects(&c, "has:attachment from:news", None).await,
        ["Rich newsletter"]
    );
    assert_eq!(
        subjects(&c, "is:unread from:news", Some(&inbox)).await,
        ["Rich newsletter"]
    );
    assert_eq!(
        subjects(&c, "is:flagged subject:lunch", None).await,
        ["Re: Lunch?"]
    );
    assert_eq!(
        subjects(&c, "subject:kickoff", None).await,
        ["Project kickoff"]
    );
    assert!(
        subjects(&c, "subject:kickoff", Some(&inbox))
            .await
            .is_empty(),
        "it's in Projects"
    );
    assert!(
        subjects(&c, "from:dave before:2026-11-20", None)
            .await
            .is_empty()
    );
    assert_eq!(
        subjects(&c, "from:dave after:2026-11-20", None).await,
        ["Project kickoff"]
    );
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn results_include_whole_threads() {
    let c = alice().await;
    let page = c
        .search(&parse_search("from:carol"), None, 0, 50)
        .await
        .unwrap();
    assert_eq!(page.emails.len(), 1);
    assert_eq!(page.thread_emails.len(), 2, "Lunch? and Re: Lunch?");
    assert_eq!(page.emails[0].thread_size, 2);
}
