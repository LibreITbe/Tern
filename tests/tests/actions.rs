//! Queued actions replayed against a real Stalwart (milestone 5).
//! Each test uses its own mailboxes so tests can run in parallel.

use std::sync::{Arc, Mutex};

use jmap_client::client::Client;
use jmap_client::email::Property;
use jmap_client::mailbox::Role;
use tern_core::{EmailOp, MailboxTarget, Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};
use tern_store::Store;
use tern_sync::{Db, SyncEngine};

const ACC: &str = "alice@tern.test@actions";

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn engine(db: &Db) -> SyncEngine<JmapClient> {
    let client = JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: "alice@tern.test".into(),
            password: Secret::new("alice-test-pw"),
        },
    )
    .await
    .unwrap();
    SyncEngine::new(Arc::new(client), db.clone(), ACC)
}

async fn raw() -> Client {
    Client::new()
        .credentials(("alice@tern.test", "alice-test-pw"))
        .follow_redirects(["127.0.0.1"])
        .connect(&url())
        .await
        .unwrap()
}

async fn mailbox(raw: &Client, name: &str) -> String {
    raw.mailbox_create(
        format!("{name}-{}", std::process::id()),
        None::<String>,
        Role::None,
    )
    .await
    .unwrap()
    .id()
    .unwrap()
    .to_owned()
}

async fn import(raw: &Client, mailbox: &str, subject: &str) -> String {
    let msg = format!(
        "From: Eve <eve@tern.test>\r\nTo: alice@tern.test\r\nSubject: {subject}\r\n\
         Message-ID: <{subject}-{}@tern.test>\r\n\r\nbody\r\n",
        std::process::id()
    );
    raw.email_import(msg.into_bytes(), [mailbox], None::<Vec<&str>>, None)
        .await
        .unwrap()
        .id()
        .unwrap()
        .to_owned()
}

/// (keywords, mailbox ids) as the server sees them; None if the email is gone.
/// Only `$seen`/`$flagged` are kept: Stalwart adds its own (e.g. `$hasnoattachment`).
async fn on_server(raw: &Client, id: &str) -> Option<(Vec<String>, Vec<String>)> {
    let email = raw
        .email_get(id, Some([Property::Keywords, Property::MailboxIds]))
        .await
        .unwrap()?;
    let mut keywords: Vec<String> = email
        .keywords()
        .iter()
        .filter(|k| matches!(**k, "$seen" | "$flagged"))
        .map(|k| k.to_string())
        .collect();
    let mut boxes: Vec<String> = email.mailbox_ids().iter().map(|m| m.to_string()).collect();
    keywords.sort();
    boxes.sort();
    Some((keywords, boxes))
}

fn new_db() -> Db {
    Arc::new(Mutex::new(Store::open_in_memory().unwrap()))
}

