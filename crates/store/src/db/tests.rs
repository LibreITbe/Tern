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
        rights: None,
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
        follow_up: false,
        follow_up_at: None,
        ..Default::default()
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
        shared_from: None,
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
        auth: Default::default(),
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

    // One row per message instead.
    let all = s.list_page(A, "inbox", 0, 10, false).unwrap();
    assert_eq!(ids(&all), ["a2", "b1", "a1"]);
    assert_eq!(s.cached_email_count(A, "inbox").unwrap(), 3);
    assert_eq!(ids(&s.list_page(A, "inbox", 2, 10, false).unwrap()), ["a1"]);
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
        receipt_to: vec![],
        mdn_sent: false,
        receipt_report: None,
        blob_id: None,
        autocrypt: None,
        poll: None,
        id: id.into(),
        thread_id: "t1".into(),
        message_id: vec![],
        references: vec![],
        bcc: vec![],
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
        sender_check: None,
        spam: None,
        trusted_check: false,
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

// --- offline operation queue ---------------------------------------------------

use tern_core::{EmailOp, MailboxTarget};

/// inbox (2 unread) + trash; e1 unread in inbox, e2 unread in inbox, both thread t1.
fn queue_store() -> Store {
    let mut s = store();
    let mut inbox = mailbox("inbox", "Inbox", Some("inbox"));
    inbox.total_emails = 2;
    inbox.unread_emails = 2;
    inbox.total_threads = 1;
    s.replace_mailboxes(A, &[inbox, mailbox("trash", "Trash", Some("trash"))], "m1")
        .unwrap();
    s.apply_email_changes(
        A,
        &[
            email("e1", "t1", 10, &["inbox"]),
            email("e2", "t1", 20, &["inbox"]),
        ],
        &[],
        Some("e1"),
    )
    .unwrap();
    s
}

fn counters(s: &Store, id: &str) -> (u32, u32) {
    let m = s.mailbox(A, id).unwrap().unwrap();
    (m.total_emails, m.unread_emails)
}

fn seen(ids: &[&str], value: bool) -> EmailOp {
    EmailOp::SetKeyword {
        email_ids: ids.iter().map(|i| i.to_string()).collect(),
        keyword: "$seen".into(),
        value,
    }
}

#[test]
fn emails_for_threads_filters_by_mailbox() {
    let s = queue_store();
    let all = s.emails_for_threads(A, &["t1".into()], None).unwrap();
    assert_eq!(ids(&all), ["e2", "e1"], "newest first");
    assert!(
        s.emails_for_threads(A, &["t1".into()], Some("trash"))
            .unwrap()
            .is_empty()
    );
}

#[test]
fn enqueue_applies_keyword_locally_and_adjusts_unread() {
    let mut s = queue_store();
    s.enqueue(A, &seen(&["e1", "e2"], true)).unwrap();
    assert!(s.thread_page(A, "inbox", 0, 10).unwrap()[0].seen);
    assert_eq!(counters(&s, "inbox"), (2, 0));
    // Setting it again changes nothing in the counters.
    s.enqueue(A, &seen(&["e1"], true)).unwrap();
    assert_eq!(counters(&s, "inbox"), (2, 0));
    assert_eq!(s.pending_count(A).unwrap(), 2);
}

#[test]
fn unread_in_mailbox_lists_cached_unread_mail_newest_first() {
    let mut s = queue_store();
    assert_eq!(s.unread_in_mailbox(A, "inbox").unwrap(), ["e2", "e1"]);
    assert!(s.unread_in_mailbox(A, "trash").unwrap().is_empty());
    assert!(s.unread_in_mailbox(B, "inbox").unwrap().is_empty());
    s.enqueue(A, &seen(&["e2"], true)).unwrap();
    assert_eq!(s.unread_in_mailbox(A, "inbox").unwrap(), ["e1"]);
    s.enqueue(A, &seen(&["e1"], true)).unwrap();
    assert!(s.unread_in_mailbox(A, "inbox").unwrap().is_empty());
    assert_eq!(counters(&s, "inbox"), (2, 0));
}

#[test]
fn mailbox_rights_are_cached() {
    let mut s = store();
    let mut shared = mailbox("x", "Shared", None);
    shared.rights = Some(tern_core::MailboxRights {
        may_set_seen: true,
        may_create_child: false,
        may_rename: false,
        may_delete: false,
    });
    s.replace_mailboxes(A, &[shared.clone(), mailbox("y", "Old", None)], "m1")
        .unwrap();
    assert_eq!(s.mailbox(A, "x").unwrap().unwrap(), shared);
    assert_eq!(s.mailbox(A, "y").unwrap().unwrap().rights, None);
}

#[test]
fn enqueue_move_updates_memberships_and_counters() {
    let mut s = queue_store();
    s.enqueue(
        A,
        &EmailOp::Move {
            email_ids: vec!["e1".into(), "e2".into()],
            from: "inbox".into(),
            to: MailboxTarget::Role {
                role: "trash".into(),
                name: "Trash".into(),
            },
        },
    )
    .unwrap();
    assert!(s.thread_page(A, "inbox", 0, 10).unwrap().is_empty());
    assert_eq!(ids(&s.thread_page(A, "trash", 0, 10).unwrap()), ["e2"]);
    assert_eq!(counters(&s, "inbox"), (0, 0));
    assert_eq!(counters(&s, "trash"), (2, 2));
    // The thread left the inbox entirely and entered the trash once.
    assert_eq!(s.mailbox(A, "inbox").unwrap().unwrap().total_threads, 0);
    assert_eq!(s.mailbox(A, "trash").unwrap().unwrap().total_threads, 1);
}

#[test]
fn moving_part_of_a_thread_keeps_its_thread_count() {
    let mut s = queue_store();
    s.enqueue(
        A,
        &EmailOp::Move {
            email_ids: vec!["e1".into()],
            from: "inbox".into(),
            to: MailboxTarget::Id { id: "trash".into() },
        },
    )
    .unwrap();
    assert_eq!(
        s.mailbox(A, "inbox").unwrap().unwrap().total_threads,
        1,
        "e2 keeps t1 in the inbox"
    );
}

#[test]
fn move_to_missing_role_mailbox_just_leaves_the_folder() {
    let mut s = queue_store();
    s.enqueue(
        A,
        &EmailOp::Move {
            email_ids: vec!["e1".into()],
            from: "inbox".into(),
            to: MailboxTarget::Role {
                role: "archive".into(),
                name: "Archive".into(),
            },
        },
    )
    .unwrap();
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 10).unwrap()), ["e2"]);
    let pending = s.pending_ops(A).unwrap();
    assert!(
        matches!(&pending[0].op, EmailOp::Move { to: MailboxTarget::Role { role, .. }, .. } if role == "archive")
    );
}

#[test]
fn enqueue_destroy_removes_email_and_body() {
    let mut s = queue_store();
    s.put_body(A, &full("e1")).unwrap();
    s.enqueue(
        A,
        &EmailOp::Destroy {
            email_ids: vec!["e1".into()],
        },
    )
    .unwrap();
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 10).unwrap()), ["e2"]);
    assert_eq!(s.body(A, "e1").unwrap(), None);
    assert_eq!(counters(&s, "inbox"), (1, 1));
}

#[test]
fn pending_ops_keep_order_and_snapshots() {
    let mut s = queue_store();
    let first = s.enqueue(A, &seen(&["e1"], true)).unwrap();
    let second = s
        .enqueue(
            A,
            &EmailOp::Destroy {
                email_ids: vec!["e2".into()],
            },
        )
        .unwrap();
    let ops = s.pending_ops(A).unwrap();
    assert_eq!(
        ops.iter().map(|o| o.id).collect::<Vec<_>>(),
        [first, second]
    );
    assert!(
        !ops[0].snapshot[0].seen,
        "snapshot is the state before the op"
    );
    assert_eq!(ops[1].snapshot[0].id, "e2");

    s.note_attempt(A, first, "offline").unwrap();
    assert_eq!(s.pending_ops(A).unwrap()[0].attempts, 1);
    s.complete_op(A, first).unwrap();
    assert_eq!(s.pending_count(A).unwrap(), 1);
    assert!(
        s.pending_ops(B).unwrap().is_empty(),
        "queues are per account"
    );
}

