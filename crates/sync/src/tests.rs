//! Sync engine against a scripted fake server.

use std::collections::VecDeque;
use std::sync::Mutex as StdMutex;

use tern_core::{Address, EmailOp, EmailSummary, FullEmail, Identity, Mailbox, Thread};
use tern_jmap::{
    Changes, Hold, OpOutcome, OutgoingMessage, PageStart, QueryPage, Snapshot, Submitted,
};

use super::*;

const ACC: &str = "alice@test";

/// (sender addresses, receivedAt) of a thread's emails.
type Senders = Vec<(Vec<String>, i64)>;

/// Each method pops its next scripted answer; calls are recorded.
#[derive(Default)]
struct Fake {
    calls: StdMutex<Vec<String>>,
    mailboxes: StdMutex<VecDeque<Result<Snapshot<Mailbox>, JmapError>>>,
    mailbox_changes: StdMutex<VecDeque<Result<Changes<Mailbox>, JmapError>>>,
    email_changes: StdMutex<VecDeque<Result<Changes<EmailSummary>, JmapError>>>,
    thread_changes: StdMutex<VecDeque<Result<Changes<Thread>, JmapError>>>,
    queries: StdMutex<VecDeque<Result<QueryPage, JmapError>>>,
    threads: StdMutex<VecDeque<Result<Snapshot<Thread>, JmapError>>>,
    ops: StdMutex<VecDeque<Result<OpOutcome, JmapError>>>,
    saves: StdMutex<VecDeque<Result<String, JmapError>>>,
    sends: StdMutex<VecDeque<Result<String, JmapError>>>,
    /// Every message handed to save_draft/send, for assertions.
    outgoing: StdMutex<Vec<OutgoingMessage>>,
    uploads: StdMutex<u32>,
    searches: StdMutex<VecDeque<Result<QueryPage, JmapError>>>,
    /// A tiny contacts server (None: the server has no JMAP Contacts).
    contacts: StdMutex<Option<FakeContacts>>,
    /// A tiny file store (None: no file storage), reusing the contacts model.
    files: StdMutex<Option<FakeContacts>>,
    /// Calendar events (None: no calendars).
    events: StdMutex<Option<FakeContacts>>,
    /// The identity's HTML signature on the server (changed by "another app").
    signature: StdMutex<String>,
    /// Thread id → (senders, receivedAt) of its emails, for `thread_senders`.
    senders: StdMutex<std::collections::HashMap<String, Senders>>,
}

#[derive(Default)]
struct FakeContacts {
    cards: std::collections::BTreeMap<String, serde_json::Value>,
    state: u32,
    /// (state after the change, card id, destroyed)
    log: Vec<(u32, String, bool)>,
    next_id: u32,
    /// Refuse every change with this reason.
    refuse: Option<String>,
    /// `/changes` fails with cannotCalculateChanges.
    forgot: bool,
}

impl FakeContacts {
    fn touch(&mut self, id: &str, destroyed: bool) {
        self.state += 1;
        self.log.push((self.state, id.to_owned(), destroyed));
    }
    /// A change made by another client.
    fn put(&mut self, card: serde_json::Value) {
        let id = card["id"].as_str().unwrap().to_owned();
        self.cards.insert(id.clone(), card);
        self.touch(&id, false);
    }
}

/// Apply a JMAP patch (top-level properties and "a/b" paths).
fn apply_patch(card: &mut serde_json::Value, patch: &serde_json::Map<String, serde_json::Value>) {
    for (path, value) in patch {
        let parts: Vec<&str> = path.split('/').collect();
        let (last, parents) = parts.split_last().unwrap();
        let mut target = &mut *card;
        for p in parents {
            target = &mut target[*p];
        }
        let obj = target.as_object_mut().expect("patch parent exists");
        if value.is_null() {
            obj.remove(*last);
        } else {
            obj.insert(last.to_string(), value.clone());
        }
    }
}

fn next<T>(q: &StdMutex<VecDeque<Result<T, JmapError>>>, what: &str) -> Result<T, JmapError> {
    q.lock()
        .unwrap()
        .pop_front()
        .unwrap_or_else(|| panic!("unexpected call: {what}"))
}

impl Fake {
    fn log(&self, s: String) {
        self.calls.lock().unwrap().push(s);
    }
    fn calls(&self) -> Vec<String> {
        self.calls.lock().unwrap().clone()
    }
}

