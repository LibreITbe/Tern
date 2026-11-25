use tern_core::{AccountKey, BodyPart, ServerUrl};

use super::*;

const A: &str = "alice@mail.example";
const B: &str = "bob@mail.example";

fn mailbox(id: &str, name: &str, role: Option<&str>) -> Mailbox {
    Mailbox {
        id: id.into(),
        name: name.into(),
        parent_id: None,
        role: role.map(Into::into),
        sort_order: 0,
        total_emails: 0,
        unread_emails: 0,
        total_threads: 0,
        unread_threads: 0,
    }
}

fn email(id: &str, thread: &str, at: i64, boxes: &[&str]) -> EmailSummary {
    EmailSummary {
        id: id.into(),
        thread_id: thread.into(),
        mailbox_ids: boxes.iter().map(|b| b.to_string()).collect(),
        from: vec![Address {
            name: Some("Carol".into()),
            email: "carol@example.com".into(),
        }],
        to: vec![],
        subject: format!("subject {id}"),
        preview: format!("preview {id}"),
        received_at: at,
        seen: false,
        flagged: false,
        answered: false,
        has_attachment: false,
        thread_size: 0,
    }
}

fn ids(page: &[EmailSummary]) -> Vec<&str> {
    page.iter().map(|e| e.id.as_str()).collect()
}

fn store() -> Store {
    Store::open_in_memory().unwrap()
}

#[test]
fn migrations_apply_once_and_reopen_cleanly() {
    let dir = std::env::temp_dir().join(format!("tern-db-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let path = dir.join("nested/tern.db");
    {
        let s = Store::open(&path).unwrap();
        assert_eq!(s.schema_version().unwrap(), MIGRATIONS.len());
        s.set_state(A, StateKind::Email, "s1").unwrap();
    }
    let s = Store::open(&path).unwrap();
    assert_eq!(s.state(A, StateKind::Email).unwrap().as_deref(), Some("s1"));
    drop(s);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn refuses_newer_schema() {
    let conn = Connection::open_in_memory().unwrap();
    conn.pragma_update(None, "user_version", 999).unwrap();
    assert!(matches!(Store::init(conn), Err(StoreError::Db(_))));
}

#[test]
fn accounts_roundtrip_and_removal_clears_only_that_account() {
    let mut s = store();
    let server = ServerUrl::parse("mail.example").unwrap();
    let account = Account {
        key: AccountKey::new(&server, "alice"),
        server,
        username: "alice".into(),
        display_name: "Alice".into(),
        jmap_account_id: "a1".into(),
        session_url: String::new(),
        api_url: String::new(),
        event_source_url: String::new(),
        upload_url: String::new(),
        download_url: String::new(),
        capabilities: vec![],
    };
    s.upsert_account(&account).unwrap();
    s.upsert_account(&account).unwrap();
    assert_eq!(s.accounts().unwrap(), vec![account.clone()]);

    let key = account.key.as_str();
    s.replace_mailboxes(key, &[mailbox("inbox", "Inbox", Some("inbox"))], "m1")
        .unwrap();
    s.apply_email_changes(key, &[email("e1", "t1", 1, &["inbox"])], &[], Some("e1"))
        .unwrap();
    s.replace_mailboxes(B, &[mailbox("inbox", "Inbox", Some("inbox"))], "m1")
        .unwrap();
    s.apply_email_changes(B, &[email("e1", "t1", 1, &["inbox"])], &[], Some("e1"))
        .unwrap();

    s.remove_account(key).unwrap();
    assert!(s.accounts().unwrap().is_empty());
    assert!(s.mailboxes(key).unwrap().is_empty());
    assert!(s.thread_page(key, "inbox", 0, 10).unwrap().is_empty());
    assert_eq!(s.state(key, StateKind::Email).unwrap(), None);
    // The other account is untouched.
    assert_eq!(ids(&s.thread_page(B, "inbox", 0, 10).unwrap()), ["e1"]);
}

#[test]
fn mailbox_changes_upsert_delete_and_drop_memberships() {
    let mut s = store();
    s.replace_mailboxes(
        A,
        &[
            mailbox("inbox", "Inbox", Some("inbox")),
            mailbox("old", "Old", None),
        ],
        "m1",
    )
    .unwrap();
    s.apply_email_changes(A, &[email("e1", "t1", 1, &["inbox", "old"])], &[], None)
        .unwrap();

    let mut renamed = mailbox("inbox", "Posteingang", Some("inbox"));
    renamed.unread_emails = 3;
    s.apply_mailbox_changes(
        A,
        &[renamed.clone(), mailbox("new", "New", None)],
        &["old".into()],
        "m2",
    )
    .unwrap();

    let mut boxes = s.mailboxes(A).unwrap();
    boxes.sort_by(|a, b| a.id.cmp(&b.id));
    assert_eq!(
        boxes.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
        ["inbox", "new"]
    );
    assert_eq!(s.mailbox(A, "inbox").unwrap().unwrap(), renamed);
    assert_eq!(
        s.state(A, StateKind::Mailbox).unwrap().as_deref(),
        Some("m2")
    );
    assert!(s.thread_page(A, "old", 0, 10).unwrap().is_empty());
    assert_eq!(
        s.thread_page(A, "inbox", 0, 10).unwrap()[0].mailbox_ids,
        vec!["inbox".to_string()]
    );
}

#[test]
fn thread_page_collapses_threads_newest_first() {
    let mut s = store();
    s.apply_email_changes(
        A,
        &[
            email("a1", "ta", 100, &["inbox"]),
            email("a2", "ta", 300, &["inbox"]), // newest of thread ta
            email("b1", "tb", 200, &["inbox"]),
            email("c1", "tc", 400, &["archive"]), // other mailbox
            email("a3", "ta", 500, &["sent"]),    // same thread, other mailbox
        ],
        &[],
        Some("e1"),
    )
    .unwrap();
    s.apply_thread_changes(
        A,
        &[Thread {
            id: "ta".into(),
            email_ids: vec!["a1".into(), "a2".into(), "a3".into()],
        }],
        &[],
        Some("t1"),
    )
    .unwrap();

    let page = s.thread_page(A, "inbox", 0, 10).unwrap();
    assert_eq!(ids(&page), ["a2", "b1"]);
    assert_eq!(page[0].thread_size, 3, "size counts the whole thread");
    assert_eq!(page[1].thread_size, 1, "unknown thread defaults to 1");
    assert_eq!(page[0].from[0].email, "carol@example.com");
    assert_eq!(s.cached_thread_count(A, "inbox").unwrap(), 2);

    assert_eq!(ids(&s.thread_page(A, "inbox", 1, 10).unwrap()), ["b1"]);
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 1).unwrap()), ["a2"]);
}