#[test]
fn rejecting_restores_snapshot_and_counters() {
    let mut s = queue_store();
    let id = s
        .enqueue(
            A,
            &EmailOp::Move {
                email_ids: vec!["e1".into(), "e2".into()],
                from: "inbox".into(),
                to: MailboxTarget::Id { id: "trash".into() },
            },
        )
        .unwrap();
    // Only e1 was rejected by the server.
    s.reject_op(A, id, &["e1".into()]).unwrap();
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 10).unwrap()), ["e1"]);
    assert_eq!(ids(&s.thread_page(A, "trash", 0, 10).unwrap()), ["e2"]);
    assert_eq!(counters(&s, "inbox"), (1, 1));
    assert_eq!(counters(&s, "trash"), (1, 1));
    assert_eq!(s.pending_count(A).unwrap(), 0);
}

#[test]
fn rejecting_a_destroy_brings_the_email_back() {
    let mut s = queue_store();
    let id = s
        .enqueue(
            A,
            &EmailOp::Destroy {
                email_ids: vec!["e1".into()],
            },
        )
        .unwrap();
    s.reject_op(A, id, &["e1".into()]).unwrap();
    assert_eq!(
        ids(&s
            .emails_for_threads(A, &["t1".into()], Some("inbox"))
            .unwrap()),
        ["e2", "e1"]
    );
    assert_eq!(counters(&s, "inbox"), (2, 2));
}

#[test]
fn schema_is_at_latest() {
    assert_eq!(store().schema_version().unwrap(), MIGRATIONS.len());
}

#[test]
fn page_cursors_are_per_mailbox_and_reset_with_the_cache() {
    let mut s = queue_store();
    assert_eq!(s.page_cursor(A, "inbox").unwrap(), None);
    s.set_page_cursor(A, "inbox", "e1", 2).unwrap();
    s.set_page_cursor(A, "trash", "x", 1).unwrap();
    s.set_page_cursor(A, "inbox", "e9", 4).unwrap();
    assert_eq!(s.page_cursor(A, "inbox").unwrap(), Some(("e9".into(), 4)));

    s.apply_mailbox_changes(A, &[], &["trash".into()], "m2")
        .unwrap();
    assert_eq!(
        s.page_cursor(A, "trash").unwrap(),
        None,
        "dropped with its mailbox"
    );
    s.clear_emails(A).unwrap();
    assert_eq!(
        s.page_cursor(A, "inbox").unwrap(),
        None,
        "dropped on a full resync"
    );
}

// --- identities and drafts ------------------------------------------------------

use tern_core::{Draft, DraftAttachment, Identity};

fn draft(id: &str, updated_at: i64) -> Draft {
    Draft {
        request_receipt: false,
        follow_up_at: None,
        pgp_sign: false,
        pgp_encrypt: false,
        smime: false,
        merge: false,
        poll: None,
        id: id.into(),
        identity_id: Some("i1".into()),
        to: vec![Address {
            name: None,
            email: "bob@example.com".into(),
        }],
        cc: vec![],
        bcc: vec![],
        subject: "Hi".into(),
        html: "<p>hello</p>".into(),
        in_reply_to: vec![],
        references: vec![],
        attachments: vec![DraftAttachment {
            id: "a1".into(),
            name: "x.pdf".into(),
            mime_type: "application/pdf".into(),
            size: 3,
            blob_id: None,
        }],
        server_email_id: None,
        updated_at,
    }
}

#[test]
fn identities_are_replaced_wholesale() {
    let mut s = store();
    let id = |i: &str| Identity {
        id: i.into(),
        name: "Alice".into(),
        email: format!("{i}@example.com"),
        text_signature: String::new(),
        html_signature: String::new(),
        reply_to: vec![],
        bcc: vec![],
        may_delete: true,
    };
    s.replace_identities(A, &[id("a"), id("b")]).unwrap();
    s.replace_identities(A, &[id("c")]).unwrap();
    assert_eq!(s.identities(A).unwrap(), vec![id("c")]);
    assert!(s.identities(B).unwrap().is_empty());
}

#[test]
fn drafts_roundtrip_and_track_dirtiness() {
    let s = store();
    s.save_draft(A, &draft("d1", 10)).unwrap();
    s.save_draft(A, &draft("d2", 20)).unwrap();
    assert_eq!(s.draft(A, "d1").unwrap(), Some(draft("d1", 10)));
    assert_eq!(
        s.drafts(A)
            .unwrap()
            .iter()
            .map(|d| d.id.as_str())
            .collect::<Vec<_>>(),
        ["d2", "d1"],
        "most recent first"
    );
    assert_eq!(s.dirty_drafts(A).unwrap().len(), 2);

    s.mark_draft_synced(A, "d1", 10, "srv1").unwrap();
    assert_eq!(s.dirty_drafts(A).unwrap().len(), 1);
    assert_eq!(
        s.draft(A, "d1")
            .unwrap()
            .unwrap()
            .server_email_id
            .as_deref(),
        Some("srv1")
    );
    assert_eq!(
        s.draft_by_server_email(A, "srv1").unwrap().unwrap().id,
        "d1"
    );

    // Edited while the sync was in flight: the server id is recorded, but it stays dirty.
    s.save_draft(A, &draft("d2", 25)).unwrap();
    s.mark_draft_synced(A, "d2", 20, "srv2").unwrap();
    let d2 = s.draft(A, "d2").unwrap().unwrap();
    assert_eq!(d2.server_email_id.as_deref(), Some("srv2"));
    assert_eq!(s.dirty_drafts(A).unwrap().len(), 1);

    // Marking a draft that's gone is a no-op.
    s.mark_draft_synced(A, "gone", 1, "x").unwrap();
}

#[test]
fn draft_attachments_are_deleted_with_their_draft() {
    let mut s = store();
    s.save_draft(A, &draft("d1", 1)).unwrap();
    s.put_draft_attachment(A, "d1", "a1", b"pdf").unwrap();
    assert_eq!(
        s.draft_attachment_data(A, "d1", "a1").unwrap(),
        Some(b"pdf".to_vec())
    );
    s.delete_draft_attachment(A, "d1", "a1").unwrap();
    assert_eq!(s.draft_attachment_data(A, "d1", "a1").unwrap(), None);

    s.put_draft_attachment(A, "d1", "a2", b"x").unwrap();
    s.delete_draft(A, "d1").unwrap();
    assert_eq!(s.draft(A, "d1").unwrap(), None);
    assert_eq!(s.draft_attachment_data(A, "d1", "a2").unwrap(), None);
}

// --- offline search ---------------------------------------------------------------

use tern_core::parse_search;

fn found(s: &Store, query: &str) -> Vec<String> {
    s.search(A, &parse_search(query), None, 0, 50)
        .unwrap()
        .0
        .into_iter()
        .map(|e| e.id)
        .collect()
}

fn searchable() -> Store {
    let mut s = store();
    let mut a = email("a1", "ta", 100, &["inbox"]);
    a.subject = "Quarterly report".into();
    a.preview = "numbers for the café".into();
    let mut b = email("b1", "tb", 200, &["archive"]);
    b.subject = "Lunch".into();
    b.from = vec![Address {
        name: Some("Dave Smith".into()),
        email: "dave@example.org".into(),
    }];
    b.seen = true;
    b.flagged = true;
    b.has_attachment = true;
    let mut b2 = email("b2", "tb", 300, &["inbox"]);
    b2.subject = "Re: Lunch".into();
    s.apply_email_changes(A, &[a, b, b2], &[], None).unwrap();
    s.apply_email_changes(B, &[email("x1", "tx", 1, &["inbox"])], &[], None)
        .unwrap();
    s
}

#[test]
fn search_follows_inserts_updates_and_deletes() {
    let mut s = searchable();
    assert_eq!(found(&s, "quart"), ["a1"], "prefix match");
    let mut a = email("a1", "ta", 100, &["inbox"]);
    a.subject = "Annual summary".into();
    s.apply_email_changes(A, &[a], &[], None).unwrap();
    assert!(found(&s, "quarterly").is_empty());
    assert_eq!(found(&s, "annual"), ["a1"]);
    s.apply_email_changes(A, &[], &["a1".into()], None).unwrap();
    assert!(found(&s, "annual").is_empty());
}