impl MailServer for Fake {
    async fn mailboxes(&self) -> Result<Snapshot<Mailbox>, JmapError> {
        self.log("Mailbox/get".into());
        next(&self.mailboxes, "Mailbox/get")
    }
    async fn mailbox_changes(&self, since: &str) -> Result<Changes<Mailbox>, JmapError> {
        self.log(format!("Mailbox/changes {since}"));
        next(&self.mailbox_changes, "Mailbox/changes")
    }
    async fn email_changes(
        &self,
        since: &str,
        _max: usize,
    ) -> Result<Changes<EmailSummary>, JmapError> {
        self.log(format!("Email/changes {since}"));
        next(&self.email_changes, "Email/changes")
    }
    async fn thread_changes(&self, since: &str, _max: usize) -> Result<Changes<Thread>, JmapError> {
        self.log(format!("Thread/changes {since}"));
        next(&self.thread_changes, "Thread/changes")
    }
    async fn query_mailbox(
        &self,
        mailbox_id: &str,
        start: &PageStart,
        limit: u32,
    ) -> Result<QueryPage, JmapError> {
        let start = match start {
            PageStart::Position(p) => p.to_string(),
            PageStart::After(id) => format!("after:{id}"),
        };
        self.log(format!("Email/query {mailbox_id} {start} {limit}"));
        next(&self.queries, "Email/query")
    }
    async fn threads(&self, ids: &[String]) -> Result<Snapshot<Thread>, JmapError> {
        self.log(format!("Thread/get {}", ids.join(",")));
        next(&self.threads, "Thread/get")
    }
    async fn thread_emails(&self, _thread_id: &str) -> Result<Vec<FullEmail>, JmapError> {
        unimplemented!()
    }
    async fn download(&self, _blob_id: &str) -> Result<Vec<u8>, JmapError> {
        unimplemented!()
    }
    async fn apply_op(&self, op: &EmailOp) -> Result<OpOutcome, JmapError> {
        self.log(format!("Email/set {}", op.describe()));
        next(&self.ops, "Email/set")
    }
    async fn search(
        &self,
        query: &tern_core::SearchQuery,
        mailbox: Option<&str>,
        position: u32,
        limit: u32,
    ) -> Result<QueryPage, JmapError> {
        self.log(format!(
            "search {:?} in {mailbox:?} {position} {limit}",
            query.text
        ));
        next(&self.searches, "search")
    }
    async fn identities(&self) -> Result<Vec<Identity>, JmapError> {
        // Not logged: fetched once per first sync, would clutter call-order assertions.
        Ok(vec![Identity {
            id: "i1".into(),
            name: "Alice".into(),
            email: "alice@example.com".into(),
            text_signature: String::new(),
            html_signature: self.signature.lock().unwrap().clone(),
            reply_to: vec![],
            bcc: vec![],
            may_delete: true,
        }])
    }
    fn supports_files(&self) -> bool {
        self.files.lock().unwrap().is_some()
    }
    async fn all_file_nodes(&self) -> Result<Snapshot<serde_json::Value>, JmapError> {
        self.log("FileNode/get all".into());
        let c = self.files.lock().unwrap();
        let c = c.as_ref().unwrap();
        Ok(Snapshot {
            state: c.state.to_string(),
            list: c.cards.values().cloned().collect(),
        })
    }
    async fn file_node_changes(
        &self,
        since: &str,
    ) -> Result<Changes<serde_json::Value>, JmapError> {
        self.log(format!("FileNode/changes {since}"));
        let c = self.files.lock().unwrap();
        let c = c.as_ref().unwrap();
        if c.forgot {
            return Err(JmapError::CannotCalculateChanges);
        }
        let since: u32 = since.parse().unwrap();
        let (mut changed, mut destroyed) = (Vec::new(), Vec::new());
        for (state, id, gone) in &c.log {
            if *state <= since {
                continue;
            }
            changed.retain(|x| x != id);
            destroyed.retain(|x| x != id);
            if *gone {
                destroyed.push(id.clone())
            } else {
                changed.push(id.clone())
            }
        }
        Ok(Changes {
            new_state: c.state.to_string(),
            has_more: false,
            changed: changed
                .iter()
                .filter_map(|id| c.cards.get(id).cloned())
                .collect(),
            destroyed,
        })
    }
    fn supports_calendars(&self) -> bool {
        self.events.lock().unwrap().is_some()
    }
    async fn calendars(&self) -> Result<Vec<serde_json::Value>, JmapError> {
        self.log("Calendar/get".into());
        Ok(vec![
            serde_json::json!({"id": "cal", "name": "Personal", "isDefault": true}),
        ])
    }
    async fn all_events(&self) -> Result<Snapshot<serde_json::Value>, JmapError> {
        self.log("CalendarEvent/get all".into());
        let c = self.events.lock().unwrap();
        let c = c.as_ref().unwrap();
        Ok(Snapshot {
            state: c.state.to_string(),
            list: c.cards.values().cloned().collect(),
        })
    }
    async fn event_changes(&self, since: &str) -> Result<Changes<serde_json::Value>, JmapError> {
        self.log(format!("CalendarEvent/changes {since}"));
        let c = self.events.lock().unwrap();
        let c = c.as_ref().unwrap();
        if c.forgot {
            return Err(JmapError::CannotCalculateChanges);
        }
        let since: u32 = since.parse().unwrap();
        let (mut changed, mut destroyed) = (Vec::new(), Vec::new());
        for (state, id, gone) in &c.log {
            if *state <= since {
                continue;
            }
            changed.retain(|x| x != id);
            destroyed.retain(|x| x != id);
            if *gone {
                destroyed.push(id.clone())
            } else {
                changed.push(id.clone())
            }
        }
        Ok(Changes {
            new_state: c.state.to_string(),
            has_more: false,
            changed: changed
                .iter()
                .filter_map(|id| c.cards.get(id).cloned())
                .collect(),
            destroyed,
        })
    }
    fn supports_contacts(&self) -> bool {
        self.contacts.lock().unwrap().is_some()
    }
    async fn address_books(&self) -> Result<Vec<tern_core::AddressBook>, JmapError> {
        self.log("AddressBook/get".into());
        Ok(vec![tern_core::AddressBook {
            id: "book".into(),
            name: "Personal".into(),
            is_default: true,
            sort_order: 0,
            may_write: true,
        }])
    }
    async fn all_cards(&self) -> Result<Snapshot<serde_json::Value>, JmapError> {
        self.log("ContactCard/get all".into());
        let c = self.contacts.lock().unwrap();
        let c = c.as_ref().unwrap();
        Ok(Snapshot {
            state: c.state.to_string(),
            list: c.cards.values().cloned().collect(),
        })
    }
    async fn card_changes(&self, since: &str) -> Result<Changes<serde_json::Value>, JmapError> {
        self.log(format!("ContactCard/changes {since}"));
        let c = self.contacts.lock().unwrap();
        let c = c.as_ref().unwrap();
        if c.forgot {
            return Err(JmapError::CannotCalculateChanges);
        }
        let since: u32 = since.parse().unwrap();
        let mut changed = Vec::new();
        let mut destroyed = Vec::new();
        for (state, id, gone) in &c.log {
            if *state <= since {
                continue;
            }
            changed.retain(|x| x != id);
            destroyed.retain(|x| x != id);
            if *gone {
                destroyed.push(id.clone())
            } else {
                changed.push(id.clone())
            }
        }
        Ok(Changes {
            new_state: c.state.to_string(),
            has_more: false,
            changed: changed
                .iter()
                .filter_map(|id| c.cards.get(id).cloned())
                .collect(),
            destroyed,
        })
    }
    async fn set_cards(
        &self,
        set: &tern_jmap::CardSet,
    ) -> Result<tern_jmap::CardSetResult, JmapError> {
        self.log(format!(
            "ContactCard/set create={} update={} destroy={}",
            set.create.len(),
            set.update.len(),
            set.destroy.len()
        ));
        let mut guard = self.contacts.lock().unwrap();
        let c = guard.as_mut().unwrap();
        let mut out = tern_jmap::CardSetResult::default();
        if let Some(reason) = &c.refuse {
            for key in set
                .create
                .iter()
                .map(|(k, _)| k)
                .chain(set.update.iter().map(|(k, _)| k))
                .chain(set.destroy.iter())
            {
                out.failed.insert(key.clone(), reason.clone());
            }
            return Ok(out);
        }
        for (key, card) in &set.create {
            c.next_id += 1;
            let id = format!("srv{}", c.next_id);
            let mut full = card.clone();
            full["id"] = serde_json::json!(id);
            c.cards.insert(id.clone(), full.clone());
            c.touch(&id, false);
            out.created.insert(key.clone(), full);
        }
        for (id, patch) in &set.update {
            let Some(card) = c.cards.get_mut(id) else {
                out.failed.insert(id.clone(), "notFound".into());
                continue;
            };
            apply_patch(card, patch);
            c.touch(id, false);
        }
        for id in &set.destroy {
            c.cards.remove(id);
            c.touch(id, true);
        }
        Ok(out)
    }
    async fn thread_senders(&self, thread_id: &str) -> Result<Vec<(Vec<String>, i64)>, JmapError> {
        self.log(format!("thread senders {thread_id}"));
        Ok(self
            .senders
            .lock()
            .unwrap()
            .get(thread_id)
            .cloned()
            .unwrap_or_default())
    }
    async fn finish_follow_up(
        &self,
        email_id: &str,
        _now: i64,
        back_to_inbox: bool,
    ) -> Result<bool, JmapError> {
        self.log(format!("follow-up {email_id} back={back_to_inbox}"));
        Ok(true)
    }
    async fn set_signature(&self, identity: &Identity) -> Result<(), JmapError> {
        self.log(format!(
            "Identity/set {} {:?}",
            identity.id, identity.text_signature
        ));
        Ok(())
    }
    async fn upload(&self, data: Vec<u8>, mime_type: &str) -> Result<String, JmapError> {
        let mut n = self.uploads.lock().unwrap();
        *n += 1;
        self.log(format!("upload {mime_type} {}", data.len()));
        Ok(format!("blob-{n}"))
    }
    async fn save_draft(
        &self,
        msg: &OutgoingMessage,
        replace: Option<&str>,
    ) -> Result<String, JmapError> {
        self.log(format!("save draft {:?} replace={replace:?}", msg.subject));
        self.outgoing.lock().unwrap().push(msg.clone());
        next(&self.saves, "save draft")
    }
    async fn send(
        &self,
        msg: &OutgoingMessage,
        identity_id: &str,
        replace: Option<&str>,
        hold: Hold,
    ) -> Result<Submitted, JmapError> {
        self.log(format!(
            "send {:?} as {identity_id} replace={replace:?} hold={hold:?}",
            msg.subject
        ));
        self.outgoing.lock().unwrap().push(msg.clone());
        next(&self.sends, "send").map(|email_id| Submitted {
            email_id,
            thread_id: "t-sent".into(),
            submission_id: "s1".into(),
        })
    }
}