fn enqueue(db: &Db, op: EmailOp) {
    db.lock().unwrap().enqueue(ACC, &op).unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn keywords_and_moves_reach_the_server() {
    let raw = raw().await;
    let (a, b) = (mailbox(&raw, "act-a").await, mailbox(&raw, "act-b").await);
    let id = import(&raw, &a, "act-move").await;
    let db = new_db();
    let engine = engine(&db).await;
    engine.sync_all().await.unwrap();

    enqueue(
        &db,
        EmailOp::SetKeyword {
            email_ids: vec![id.clone()],
            keyword: "$seen".into(),
            value: true,
        },
    );
    enqueue(
        &db,
        EmailOp::SetKeyword {
            email_ids: vec![id.clone()],
            keyword: "$flagged".into(),
            value: true,
        },
    );
    enqueue(
        &db,
        EmailOp::Move {
            email_ids: vec![id.clone()],
            from: a.clone(),
            to: MailboxTarget::Id { id: b.clone() },
        },
    );
    let report = engine.sync_all().await.unwrap();
    assert!(report.rejected.is_empty(), "{:?}", report.rejected);
    assert_eq!(db.lock().unwrap().pending_count(ACC).unwrap(), 0);

    let (keywords, boxes) = on_server(&raw, &id).await.unwrap();
    assert_eq!(keywords, ["$flagged", "$seen"]);
    assert_eq!(boxes, vec![b.clone()], "removed from a, added to b");
    // The pull after the flush agrees with the optimistic state.
    let row = &db.lock().unwrap().thread_page(ACC, &b, 0, 1).unwrap()[0];
    assert!(row.seen && row.flagged);
    assert!(
        db.lock()
            .unwrap()
            .thread_page(ACC, &a, 0, 1)
            .unwrap()
            .is_empty()
    );

    enqueue(
        &db,
        EmailOp::SetKeyword {
            email_ids: vec![id.clone()],
            keyword: "$flagged".into(),
            value: false,
        },
    );
    engine.sync_all().await.unwrap();
    assert_eq!(on_server(&raw, &id).await.unwrap().0, ["$seen"]);

    raw.mailbox_destroy(&a, true).await.unwrap();
    raw.mailbox_destroy(&b, true).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn archive_creates_the_folder_and_delete_goes_to_trash_then_away() {
    let raw = raw().await;
    let a = mailbox(&raw, "act-arch").await;
    let kept = import(&raw, &a, "act-archive").await;
    let gone = import(&raw, &a, "act-delete").await;
    let db = new_db();
    let engine = engine(&db).await;
    engine.sync_all().await.unwrap();

    let role = |role: &str, name: &str| MailboxTarget::Role {
        role: role.into(),
        name: name.into(),
    };
    enqueue(
        &db,
        EmailOp::Move {
            email_ids: vec![kept.clone()],
            from: a.clone(),
            to: role("archive", "Archive"),
        },
    );
    enqueue(
        &db,
        EmailOp::Move {
            email_ids: vec![gone.clone()],
            from: a.clone(),
            to: role("trash", "Trash"),
        },
    );
    let report = engine.sync_all().await.unwrap();
    assert!(report.rejected.is_empty(), "{:?}", report.rejected);

    let boxes = db.lock().unwrap().mailboxes(ACC).unwrap();
    let archive = boxes
        .iter()
        .find(|m| m.role.as_deref() == Some("archive"))
        .unwrap();
    let trash = boxes
        .iter()
        .find(|m| m.role.as_deref() == Some("trash"))
        .unwrap();
    assert_eq!(
        on_server(&raw, &kept).await.unwrap().1,
        vec![archive.id.clone()]
    );
    assert_eq!(
        on_server(&raw, &gone).await.unwrap().1,
        vec![trash.id.clone()]
    );

    enqueue(
        &db,
        EmailOp::Destroy {
            email_ids: vec![gone.clone()],
        },
    );
    engine.sync_all().await.unwrap();
    assert_eq!(on_server(&raw, &gone).await, None, "deleted permanently");

    raw.email_destroy(&kept).await.unwrap();
    raw.mailbox_destroy(&a, true).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn refused_move_is_rolled_back() {
    let raw = raw().await;
    let a = mailbox(&raw, "act-bad").await;
    let id = import(&raw, &a, "act-refused").await;
    let db = new_db();
    let engine = engine(&db).await;
    engine.sync_all().await.unwrap();

    enqueue(
        &db,
        EmailOp::Move {
            email_ids: vec![id.clone()],
            from: a.clone(),
            to: MailboxTarget::Id {
                id: "no-such-mailbox".into(),
            },
        },
    );
    assert!(
        db.lock()
            .unwrap()
            .thread_page(ACC, &a, 0, 1)
            .unwrap()
            .is_empty()
    );
    let report = engine.sync_all().await.unwrap();
    assert_eq!(report.rejected.len(), 1, "{:?}", report.rejected);
    assert!(
        report.rejected[0].starts_with("Couldn't move message"),
        "{:?}",
        report.rejected
    );
    assert_eq!(
        db.lock().unwrap().thread_page(ACC, &a, 0, 1).unwrap()[0].id,
        id,
        "back in its folder"
    );
    assert_eq!(on_server(&raw, &id).await.unwrap().1, vec![a.clone()]);

    raw.mailbox_destroy(&a, true).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn thread_actions_cover_every_email_of_the_thread() {
    // The bug this guards against: only the newest email of a thread was cached,
    // so deleting a conversation left its older emails behind on the server.
    let raw = raw().await;
    let a = mailbox(&raw, "act-thread").await;
    let first_id = format!("<thread-root-{}@tern.test>", std::process::id());
    let first = format!(
        "From: Carol <carol@tern.test>\r\nTo: alice@tern.test\r\nSubject: Plan\r\n\
         Message-ID: {first_id}\r\nDate: Fri, 20 Nov 2026 09:00:00 +0000\r\n\r\nplan?\r\n"
    );
    let reply = format!(
        "From: Alice <alice@tern.test>\r\nTo: carol@tern.test\r\nSubject: Re: Plan\r\n\
         Message-ID: <thread-reply-{}@tern.test>\r\nIn-Reply-To: {first_id}\r\n\
         References: {first_id}\r\nDate: Fri, 20 Nov 2026 10:00:00 +0000\r\n\r\nyes\r\n",
        std::process::id()
    );
    let e1 = raw
        .email_import(first.into_bytes(), [a.as_str()], None::<Vec<&str>>, None)
        .await
        .unwrap();
    let e2 = raw
        .email_import(reply.into_bytes(), [a.as_str()], None::<Vec<&str>>, None)
        .await
        .unwrap();
    assert_eq!(
        e1.thread_id(),
        e2.thread_id(),
        "Stalwart threads them together"
    );

    let db = new_db();
    let engine = engine(&db).await;
    engine.sync_all().await.unwrap();

    let thread = e1.thread_id().unwrap().to_owned();
    let emails = db
        .lock()
        .unwrap()
        .emails_for_threads(ACC, &[thread], Some(&a))
        .unwrap();
    assert_eq!(
        emails.len(),
        2,
        "both emails of the conversation are cached"
    );

    enqueue(
        &db,
        EmailOp::Move {
            email_ids: emails.iter().map(|e| e.id.clone()).collect(),
            from: a.clone(),
            to: MailboxTarget::Role {
                role: "trash".into(),
                name: "Trash".into(),
            },
        },
    );
    engine.sync_all().await.unwrap();
    for id in [e1.id().unwrap(), e2.id().unwrap()] {
        assert!(
            !on_server(&raw, id).await.unwrap().1.contains(&a),
            "{id} left the folder"
        );
    }

    for id in [e1.id().unwrap(), e2.id().unwrap()] {
        raw.email_destroy(id).await.unwrap();
    }
    raw.mailbox_destroy(&a, true).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn paging_continues_after_the_first_page() {
    let raw = raw().await;
    let a = mailbox(&raw, "act-paging").await;
    for i in 0..3 {
        import(&raw, &a, &format!("page-{i}")).await;
    }
    let db = new_db();
    let engine = engine(&db).await.with_initial_page(1);
    engine.sync_all().await.unwrap();
    let rows = |db: &Db| {
        db.lock()
            .unwrap()
            .thread_page(ACC, &a, 0, 10)
            .unwrap()
            .len()
    };
    assert_eq!(rows(&db), 1);

    assert!(engine.ensure_page(&a, 0, 3).await.unwrap());
    assert_eq!(rows(&db), 3);
    assert!(
        !engine.ensure_page(&a, 0, 10).await.unwrap(),
        "nothing more on the server"
    );

    raw.mailbox_destroy(&a, true).await.unwrap();
}