#[test]
fn word_parts_find_what_a_whole_word_search_misses() {
    let mut s = store();
    let mut compound = email("c1", "tc", 100, &["inbox"]);
    compound.subject = "Nieuw contactformulier ingevuld".into();
    let mut word = email("c2", "td", 200, &["inbox"]);
    word.subject = "Contact details".into();
    s.apply_email_changes(A, &[compound, word], &[], None)
        .unwrap();
    let parts = |query: &str| -> Vec<String> {
        s.search_word_parts(A, &parse_search(query), None, 0, 50)
            .unwrap()
            .0
            .into_iter()
            .map(|e| e.id)
            .collect()
    };
    // The whole word "Contact" is the server's; only the compound is extra.
    assert_eq!(parts("contact"), ["c1"]);
    assert_eq!(
        parts("Contactformulier"),
        Vec::<String>::new(),
        "a whole word"
    );
    assert_eq!(parts("subject:contact"), ["c1"]);
    assert!(parts("is:unread").is_empty(), "no words, nothing extra");
}

#[test]
fn search_covers_senders_bodies_and_ignores_diacritics() {
    let s = searchable();
    assert_eq!(found(&s, "from:dave"), ["b1"]);
    assert_eq!(found(&s, "from:smith"), ["b1"]);
    assert_eq!(found(&s, "from:dave@example.org"), ["b1"]);
    assert_eq!(found(&s, "cafe"), ["a1"], "café");
    assert!(found(&s, "budget").is_empty());
    s.set_body_text(A, "a1", "The budget is approved.").unwrap();
    assert_eq!(found(&s, "budget approved"), ["a1"]);
    assert_eq!(found(&s, "\"budget is approved\""), ["a1"], "phrase");
    assert!(found(&s, "\"approved budget\"").is_empty());
}

#[test]
fn search_collapses_threads_and_scopes_by_account_and_mailbox() {
    let s = searchable();
    // Both b1 and b2 match "lunch": one row, the newest.
    let (rows, total) = s.search(A, &parse_search("lunch"), None, 0, 50).unwrap();
    assert_eq!(
        rows.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(),
        ["b2"]
    );
    assert_eq!(total, 1);
    let in_archive = s
        .search(A, &parse_search("lunch"), Some("archive"), 0, 50)
        .unwrap()
        .0;
    assert_eq!(in_archive[0].id, "b1", "newest match within the mailbox");
    // "subject x1" only exists in account B.
    assert!(found(&s, "x1").is_empty(), "other account excluded");
}

#[test]
fn structured_filters_work_with_and_without_text() {
    let s = searchable();
    assert_eq!(found(&s, "is:flagged"), ["b1"]);
    assert_eq!(found(&s, "has:attachment lunch"), ["b1"]);
    assert_eq!(found(&s, "is:read"), ["b1"]);
    assert_eq!(found(&s, "is:unread"), ["b2", "a1"]);
    // 100 and 200 seconds after the epoch: before/after use whole days, so all match today.
    assert_eq!(found(&s, "after:1970-01-01").len(), 2);
    assert!(found(&s, "after:1970-01-02").is_empty());
    assert_eq!(found(&s, "subject:lunch is:unread"), ["b2"]);
}

#[test]
fn search_paginates() {
    let s = searchable();
    let q = parse_search("is:unread");
    let (first, total) = s.search(A, &q, None, 0, 1).unwrap();
    let (second, _) = s.search(A, &q, None, 1, 1).unwrap();
    assert_eq!(total, 2);
    assert_eq!((first[0].id.as_str(), second[0].id.as_str()), ("b2", "a1"));
}

#[test]
fn hostile_query_syntax_is_treated_as_text() {
    let s = searchable();
    for q in [
        "\"a\" OR b*",
        "NEAR(a b)",
        "subject:(",
        "-lunch",
        "a\"b",
        "*",
        "^x",
        "col:umn",
    ] {
        assert!(s.search(A, &parse_search(q), None, 0, 10).is_ok(), "{q}");
    }
}

#[test]
fn migration_backfills_the_index_for_existing_mail() {
    let mut conn = Connection::open_in_memory().unwrap();
    // A cache from before search existed (schema v4) with one email.
    for (i, sql) in MIGRATIONS.iter().enumerate().take(4) {
        let tx = conn.transaction().unwrap();
        tx.execute_batch(sql).unwrap();
        tx.pragma_update(None, "user_version", (i + 1) as i64)
            .unwrap();
        tx.commit().unwrap();
    }
    conn.execute(
        "INSERT INTO email VALUES (?1, 'old', 't', 5, 'Legacy invoice', '', '[{\"name\":\"Erin\",\"email\":\"erin@x.org\"}]', '[]', 0, 0, 0, 0)",
        [A],
    )
    .unwrap();
    let s = Store::init(conn).unwrap();
    assert_eq!(found(&s, "invoice"), ["old"]);
    assert_eq!(found(&s, "from:erin"), ["old"]);
}

// --- settings, signatures, cache --------------------------------------------------

#[test]
fn settings_roundtrip_with_defaults() {
    let s = store();
    assert_eq!(s.settings().unwrap(), tern_core::Settings::default());
    let custom = tern_core::Settings {
        theme: tern_core::Theme::Dark,
        preview_lines: 2,
        ..Default::default()
    };
    s.save_settings(&custom).unwrap();
    assert_eq!(s.settings().unwrap(), custom);
}

#[test]
fn settings_sync_meta_is_kept_apart_from_the_settings() {
    let s = store();
    assert_eq!(
        s.settings_sync_meta().unwrap(),
        tern_core::SyncMeta::default()
    );
    let meta = tern_core::SyncMeta {
        device: "d1".into(),
        updated: 42,
        dirty: true,
        account: Some("a@b".into()),
        seen_blob: None,
        shared_look: serde_json::json!({"style": "aurora"})
            .as_object()
            .cloned()
            .unwrap_or_default(),
    };
    s.save_settings_sync_meta(&meta).unwrap();
    assert_eq!(s.settings_sync_meta().unwrap(), meta);
    assert_eq!(s.settings().unwrap(), tern_core::Settings::default());
}

fn identity(id: &str, sig: &str) -> Identity {
    Identity {
        id: id.into(),
        name: "Alice".into(),
        email: "alice@example.com".into(),
        text_signature: sig.into(),
        html_signature: format!("<p>{sig}</p>"),
        reply_to: vec![],
        bcc: vec![],
        may_delete: true,
    }
}

#[test]
fn local_signature_edits_survive_server_refreshes_until_pushed() {
    let mut s = store();
    s.replace_identities(A, &[identity("i1", "old")]).unwrap();
    assert!(
        s.set_identity_signature(A, "i1", "<p>new</p>", "new")
            .unwrap()
    );
    assert!(!s.set_identity_signature(A, "nope", "", "").unwrap());

    // A refresh from the server (still with the old signature) keeps our edit.
    s.replace_identities(A, &[identity("i1", "old")]).unwrap();
    let i = &s.identities(A).unwrap()[0];
    assert_eq!(i.text_signature, "new");
    let pushed = s.dirty_identities(A).unwrap().remove(0);

    // Edited again while the push was in flight: stays dirty.
    s.set_identity_signature(A, "i1", "<p>newer</p>", "newer")
        .unwrap();
    s.mark_identity_synced(A, &pushed).unwrap();
    assert_eq!(s.dirty_identities(A).unwrap().len(), 1);

    let latest = s.dirty_identities(A).unwrap().remove(0);
    s.mark_identity_synced(A, &latest).unwrap();
    assert!(s.dirty_identities(A).unwrap().is_empty());
    // Now the server's version wins again.
    s.replace_identities(A, &[identity("i1", "server")])
        .unwrap();
    assert_eq!(s.identities(A).unwrap()[0].text_signature, "server");
}

#[test]
fn allowed_senders_can_be_listed_and_removed() {
    let s = store();
    s.allow_remote(A, RemoteAllow::Sender, "News@Example.com")
        .unwrap();
    s.allow_remote(A, RemoteAllow::Sender, "a@b.org").unwrap();
    s.allow_remote(A, RemoteAllow::Message, "e1").unwrap();
    assert_eq!(
        s.allowed_senders(A).unwrap(),
        ["a@b.org", "news@example.com"]
    );
    s.disallow_remote(A, RemoteAllow::Sender, "NEWS@example.com")
        .unwrap();
    assert_eq!(s.allowed_senders(A).unwrap(), ["a@b.org"]);
}

#[test]
fn clearing_the_cache_keeps_account_drafts_and_queue() {
    let mut s = queue_store();
    s.save_draft(A, &draft("d1", 1)).unwrap();
    s.enqueue(A, &seen(&["e1"], true)).unwrap();
    s.put_body(A, &full("e1")).unwrap();
    s.clear_cache(A).unwrap();
    assert!(s.mailboxes(A).unwrap().is_empty());
    assert!(s.thread_page(A, "inbox", 0, 10).unwrap().is_empty());
    assert_eq!(s.body(A, "e1").unwrap(), None);
    assert_eq!(s.state(A, StateKind::Mailbox).unwrap(), None);
    assert!(s.draft(A, "d1").unwrap().is_some());
    assert_eq!(s.pending_count(A).unwrap(), 1);
}