fn mailbox(id: &str, total_threads: u32) -> Mailbox {
    Mailbox {
        id: id.into(),
        name: id.into(),
        parent_id: None,
        role: None,
        sort_order: 0,
        total_emails: total_threads,
        unread_emails: 0,
        total_threads,
        unread_threads: 0,
        rights: None,
    }
}

fn email(id: &str, thread: &str, at: i64, mailbox: &str) -> EmailSummary {
    EmailSummary {
        category: Default::default(),
        labels: vec![],
        code: None,
        unsubscribe: None,
        id: id.into(),
        thread_id: thread.into(),
        mailbox_ids: vec![mailbox.into()],
        from: vec![Address {
            name: None,
            email: "x@example.com".into(),
        }],
        to: vec![],
        subject: id.into(),
        preview: String::new(),
        received_at: at,
        seen: false,
        flagged: false,
        answered: false,
        has_attachment: false,
        thread_size: 1,
        follow_up: false,
        follow_up_at: None,
        brand: None,
    }
}

fn thread(id: &str, emails: &[&str]) -> Thread {
    Thread {
        id: id.into(),
        email_ids: emails.iter().map(|e| e.to_string()).collect(),
    }
}

fn page(emails: Vec<EmailSummary>, threads: Vec<Thread>) -> QueryPage {
    QueryPage {
        email_state: "e0".into(),
        thread_state: "t0".into(),
        position: 0,
        total: None,
        emails,
        thread_emails: vec![],
        threads,
    }
}

fn changes<T>(new_state: &str, has_more: bool, changed: Vec<T>, destroyed: &[&str]) -> Changes<T> {
    Changes {
        new_state: new_state.into(),
        has_more,
        changed,
        destroyed: destroyed.iter().map(|d| d.to_string()).collect(),
    }
}

fn setup() -> (Arc<Fake>, Db, SyncEngine<Fake>) {
    let fake = Arc::new(Fake::default());
    let db: Db = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let engine = SyncEngine::new(fake.clone(), db.clone(), ACC);
    (fake, db, engine)
}

fn list(db: &Db, mailbox: &str) -> Vec<String> {
    db.lock()
        .unwrap()
        .thread_page(ACC, mailbox, 0, 100)
        .unwrap()
        .into_iter()
        .map(|e| e.id)
        .collect()
}

fn state(db: &Db, kind: StateKind) -> Option<String> {
    db.lock().unwrap().state(ACC, kind).unwrap()
}

/// Script and run a first sync: two mailboxes, one email each.
async fn initial(fake: &Fake, engine: &SyncEngine<Fake>) {
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m0".into(),
        list: vec![mailbox("inbox", 1), mailbox("archive", 1)],
    }));
    for (m, e, t) in [("inbox", "e1", "t1"), ("archive", "e2", "t2")] {
        fake.queries
            .lock()
            .unwrap()
            .push_back(Ok(page(vec![email(e, t, 10, m)], vec![thread(t, &[e])])));
    }
    // Threads that changed during the walk are caught right away.
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    let report = engine.sync_all().await.unwrap();
    assert_eq!(
        report,
        SyncReport {
            mailboxes: true,
            emails: true,
            threads: false,
            contacts: fake.contacts.lock().unwrap().is_some(),
            files: fake.files.lock().unwrap().is_some(),
            calendars: fake.events.lock().unwrap().is_some(),
            identities: true,
            rejected: vec![],
        }
    );
}

#[tokio::test]
async fn first_sync_fetches_mailboxes_and_first_pages() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    let calls = fake.calls();
    assert_eq!(calls[0], "Mailbox/get");
    assert!(calls.contains(&format!(
        "Email/query inbox 0 {}",
        SyncEngine::<Fake>::INITIAL_PAGE
    )));
    assert!(calls.contains(&format!(
        "Email/query archive 0 {}",
        SyncEngine::<Fake>::INITIAL_PAGE
    )));
    // The thread state came with the query: no Thread/get refetch, just changes since then.
    assert!(!calls.iter().any(|c| c.starts_with("Thread/get")));
    assert_eq!(calls.last().unwrap(), "Thread/changes t0");

    assert_eq!(list(&db, "inbox"), ["e1"]);
    assert_eq!(list(&db, "archive"), ["e2"]);
    assert_eq!(state(&db, StateKind::Mailbox).as_deref(), Some("m0"));
    assert_eq!(state(&db, StateKind::Email).as_deref(), Some("e0"));
    assert_eq!(state(&db, StateKind::Thread).as_deref(), Some("t0"));
}

#[tokio::test]
async fn incremental_sync_applies_changes_and_follows_has_more() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    fake.mailbox_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("m1", false, vec![], &[])));
    fake.email_changes.lock().unwrap().extend([
        Ok(changes(
            "e1",
            true,
            vec![email("e3", "t1", 20, "inbox")],
            &[],
        )),
        Ok(changes("e2", false, vec![], &["e2"])),
    ]);
    fake.thread_changes.lock().unwrap().push_back(Ok(changes(
        "t1",
        false,
        vec![thread("t1", &["e1", "e3"])],
        &["t2"],
    )));

    let report = engine.sync_all().await.unwrap();
    assert_eq!(
        report,
        SyncReport {
            mailboxes: false,
            emails: true,
            threads: true,
            contacts: false,
            files: false,
            calendars: false,
            identities: false,
            rejected: vec![],
        }
    );
    let calls = fake.calls();
    assert!(calls.contains(&"Mailbox/changes m0".to_string()));
    assert!(calls.contains(&"Email/changes e0".to_string()));
    assert!(
        calls.contains(&"Email/changes e1".to_string()),
        "has_more must loop: {calls:?}"
    );
    assert!(calls.contains(&"Thread/changes t0".to_string()));

    assert_eq!(list(&db, "inbox"), ["e3"], "e3 is the newest of thread t1");
    assert!(list(&db, "archive").is_empty());
    let row = &db.lock().unwrap().thread_page(ACC, "inbox", 0, 10).unwrap()[0];
    assert_eq!(row.thread_size, 2);
    assert_eq!(state(&db, StateKind::Email).as_deref(), Some("e2"));
    assert_eq!(state(&db, StateKind::Thread).as_deref(), Some("t1"));
    assert_eq!(state(&db, StateKind::Mailbox).as_deref(), Some("m1"));
}

