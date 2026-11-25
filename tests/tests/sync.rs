//! Sync engine and push session against a real Stalwart.
//! Each test works in its own fresh mailbox so tests can run in parallel
//! without disturbing the seeded inbox.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use jmap_client::client::Client;
use jmap_client::mailbox::Role;
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};
use tern_store::Store;
use tern_sync::{Db, SessionEvent, SyncEngine, run_session};

const ACC: &str = "alice@tern.test@stalwart";

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

fn creds() -> Credentials {
    Credentials::Basic {
        username: "alice@tern.test".into(),
        password: Secret::new("alice-test-pw"),
    }
}

async fn tern_client() -> JmapClient {
    JmapClient::connect(&ServerUrl::parse(&url()).unwrap(), &creds())
        .await
        .unwrap()
}

/// A plain jmap-client to change things on the server behind Tern's back.
async fn raw_client() -> Client {
    Client::new()
        .credentials(("alice@tern.test", "alice-test-pw"))
        .follow_redirects(["127.0.0.1"])
        .connect(&url())
        .await
        .unwrap()
}

fn new_db() -> Db {
    Arc::new(Mutex::new(Store::open_in_memory().unwrap()))
}

fn subjects(db: &Db, mailbox: &str) -> Vec<String> {
    db.lock()
        .unwrap()
        .thread_page(ACC, mailbox, 0, 100)
        .unwrap()
        .into_iter()
        .map(|e| e.subject)
        .collect()
}

fn message(subject: &str) -> Vec<u8> {
    format!(
        "From: Eve <eve@tern.test>\r\nTo: alice@tern.test\r\nSubject: {subject}\r\n\
         Date: Fri, 20 Nov 2026 12:00:00 +0000\r\nMessage-ID: <{subject}@tern.test>\r\n\r\nbody\r\n"
    )
    .into_bytes()
}

async fn fresh_mailbox(raw: &Client, name: &str) -> String {
    let unique = format!("{name}-{}", std::process::id());
    raw.mailbox_create(unique, None::<String>, Role::None)
        .await
        .unwrap()
        .id()
        .unwrap()
        .to_owned()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn first_sync_mirrors_the_server() {
    let db = new_db();
    let engine = SyncEngine::new(Arc::new(tern_client().await), db.clone(), ACC);
    let report = engine.sync_all().await.unwrap();
    assert!(report.mailboxes && report.emails);

    let boxes = db.lock().unwrap().mailboxes(ACC).unwrap();
    let inbox = boxes
        .iter()
        .find(|m| m.role.as_deref() == Some("inbox"))
        .unwrap();
    assert!(boxes.iter().any(|m| m.name == "Projects"));
    assert_eq!(
        subjects(&db, &inbox.id),
        ["Re: Lunch?", "Rich newsletter", "Plain hello"]
    );
    let lunch = &db
        .lock()
        .unwrap()
        .thread_page(ACC, &inbox.id, 0, 1)
        .unwrap()[0];
    assert_eq!(lunch.thread_size, 2);

    // A second (incremental) sync works and leaves the seeded inbox as is.
    // (Not asserting "no changes": other tests mutate the account in parallel.)
    engine.sync_all().await.unwrap();
    assert_eq!(
        subjects(&db, &inbox.id),
        ["Re: Lunch?", "Rich newsletter", "Plain hello"]
    );
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn incremental_sync_sees_new_flagged_and_deleted_mail() {
    let raw = raw_client().await;
    let mailbox = fresh_mailbox(&raw, "incremental").await;
    let db = new_db();
    let engine = SyncEngine::new(Arc::new(tern_client().await), db.clone(), ACC);
    engine.sync_all().await.unwrap();
    assert!(subjects(&db, &mailbox).is_empty());

    let email = raw
        .email_import(
            message("Hello-sync"),
            [mailbox.as_str()],
            None::<Vec<&str>>,
            None,
        )
        .await
        .unwrap();
    let id = email.id().unwrap().to_owned();
    assert!(engine.sync_all().await.unwrap().emails);
    assert_eq!(subjects(&db, &mailbox), ["Hello-sync"]);
    let mb = db.lock().unwrap().mailbox(ACC, &mailbox).unwrap().unwrap();
    assert_eq!(
        mb.total_emails, 1,
        "mailbox counters follow via Mailbox/changes"
    );

    raw.email_set_keyword(&id, "$flagged", true).await.unwrap();
    engine.sync_all().await.unwrap();
    assert!(db.lock().unwrap().thread_page(ACC, &mailbox, 0, 1).unwrap()[0].flagged);

    raw.email_destroy(&id).await.unwrap();
    engine.sync_all().await.unwrap();
    assert!(subjects(&db, &mailbox).is_empty());

    raw.mailbox_destroy(&mailbox, true).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn push_triggers_sync_for_new_mail() {
    let raw = raw_client().await;
    let mailbox = fresh_mailbox(&raw, "push").await;
    let db = new_db();

    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<String>();
    let session = tokio::spawn(run_session(
        || async {
            Ok(tern_sync::Connection {
                client: JmapClient::connect(&ServerUrl::parse(&url()).unwrap(), &creds()).await?,
                renew_after: None,
            })
        },
        db.clone(),
        ACC.to_owned(),
        Arc::new(tokio::sync::Notify::new()),
        move |event| {
            let label = match event {
                SessionEvent::Connected(_) => "connected".to_owned(),
                SessionEvent::Synced(r) => format!("synced emails={}", r.emails),
                SessionEvent::Offline { message, .. } => format!("offline {message}"),
                SessionEvent::AuthFailed(e) => format!("auth {e}"),
            };
            let _ = tx.send(label);
        },
    ));

    let next = async |rx: &mut tokio::sync::mpsc::UnboundedReceiver<String>| {
        tokio::time::timeout(Duration::from_secs(20), rx.recv())
            .await
            .expect("timed out waiting for a session event")
            .unwrap()
    };
    assert_eq!(next(&mut rx).await, "connected");
    assert_eq!(next(&mut rx).await, "synced emails=true", "initial sync");
    // Give the EventSource a moment to subscribe before changing things.
    tokio::time::sleep(Duration::from_millis(500)).await;

    raw.email_import(
        message("Pushed"),
        [mailbox.as_str()],
        None::<Vec<&str>>,
        None,
    )
    .await
    .unwrap();
    // Other tests change the account too, so a sync isn't necessarily ours:
    // wait until our message is in the cache.
    while subjects(&db, &mailbox) != ["Pushed"] {
        let event = next(&mut rx).await;
        assert!(
            !event.starts_with("offline") && !event.starts_with("auth"),
            "{event}"
        );
    }
    session.abort();
    raw.mailbox_destroy(&mailbox, true).await.unwrap();
}