// --- several accounts -----------------------------------------------------------------

fn account_named(name: &str) -> Account {
    let server = ServerUrl::parse("mail.example").unwrap();
    Account {
        shared_from: None,
        key: AccountKey::new(&server, name),
        server,
        username: name.into(),
        display_name: name.into(),
        jmap_account_id: "a1".into(),
        session_url: String::new(),
        api_url: String::new(),
        event_source_url: String::new(),
        upload_url: String::new(),
        download_url: String::new(),
        capabilities: vec![],
        auth: Default::default(),
    }
}

fn names(s: &Store) -> Vec<String> {
    s.accounts()
        .unwrap()
        .into_iter()
        .map(|a| a.username)
        .collect()
}

#[test]
fn accounts_keep_their_order_and_colour_across_updates() {
    let mut s = store();
    for n in ["a", "b", "c"] {
        s.upsert_account(&account_named(n)).unwrap();
    }
    assert_eq!(names(&s), ["a", "b", "c"]);
    let key = |n: &str| account_named(n).key.as_str().to_owned();

    s.set_account_order(&[key("c"), key("a")]).unwrap();
    assert_eq!(names(&s), ["c", "a", "b"]);
    s.set_account_color(&key("a"), "#16a34a").unwrap();

    // A refresh of the account data (on every connect) keeps both.
    let mut changed = account_named("a");
    changed.display_name = "Alice".into();
    s.upsert_account(&changed).unwrap();
    assert_eq!(names(&s), ["c", "a", "b"]);
    let with_color = s.accounts_with_color().unwrap();
    assert_eq!(with_color[1].0.display_name, "Alice");
    assert_eq!(with_color[1].1, "#16a34a");
    assert_eq!(with_color[0].1, "");
    assert_eq!(s.account(&key("b")).unwrap().unwrap().username, "b");
    assert_eq!(s.account("nobody@x").unwrap(), None);

    // New accounts go to the end.
    s.upsert_account(&account_named("d")).unwrap();
    assert_eq!(names(&s), ["c", "a", "b", "d"]);
}

// --- unified views ------------------------------------------------------------

fn unified_ids(s: &Store, view: crate::UnifiedView) -> Vec<(String, String)> {
    s.unified_page(view, 0, 50, true)
        .unwrap()
        .into_iter()
        .map(|(acc, e)| (acc.chars().next().unwrap().to_string(), e.id))
        .collect()
}

fn two_accounts() -> Store {
    let mut s = store();
    for acc in [A, B] {
        s.replace_mailboxes(
            acc,
            &[
                mailbox("in", "Inbox", Some("inbox")),
                mailbox("arch", "Archive", Some("archive")),
                mailbox("bin", "Trash", Some("trash")),
            ],
            "m1",
        )
        .unwrap();
    }
    let seen = |mut e: EmailSummary| {
        e.seen = true;
        e
    };
    let flagged = |mut e: EmailSummary| {
        e.flagged = true;
        e
    };
    // alice: a two-email conversation in the inbox (newest read), an archived flagged one,
    // a flagged one in the trash.
    s.apply_email_changes(
        A,
        &[
            email("a1", "ta", 10, &["in"]),
            seen(email("a2", "ta", 30, &["in"])),
            flagged(seen(email("a3", "tb", 25, &["arch"]))),
            flagged(email("a4", "tc", 50, &["bin"])),
        ],
        &[],
        Some("e1"),
    )
    .unwrap();
    // bob: two inbox conversations, one of them read and flagged.
    s.apply_email_changes(
        B,
        &[
            email("b1", "tx", 20, &["in"]),
            flagged(seen(email("b2", "ty", 40, &["in"]))),
        ],
        &[],
        Some("e1"),
    )
    .unwrap();
    s
}

#[test]
fn all_inboxes_merge_accounts_by_date_one_row_per_conversation() {
    let s = two_accounts();
    let pair = |a: &str, id: &str| (a.to_owned(), id.to_owned());
    assert_eq!(
        unified_ids(&s, crate::UnifiedView::Inboxes),
        [pair("b", "b2"), pair("a", "a2"), pair("b", "b1")]
    );
    assert_eq!(
        s.unified_count(crate::UnifiedView::Inboxes, true).unwrap(),
        3
    );
    // Paging.
    let page = s
        .unified_page(crate::UnifiedView::Inboxes, 1, 1, true)
        .unwrap();
    assert_eq!(page[0].1.id, "a2");
    assert_eq!(page[0].1.thread_size, 1, "thread not cached in this test");
    assert_eq!(page[0].1.mailbox_ids, ["in"]);
}

#[test]
fn unread_and_flagged_views() {
    let s = two_accounts();
    let pair = |a: &str, id: &str| (a.to_owned(), id.to_owned());
    // alice's conversation is unread through its older email; bob's b1 is unread.
    assert_eq!(
        unified_ids(&s, crate::UnifiedView::Unread),
        [pair("b", "b1"), pair("a", "a1")]
    );
    // Flagged anywhere but Trash/Junk.
    assert_eq!(
        unified_ids(&s, crate::UnifiedView::Flagged),
        [pair("b", "b2"), pair("a", "a3")]
    );
    assert_eq!(
        s.unified_count(crate::UnifiedView::Flagged, true).unwrap(),
        2
    );
    let mut inboxes = s.inbox_ids().unwrap();
    inboxes.sort();
    assert_eq!(
        inboxes,
        [
            (A.to_owned(), "in".to_owned()),
            (B.to_owned(), "in".to_owned())
        ]
    );
}

// --- contacts -----------------------------------------------------------------

fn card(id: &str, given: &str, emails: &[&str]) -> serde_json::Value {
    let mut map = serde_json::Map::new();
    for (i, e) in emails.iter().enumerate() {
        map.insert(format!("e{}", i + 1), serde_json::json!({"address": e}));
    }
    serde_json::json!({
        "id": id, "addressBookIds": {"book": true},
        "name": {"full": given, "components": [{"kind": "given", "value": given}]},
        "emails": map,
    })
}

fn contact_names(list: &[(String, tern_core::Contact)]) -> Vec<String> {
    list.iter().map(|(_, c)| c.display_name.clone()).collect()
}

#[test]
fn cards_are_cached_listed_and_searched() {
    let mut s = store();
    s.replace_cards(
        A,
        &[
            card("c1", "Zoe", &["zoe@x.org"]),
            card("c2", "Adam", &["adam@y.org"]),
        ],
        "s1",
    )
    .unwrap();
    s.replace_cards(B, &[card("c1", "Bea", &["bea@z.org"])], "s1")
        .unwrap();
    assert_eq!(
        s.state(A, StateKind::ContactCard).unwrap().as_deref(),
        Some("s1")
    );
    assert_eq!(
        contact_names(&s.contacts(Some(A), None, "", 50).unwrap()),
        ["Adam", "Zoe"]
    );
    assert_eq!(
        contact_names(&s.contacts(None, None, "", 50).unwrap()),
        ["Adam", "Bea", "Zoe"]
    );
    assert_eq!(
        contact_names(&s.contacts(None, None, "Z.ORG", 50).unwrap()),
        ["Bea"]
    );
    assert_eq!(
        contact_names(&s.contacts(None, None, "%", 50).unwrap()),
        Vec::<String>::new(),
        "LIKE escaped"
    );
    assert_eq!(
        contact_names(&s.contacts(Some(A), Some("other"), "", 50).unwrap()),
        Vec::<String>::new()
    );

    let found = s
        .contacts_by_address(&["ADAM@y.org".into(), "nobody@x".into()])
        .unwrap();
    assert_eq!(contact_names(&found), ["Adam"]);
    assert_eq!(found[0].0, A);

    // Changes: update one, destroy one.
    s.apply_card_changes(
        A,
        &[card("c1", "Zoey", &["zoe@x.org"])],
        &["c2".into()],
        "s2",
    )
    .unwrap();
    assert_eq!(
        contact_names(&s.contacts(Some(A), None, "", 50).unwrap()),
        ["Zoey"]
    );
    assert_eq!(s.contact(A, "c2").unwrap(), None);
}