#[tokio::test]
async fn cannot_calculate_email_changes_triggers_resync() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    fake.mailbox_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("m0", false, vec![], &[])));
    fake.email_changes
        .lock()
        .unwrap()
        .push_back(Err(JmapError::CannotCalculateChanges));
    let mut fresh = page(
        vec![email("e9", "t9", 99, "inbox")],
        vec![thread("t9", &["e9"])],
    );
    fresh.email_state = "e7".into();
    fake.queries.lock().unwrap().push_back(Ok(fresh));
    fake.queries
        .lock()
        .unwrap()
        .push_back(Ok(page(vec![], vec![])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));

    let report = engine.sync_all().await.unwrap();
    assert!(report.emails);
    assert_eq!(
        list(&db, "inbox"),
        ["e9"],
        "old cache dropped, fresh page stored"
    );
    assert!(list(&db, "archive").is_empty());
    assert_eq!(state(&db, StateKind::Email).as_deref(), Some("e7"));
    assert_eq!(
        state(&db, StateKind::Thread).as_deref(),
        Some("t0"),
        "an existing Thread state is kept"
    );
}

#[tokio::test]
async fn cannot_calculate_thread_changes_refetches_referenced_threads() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    fake.mailbox_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("m0", false, vec![], &[])));
    fake.email_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("e0", false, vec![], &[])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Err(JmapError::CannotCalculateChanges));
    fake.threads.lock().unwrap().push_back(Ok(Snapshot {
        state: "t5".into(),
        list: vec![thread("t1", &["e1", "x"]), thread("t2", &["e2"])],
    }));

    engine.sync_all().await.unwrap();
    let get = fake
        .calls()
        .into_iter()
        .find(|c| c.starts_with("Thread/get"))
        .unwrap();
    assert!(get.contains("t1") && get.contains("t2"), "{get}");
    assert_eq!(state(&db, StateKind::Thread).as_deref(), Some("t5"));
    assert_eq!(
        db.lock().unwrap().thread_page(ACC, "inbox", 0, 1).unwrap()[0].thread_size,
        2
    );
}

#[tokio::test]
async fn cannot_calculate_mailbox_changes_replaces_all() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    fake.mailbox_changes
        .lock()
        .unwrap()
        .push_back(Err(JmapError::CannotCalculateChanges));
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m9".into(),
        list: vec![mailbox("inbox", 1)],
    }));
    fake.email_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("e0", false, vec![], &[])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));

    let report = engine.sync_all().await.unwrap();
    assert!(report.mailboxes);
    let boxes = db.lock().unwrap().mailboxes(ACC).unwrap();
    assert_eq!(boxes.len(), 1);
    assert!(
        list(&db, "archive").is_empty(),
        "memberships of vanished mailboxes are dropped"
    );
    assert_eq!(state(&db, StateKind::Mailbox).as_deref(), Some("m9"));
}

#[tokio::test]
async fn network_errors_propagate_without_touching_state() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    fake.mailbox_changes
        .lock()
        .unwrap()
        .push_back(Err(JmapError::Network("down".into())));
    assert!(matches!(
        engine.sync_all().await,
        Err(SyncError::Jmap(JmapError::Network(_)))
    ));
    assert_eq!(state(&db, StateKind::Mailbox).as_deref(), Some("m0"));
    assert_eq!(list(&db, "inbox"), ["e1"]);
}

#[tokio::test]
async fn ensure_page_fetches_only_past_the_cache() {
    let (fake, db, engine) = setup();
    // inbox claims 3 threads on the server; 1 is cached after the first sync.
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m0".into(),
        list: vec![mailbox("inbox", 3)],
    }));
    fake.queries
        .lock()
        .unwrap()
        .push_back(Ok(page(vec![email("e1", "t1", 30, "inbox")], vec![])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    engine.sync_all().await.unwrap();

    // Within the cache: no request.
    assert!(!engine.ensure_page("inbox", 0, 1).await.unwrap());

    fake.queries.lock().unwrap().push_back(Ok(page(
        vec![
            email("e2", "t2", 20, "inbox"),
            email("e3", "t3", 10, "inbox"),
        ],
        vec![],
    )));
    assert!(engine.ensure_page("inbox", 0, 50).await.unwrap());
    assert_eq!(
        fake.calls().last().unwrap(),
        "Email/query inbox after:e1 50",
        "continues right after the last fetched row"
    );
    assert_eq!(list(&db, "inbox"), ["e1", "e2", "e3"]);

    // Everything the server has is cached now.
    assert!(!engine.ensure_page("inbox", 0, 100).await.unwrap());
}

#[tokio::test]
async fn paging_ignores_extra_cached_threads_and_survives_a_lost_anchor() {
    let (fake, db, engine) = setup();
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m0".into(),
        list: vec![mailbox("inbox", 5)],
    }));
    fake.queries
        .lock()
        .unwrap()
        .push_back(Ok(page(vec![email("e1", "t1", 50, "inbox")], vec![])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    engine.sync_all().await.unwrap();

    // An old email of this mailbox arrives via another route (e.g. a thread member):
    // the cache now has 2 threads, but only 1 list row was fetched from the server.
    db.lock()
        .unwrap()
        .apply_email_changes(ACC, &[email("old", "t9", 1, "inbox")], &[], None)
        .unwrap();

    // The anchor email was deleted meanwhile: fall back to the position.
    fake.queries.lock().unwrap().extend([
        Err(JmapError::AnchorNotFound),
        Ok(page(vec![email("e2", "t2", 40, "inbox")], vec![])),
    ]);
    assert!(engine.ensure_page("inbox", 0, 2).await.unwrap());
    let calls = fake.calls();
    assert_eq!(
        &calls[calls.len() - 2..],
        ["Email/query inbox after:e1 2", "Email/query inbox 1 2"],
        "position = rows fetched (1), not threads cached (2)"
    );
    assert_eq!(
        db.lock().unwrap().page_cursor(ACC, "inbox").unwrap(),
        Some(("e2".into(), 2))
    );
}

#[tokio::test]
async fn list_pages_cache_every_email_of_their_threads() {
    let (fake, db, engine) = setup();
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m0".into(),
        list: vec![mailbox("inbox", 1)],
    }));
    let mut p = page(
        vec![email("e2", "t1", 20, "inbox")],
        vec![thread("t1", &["e1", "e2"])],
    );
    p.thread_emails = vec![
        email("e1", "t1", 10, "inbox"),
        email("e2", "t1", 20, "inbox"),
    ];
    fake.queries.lock().unwrap().push_back(Ok(p));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    engine.sync_all().await.unwrap();

    let all = db
        .lock()
        .unwrap()
        .emails_for_threads(ACC, &["t1".into()], Some("inbox"))
        .unwrap();
    assert_eq!(
        all.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(),
        ["e2", "e1"],
        "thread actions will see the older email too"
    );
    assert_eq!(
        list(&db, "inbox"),
        ["e2"],
        "the list still shows one row per thread"
    );
}

// --- operation queue ------------------------------------------------------------

fn seen_op(ids: &[&str]) -> EmailOp {
    EmailOp::SetKeyword {
        email_ids: ids.iter().map(|i| i.to_string()).collect(),
        keyword: "$seen".into(),
        value: true,
    }
}