#[test]
fn email_updates_move_between_mailboxes_and_flags() {
    let mut s = store();
    s.apply_email_changes(A, &[email("e1", "t1", 1, &["inbox"])], &[], Some("e1"))
        .unwrap();
    let mut moved = email("e1", "t1", 1, &["archive"]);
    moved.seen = true;
    moved.flagged = true;
    s.apply_email_changes(A, &[moved], &[], Some("e2")).unwrap();

    assert!(s.thread_page(A, "inbox", 0, 10).unwrap().is_empty());
    let page = s.thread_page(A, "archive", 0, 10).unwrap();
    assert!(page[0].seen && page[0].flagged);
    assert_eq!(s.state(A, StateKind::Email).unwrap().as_deref(), Some("e2"));
}

#[test]
fn destroyed_emails_drop_list_body_and_message_permission() {
    let mut s = store();
    s.apply_email_changes(A, &[email("e1", "t1", 1, &["inbox"])], &[], None)
        .unwrap();
    s.put_body(A, &full("e1")).unwrap();
    s.allow_remote(A, RemoteAllow::Message, "e1").unwrap();

    s.apply_email_changes(A, &[], &["e1".into()], Some("e2"))
        .unwrap();
    assert!(s.thread_page(A, "inbox", 0, 10).unwrap().is_empty());
    assert_eq!(s.body(A, "e1").unwrap(), None);
    assert!(!s.is_remote_allowed(A, RemoteAllow::Message, "e1").unwrap());
}

#[test]
fn clear_emails_keeps_bodies_and_resets_state() {
    let mut s = store();
    s.apply_email_changes(A, &[email("e1", "t1", 1, &["inbox"])], &[], Some("e1"))
        .unwrap();
    s.put_body(A, &full("e1")).unwrap();
    s.clear_emails(A).unwrap();
    assert!(s.thread_page(A, "inbox", 0, 10).unwrap().is_empty());
    assert_eq!(s.state(A, StateKind::Email).unwrap(), None);
    assert!(s.body(A, "e1").unwrap().is_some());
}

#[test]
fn threads_and_referenced_ids() {
    let mut s = store();
    s.apply_email_changes(
        A,
        &[
            email("e1", "t1", 1, &["inbox"]),
            email("e2", "t2", 2, &["inbox"]),
        ],
        &[],
        None,
    )
    .unwrap();
    let t1 = Thread {
        id: "t1".into(),
        email_ids: vec!["e1".into()],
    };
    s.apply_thread_changes(A, std::slice::from_ref(&t1), &[], Some("t1"))
        .unwrap();
    assert_eq!(s.thread(A, "t1").unwrap(), Some(t1));
    let mut refs = s.referenced_thread_ids(A).unwrap();
    refs.sort();
    assert_eq!(refs, ["t1", "t2"]);

    s.apply_thread_changes(A, &[], &["t1".into()], Some("t2"))
        .unwrap();
    assert_eq!(s.thread(A, "t1").unwrap(), None);
    s.clear_threads(A).unwrap();
    assert_eq!(s.state(A, StateKind::Thread).unwrap(), None);
}

fn full(id: &str) -> FullEmail {
    FullEmail {
        id: id.into(),
        thread_id: "t1".into(),
        from: vec![],
        to: vec![],
        cc: vec![],
        reply_to: vec![],
        subject: "s".into(),
        preview: "p".into(),
        received_at: 1,
        sent_at: None,
        seen: false,
        flagged: false,
        body: vec![BodyPart::Html("<p>hi</p>".into())],
        inline_parts: vec![],
        attachments: vec![],
        truncated: false,
    }
}

#[test]
fn bodies_and_blobs_roundtrip() {
    let s = store();
    s.put_body(A, &full("e1")).unwrap();
    assert_eq!(s.body(A, "e1").unwrap(), Some(full("e1")));
    assert_eq!(s.body(B, "e1").unwrap(), None);

    s.put_blob(A, "b1", "image/png", b"\x89PNG").unwrap();
    assert_eq!(
        s.blob(A, "b1").unwrap(),
        Some(("image/png".into(), b"\x89PNG".to_vec()))
    );
}

#[test]
fn remote_permissions_normalise_senders() {
    let s = store();
    s.allow_remote(A, RemoteAllow::Sender, " News@Example.COM ")
        .unwrap();
    assert!(
        s.is_remote_allowed(A, RemoteAllow::Sender, "news@example.com")
            .unwrap()
    );
    assert!(
        !s.is_remote_allowed(B, RemoteAllow::Sender, "news@example.com")
            .unwrap()
    );
    assert!(
        !s.is_remote_allowed(A, RemoteAllow::Message, "news@example.com")
            .unwrap()
    );
}