#[test]
fn local_edits_win_until_pushed_and_survive_refreshes() {
    let mut s = store();
    s.replace_cards(A, &[card("c1", "Zoe", &["zoe@x.org"])], "s1")
        .unwrap();
    let mut c = s.contact(A, "c1").unwrap().unwrap();
    c.given = "Zoë".into();
    let saved = s.save_contact(A, &c).unwrap();
    assert_eq!(saved.display_name, "Zoë");

    // A refresh from the server keeps the edit (and its index).
    s.apply_card_changes(A, &[card("c1", "Zoe", &["zoe@x.org"])], &[], "s2")
        .unwrap();
    assert_eq!(s.contact(A, "c1").unwrap().unwrap().given, "Zoë");
    assert_eq!(
        contact_names(&s.contacts(Some(A), None, "zoë", 50).unwrap()),
        ["Zoë"]
    );

    let pending = s.pending_contacts(A).unwrap();
    assert_eq!(pending.len(), 1);
    assert!(pending[0].card.is_some() && !pending[0].deleted);

    // Edited again while the push was in flight: stays pending.
    let mut again = saved.clone();
    again.surname = "Smith".into();
    s.save_contact(A, &again).unwrap();
    s.contact_pushed(A, &pending[0], None).unwrap();
    assert_eq!(s.pending_contacts(A).unwrap().len(), 1);
    let latest = s.pending_contacts(A).unwrap().remove(0);
    s.contact_pushed(A, &latest, None).unwrap();
    assert!(s.pending_contacts(A).unwrap().is_empty());
}

#[test]
fn new_contacts_get_their_server_id() {
    let mut s = store();
    let new = tern_core::Contact {
        given: "Dave".into(),
        emails: vec![tern_core::ContactEntry {
            key: None,
            value: "dave@d.org".into(),
            label: Default::default(),
        }],
        ..Default::default()
    };
    let saved = s.save_contact(A, &new).unwrap();
    assert!(saved.id.starts_with("local-"));
    let pending = s.pending_contacts(A).unwrap().remove(0);
    assert!(pending.card.is_none());

    let mut created = card("srv9", "Dave", &["dave@d.org"]);
    created["uid"] = serde_json::json!("urn:uuid:9");
    s.contact_pushed(A, &pending, Some(&created)).unwrap();
    assert_eq!(s.contact(A, &saved.id).unwrap(), None);
    assert_eq!(s.contact(A, "srv9").unwrap().unwrap().display_name, "Dave");
    assert!(s.pending_contacts(A).unwrap().is_empty());
}

#[test]
fn deleting_and_rejections() {
    let mut s = store();
    s.replace_cards(A, &[card("c1", "Zoe", &["zoe@x.org"])], "s1")
        .unwrap();
    s.delete_contact(A, "c1").unwrap();
    assert_eq!(s.contact(A, "c1").unwrap(), None, "hidden at once");
    let pending = s.pending_contacts(A).unwrap().remove(0);
    assert!(pending.deleted);

    // The server refused: the contact comes back.
    s.contact_rejected(A, "c1").unwrap();
    assert_eq!(s.contact(A, "c1").unwrap().unwrap().display_name, "Zoe");

    // Deleted for real.
    s.delete_contact(A, "c1").unwrap();
    let pending = s.pending_contacts(A).unwrap().remove(0);
    s.contact_pushed(A, &pending, None).unwrap();
    assert!(s.pending_contacts(A).unwrap().is_empty());

    // A local-only contact just disappears.
    let local = s
        .save_contact(
            A,
            &tern_core::Contact {
                given: "Tmp".into(),
                ..Default::default()
            },
        )
        .unwrap();
    s.delete_contact(A, &local.id).unwrap();
    assert!(s.pending_contacts(A).unwrap().is_empty());
}

#[test]
fn full_resync_keeps_unsynced_new_contacts() {
    let mut s = store();
    s.replace_cards(A, &[card("c1", "Zoe", &[]), card("c2", "Old", &[])], "s1")
        .unwrap();
    let local = s
        .save_contact(
            A,
            &tern_core::Contact {
                given: "New".into(),
                ..Default::default()
            },
        )
        .unwrap();
    s.replace_cards(A, &[card("c1", "Zoe", &[])], "s5").unwrap();
    let names = contact_names(&s.contacts(Some(A), None, "", 50).unwrap());
    assert_eq!(names, ["New", "Zoe"]);
    assert!(s.contact(A, &local.id).unwrap().is_some());
}

#[test]
fn address_suggestions_mix_contacts_and_history() {
    let mut s = store();
    s.replace_cards(
        A,
        &[card("c1", "Carol Jones", &["carol@work.example"])],
        "s1",
    )
    .unwrap();
    s.record_recipients(
        B,
        &[
            Address {
                name: Some("Carl".into()),
                email: "Carl@Mail.example".into(),
            },
            Address {
                name: None,
                email: "random@x.org".into(),
            },
        ],
        100,
    )
    .unwrap();
    s.record_recipients(
        B,
        &[Address {
            name: None,
            email: "carl@mail.example".into(),
        }],
        200,
    )
    .unwrap();
    // Sent mail in the cache counts too.
    s.replace_mailboxes(A, &[mailbox("sent", "Sent", Some("sent"))], "m1")
        .unwrap();
    let mut sent = email("s1", "ts", 5, &["sent"]);
    sent.to = vec![Address {
        name: Some("Cara Delta".into()),
        email: "cara@d.example".into(),
    }];
    s.apply_email_changes(A, &[sent], &[], Some("e1")).unwrap();

    // Senders: only those replied to.
    let mut replied = email("r1", "tr", 6, &["sent"]);
    replied.from = vec![Address {
        name: Some("Carmen Replied".into()),
        email: "carmen@r.example".into(),
    }];
    replied.answered = true;
    let mut ignored = email("r2", "tr2", 7, &["sent"]);
    ignored.from = vec![Address {
        name: Some("Cargo News".into()),
        email: "news@cargo.example".into(),
    }];
    s.apply_email_changes(A, &[replied, ignored], &[], Some("e2"))
        .unwrap();
    let carmen = s.suggest_addresses("carmen", 10).unwrap();
    assert_eq!(carmen.len(), 1);
    assert_eq!(carmen[0].name.as_deref(), Some("Carmen Replied"));
    assert!(s.suggest_addresses("news", 10).unwrap().is_empty());

    let got = s.suggest_addresses("car", 10).unwrap();
    let emails: Vec<&str> = got.iter().map(|x| x.email.as_str()).collect();
    assert_eq!(
        emails,
        [
            "carol@work.example",
            "carl@mail.example",
            "carmen@r.example",
            "cara@d.example"
        ]
    );
    assert!(got[0].contact && !got[1].contact);
    assert_eq!(got[0].name.as_deref(), Some("Carol Jones"));
    assert_eq!(got[1].name.as_deref(), Some("Carl"));
    // Word starts only: "ar" matches nothing.
    assert!(s.suggest_addresses("ar", 10).unwrap().is_empty());
    assert_eq!(
        s.suggest_addresses("jones", 10).unwrap()[0].email,
        "carol@work.example"
    );
    assert!(s.suggest_addresses("  ", 10).unwrap().is_empty());
}