/// Script the pull half of a sync where nothing changed on the server.
fn quiet_pull(fake: &Fake) {
    fake.mailbox_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("m0", false, vec![], &[])));
    fake.email_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("e0", false, vec![], &[])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
}

fn enqueue(db: &Db, op: EmailOp) {
    db.lock().unwrap().enqueue(ACC, &op).unwrap();
}

fn pending(db: &Db) -> u32 {
    db.lock().unwrap().pending_count(ACC).unwrap()
}

fn is_seen(db: &Db, mailbox: &str) -> bool {
    db.lock().unwrap().thread_page(ACC, mailbox, 0, 1).unwrap()[0].seen
}

#[tokio::test]
async fn queued_actions_are_sent_before_pulling() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    enqueue(&db, seen_op(&["e1"]));
    assert!(is_seen(&db, "inbox"), "applied locally at once");

    fake.ops.lock().unwrap().push_back(Ok(OpOutcome::default()));
    quiet_pull(&fake);
    let report = engine.sync_all().await.unwrap();
    assert!(report.rejected.is_empty());
    assert_eq!(pending(&db), 0);
    assert!(is_seen(&db, "inbox"));

    let calls = fake.calls();
    let set = calls
        .iter()
        .position(|c| c.starts_with("Email/set"))
        .unwrap();
    let pull = calls
        .iter()
        .position(|c| c == "Mailbox/changes m0")
        .unwrap();
    assert!(set < pull, "push local changes first: {calls:?}");
}

#[tokio::test]
async fn offline_keeps_actions_queued_and_in_order() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    enqueue(&db, seen_op(&["e1"]));
    enqueue(
        &db,
        EmailOp::Destroy {
            email_ids: vec!["e2".into()],
        },
    );

    fake.ops
        .lock()
        .unwrap()
        .push_back(Err(JmapError::Network("down".into())));
    assert!(matches!(
        engine.sync_all().await,
        Err(SyncError::Jmap(JmapError::Network(_)))
    ));
    let ops = db.lock().unwrap().pending_ops(ACC).unwrap();
    assert_eq!(ops.len(), 2, "nothing dropped");
    assert_eq!(ops[0].attempts, 1);
    assert!(is_seen(&db, "inbox"), "optimistic state kept while offline");

    // Back online: both go out, in order.
    fake.ops
        .lock()
        .unwrap()
        .extend([Ok(OpOutcome::default()), Ok(OpOutcome::default())]);
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert_eq!(pending(&db), 0);
    let sets: Vec<String> = fake
        .calls()
        .into_iter()
        .filter(|c| c.starts_with("Email/set"))
        .collect();
    assert_eq!(
        sets,
        [
            "Email/set mark message as read",
            "Email/set mark message as read",
            "Email/set delete message permanently"
        ]
    );
}

#[tokio::test]
async fn refused_actions_are_rolled_back_and_reported() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    enqueue(&db, seen_op(&["e1"]));
    enqueue(
        &db,
        EmailOp::Destroy {
            email_ids: vec!["e2".into()],
        },
    );

    fake.ops.lock().unwrap().extend([
        Ok(OpOutcome {
            rejected: vec![("e1".into(), "forbidden".into())],
        }),
        Err(JmapError::Rejected("account is read-only".into())),
    ]);
    // After a rollback the mailboxes (and their counters) are refetched in full.
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m1".into(),
        list: vec![mailbox("inbox", 1), mailbox("archive", 1)],
    }));
    fake.email_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("e0", false, vec![], &[])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    let report = engine.sync_all().await.unwrap();
    assert_eq!(
        report.rejected,
        [
            "Couldn't mark message as read: forbidden",
            "Couldn't delete message permanently: account is read-only"
        ]
    );
    assert!(report.emails, "the UI must refresh after a rollback");
    assert_eq!(pending(&db), 0);
    assert!(!is_seen(&db, "inbox"), "e1 rolled back to unread");
    assert_eq!(list(&db, "archive"), ["e2"], "e2 restored");
}

// --- drafts and sending -----------------------------------------------------------

use tern_core::{Draft, DraftAttachment};

const PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

fn new_draft(id: &str, version: i64) -> Draft {
    Draft {
        request_receipt: false,
        follow_up_at: None,
        pgp_sign: false,
        pgp_encrypt: false,
        smime: false,
        merge: false,
        poll: None,
        id: id.into(),
        identity_id: None,
        to: vec![Address {
            name: Some("Bob".into()),
            email: "bob@example.com".into(),
        }],
        cc: vec![],
        bcc: vec![],
        subject: "Plan".into(),
        html: format!(
            "<p>Hi <b>Bob</b></p><img src=\"data:image/png;base64,{PNG_B64}\"><script>x()</script>"
        ),
        in_reply_to: vec!["orig@x".into()],
        references: vec!["root@x".into(), "orig@x".into()],
        attachments: vec![],
        server_email_id: None,
        updated_at: version,
    }
}

fn save_local(db: &Db, d: &Draft) {
    db.lock().unwrap().save_draft(ACC, d).unwrap();
}

fn stored(db: &Db, id: &str) -> Option<Draft> {
    db.lock().unwrap().draft(ACC, id).unwrap()
}

#[tokio::test]
async fn changed_drafts_are_pushed_and_replace_their_previous_copy() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    save_local(&db, &new_draft("d1", 1));
    fake.saves.lock().unwrap().push_back(Ok("srv1".into()));
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert_eq!(
        stored(&db, "d1").unwrap().server_email_id.as_deref(),
        Some("srv1")
    );
    assert!(db.lock().unwrap().dirty_drafts(ACC).unwrap().is_empty());

    let msg = fake.outgoing.lock().unwrap()[0].clone();
    assert_eq!(msg.from.email, "alice@example.com", "default identity");
    assert!(
        !msg.html.contains("script"),
        "sanitized again before leaving"
    );
    assert!(msg.html.contains("cid:img1.d1@tern"), "{}", msg.html);
    assert_eq!(msg.inline.len(), 1);
    assert_eq!(msg.text, "Hi Bob");
    assert_eq!(msg.in_reply_to, ["orig@x"]);

    // Nothing changed: no new save.
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert_eq!(
        fake.calls()
            .iter()
            .filter(|c| c.starts_with("save draft"))
            .count(),
        1
    );

    // Edited: saved again, replacing srv1.
    let mut d = stored(&db, "d1").unwrap();
    d.subject = "Plan v2".into();
    d.updated_at = 2;
    save_local(&db, &d);
    fake.saves.lock().unwrap().push_back(Ok("srv2".into()));
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert!(
        fake.calls()
            .contains(&"save draft \"Plan v2\" replace=Some(\"srv1\")".to_string())
    );
    assert_eq!(
        stored(&db, "d1").unwrap().server_email_id.as_deref(),
        Some("srv2")
    );
}

