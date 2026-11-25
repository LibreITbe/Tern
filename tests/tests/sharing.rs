//! Mail shared between users (`mail:share`): alice shares a folder with bob,
//! bob sees it as a separate, mail-only account.

use serde_json::{Value, json};
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Access, Credentials, JmapClient, MailServer};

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

async fn share(a: &JmapClient, mailbox: &str, with: &str, on: bool) {
    let rights: Value = if on {
        json!({"mayReadItems": true, "mayAddItems": true, "mayRemoveItems": true,
            "maySetSeen": true, "maySetKeywords": true})
    } else {
        Value::Null
    };
    let r = a
        .raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
            vec![(
                "Mailbox/set",
                json!({"accountId": a.mail_account_id(),
                    "update": {mailbox: {format!("shareWith/{with}"): rights}}}),
            )],
        )
        .await
        .unwrap();
    assert!(r[0]["notUpdated"].is_null(), "{r:?}");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn a_shared_folder_shows_up_as_a_mail_only_account() {
    let (a, b) = (alice().await, bob().await);
    let projects = MailServer::mailboxes(&a)
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|m| m.name == "Projects")
        .unwrap();
    assert!(b.shared_accounts().is_empty(), "nothing shared yet");

    share(&a, &projects.id, b.mail_account_id(), true).await;
    let b = bob().await; // the session lists accounts as of connecting
    let shared = b.shared_accounts();
    assert_eq!(shared.len(), 1);
    assert_eq!(shared[0].id, a.mail_account_id());
    assert_eq!(shared[0].name, "alice@tern.test");

    let s = bob().await.use_shared(&shared[0].id).unwrap();
    assert!(s.is_shared());
    let boxes = MailServer::mailboxes(&s).await.unwrap().list;
    assert_eq!(boxes.len(), 1, "only what alice shared");
    assert_eq!(boxes[0].name, "Projects");
    assert_eq!(boxes[0].total_emails, projects.total_emails);
    assert!(
        s.identities().await.unwrap().is_empty(),
        "no sending as alice"
    );
    assert!(!s.supports_contacts() && !s.supports_calendars() && !s.supports_files());
    assert_eq!(s.quota().await.unwrap(), None);

    share(&a, &projects.id, b.mail_account_id(), false).await;
    assert!(bob().await.shared_accounts().is_empty());
    assert!(bob().await.use_shared(&shared[0].id).is_err());
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn shares_are_listed_changed_and_removed() {
    let (a, b) = (alice().await, bob().await);
    let projects = MailServer::mailboxes(&a)
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|m| m.name == "Projects")
        .unwrap()
        .id;
    // Stalwart's default: no looking people up by address.
    let lookup = a.find_principal("bob@tern.test").await;
    assert!(
        matches!(&lookup, Err(tern_jmap::JmapError::Rejected(m)) if m.contains("administrator")),
        "{lookup:?}"
    );
    let bob_id = b.mail_account_id();
    a.set_mailbox_share(&projects, bob_id, Some(Access::Read))
        .await
        .unwrap();
    let shares = a.mailbox_shares(&projects).await.unwrap();
    assert_eq!(shares.len(), 1);
    assert_eq!(
        (shares[0].principal_id.as_str(), shares[0].access),
        (bob_id, Access::Read)
    );
    a.set_mailbox_share(&projects, bob_id, Some(Access::Organize))
        .await
        .unwrap();
    assert_eq!(
        a.mailbox_shares(&projects).await.unwrap()[0].access,
        Access::Organize
    );
    a.set_mailbox_share(&projects, bob_id, None).await.unwrap();
    assert!(a.mailbox_shares(&projects).await.unwrap().is_empty());
}