#[test]
fn groups_are_listed_apart_and_expand_in_suggestions() {
    let mut s = store();
    let mut ann = card("c1", "Ann Lee", &["ann@x.org", "ann@home.org"]);
    ann["uid"] = serde_json::json!("urn:uuid:ann");
    let mut bob = card("c2", "Bob Day", &["bob@x.org"]);
    bob["uid"] = serde_json::json!("urn:uuid:bob");
    let mut nomail = card("c3", "No Mail", &[]);
    nomail["uid"] = serde_json::json!("urn:uuid:nomail");
    let team = serde_json::json!({"id": "g1", "kind": "group", "uid": "urn:uuid:team",
        "addressBookIds": {"book": true}, "name": {"full": "Team Rocket"},
        "members": {"urn:uuid:ann": true, "urn:uuid:bob": true, "urn:uuid:nomail": true,
                    "urn:uuid:elsewhere": true}});
    s.replace_cards(A, &[ann, bob, nomail, team], "s1").unwrap();

    // Groups aren't contacts in the list, and are listed on their own.
    assert_eq!(
        contact_names(&s.contacts(Some(A), None, "", 50).unwrap()),
        ["Ann Lee", "Bob Day", "No Mail"]
    );
    let groups = s.contact_groups(None, "", 50).unwrap();
    assert_eq!(contact_names(&groups), ["Team Rocket"]);
    let (members, unknown) = s.group_members(A, "g1").unwrap();
    let names: Vec<&str> = members.iter().map(|c| c.display_name.as_str()).collect();
    assert_eq!(names, ["Ann Lee", "Bob Day", "No Mail"]);
    assert_eq!(unknown, 1, "a member that isn't cached");
    assert_eq!(
        s.contact_by_uid(A, "urn:uuid:bob").unwrap().unwrap().id,
        "c2"
    );

    // Typing the group's name suggests it, expanded to each member's first
    // address (members without one are left out), before single people.
    let got = s.suggest_addresses("team", 10).unwrap();
    assert_eq!(got.len(), 1);
    assert_eq!(got[0].name.as_deref(), Some("Team Rocket"));
    assert_eq!(got[0].email, "");
    let expanded: Vec<(Option<&str>, &str)> = got[0]
        .members
        .as_ref()
        .unwrap()
        .iter()
        .map(|a| (a.name.as_deref(), a.email.as_str()))
        .collect();
    assert_eq!(
        expanded,
        [
            (Some("Ann Lee"), "ann@x.org"),
            (Some("Bob Day"), "bob@x.org")
        ]
    );
    assert!(
        s.suggest_addresses("rocket", 10).unwrap()[0]
            .members
            .is_some()
    );
    assert!(s.suggest_addresses("ann", 10).unwrap()[0].members.is_none());

    // A local edit (new group, saved offline) counts as a group right away.
    let g = s
        .save_contact(
            A,
            &tern_core::Contact {
                display_name: "Bowling".into(),
                is_group: true,
                members: vec!["urn:uuid:bob".into()],
                ..Default::default()
            },
        )
        .unwrap();
    assert!(g.id.starts_with("local-") && g.uid.starts_with("urn:uuid:"));
    assert_eq!(
        contact_names(&s.contact_groups(Some(A), "bow", 50).unwrap()),
        ["Bowling"]
    );
    assert_eq!(s.contacts(Some(A), None, "bow", 50).unwrap().len(), 0);
    let exported = s.contact_cards(Some(A)).unwrap();
    let bowling = exported
        .iter()
        .find(|(_, c)| c["name"]["full"] == "Bowling")
        .unwrap();
    assert_eq!(bowling.1["kind"], "group");
    assert_eq!(
        bowling.1["members"],
        serde_json::json!({"urn:uuid:bob": true})
    );
    assert_eq!(exported.len(), 5);
}

#[test]
fn address_books_sort_default_first() {
    let mut s = store();
    let book = |id: &str, name: &str, default: bool| tern_core::AddressBook {
        id: id.into(),
        name: name.into(),
        is_default: default,
        sort_order: 0,
        may_write: true,
    };
    s.replace_address_books(A, &[book("x", "Work", false), book("y", "Personal", true)])
        .unwrap();
    let names: Vec<String> = s
        .address_books(A)
        .unwrap()
        .into_iter()
        .map(|b| b.name)
        .collect();
    assert_eq!(names, ["Personal", "Work"]);
}

// --- files ----------------------------------------------------------------------

fn node(id: &str, parent: Option<&str>, name: &str, folder: bool) -> serde_json::Value {
    let mut v = serde_json::json!({"id": id, "parentId": parent, "name": name,
        "@type": if folder { "Directory" } else { "File" }, "modified": "2026-11-25T20:00:00Z"});
    if !folder {
        v["blobId"] = serde_json::json!(format!("blob-{id}"));
        v["size"] = serde_json::json!(3);
    }
    v
}

fn names_of(list: &[tern_core::FileNode]) -> Vec<&str> {
    list.iter().map(|n| n.name.as_str()).collect()
}

#[test]
fn the_file_tree_is_cached_and_updated() {
    let mut s = store();
    s.replace_file_nodes(
        A,
        &[
            node("d1", None, "Documents", true),
            node("f1", None, "zeta.txt", false),
            node("f0", None, "Alpha.txt", false),
            node("d2", Some("d1"), "Taxes", true),
            node("f2", Some("d2"), "2026.pdf", false),
        ],
        "s1",
    )
    .unwrap();
    assert_eq!(
        s.state(A, StateKind::FileNode).unwrap().as_deref(),
        Some("s1")
    );
    assert_eq!(
        names_of(&s.file_children(A, None).unwrap()),
        ["Documents", "Alpha.txt", "zeta.txt"]
    );
    assert_eq!(
        names_of(&s.file_children(A, Some("d2")).unwrap()),
        ["2026.pdf"]
    );
    assert_eq!(
        names_of(&s.file_path(A, "f2").unwrap()),
        ["Documents", "Taxes", "2026.pdf"]
    );
    assert_eq!(
        names_of(&s.file_folders(A).unwrap()),
        ["Documents", "Taxes"]
    );
    assert!(s.file_children(B, None).unwrap().is_empty(), "per account");
    assert_eq!(s.files_size(A).unwrap(), 9, "three files of 3 bytes");
    assert_eq!(s.files_size(B).unwrap(), 0);

    // Moved and renamed, one deleted.
    s.apply_file_node_changes(
        A,
        &[node("f2", None, "2026 taxes.pdf", false)],
        &["f1".into()],
        "s2",
    )
    .unwrap();
    assert_eq!(
        names_of(&s.file_children(A, None).unwrap()),
        ["Documents", "2026 taxes.pdf", "Alpha.txt"]
    );
    assert!(s.file_children(A, Some("d2")).unwrap().is_empty());
    assert_eq!(s.file_node(A, "f1").unwrap(), None);
    let f2 = s.file_node(A, "f2").unwrap().unwrap();
    assert_eq!((f2.blob_id.as_deref(), f2.size), (Some("blob-f2"), 3));

    // A full refresh replaces everything.
    s.replace_file_nodes(A, &[node("d9", None, "Only", true)], "s3")
        .unwrap();
    assert_eq!(names_of(&s.file_children(A, None).unwrap()), ["Only"]);
}

// --- calendar ----------------------------------------------------------------------

#[test]
fn calendars_and_events_are_cached() {
    let mut s = store();
    s.replace_calendars(A, &[serde_json::json!({"id": "c1", "name": "Work"})])
        .unwrap();
    assert_eq!(s.calendars(A).unwrap()[0]["name"], "Work");
    let ev = |id: &str, uid: &str, title: &str| serde_json::json!({"id": id, "uid": uid, "title": title});
    s.replace_events(A, &[ev("e1", "u1", "One"), ev("e2", "u2", "Two")], "s1")
        .unwrap();
    assert_eq!(
        s.state(A, StateKind::CalendarEvent).unwrap().as_deref(),
        Some("s1")
    );
    assert_eq!(s.events(A).unwrap().len(), 2);
    assert!(s.events(B).unwrap().is_empty(), "per account");
    s.apply_event_changes(A, &[ev("e1", "u1", "One (edited)")], &["e2".into()], "s2")
        .unwrap();
    assert_eq!(s.event(A, "e1").unwrap().unwrap()["title"], "One (edited)");
    assert_eq!(s.event(A, "e2").unwrap(), None);
    assert_eq!(s.event_by_uid(A, "u1").unwrap().unwrap()["id"], "e1");
    assert_eq!(s.event_by_uid(A, "nope").unwrap(), None);

    // Reminders fire once.
    assert!(s.mark_alert_fired(A, "e1/a1/2026", 100).unwrap());
    assert!(!s.mark_alert_fired(A, "e1/a1/2026", 200).unwrap());
    s.prune_fired_alerts(150).unwrap();
    assert!(s.mark_alert_fired(A, "e1/a1/2026", 300).unwrap(), "pruned");
}

#[test]
fn gravatar_only_for_people_written_to_and_contacts() {
    let mut s = store();
    s.replace_cards(A, &[card("c1", "Carol", &["carol@work.example"])], "s1")
        .unwrap();
    s.record_recipients(
        B,
        &[Address {
            name: None,
            email: "Dave@Mail.example".into(),
        }],
        100,
    )
    .unwrap();
    s.replace_mailboxes(
        A,
        &[
            mailbox("sent", "Sent", Some("sent")),
            mailbox("in", "Inbox", Some("inbox")),
        ],
        "m1",
    )
    .unwrap();
    let mut sent = email("s1", "ts", 5, &["sent"]);
    sent.to = vec![Address {
        name: None,
        email: "Erin@E.example".into(),
    }];
    // Mail received (and its recipients) doesn't count.
    let mut received = email("i1", "ti", 6, &["in"]);
    received.to = vec![Address {
        name: None,
        email: "frank@f.example".into(),
    }];
    s.apply_email_changes(A, &[sent, received], &[], Some("e1"))
        .unwrap();

    let asked: Vec<String> = [
        "carol@work.example",
        " DAVE@mail.example",
        "erin@e.example",
        "frank@f.example",
        "carol@example.com", // the inbox mail's sender
        "",
    ]
    .map(String::from)
    .to_vec();
    assert_eq!(
        s.gravatar_eligible(&asked).unwrap(),
        ["carol@work.example", "dave@mail.example", "erin@e.example"]
    );
}