#[tokio::test]
async fn attachments_are_uploaded_once() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    let mut d = new_draft("d1", 1);
    d.attachments.push(DraftAttachment {
        id: "a1".into(),
        name: "report.pdf".into(),
        mime_type: "application/pdf".into(),
        size: 4,
        blob_id: None,
    });
    save_local(&db, &d);
    db.lock()
        .unwrap()
        .put_draft_attachment(ACC, "d1", "a1", b"%PDF")
        .unwrap();

    fake.saves.lock().unwrap().push_back(Ok("srv1".into()));
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    let a = &stored(&db, "d1").unwrap().attachments[0];
    assert_eq!(a.blob_id.as_deref(), Some("blob-1"));
    assert_eq!(
        db.lock()
            .unwrap()
            .draft_attachment_data(ACC, "d1", "a1")
            .unwrap(),
        None,
        "local bytes dropped once uploaded"
    );

    let mut d = stored(&db, "d1").unwrap();
    d.updated_at = 2;
    save_local(&db, &d);
    fake.saves.lock().unwrap().push_back(Ok("srv2".into()));
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    let pdf_uploads = fake
        .calls()
        .iter()
        .filter(|c| c.starts_with("upload application/pdf"))
        .count();
    assert_eq!(pdf_uploads, 1);
}

#[tokio::test]
async fn a_draft_missing_an_attachment_does_not_stop_the_sync() {
    // Seen in the app: the editor wrote the draft back without the blob id the
    // sync had recorded (and the bytes were gone), so every sync failed and
    // the account stayed offline until it was removed.
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    let mut d = new_draft("d1", 1);
    d.attachments.push(DraftAttachment {
        id: "a1".into(),
        name: "signed.pdf".into(),
        mime_type: "application/pdf".into(),
        size: 4,
        blob_id: None,
    });
    save_local(&db, &d);
    quiet_pull(&fake);
    engine.sync_all().await.expect("the sync goes on");
    assert!(
        db.lock().unwrap().dirty_drafts(ACC).unwrap().is_empty(),
        "reported once, not retried until the draft changes"
    );
}

#[tokio::test]
async fn encrypted_drafts_stay_local_and_lose_their_server_copy() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;

    let mut d = new_draft("d1", 1);
    d.pgp_encrypt = true;
    d.server_email_id = Some("srv1".into()); // saved before encryption was on
    save_local(&db, &d);
    fake.ops.lock().unwrap().push_back(Ok(OpOutcome::default()));
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    let calls = fake.calls();
    assert!(
        !calls.iter().any(|c| c.starts_with("save draft")),
        "{calls:?}"
    );
    assert!(
        calls.iter().any(|c| c.starts_with("Email/set")),
        "{calls:?}"
    );
    assert_eq!(stored(&db, "d1").unwrap().server_email_id, None);
    // Next time: nothing to destroy, still nothing saved.
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert_eq!(
        fake.calls()
            .iter()
            .filter(|c| c.starts_with("Email/set"))
            .count(),
        1
    );
}

#[tokio::test]
async fn draft_sync_survives_offline_and_reports_refusals_once() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    save_local(&db, &new_draft("d1", 1));

    fake.saves
        .lock()
        .unwrap()
        .push_back(Err(JmapError::Network("down".into())));
    assert!(engine.sync_all().await.is_err());
    assert_eq!(
        db.lock().unwrap().dirty_drafts(ACC).unwrap().len(),
        1,
        "still to sync"
    );

    fake.saves
        .lock()
        .unwrap()
        .push_back(Err(JmapError::Rejected("too large".into())));
    quiet_pull(&fake);
    let report = engine.sync_all().await.unwrap();
    assert_eq!(
        report.rejected,
        ["Couldn't save the draft “Plan” on the server: too large"]
    );
    assert!(stored(&db, "d1").is_some(), "kept locally");
    quiet_pull(&fake);
    assert!(
        engine.sync_all().await.unwrap().rejected.is_empty(),
        "not retried until edited"
    );
}

#[tokio::test]
async fn sending_removes_the_local_draft_and_its_server_copy() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    let mut d = new_draft("d1", 1);
    d.server_email_id = Some("srv1".into());
    save_local(&db, &d);

    fake.sends.lock().unwrap().push_back(Ok("sent1".into()));
    assert_eq!(
        engine
            .send_draft("d1", Hold::For(10))
            .await
            .unwrap()
            .email_id,
        "sent1"
    );
    assert!(
        fake.calls()
            .contains(&"send \"Plan\" as i1 replace=Some(\"srv1\") hold=For(10)".to_string())
    );
    assert_eq!(stored(&db, "d1"), None);
}

#[tokio::test]
async fn sending_needs_recipients_and_keeps_the_draft_on_failure() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    let mut d = new_draft("d1", 1);
    d.to.clear();
    save_local(&db, &d);
    assert!(matches!(
        engine.send_draft("d1", Hold::Now).await,
        Err(SyncError::Jmap(JmapError::Rejected(m))) if m.contains("recipient")
    ));

    save_local(&db, &new_draft("d2", 1));
    fake.sends
        .lock()
        .unwrap()
        .push_back(Err(JmapError::Rejected("forbidden from".into())));
    assert!(engine.send_draft("d2", Hold::Now).await.is_err());
    assert!(
        stored(&db, "d2").is_some(),
        "nothing lost when sending fails"
    );
}

// --- search ---------------------------------------------------------------------

#[tokio::test]
async fn server_search_results_are_cached_for_offline_use() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    let mut old = email("old", "t9", 1, "archive");
    old.subject = "Ancient invoice".into();
    let mut p = page(vec![old.clone()], vec![thread("t9", &["old"])]);
    p.total = Some(1);
    p.thread_emails = vec![old];
    fake.searches.lock().unwrap().push_back(Ok(p));

    let q = tern_core::parse_search("invoice");
    let (rows, total) = engine.search_server(&q, None, 0, 20).await.unwrap();
    assert_eq!((rows[0].id.as_str(), total), ("old", Some(1)));
    assert!(
        fake.calls()
            .last()
            .unwrap()
            .starts_with("search [\"invoice\"]")
    );

    // Offline later: the local index finds it.
    let (local, _) = db.lock().unwrap().search(ACC, &q, None, 0, 20).unwrap();
    assert_eq!(local[0].id, "old");
}

#[tokio::test]
async fn edited_signatures_are_pushed_once() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    db.lock()
        .unwrap()
        .set_identity_signature(ACC, "i1", "<p>Cheers, <b>Alice</b></p>", "Cheers, Alice")
        .unwrap();
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    let pushes: Vec<String> = fake
        .calls()
        .into_iter()
        .filter(|c| c.starts_with("Identity/set"))
        .collect();
    assert_eq!(pushes, ["Identity/set i1 \"Cheers, Alice\""]);
}

#[tokio::test]
async fn signatures_changed_in_another_app_are_picked_up() {
    let (fake, db, engine) = setup();
    initial(&fake, &engine).await;
    quiet_pull(&fake);
    assert!(
        !engine.sync_all().await.unwrap().identities,
        "nothing changed"
    );
    *fake.signature.lock().unwrap() = "<p>Made in webmail</p>".into();
    quiet_pull(&fake);
    assert!(engine.sync_all().await.unwrap().identities);
    let cached = db.lock().unwrap().identities(ACC).unwrap();
    assert_eq!(cached[0].html_signature, "<p>Made in webmail</p>");
}

// --- contacts -------------------------------------------------------------------

fn server_card(id: &str, given: &str, email: &str) -> serde_json::Value {
    serde_json::json!({
        "id": id, "addressBookIds": {"book": true},
        "name": {"full": given, "components": [{"kind": "given", "value": given}]},
        "emails": {"e1": {"address": email}},
        "nicknames": {"k1": {"name": "only on the server"}},
    })
}

fn with_contacts(fake: &Fake, cards: &[serde_json::Value]) {
    let mut c = FakeContacts::default();
    for card in cards {
        c.put(card.clone());
    }
    *fake.contacts.lock().unwrap() = Some(c);
}

fn fake_contacts<T>(fake: &Fake, f: impl FnOnce(&mut FakeContacts) -> T) -> T {
    f(fake.contacts.lock().unwrap().as_mut().unwrap())
}

fn names(db: &Db) -> Vec<String> {
    db.lock()
        .unwrap()
        .contacts(Some(ACC), None, "", 100)
        .unwrap()
        .into_iter()
        .map(|(_, c)| c.display_name)
        .collect()
}

#[tokio::test]
async fn contacts_are_fetched_then_kept_up_to_date() {
    let (fake, db, engine) = setup();
    with_contacts(
        &fake,
        &[
            server_card("c1", "Zoe", "zoe@x.org"),
            server_card("c2", "Adam", "adam@y.org"),
        ],
    );
    initial(&fake, &engine).await;
    assert_eq!(names(&db), ["Adam", "Zoe"]);
    assert_eq!(state(&db, StateKind::ContactCard).as_deref(), Some("2"));
    assert_eq!(
        db.lock().unwrap().address_books(ACC).unwrap()[0].name,
        "Personal"
    );

    // Nothing new: one cheap /changes call, nothing reported.
    quiet_pull(&fake);
    let report = engine.sync_all().await.unwrap();
    assert!(!report.contacts);

    // Changed elsewhere: an edit and a deletion arrive.
    fake_contacts(&fake, |c| {
        c.put(server_card("c1", "Zoey", "zoe@x.org"));
        c.cards.remove("c2");
        c.touch("c2", true);
    });
    quiet_pull(&fake);
    assert!(engine.sync_all().await.unwrap().contacts);
    assert_eq!(names(&db), ["Zoey"]);
}

#[tokio::test]
async fn local_contact_edits_reach_the_server() {
    let (fake, db, engine) = setup();
    with_contacts(&fake, &[server_card("c1", "Zoe", "zoe@x.org")]);
    initial(&fake, &engine).await;

    // New contact (offline-style: saved locally first).
    let new = tern_core::Contact {
        given: "Dave".into(),
        emails: vec![tern_core::ContactEntry {
            key: None,
            value: "dave@d.org".into(),
            label: tern_core::Label::Work,
        }],
        ..Default::default()
    };
    db.lock().unwrap().save_contact(ACC, &new).unwrap();
    // Edit of an existing one.
    let mut zoe = db.lock().unwrap().contact(ACC, "c1").unwrap().unwrap();
    zoe.surname = "Smith".into();
    db.lock().unwrap().save_contact(ACC, &zoe).unwrap();

    quiet_pull(&fake);
    let report = engine.sync_all().await.unwrap();
    assert!(report.contacts && report.rejected.is_empty());
    assert!(db.lock().unwrap().pending_contacts(ACC).unwrap().is_empty());
    assert_eq!(names(&db), ["Dave", "Zoe Smith"]);

    fake_contacts(&fake, |c| {
        let dave = c
            .cards
            .values()
            .find(|v| v["name"]["full"] == "Dave")
            .unwrap();
        assert_eq!(
            dave["addressBookIds"],
            serde_json::json!({"book": true}),
            "default book"
        );
        let zoe = &c.cards["c1"];
        assert_eq!(zoe["name"]["full"], "Zoe Smith");
        assert_eq!(zoe["nicknames"]["k1"]["name"], "only on the server", "kept");
    });

    // Delete.
    db.lock().unwrap().delete_contact(ACC, "c1").unwrap();
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert!(fake_contacts(&fake, |c| !c.cards.contains_key("c1")));
    assert_eq!(names(&db), ["Dave"]);
    // Unchanged contacts aren't sent again.
    let sets = fake
        .calls()
        .into_iter()
        .filter(|c| c.starts_with("ContactCard/set"))
        .count();
    assert_eq!(sets, 2);
}

#[tokio::test]
async fn refused_contact_edits_are_rolled_back_and_reported() {
    let (fake, db, engine) = setup();
    with_contacts(&fake, &[server_card("c1", "Zoe", "zoe@x.org")]);
    initial(&fake, &engine).await;
    fake_contacts(&fake, |c| c.refuse = Some("forbidden: read-only".into()));
    let mut zoe = db.lock().unwrap().contact(ACC, "c1").unwrap().unwrap();
    zoe.given = "Nope".into();
    db.lock().unwrap().save_contact(ACC, &zoe).unwrap();

    quiet_pull(&fake);
    let report = engine.sync_all().await.unwrap();
    assert_eq!(
        report.rejected,
        ["Couldn't save Nope: forbidden: read-only"]
    );
    assert_eq!(names(&db), ["Zoe"], "the server's version is back");
    assert!(db.lock().unwrap().pending_contacts(ACC).unwrap().is_empty());
}

#[tokio::test]
async fn lost_contact_state_means_a_full_refetch() {
    let (fake, db, engine) = setup();
    with_contacts(&fake, &[server_card("c1", "Zoe", "zoe@x.org")]);
    initial(&fake, &engine).await;
    fake_contacts(&fake, |c| {
        c.forgot = true;
        c.put(server_card("c9", "Nina", "nina@n.org"));
    });
    quiet_pull(&fake);
    assert!(engine.sync_all().await.unwrap().contacts);
    assert_eq!(names(&db), ["Nina", "Zoe"]);
    assert!(
        fake.calls()
            .iter()
            .filter(|c| *c == "ContactCard/get all")
            .count()
            == 2
    );
}

#[tokio::test]
async fn servers_without_contacts_are_left_alone() {
    let (fake, _db, engine) = setup();
    initial(&fake, &engine).await;
    assert!(
        !fake
            .calls()
            .iter()
            .any(|c| c.contains("Contact") || c.contains("AddressBook"))
    );
}

// --- files ----------------------------------------------------------------------

fn fnode(id: &str, parent: Option<&str>, name: &str) -> serde_json::Value {
    serde_json::json!({"id": id, "parentId": parent, "name": name, "@type": "Directory"})
}

fn top_level(db: &Db) -> Vec<String> {
    db.lock()
        .unwrap()
        .file_children(ACC, None)
        .unwrap()
        .into_iter()
        .map(|n| n.name)
        .collect()
}