#[test]
fn gravatar_cache_fresh_stale_and_negative() {
    let s = store();
    let week = GRAVATAR_MAX_AGE_SECS;
    s.put_gravatar("h1", 1000, Some(("image/png", b"\x89PNG")))
        .unwrap();
    s.put_gravatar("h2", 1000, None).unwrap();
    let got = s
        .gravatars(&["h1".into(), "h2".into(), "h3".into()])
        .unwrap();
    assert_eq!(got.len(), 2, "never asked: no entry");
    let h1 = &got["h1"];
    assert_eq!(
        h1.image,
        Some(("image/png".to_owned(), b"\x89PNG".to_vec()))
    );
    assert!(h1.is_fresh(1000 + week - 1));
    assert!(!h1.is_fresh(1000 + week), "stale after a week");
    assert_eq!(got["h2"].image, None, "404 is remembered");
    assert!(got["h2"].is_fresh(1000));

    // A refresh replaces the answer (picture gone).
    s.put_gravatar("h1", 9000, None).unwrap();
    let h1 = &s.gravatars(&["h1".into()]).unwrap()["h1"];
    assert_eq!((h1.fetched_at, h1.image.clone()), (9000, None));

    s.clear_gravatars().unwrap();
    assert!(s.gravatars(&["h1".into(), "h2".into()]).unwrap().is_empty());
}

#[test]
fn due_follow_ups_come_back_to_the_inbox_unread() {
    let mut s = store();
    s.replace_mailboxes(
        A,
        &[
            mailbox("inbox", "Inbox", Some("inbox")),
            mailbox("sent", "Sent", Some("sent")),
            mailbox("drafts", "Drafts", Some("drafts")),
        ],
        "m1",
    )
    .unwrap();
    let mut sent = email("s1", "t1", 100, &["sent"]);
    sent.seen = true;
    sent.follow_up_at = Some(500);
    let mut later = email("s2", "t2", 100, &["sent"]);
    later.follow_up_at = Some(900);
    let mut draft = email("d1", "t3", 100, &["drafts"]);
    draft.follow_up_at = Some(200); // put back after "Undo": not waiting for a reply
    s.apply_email_changes(A, &[sent, later, draft], &[], Some("e1"))
        .unwrap();

    assert_eq!(ids(&s.due_follow_ups(A, 600).unwrap()), ["s1"]);
    assert!(s.due_follow_ups(A, 400).unwrap().is_empty());
    // The calendar's markers: sent mail only, in the range, with the time.
    let between = s.follow_ups_between(A, 0, 1000).unwrap();
    assert_eq!(
        between
            .iter()
            .map(|(e, at)| (e.id.as_str(), *at))
            .collect::<Vec<_>>(),
        [("s1", 500), ("s2", 900)]
    );
    assert_eq!(s.follow_ups_between(A, 600, 1000).unwrap().len(), 1);

    s.finish_follow_up(A, "s1", true).unwrap();
    assert!(s.due_follow_ups(A, 600).unwrap().is_empty());
    let inbox = s.thread_page(A, "inbox", 0, 10).unwrap();
    assert_eq!(ids(&inbox), ["s1"]);
    assert!(inbox[0].follow_up && !inbox[0].seen && inbox[0].follow_up_at.is_none());
    let boxes = s.mailbox(A, "inbox").unwrap().unwrap();
    assert_eq!((boxes.total_emails, boxes.unread_emails), (1, 1));
    assert_eq!(ids(&s.thread_page(A, "sent", 0, 10).unwrap()), ["s2", "s1"]);

    // Answered: only the reminder goes.
    s.finish_follow_up(A, "s2", false).unwrap();
    assert!(s.due_follow_ups(A, 1000).unwrap().is_empty());
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 10).unwrap()), ["s1"]);

    // "Done" clears the chip like any queued keyword.
    s.enqueue(
        A,
        &EmailOp::SetKeyword {
            email_ids: vec!["s1".into()],
            keyword: "$followup".into(),
            value: false,
        },
    )
    .unwrap();
    assert!(!s.thread_page(A, "inbox", 0, 10).unwrap()[0].follow_up);
}

/// Undo after the server took the move: the inverse ops are queued and the
/// counters come back exactly. Before that: the queued op is cancelled.
#[test]
fn undoing_a_move_restores_counters() {
    let mut s = queue_store();
    let archive = mailbox("arch", "Archive", Some("archive"));
    let inbox = s.mailbox(A, "inbox").unwrap().unwrap();
    let trash = s.mailbox(A, "trash").unwrap().unwrap();
    s.replace_mailboxes(A, &[inbox, trash, archive], "m2")
        .unwrap();
    let before = |s: &Store| {
        ["inbox", "arch"].map(|m| {
            let m = s.mailbox(A, m).unwrap().unwrap();
            (m.total_emails, m.unread_emails, m.total_threads)
        })
    };
    let start = before(&s);
    let op = EmailOp::Move {
        email_ids: vec!["e1".into(), "e2".into()],
        from: "inbox".into(),
        to: MailboxTarget::Role {
            role: "archive".into(),
            name: "Archive".into(),
        },
    };
    let id = s.enqueue(A, &op).unwrap();
    assert_ne!(before(&s), start);
    let queued = s.queued_op(A, id).unwrap().unwrap();
    // The server confirmed it; undo queues the inverse.
    s.complete_op(A, id).unwrap();
    assert_eq!(s.queued_op(A, id).unwrap(), None);
    let target = s.role_mailbox(A, "archive").unwrap();
    assert_eq!(target.as_deref(), Some("arch"));
    for inv in queued
        .op
        .inverse(&queued.snapshot, target.as_deref())
        .unwrap()
    {
        s.enqueue(A, &inv).unwrap();
    }
    assert_eq!(before(&s), start);
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 10).unwrap()), ["e2"]);
    assert!(s.thread_page(A, "arch", 0, 10).unwrap().is_empty());

    // Still queued: cancelling restores the cache and drops the op.
    let start = before(&s);
    let pending = s.pending_count(A).unwrap();
    let id = s.enqueue(A, &op).unwrap();
    assert!(s.cancel_op(A, id).unwrap());
    assert!(!s.cancel_op(A, id).unwrap(), "already gone");
    assert_eq!(before(&s), start);
    assert_eq!(s.pending_count(A).unwrap(), pending);
    assert_eq!(ids(&s.thread_page(A, "inbox", 0, 10).unwrap()), ["e2"]);
}

#[test]
fn muted_conversations_report_new_inbox_mail() {
    let mut s = queue_store();
    assert!(s.muted_arrivals(A).unwrap().is_empty());
    s.enqueue(
        A,
        &EmailOp::SetKeyword {
            email_ids: vec!["e1".into()],
            keyword: "$muted".into(),
            value: true,
        },
    )
    .unwrap();
    // e2 shares the conversation and has no keyword yet.
    assert_eq!(
        s.muted_arrivals(A).unwrap(),
        vec![("e2".to_owned(), "inbox".to_owned())]
    );
}

#[test]
fn labels_apply_locally_are_searchable_and_roll_back() {
    let mut s = queue_store();
    let tag = |value: bool| EmailOp::SetKeyword {
        email_ids: vec!["e1".into()],
        keyword: "$label2".into(),
        value,
    };
    s.enqueue(A, &tag(true)).unwrap();
    let page = s.thread_page(A, "inbox", 0, 10).unwrap();
    let e1 = page.iter().find(|e| e.id == "e1").or(page.first()).unwrap();
    assert!(
        s.emails_for_threads(A, std::slice::from_ref(&e1.thread_id), None)
            .unwrap()
            .iter()
            .any(|e| e.id == "e1" && e.labels == ["$label2"])
    );
    let q = parse_search("label:work").resolve_labels(&tern_core::default_labels());
    let (rows, _) = s.search(A, &q, None, 0, 50).unwrap();
    assert_eq!(
        rows.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(),
        ["e1"]
    );
    // The server refused it: the label is gone again.
    let op = s.pending_ops(A).unwrap().pop().unwrap();
    s.reject_op(A, op.id, &["e1".into()]).unwrap();
    let (rows, _) = s.search(A, &q, None, 0, 50).unwrap();
    assert!(rows.is_empty());
}

#[test]
fn mail_stats_reads_inbox_and_sent_from_the_cache() {
    let s = queue_store();
    let stats = s.mail_stats(&[A.to_owned()], &[0], 100).unwrap();
    assert_eq!(stats.weeks[0].received, 2);
    assert_eq!(stats.weeks[0].sent, 0);
    assert_eq!(stats.since, Some(10));
    assert_eq!(stats.hours.iter().sum::<u32>(), 2, "local hour of both");
    assert!(
        stats
            .top_senders
            .iter()
            .all(|t| t.email == t.email.to_lowercase())
    );
}

#[test]
fn offline_candidates_cover_whole_recent_conversations() {
    let mut s = store();
    s.replace_mailboxes(
        A,
        &[
            mailbox("inbox", "Inbox", Some("inbox")),
            mailbox("trash", "Trash", Some("trash")),
        ],
        "m1",
    )
    .unwrap();
    s.apply_email_changes(
        A,
        &[
            // t1: recent, with an old first message and a deleted one.
            email("old", "t1", 10, &["inbox"]),
            email("new", "t1", 1000, &["inbox"]),
            email("binned", "t1", 900, &["trash"]),
            // t2: only old mail.
            email("ancient", "t2", 5, &["inbox"]),
            // t3: recent, but only in the Trash.
            email("junk", "t3", 1000, &["trash"]),
        ],
        &[],
        Some("e1"),
    )
    .unwrap();
    assert_eq!(
        s.offline_candidates(A, 500, 10).unwrap(),
        ["new", "binned", "old"]
    );
    assert_eq!(s.offline_candidates(A, 500, 1).unwrap(), ["new"]);
    assert!(s.offline_candidates(B, 0, 10).unwrap().is_empty());

    // Fetched ones drop out; the stats count them.
    let mut body = full("new");
    body.thread_id = "t1".into();
    s.put_body(A, &body).unwrap();
    assert_eq!(s.offline_candidates(A, 500, 10).unwrap(), ["binned", "old"]);
    let (count, bytes) = s.offline_stats().unwrap();
    assert_eq!(count, 1);
    assert!(bytes > 0);
}

#[test]
fn searching_inside_attachments() {
    let mut s = store();
    s.replace_mailboxes(A, &[mailbox("inbox", "Inbox", Some("inbox"))], "m1")
        .unwrap();
    let mut e1 = email("e1", "t1", 100, &["inbox"]);
    e1.subject = "Contract".into();
    e1.has_attachment = true;
    let e2 = email("e2", "t2", 200, &["inbox"]);
    s.apply_email_changes(A, &[e1, e2], &[], Some("e1"))
        .unwrap();
    let mut body = full("e1");
    let pdf = tern_core::Attachment {
        blob_id: "b1".into(),
        name: Some("agreement.pdf".into()),
        mime_type: "application/pdf".into(),
        size: 1200,
    };
    body.attachments = vec![(pdf, None)];
    s.put_body(A, &body).unwrap();

    // Not read yet: offered once, then remembered.
    let todo = s.attachments_to_read(A, 10).unwrap();
    assert_eq!(todo.len(), 1);
    assert_eq!(
        (
            todo[0].blob_id.as_str(),
            todo[0].name.as_deref(),
            todo[0].size
        ),
        ("b1", Some("agreement.pdf"), 1200)
    );
    assert_eq!(s.attachments_unread(A, &["e1".into()]).unwrap(), ["e1"]);
    s.put_attachment_text(
        A,
        "e1",
        "b1",
        Some("agreement.pdf"),
        Some("Article 7: the notice period is three months."),
        "ok",
    )
    .unwrap();
    assert!(s.attachments_to_read(A, 10).unwrap().is_empty());
    assert!(s.attachments_unread(A, &["e1".into()]).unwrap().is_empty());

    // The offline search finds the email by words inside its attachment.
    let q = tern_core::parse_search("notice period");
    let (rows, total) = s.search(A, &q, None, 0, 10).unwrap();
    assert_eq!((total, rows[0].id.as_str()), (1, "e1"));
    // Column parts must still match the email itself.
    let (_, total) = s
        .search(
            A,
            &tern_core::parse_search("subject:contract notice"),
            None,
            0,
            10,
        )
        .unwrap();
    assert_eq!(total, 1);
    let (_, total) = s
        .search(
            A,
            &tern_core::parse_search("subject:invoice notice"),
            None,
            0,
            10,
        )
        .unwrap();
    assert_eq!(total, 0);

    // Where it matched.
    let hits = s
        .attachment_hits(A, &["e1".into(), "e2".into()], &q)
        .unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].name.as_deref(), Some("agreement.pdf"));
    assert!(
        hits[0]
            .snippet
            .contains("\u{2}notice\u{3} \u{2}period\u{3}"),
        "{}",
        hits[0].snippet
    );

    // Gone from the cache: forgotten.
    s.apply_email_changes(A, &[], &["e1".into()], Some("e2"))
        .unwrap();
    s.prune_attachment_text(A).unwrap();
    assert!(s.attachment_hits(A, &["e1".into()], &q).unwrap().is_empty());
    assert_eq!(s.attachment_text_stats().unwrap(), (0, 0));
}

#[test]
fn bills_and_contracts_are_found_by_subject_or_attachment_name() {
    let mut s = store();
    s.replace_mailboxes(
        A,
        &[
            mailbox("inbox", "Inbox", Some("inbox")),
            mailbox("sent", "Sent", Some("sent")),
        ],
        "m1",
    )
    .unwrap();
    let mut by_subject = email("e1", "t1", 300, &["inbox"]);
    by_subject.subject = "Your Invoice 2026-118".into();
    let by_name = email("e2", "t2", 200, &["inbox"]);
    let mut sent = email("e3", "t3", 100, &["sent"]);
    sent.subject = "Invoice for you".into();
    let other = email("e4", "t4", 50, &["inbox"]);
    s.apply_email_changes(A, &[by_subject, by_name, sent, other], &[], Some("e1"))
        .unwrap();
    s.put_body(A, &full("e2")).unwrap();
    s.put_attachment_text(
        A,
        "e2",
        "b2",
        Some("Factuur-778.pdf"),
        Some("Te betalen: € 50,00"),
        "ok",
    )
    .unwrap();

    let found = s
        .money_candidates(A, 0, &["invoice", "factuur"], 10)
        .unwrap();
    let ids: Vec<_> = found.iter().map(|m| (m.id.as_str(), m.has_body)).collect();
    assert_eq!(ids, [("e1", false), ("e2", true)]);
    assert!(
        s.email_full_text(A, "e2")
            .unwrap()
            .contains("Te betalen: € 50,00")
    );
    assert!(
        s.money_candidates(A, 250, &["invoice", "factuur"], 10)
            .unwrap()
            .len()
            == 1
    );
}

#[test]
fn pinned_conversations_come_first() {
    let mut s = queue_store();
    s.apply_email_changes(
        A,
        &[
            email("e3", "t2", 30, &["inbox"]),
            email("e4", "t3", 40, &["inbox"]),
        ],
        &[],
        Some("e2"),
    )
    .unwrap();
    let order = |s: &Store| {
        s.thread_page(A, "inbox", 0, 10)
            .unwrap()
            .into_iter()
            .map(|e| e.thread_id)
            .collect::<Vec<_>>()
    };
    assert_eq!(order(&s), ["t3", "t2", "t1"]);
    // Pinning the older email of t1 is enough: the whole conversation floats up,
    // still shown by its newest email.
    s.enqueue(
        A,
        &EmailOp::SetKeyword {
            email_ids: vec!["e1".into()],
            keyword: tern_core::PINNED.into(),
            value: true,
        },
    )
    .unwrap();
    assert_eq!(order(&s), ["t1", "t3", "t2"]);
    assert_eq!(s.thread_page(A, "inbox", 0, 10).unwrap()[0].id, "e2");
    let unified = s
        .unified_page(super::UnifiedView::Inboxes, 0, 10, true)
        .unwrap();
    assert_eq!(unified[0].1.thread_id, "t1");
    // Paging continues after the pinned one.
    assert_eq!(s.thread_page(A, "inbox", 1, 1).unwrap()[0].thread_id, "t3");
}