#[tokio::test]
async fn the_file_tree_is_synced() {
    let (fake, db, engine) = setup();
    let mut files = FakeContacts::default();
    files.put(fnode("d1", None, "Documents"));
    *fake.files.lock().unwrap() = Some(files);
    initial(&fake, &engine).await;
    assert_eq!(top_level(&db), ["Documents"]);

    quiet_pull(&fake);
    assert!(!engine.sync_all().await.unwrap().files, "nothing new");

    // Renamed elsewhere, and a new folder.
    {
        let mut f = fake.files.lock().unwrap();
        let f = f.as_mut().unwrap();
        f.put(fnode("d1", None, "Docs"));
        f.put(fnode("d2", None, "Photos"));
    }
    quiet_pull(&fake);
    assert!(engine.sync_all().await.unwrap().files);
    assert_eq!(top_level(&db), ["Docs", "Photos"]);

    // State lost: full refetch.
    {
        let mut f = fake.files.lock().unwrap();
        let f = f.as_mut().unwrap();
        f.forgot = true;
        f.cards.remove("d1");
        f.touch("d1", true);
    }
    quiet_pull(&fake);
    assert!(engine.sync_all().await.unwrap().files);
    assert_eq!(top_level(&db), ["Photos"]);
}

// --- calendars ---------------------------------------------------------------------

#[tokio::test]
async fn calendars_and_events_are_synced() {
    let (fake, db, engine) = setup();
    let mut events = FakeContacts::default();
    events.put(serde_json::json!({"id": "e1", "uid": "u1", "title": "Standup"}));
    *fake.events.lock().unwrap() = Some(events);
    initial(&fake, &engine).await;
    assert_eq!(
        db.lock().unwrap().calendars(ACC).unwrap()[0]["name"],
        "Personal"
    );
    assert_eq!(db.lock().unwrap().events(ACC).unwrap().len(), 1);

    quiet_pull(&fake);
    assert!(!engine.sync_all().await.unwrap().calendars, "nothing new");

    {
        let mut e = fake.events.lock().unwrap();
        let e = e.as_mut().unwrap();
        e.put(serde_json::json!({"id": "e1", "uid": "u1", "title": "Standup (moved)"}));
        e.cards.remove("e1");
        e.touch("e1", true);
        e.put(serde_json::json!({"id": "e2", "uid": "u2", "title": "Lunch"}));
    }
    quiet_pull(&fake);
    assert!(engine.sync_all().await.unwrap().calendars);
    let s = db.lock().unwrap();
    assert_eq!(s.event(ACC, "e1").unwrap(), None);
    assert_eq!(
        s.event_by_uid(ACC, "u2").unwrap().unwrap()["title"],
        "Lunch"
    );
}

// --- follow-up reminders ----------------------------------------------------------

/// First sync with Inbox, Sent and a sent message `s1` (thread `ts`) whose
/// reminder is at `due`; `others` are further emails of that thread.
async fn with_sent(fake: &Fake, engine: &SyncEngine<Fake>, due: i64, others: Vec<EmailSummary>) {
    let mut inbox = mailbox("inbox", 0);
    inbox.role = Some("inbox".into());
    let mut sent_box = mailbox("sent", 1);
    sent_box.role = Some("sent".into());
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m0".into(),
        list: vec![inbox, sent_box],
    }));
    let mut sent = email("s1", "ts", 100, "sent");
    sent.seen = true;
    sent.from[0].email = "alice@example.com".into();
    sent.follow_up_at = Some(due);
    let mut ids = vec!["s1".to_owned()];
    ids.extend(others.iter().map(|e| e.id.clone()));
    let ids: Vec<&str> = ids.iter().map(String::as_str).collect();
    fake.queries
        .lock()
        .unwrap()
        .push_back(Ok(page(vec![], vec![])));
    let mut p = page(vec![sent], vec![thread("ts", &ids)]);
    p.thread_emails = others;
    fake.queries.lock().unwrap().push_back(Ok(p));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    engine.sync_all().await.unwrap();
}

fn follow_up_calls(fake: &Fake) -> Vec<String> {
    fake.calls()
        .into_iter()
        .filter(|c| c.starts_with("follow-up") || c.starts_with("thread senders"))
        .collect()
}

#[tokio::test]
async fn unanswered_mail_comes_back_to_the_inbox_unread() {
    let (fake, db, engine) = setup();
    // Alice's own later message in the thread isn't a reply.
    let mut own = email("s0", "ts", 200, "sent");
    own.from[0].email = "Alice@Example.com".into();
    with_sent(&fake, &engine, 1000, vec![own]).await;
    assert_eq!(follow_up_calls(&fake), ["follow-up s1 back=true"]);
    let inbox = db.lock().unwrap().thread_page(ACC, "inbox", 0, 10).unwrap();
    assert_eq!(inbox.len(), 1);
    assert_eq!(inbox[0].id, "s1");
    assert!(inbox[0].follow_up && !inbox[0].seen && inbox[0].follow_up_at.is_none());

    // Handled once: the next sync leaves it alone.
    quiet_pull(&fake);
    engine.sync_all().await.unwrap();
    assert_eq!(follow_up_calls(&fake).len(), 1);
}

#[tokio::test]
async fn answered_mail_only_loses_its_reminder() {
    let (fake, db, engine) = setup();
    let reply = email("r1", "ts", 300, "inbox"); // from x@example.com
    with_sent(&fake, &engine, 1000, vec![reply]).await;
    assert_eq!(follow_up_calls(&fake), ["follow-up s1 back=false"]);
    let s = db.lock().unwrap();
    let inbox = s.thread_page(ACC, "inbox", 0, 10).unwrap();
    assert_eq!(
        inbox.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(),
        ["r1"]
    );
    assert!(s.due_follow_ups(ACC, i64::MAX).unwrap().is_empty());
}

#[tokio::test]
async fn threads_missing_from_the_cache_are_checked_on_the_server() {
    let (fake, db, engine) = setup();
    // The thread holds r1, which isn't cached: the server says it's a reply.
    fake.senders.lock().unwrap().insert(
        "ts".into(),
        vec![
            (vec!["alice@example.com".into()], 100),
            (vec!["bob@example.com".into()], 300),
        ],
    );
    let mut sent_box = mailbox("sent", 1);
    sent_box.role = Some("sent".into());
    let mut sent = email("s1", "ts", 100, "sent");
    sent.from[0].email = "alice@example.com".into();
    sent.follow_up_at = Some(1000);
    fake.mailboxes.lock().unwrap().push_back(Ok(Snapshot {
        state: "m0".into(),
        list: vec![sent_box],
    }));
    fake.queries
        .lock()
        .unwrap()
        .push_back(Ok(page(vec![sent], vec![thread("ts", &["s1", "r1"])])));
    fake.thread_changes
        .lock()
        .unwrap()
        .push_back(Ok(changes("t0", false, vec![], &[])));
    engine.sync_all().await.unwrap();
    assert_eq!(
        follow_up_calls(&fake),
        ["thread senders ts", "follow-up s1 back=false"]
    );
    assert!(
        db.lock()
            .unwrap()
            .due_follow_ups(ACC, i64::MAX)
            .unwrap()
            .is_empty()
    );
}

#[tokio::test]
async fn reminders_not_yet_due_are_left_alone() {
    let (fake, db, engine) = setup();
    with_sent(&fake, &engine, i64::MAX / 2, vec![]).await;
    assert!(follow_up_calls(&fake).is_empty());
    assert!(
        db.lock()
            .unwrap()
            .thread_page(ACC, "inbox", 0, 10)
            .unwrap()
            .is_empty()
    );
    assert_eq!(
        db.lock()
            .unwrap()
            .due_follow_ups(ACC, i64::MAX)
            .unwrap()
            .len(),
        1
    );
}
