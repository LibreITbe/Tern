use std::path::PathBuf;
use std::time::Duration;

use serde_json::json;
use tern_auth::MemoryStore;
use tern_store::Store;
use wiremock::matchers::{header, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

use super::*;
use tern_core::AuthMethod;

const ALICE_S3CRET: &str = "Basic YWxpY2U6czNjcmV0"; // base64("alice:s3cret")
const BOB_HUNTER2: &str = "Basic Ym9iOmh1bnRlcjI="; // base64("bob:hunter2")

struct Fixture {
    mock: MockServer,
    secrets: Arc<MemoryStore>,
    db: Db,
    events: Arc<StdMutex<Vec<AppEvent>>>,
    svc: AccountService,
}

fn new_service(
    db: &Db,
    secrets: &Arc<MemoryStore>,
    events: &Arc<StdMutex<Vec<AppEvent>>>,
) -> AccountService {
    let sink = events.clone();
    AccountService::new(
        db.clone(),
        secrets.clone(),
        Arc::new(move |e| sink.lock().unwrap().push(e)),
    )
}

async fn fixture() -> Fixture {
    let mock = MockServer::builder().start().await;
    let base = mock.uri();
    let session = json!({
        "capabilities": {
            "urn:ietf:params:jmap:core": {
                "maxSizeUpload": 1, "maxConcurrentUpload": 1, "maxSizeRequest": 1,
                "maxConcurrentRequests": 1, "maxCallsInRequest": 1, "maxObjectsInGet": 1,
                "maxObjectsInSet": 1, "collationAlgorithms": []
            },
            "urn:ietf:params:jmap:mail": {}
        },
        "accounts": { "acc1": { "name": "alice@example.com", "isPersonal": true,
                                "isReadOnly": false, "accountCapabilities": {} } },
        "primaryAccounts": { "urn:ietf:params:jmap:mail": "acc1" },
        "username": "alice",
        "apiUrl": format!("{base}/jmap/"),
        "downloadUrl": format!("{base}/d/{{accountId}}/{{blobId}}/{{name}}?accept={{type}}"),
        "uploadUrl": format!("{base}/u/{{accountId}}/"),
        "eventSourceUrl": format!("{base}/es/?types={{types}}&closeafter={{closeafter}}&ping={{ping}}"),
        "state": "s1"
    });
    Mock::given(path("/.well-known/jmap"))
        .and(header("authorization", ALICE_S3CRET))
        .respond_with(ResponseTemplate::new(200).set_body_json(session.clone()))
        .mount(&mock)
        .await;
    let mut bob = session;
    bob["username"] = json!("bob");
    bob["accounts"] = json!({ "acc2": { "name": "bob@example.com", "isPersonal": true,
                                        "isReadOnly": false, "accountCapabilities": {} } });
    bob["primaryAccounts"] = json!({ "urn:ietf:params:jmap:mail": "acc2" });
    Mock::given(path("/.well-known/jmap"))
        .and(header("authorization", BOB_HUNTER2))
        .respond_with(ResponseTemplate::new(200).set_body_json(bob))
        .mount(&mock)
        .await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(401))
        .mount(&mock)
        .await;
    // Anything else (the sync's API calls) fails: the session goes "offline".

    let db: Db = Arc::new(StdMutex::new(Store::open_in_memory().unwrap()));
    let secrets = Arc::new(MemoryStore::default());
    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc = new_service(&db, &secrets, &events);
    Fixture {
        mock,
        secrets,
        db,
        events,
        svc,
    }
}

/// Wait (briefly) until an event matching `pred` was emitted.
async fn wait_for(events: &Arc<StdMutex<Vec<AppEvent>>>, pred: impl Fn(&AppEvent) -> bool) {
    for _ in 0..100 {
        if events.lock().unwrap().iter().any(&pred) {
            return;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    panic!("event not seen; got {:?}", events.lock().unwrap());
}

fn is_status(e: &AppEvent, f: impl Fn(&ConnStatus) -> bool) -> bool {
    matches!(e, AppEvent::Status { status, .. } if f(status))
}

fn is_status_of(e: &AppEvent, key: &str, f: impl Fn(&ConnStatus) -> bool) -> bool {
    matches!(e, AppEvent::Status { account, status } if account == key && f(status))
}

async fn only_account(svc: &AccountService) -> Option<Account> {
    let mut all = svc.accounts().await.unwrap();
    assert!(all.len() <= 1, "{all:?}");
    all.pop()
}

async fn login(f: &Fixture) -> Account {
    f.svc
        .login_basic(&f.mock.uri(), " alice ", Secret::new("s3cret"))
        .await
        .unwrap()
}

#[tokio::test]
async fn login_stores_account_and_secret_and_starts_session() {
    let f = fixture().await;
    let acc = login(&f).await;
    assert_eq!(acc.username, "alice");
    assert_eq!(acc.jmap_account_id, "acc1");
    assert_eq!(only_account(&f.svc).await, Some(acc.clone()));
    assert_eq!(
        f.secrets.get(&acc.key).unwrap(),
        Some(Secret::new("s3cret"))
    );
    assert!(f.svc.has_session(acc.key.as_str()).await);

    // The login's client is reused: Connected -> Online without another discovery...
    wait_for(&f.events, |e| is_status(e, |s| *s == ConnStatus::Online)).await;
    // ...then the first sync fails against this fake server, so we go offline and retry.
    wait_for(&f.events, |e| {
        is_status(e, |s| matches!(s, ConnStatus::Offline { .. }))
    })
    .await;
    assert!(f.svc.engine(acc.key.as_str()).is_none());
}

#[tokio::test]
async fn wrong_password_stores_nothing() {
    let f = fixture().await;
    let err = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("nope"))
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::Unauthorized);
    assert_eq!(only_account(&f.svc).await, None);
    assert!(f.svc.sessions.lock().await.is_empty());
}

#[tokio::test]
async fn validates_input_before_network() {
    let f = fixture().await;
    let uri = f.mock.uri();
    for (server, user, pw) in [
        ("", "alice", "x"),
        ("http://mail.example.com", "alice", "x"),
        (uri.as_str(), "  ", "x"),
        (uri.as_str(), "alice", ""),
    ] {
        let err = f
            .svc
            .login_basic(server, user, Secret::new(pw))
            .await
            .unwrap_err();
        assert_eq!(err.kind, ErrorKind::InvalidInput, "{server:?} {user:?}");
    }
    assert!(f.mock.received_requests().await.unwrap().is_empty());
}

#[tokio::test]
async fn signing_in_again_reauthenticates_the_same_account() {
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str().to_owned();
    f.db.lock()
        .unwrap()
        .set_state(&key, tern_store::StateKind::Email, "e1")
        .unwrap();
    let again = login(&f).await;
    assert_eq!(again.key, acc.key);
    assert_eq!(
        f.svc.accounts().await.unwrap().len(),
        1,
        "still one account"
    );
    assert!(f.svc.has_session(&key).await);
    assert_eq!(
        f.db.lock()
            .unwrap()
            .state(&key, tern_store::StateKind::Email)
            .unwrap()
            .as_deref(),
        Some("e1"),
        "the cache is kept"
    );
}

#[tokio::test]
async fn several_accounts_run_side_by_side() {
    let f = fixture().await;
    let alice = login(&f).await;
    let bob = f
        .svc
        .login_basic(&f.mock.uri(), "bob", Secret::new("hunter2"))
        .await
        .unwrap();
    assert_ne!(alice.key, bob.key);
    assert_eq!(bob.jmap_account_id, "acc2");
    let infos = f.svc.account_infos().await.unwrap();
    assert_eq!(
        infos
            .iter()
            .map(|i| i.account.username.as_str())
            .collect::<Vec<_>>(),
        ["alice", "bob"]
    );
    assert!(infos.iter().all(|i| i.color.starts_with('#')));
    assert_ne!(infos[0].color, infos[1].color, "distinct default colours");
    let (a, b) = (alice.key.as_str(), bob.key.as_str());
    wait_for(&f.events, |e| {
        is_status_of(e, a, |s| *s == ConnStatus::Online)
    })
    .await;
    wait_for(&f.events, |e| {
        is_status_of(e, b, |s| *s == ConnStatus::Online)
    })
    .await;
    assert!(f.svc.has_session(a).await && f.svc.has_session(b).await);

    // Reorder and recolour.
    f.svc
        .set_order(vec![b.to_owned(), a.to_owned()])
        .await
        .unwrap();
    f.svc.set_color(a, "#123456").await.unwrap();
    assert!(f.svc.set_color(a, "red; x").await.is_err());
    let infos = f.svc.account_infos().await.unwrap();
    assert_eq!(infos[0].account.key, bob.key);
    assert_eq!(infos[1].color, "#123456");

    // Removing one leaves the other running, with its secret.
    f.svc.logout(a).await.unwrap();
    assert!(!f.svc.has_session(a).await);
    assert!(f.svc.has_session(b).await);
    assert_eq!(f.secrets.get(&alice.key).unwrap(), None);
    assert_eq!(
        f.secrets.get(&bob.key).unwrap(),
        Some(Secret::new("hunter2"))
    );
    assert_eq!(only_account(&f.svc).await.unwrap().key, bob.key);
    assert!(
        f.events
            .lock()
            .unwrap()
            .iter()
            .any(|e| matches!(e, AppEvent::AccountsChanged))
    );
}

#[tokio::test]
async fn start_all_starts_every_account_and_reports_missing_secrets() {
    let f = fixture().await;
    let alice = login(&f).await;
    let bob = f
        .svc
        .login_basic(&f.mock.uri(), "bob", Secret::new("hunter2"))
        .await
        .unwrap();
    f.secrets.delete(&bob.key).unwrap();

    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc2 = new_service(&f.db, &f.secrets, &events);
    let infos = svc2.start_all().await.unwrap();
    assert_eq!(infos.len(), 2, "both listed");
    assert!(svc2.has_session(alice.key.as_str()).await);
    assert!(!svc2.has_session(bob.key.as_str()).await);
    let b = bob.key.as_str();
    wait_for(&events, |e| {
        matches!(e, AppEvent::AuthFailed { account, error } if account == b && error.kind == ErrorKind::NeedsLogin)
    })
    .await;
    assert_eq!(svc2.status(b), ConnStatus::Stopped);
}

#[tokio::test]
async fn start_after_restart_uses_keyring_secret() {
    let f = fixture().await;
    let acc = login(&f).await;

    // Simulate an app restart: fresh service over the same database and keyring.
    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc2 = new_service(&f.db, &f.secrets, &events);
    let infos = svc2.start_all().await.unwrap();
    assert_eq!(infos[0].account, acc, "returns the cached account at once");
    assert!(svc2.has_session(acc.key.as_str()).await);
    wait_for(&events, |e| is_status(e, |s| *s == ConnStatus::Online)).await;
    // Starting twice keeps the one session.
    svc2.start_all().await.unwrap();
    assert_eq!(svc2.sessions.lock().await.len(), 1);
}

#[tokio::test]
async fn start_with_rejected_password_reports_auth_failure() {
    let f = fixture().await;
    let acc = login(&f).await;
    f.secrets
        .set(&acc.key, &Secret::new("changed-elsewhere"))
        .unwrap();

    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc2 = new_service(&f.db, &f.secrets, &events);
    svc2.start_all().await.unwrap();
    wait_for(
        &events,
        |e| matches!(e, AppEvent::AuthFailed { error, .. } if error.kind == ErrorKind::Unauthorized),
    )
    .await;
    assert_eq!(svc2.status(acc.key.as_str()), ConnStatus::Stopped);
    assert_eq!(
        only_account(&svc2).await,
        Some(acc),
        "kept for signing in again"
    );
}

#[tokio::test]
async fn start_all_without_accounts_is_empty() {
    let f = fixture().await;
    assert!(f.svc.start_all().await.unwrap().is_empty());
}

#[tokio::test]
async fn logout_stops_session_and_removes_everything() {
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str().to_owned();
    f.db.lock()
        .unwrap()
        .set_state(&key, tern_store::StateKind::Email, "e1")
        .unwrap();

    f.svc.logout(&key).await.unwrap();
    assert!(!f.svc.has_session(&key).await);
    assert_eq!(f.svc.status(&key), ConnStatus::Stopped);
    assert_eq!(only_account(&f.svc).await, None);
    assert_eq!(f.secrets.get(&acc.key).unwrap(), None);
    assert_eq!(
        f.db.lock()
            .unwrap()
            .state(&key, tern_store::StateKind::Email)
            .unwrap(),
        None,
        "cached data is gone too"
    );
    // Logging out twice is fine.
    f.svc.logout(&key).await.unwrap();
}

#[test]
fn legacy_accounts_json_is_migrated_once() {
    let dir: PathBuf = std::env::temp_dir().join(format!("tern-legacy-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let file = AccountsFile::new(dir.join("accounts.json"));
    let server = ServerUrl::parse("mail.example.com").unwrap();
    let account = Account {
        shared_from: None,
        key: tern_core::AccountKey::new(&server, "alice"),
        server,
        username: "alice".into(),
        display_name: "Alice".into(),
        jmap_account_id: "a".into(),
        session_url: String::new(),
        api_url: String::new(),
        event_source_url: String::new(),
        upload_url: String::new(),
        download_url: String::new(),
        capabilities: vec![],
        auth: Default::default(),
    };
    file.upsert(&account).unwrap();

    let db: Db = Arc::new(StdMutex::new(Store::open_in_memory().unwrap()));
    migrate_legacy_accounts(&db, &file).unwrap();
    assert_eq!(db.lock().unwrap().accounts().unwrap(), vec![account]);
    assert!(
        !file.path().exists(),
        "the JSON file is removed after migration"
    );
    // Nothing to do the second time.
    migrate_legacy_accounts(&db, &file).unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn actions_apply_locally_and_queue_even_when_offline() {
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str().to_owned();
    {
        let mut s = f.db.lock().unwrap();
        let inbox = tern_core::Mailbox {
            id: "inbox".into(),
            name: "Inbox".into(),
            parent_id: None,
            role: Some("inbox".into()),
            sort_order: 0,
            total_emails: 1,
            unread_emails: 1,
            total_threads: 1,
            unread_threads: 1,
            rights: None,
        };
        s.replace_mailboxes(&key, &[inbox], "m0").unwrap();
        let email = tern_core::EmailSummary {
            category: Default::default(),
            labels: vec![],
            code: None,
            unsubscribe: None,
            id: "e1".into(),
            thread_id: "t1".into(),
            mailbox_ids: vec!["inbox".into()],
            from: vec![],
            to: vec![],
            subject: "hi".into(),
            preview: String::new(),
            received_at: 1,
            seen: false,
            flagged: false,
            answered: false,
            has_attachment: false,
            thread_size: 1,
            follow_up: false,
            follow_up_at: None,
            brand: None,
        };
        s.apply_email_changes(&key, &[email], &[], Some("e0"))
            .unwrap();
    }
    f.events.lock().unwrap().clear();

    crate::actions::perform(
        &f.svc,
        &key,
        crate::actions::Action::MarkRead {
            thread_ids: vec!["t1".into()],
            mailbox_id: "inbox".into(),
            seen: true,
        },
        None,
    )
    .await
    .unwrap();

    assert_eq!(
        f.svc.pending_counts().await.unwrap()[&key],
        1,
        "queued for the server"
    );
    let s = f.db.lock().unwrap();
    assert!(
        s.thread_page(&key, "inbox", 0, 1).unwrap()[0].seen,
        "applied locally"
    );
    assert_eq!(s.mailbox(&key, "inbox").unwrap().unwrap().unread_emails, 0);
    drop(s);
    assert!(
        f.events
            .lock()
            .unwrap()
            .iter()
            .any(|e| matches!(e, AppEvent::Synced { emails: true, .. })),
        "the UI is told to refresh"
    );
}

#[tokio::test]
async fn search_falls_back_to_the_local_index_when_offline() {
    let f = fixture().await;
    let acc = login(&f).await;
    // The fake server can't sync, so the session goes offline (no engine).
    wait_for(&f.events, |e| {
        is_status(e, |s| matches!(s, ConnStatus::Offline { .. }))
    })
    .await;
    let key = acc.key.as_str().to_owned();
    let mut email = tern_core::EmailSummary {
        category: Default::default(),
        labels: vec![],
        code: None,
        unsubscribe: None,
        id: "e1".into(),
        thread_id: "t1".into(),
        mailbox_ids: vec!["inbox".into()],
        from: vec![],
        to: vec![],
        subject: "Quarterly numbers".into(),
        preview: String::new(),
        received_at: 1,
        seen: false,
        flagged: false,
        answered: false,
        has_attachment: false,
        thread_size: 1,
        follow_up: false,
        follow_up_at: None,
        brand: None,
    };
    f.db.lock()
        .unwrap()
        .apply_email_changes(&key, &[email.clone()], &[], None)
        .unwrap();
    email.id = "e2".into();
    email.thread_id = "t2".into();
    email.subject = "Unrelated".into();
    f.db.lock()
        .unwrap()
        .apply_email_changes(&key, &[email], &[], None)
        .unwrap();

    let r = crate::search::search(&f.svc, &key, "quarter", None, 0, 20)
        .await
        .unwrap();
    assert!(r.offline);
    assert_eq!(
        r.items.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(),
        ["e1"]
    );
    assert_eq!(r.total, Some(1));

    let empty = crate::search::search(&f.svc, &key, "   ", None, 0, 20)
        .await
        .unwrap();
    assert!(empty.items.is_empty());
}

// --- OAuth sign-in ------------------------------------------------------------

use wiremock::matchers::{body_string_contains, method};

/// A mock OpenID provider + JMAP server in one; JMAP only accepts the bearer
/// tokens it's told about.
async fn oauth_server(valid_access: &[&str]) -> MockServer {
    let mock = MockServer::builder().start().await;
    let base = mock.uri();
    Mock::given(path("/.well-known/openid-configuration"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "issuer": base,
            "authorization_endpoint": format!("{base}/authorize"),
            "token_endpoint": format!("{base}/token"),
            "code_challenge_methods_supported": ["S256"],
        })))
        .mount(&mock)
        .await;
    let session = json!({
        "capabilities": {
            "urn:ietf:params:jmap:core": {
                "maxSizeUpload": 1, "maxConcurrentUpload": 1, "maxSizeRequest": 1,
                "maxConcurrentRequests": 4, "maxCallsInRequest": 1, "maxObjectsInGet": 1,
                "maxObjectsInSet": 1, "collationAlgorithms": []
            },
            "urn:ietf:params:jmap:mail": {}
        },
        "accounts": { "acc1": { "name": "alice@example.com", "isPersonal": true,
                                "isReadOnly": false, "accountCapabilities": {} } },
        "primaryAccounts": { "urn:ietf:params:jmap:mail": "acc1" },
        "username": "alice@example.com",
        "apiUrl": format!("{base}/jmap/"),
        "downloadUrl": format!("{base}/d/{{accountId}}/{{blobId}}/{{name}}?accept={{type}}"),
        "uploadUrl": format!("{base}/u/{{accountId}}/"),
        "eventSourceUrl": format!("{base}/es/?types={{types}}&closeafter={{closeafter}}&ping={{ping}}"),
        "state": "s1"
    });
    for token in valid_access {
        Mock::given(path("/.well-known/jmap"))
            .and(header("authorization", format!("Bearer {token}").as_str()))
            .respond_with(ResponseTemplate::new(200).set_body_json(session.clone()))
            .mount(&mock)
            .await;
    }
    Mock::given(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(401))
        .mount(&mock)
        .await;
    mock
}

async fn mount_tokens(mock: &MockServer, grant: &str, status: u16, body: serde_json::Value) {
    Mock::given(method("POST"))
        .and(path("/token"))
        .and(body_string_contains(format!("grant_type={grant}").as_str()))
        .respond_with(ResponseTemplate::new(status).set_body_json(body))
        .mount(mock)
        .await;
}

/// The user signs in in the browser: follow the redirect with a code.
fn browser() -> impl FnOnce(&str) -> Result<(), String> {
    |url: &str| {
        let url = tauri::Url::parse(url).unwrap();
        let q: std::collections::HashMap<String, String> = url.query_pairs().into_owned().collect();
        let mut back = tauri::Url::parse(&q["redirect_uri"]).unwrap();
        back.query_pairs_mut()
            .append_pair("code", "c1")
            .append_pair("state", &q["state"]);
        tokio::spawn(async move { reqwest::get(back).await.unwrap() });
        Ok(())
    }
}

fn oidc(mock: &MockServer) -> OAuthProvider {
    OAuthProvider::Oidc {
        issuer: mock.uri(),
        client_id: "tern".into(),
    }
}

#[tokio::test]
async fn oauth_sign_in_stores_refresh_token_and_starts_session() {
    let mock = oauth_server(&["acc-1"]).await;
    mount_tokens(
        &mock,
        "authorization_code",
        200,
        json!({"access_token": "acc-1", "refresh_token": "ref-1", "expires_in": 3600}),
    )
    .await;
    let f = fixture().await;
    let acc = f
        .svc
        .login_oauth(&mock.uri(), oidc(&mock), browser())
        .await
        .unwrap();
    assert_eq!(acc.username, "alice@example.com");
    assert!(matches!(acc.auth, AuthMethod::OAuth { ref client_id, .. } if client_id == "tern"));
    assert_eq!(f.secrets.get(&acc.key).unwrap(), Some(Secret::new("ref-1")));
    assert_eq!(
        only_account(&f.svc).await.unwrap().auth,
        acc.auth,
        "stored with the account"
    );
    wait_for(&f.events, |e| is_status(e, |s| *s == ConnStatus::Online)).await;
}

#[tokio::test]
async fn oauth_restart_refreshes_and_keeps_the_rotated_token() {
    let mock = oauth_server(&["acc-1", "acc-2"]).await;
    mount_tokens(
        &mock,
        "authorization_code",
        200,
        json!({"access_token": "acc-1", "refresh_token": "ref-1", "expires_in": 3600}),
    )
    .await;
    mount_tokens(
        &mock,
        "refresh_token",
        200,
        json!({"access_token": "acc-2", "refresh_token": "ref-2", "expires_in": 3600}),
    )
    .await;
    let f = fixture().await;
    let acc = f
        .svc
        .login_oauth(&mock.uri(), oidc(&mock), browser())
        .await
        .unwrap();

    // App restart: the access token is gone, the refresh token gets a new one.
    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc2 = new_service(&f.db, &f.secrets, &events);
    svc2.start_all().await.unwrap();
    wait_for(&events, |e| is_status(e, |s| *s == ConnStatus::Online)).await;
    assert_eq!(
        f.secrets.get(&acc.key).unwrap(),
        Some(Secret::new("ref-2")),
        "rotated token saved"
    );
}

#[tokio::test]
async fn oauth_revoked_refresh_token_asks_to_sign_in_again() {
    let mock = oauth_server(&["acc-1"]).await;
    mount_tokens(
        &mock,
        "authorization_code",
        200,
        json!({"access_token": "acc-1", "refresh_token": "ref-1", "expires_in": 3600}),
    )
    .await;
    mount_tokens(
        &mock,
        "refresh_token",
        400,
        json!({"error": "invalid_grant"}),
    )
    .await;
    let f = fixture().await;
    f.svc
        .login_oauth(&mock.uri(), oidc(&mock), browser())
        .await
        .unwrap();

    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc2 = new_service(&f.db, &f.secrets, &events);
    svc2.start_all().await.unwrap();
    wait_for(
        &events,
        |e| matches!(e, AppEvent::AuthFailed { error, .. } if error.message.contains("sign in again")),
    )
    .await;
}

#[tokio::test]
async fn oauth_sign_in_can_be_cancelled() {
    let mock = oauth_server(&[]).await;
    let f = Arc::new(fixture().await);
    let f2 = f.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(200)).await;
        f2.svc.cancel_login();
    });
    let err = f
        .svc
        .login_oauth(&mock.uri(), oidc(&mock), |_| Ok(()))
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::Cancelled);
    assert_eq!(only_account(&f.svc).await, None, "nothing stored");
}

#[tokio::test]
async fn drafts_move_between_accounts_with_their_attachments() {
    let f = fixture().await;
    let alice = login(&f).await;
    let bob = f
        .svc
        .login_basic(&f.mock.uri(), "bob", Secret::new("hunter2"))
        .await
        .unwrap();
    let (a, b) = (alice.key.as_str(), bob.key.as_str());
    let mut draft = tern_core::Draft {
        request_receipt: false,
        follow_up_at: None,
        pgp_sign: false,
        pgp_encrypt: false,
        smime: false,
        merge: false,
        poll: None,
        id: "d1".into(),
        identity_id: None,
        to: vec![],
        cc: vec![],
        bcc: vec![],
        subject: "Hello".into(),
        html: "<p>hi</p>".into(),
        in_reply_to: vec![],
        references: vec![],
        attachments: vec![],
        server_email_id: None,
        updated_at: 0,
    };
    let att = crate::compose::add_attachment_bytes(&f.svc, a, "d1", "notes.txt", b"abc".to_vec())
        .await
        .unwrap();
    draft.attachments.push(att.clone());
    let draft = crate::compose::save_draft(&f.svc, a, draft).await.unwrap();
    // Pretend alice's sync already uploaded it and stored a server copy.
    {
        let s = f.db.lock().unwrap();
        let mut synced = draft.clone();
        synced.server_email_id = Some("srv-1".into());
        synced.attachments[0].blob_id = Some("blob-in-alice".into());
        s.update_draft_metadata(a, &synced).unwrap();
    }
    let mut from_ui = draft.clone();
    from_ui.attachments[0].blob_id = Some("blob-in-alice".into());
    from_ui.server_email_id = Some("srv-1".into());

    let moved = crate::compose::move_draft(&f.svc, a, b, from_ui)
        .await
        .unwrap();
    assert_eq!(
        moved.server_email_id, None,
        "no server copy in bob's account yet"
    );
    assert_eq!(
        moved.attachments[0].blob_id, None,
        "uploaded again from bob"
    );
    let s = f.db.lock().unwrap();
    assert_eq!(s.draft(a, "d1").unwrap(), None);
    assert_eq!(s.draft(b, "d1").unwrap().unwrap().subject, "Hello");
    assert_eq!(
        s.draft_attachment_data(b, "d1", &att.id)
            .unwrap()
            .as_deref(),
        Some(&b"abc"[..])
    );
    assert_eq!(
        s.pending_count(a).unwrap(),
        1,
        "alice's server copy is destroyed later"
    );
}

#[tokio::test]
async fn unified_inbox_and_search_span_accounts() {
    let f = fixture().await;
    let alice = login(&f).await;
    let bob = f
        .svc
        .login_basic(&f.mock.uri(), "bob", Secret::new("hunter2"))
        .await
        .unwrap();
    let (a, b) = (alice.key.as_str(), bob.key.as_str());
    for key in [a, b] {
        wait_for(&f.events, |e| {
            is_status_of(e, key, |s| matches!(s, ConnStatus::Offline { .. }))
        })
        .await;
    }
    let mail = |id: &str, at: i64, subject: &str| tern_core::EmailSummary {
        category: Default::default(),
        labels: vec![],
        code: None,
        unsubscribe: None,
        id: id.into(),
        thread_id: format!("t-{id}"),
        mailbox_ids: vec!["inbox".into()],
        from: vec![],
        to: vec![],
        subject: subject.into(),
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
    };
    {
        let mut s = f.db.lock().unwrap();
        for (key, emails) in [
            (
                a,
                vec![mail("a1", 10, "Report draft"), mail("a2", 30, "Lunch")],
            ),
            (b, vec![mail("b1", 20, "Final report")]),
        ] {
            let inbox = tern_core::Mailbox {
                id: "inbox".into(),
                name: "Inbox".into(),
                parent_id: None,
                role: Some("inbox".into()),
                sort_order: 0,
                total_emails: 0,
                unread_emails: 0,
                total_threads: 0,
                unread_threads: 0,
                rights: None,
            };
            s.replace_mailboxes(key, &[inbox], "m0").unwrap();
            s.apply_email_changes(key, &emails, &[], None).unwrap();
        }
    }

    let page = crate::unified::list(&f.svc, tern_store::UnifiedView::Inboxes, 0, 10)
        .await
        .unwrap();
    let got: Vec<(&str, &str)> = page
        .items
        .iter()
        .map(|r| (r.account.as_str(), r.email.id.as_str()))
        .collect();
    assert_eq!(got, [(a, "a2"), (b, "b1"), (a, "a1")]);
    assert_eq!(page.total, Some(3));

    let found = crate::unified::search_all(&f.svc, "report", 0, 10)
        .await
        .unwrap();
    assert!(found.offline);
    let got: Vec<(&str, &str)> = found
        .items
        .iter()
        .map(|r| (r.account.as_str(), r.email.id.as_str()))
        .collect();
    assert_eq!(got, [(b, "b1"), (a, "a1")]);
    assert_eq!(found.total, Some(2));
    // Second page of one.
    let second = crate::unified::search_all(&f.svc, "report", 1, 1)
        .await
        .unwrap();
    assert_eq!(second.items[0].email.id, "a1");
}

#[tokio::test]
async fn throttled_jobs_run_once_per_period() {
    let f = fixture().await;
    let every = Duration::from_secs(60);
    assert!(f.svc.throttle("unread/a", every));
    assert!(!f.svc.throttle("unread/a", every), "again too soon");
    assert!(f.svc.throttle("unread/b", every), "separate per job");
    assert!(
        f.svc.throttle("unread/a", Duration::ZERO),
        "after the period"
    );
}

#[tokio::test]
async fn contacts_are_edited_locally_and_looked_up() {
    use tern_core::{Contact, ContactEntry, Label};
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str();

    // From a message: "Carol Jones <carol@x.org>".
    let carol =
        crate::contacts::add_person(&f.svc, key, Some("Carol Ann Jones".into()), "carol@x.org")
            .await
            .unwrap();
    assert!(carol.id.starts_with("local-"), "pushed later");
    assert_eq!(
        (carol.given.as_str(), carol.surname.as_str()),
        ("Carol Ann", "Jones")
    );
    let only_mail =
        crate::contacts::add_person(&f.svc, key, Some("dave@y.org".into()), "dave@y.org")
            .await
            .unwrap();
    assert_eq!(
        only_mail.display_name, "dave@y.org",
        "an address isn't a name"
    );

    let people = crate::contacts::people(&f.svc, vec!["CAROL@x.org".into(), "nobody@z".into()])
        .await
        .unwrap();
    assert_eq!(people.len(), 1);
    assert_eq!(
        (people[0].name.as_str(), people[0].account.as_str()),
        ("Carol Ann Jones", key)
    );
    assert!(!people[0].has_photo);

    let listed = crate::contacts::list(&f.svc, None, None, "jon".into(), 50)
        .await
        .unwrap();
    assert_eq!(listed.len(), 1);
    let suggestions = crate::contacts::suggest(&f.svc, "car".into(), 10)
        .await
        .unwrap();
    assert_eq!(suggestions[0].email, "carol@x.org");

    // Validation.
    let bad = Contact {
        given: "X".into(),
        emails: vec![ContactEntry {
            key: None,
            value: "not an address".into(),
            label: Label::Other,
        }],
        ..Default::default()
    };
    assert_eq!(
        crate::contacts::save(&f.svc, key, bad)
            .await
            .unwrap_err()
            .kind,
        ErrorKind::InvalidInput
    );
    let nameless = Contact::default();
    assert_eq!(
        crate::contacts::save(&f.svc, key, nameless)
            .await
            .unwrap_err()
            .kind,
        ErrorKind::InvalidInput
    );
    let svg = Contact {
        given: "Y".into(),
        new_photo: Some("data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=".into()),
        ..Default::default()
    };
    assert_eq!(
        crate::contacts::save(&f.svc, key, svg)
            .await
            .unwrap_err()
            .kind,
        ErrorKind::InvalidInput
    );

    // A photo chosen in the editor is shown before it's synced.
    let png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC";
    let mut with_photo = carol.clone();
    with_photo.new_photo = Some(png.into());
    let saved = crate::contacts::save(&f.svc, key, with_photo)
        .await
        .unwrap();
    assert_eq!(
        crate::contacts::photo(&f.svc, key, &saved.id)
            .await
            .unwrap()
            .as_deref(),
        Some(png)
    );

    // Deleting a contact the server never had just removes it.
    crate::contacts::delete(&f.svc, key, &saved.id)
        .await
        .unwrap();
    assert!(
        crate::contacts::get(&f.svc, key, &saved.id)
            .await
            .unwrap()
            .is_none()
    );
    assert!(
        f.events
            .lock()
            .unwrap()
            .iter()
            .any(|e| matches!(e, AppEvent::Synced { contacts: true, .. }))
    );
}

#[tokio::test]
async fn filters_need_a_connection_and_valid_rules() {
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str();
    wait_for(&f.events, |e| {
        is_status(e, |s| matches!(s, ConnStatus::Offline { .. }))
    })
    .await;
    let incomplete = tern_core::Filters {
        rules: vec![tern_core::Rule {
            name: "Half".into(),
            ..Default::default()
        }],
        ..Default::default()
    };
    let err = crate::filters::save(&f.svc, key, incomplete)
        .await
        .unwrap_err();
    assert_eq!(
        (err.kind, err.message.as_str()),
        (ErrorKind::InvalidInput, "Half: add a condition")
    );
    let err = crate::filters::save(&f.svc, key, tern_core::Filters::default())
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::NotConnected);
    assert_eq!(
        crate::filters::load(&f.svc, key).await.unwrap_err().kind,
        ErrorKind::NotConnected
    );
}

#[tokio::test]
async fn files_list_offline_and_guard_changes() {
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str();
    wait_for(&f.events, |e| {
        is_status(e, |s| matches!(s, ConnStatus::Offline { .. }))
    })
    .await;
    let node = |id: &str, parent: Option<&str>, name: &str, dir: bool| {
        let mut v = json!({"id": id, "parentId": parent, "name": name, "@type": if dir { "Directory" } else { "File" }});
        if !dir {
            v["blobId"] = json!("b1");
        }
        v
    };
    f.db.lock()
        .unwrap()
        .replace_file_nodes(
            key,
            &[
                node("d1", None, "Docs", true),
                node("d2", Some("d1"), "Sub", true),
                node("f1", Some("d2"), "a.txt", false),
            ],
            "s1",
        )
        .unwrap();

    // Browsing works from the cache, offline.
    let top = crate::files::list(&f.svc, key, None).await.unwrap();
    assert_eq!(top.items.len(), 1);
    assert!(top.path.is_empty());
    let sub = crate::files::list(&f.svc, key, Some("d2".into()))
        .await
        .unwrap();
    assert_eq!(
        sub.path.iter().map(|n| n.name.as_str()).collect::<Vec<_>>(),
        ["Docs", "Sub"]
    );
    assert_eq!(sub.items[0].name, "a.txt");
    let folders = crate::files::folders(&f.svc, key).await.unwrap();
    assert_eq!(
        folders.iter().map(|c| c.path.as_str()).collect::<Vec<_>>(),
        ["Docs", "Docs / Sub"]
    );

    // Checks before the network.
    let bad = crate::files::create_folder(&f.svc, key, None, "a/b")
        .await
        .unwrap_err();
    assert_eq!(bad.kind, ErrorKind::InvalidInput);
    let into_itself = crate::files::move_to(&f.svc, key, &["d1".into()], Some("d2".into()))
        .await
        .unwrap_err();
    assert_eq!(into_itself.kind, ErrorKind::InvalidInput);
    // Changes need the server.
    let err = crate::files::create_folder(&f.svc, key, None, "New")
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::NotConnected);
    assert_eq!(
        crate::files::delete(&f.svc, key, &["f1".into()])
            .await
            .unwrap_err()
            .kind,
        ErrorKind::NotConnected
    );
    assert_eq!(
        crate::files::preview(&f.svc, key, "f1")
            .await
            .unwrap_err()
            .kind,
        ErrorKind::NotConnected,
        "text can be previewed, but that needs the server"
    );
    f.db.lock()
        .unwrap()
        .apply_file_node_changes(key, &[node("f2", None, "data.bin", false)], &[], "s2")
        .unwrap();
    assert_eq!(
        crate::files::preview(&f.svc, key, "f2").await.unwrap(),
        crate::files::Preview::None,
        "nothing to show for other types (no download needed)"
    );
}

#[tokio::test]
async fn calendar_views_and_reminders_work_from_the_cache() {
    let f = fixture().await;
    let acc = login(&f).await;
    let key = acc.key.as_str();
    wait_for(&f.events, |e| {
        is_status(e, |s| matches!(s, ConnStatus::Offline { .. }))
    })
    .await;
    let start = 2_000_000_000i64; // 2033-05-18T03:33:20Z
    let local = |t: i64| chrono_like(t);
    let event = json!({
        "id": "e1", "uid": "u1", "calendarIds": {"cal": true}, "title": "Standup",
        "start": local(start), "timeZone": "UTC", "duration": "PT15M",
        "recurrenceRules": [{"frequency": "daily", "count": 3}],
        "alerts": {"a1": {"trigger": {"@type": "OffsetTrigger", "offset": "-PT10M"}}},
        "organizerCalendarAddress": "mailto:boss@example.com",
        "participants": {
            "o": {"calendarAddress": "mailto:boss@example.com", "roles": {"owner": true}, "participationStatus": "accepted"},
            "me": {"calendarAddress": "mailto:alice@example.com", "roles": {"attendee": true}, "participationStatus": "needs-action"}
        }
    });
    {
        let mut s = f.db.lock().unwrap();
        s.replace_calendars(
            key,
            &[json!({"id": "cal", "name": "Work", "isDefault": true})],
        )
        .unwrap();
        s.replace_identities(
            key,
            &[tern_core::Identity {
                id: "i1".into(),
                name: "Alice".into(),
                email: "alice@example.com".into(),
                text_signature: String::new(),
                html_signature: String::new(),
                reply_to: vec![],
                bcc: vec![],
                may_delete: true,
            }],
        )
        .unwrap();
        s.replace_events(key, std::slice::from_ref(&event), "s1")
            .unwrap();
    }
    // The login "alice" is one of my addresses here.
    let occ = crate::calendar::occurrences(&f.svc, start - 3600, start + 3 * 86_400)
        .await
        .unwrap();
    assert_eq!(occ.len(), 3);
    assert_eq!(occ[0].calendar_id, "cal");
    assert_eq!(
        occ[0].my_status,
        Some(tern_calendar::ParticipationStatus::NeedsAction)
    );
    let cals = crate::calendar::calendars(&f.svc).await.unwrap();
    assert_eq!(cals[0].calendar.name, "Work");

    // The reminder 10 minutes before the second instance fires once.
    // English regardless of the machine's locale.
    let english = tern_core::Settings {
        language: "en".into(),
        ..Default::default()
    };
    crate::settings::save(&f.svc, english).await.unwrap();
    let at = start + 86_400 - 600;
    let due = crate::calendar::due_reminders(&f.svc, at + 5)
        .await
        .unwrap();
    assert_eq!(due.len(), 1);
    assert_eq!(due[0].title, "Standup");
    assert_eq!(due[0].body, "in 10 min");
    assert!(
        crate::calendar::due_reminders(&f.svc, at + 35)
            .await
            .unwrap()
            .is_empty(),
        "only once"
    );

    // Declined: no reminders.
    let mut declined = event.clone();
    declined["participants"]["me"]["participationStatus"] = json!("declined");
    f.db.lock()
        .unwrap()
        .replace_events(key, &[declined], "s2")
        .unwrap();
    assert!(
        crate::calendar::due_reminders(&f.svc, start + 2 * 86_400 - 595)
            .await
            .unwrap()
            .is_empty()
    );

    // Changes need the server.
    let err = crate::calendar::delete(&f.svc, key, "e1", None, false)
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::NotConnected);
    let untitled = tern_calendar::Event {
        start: "2033-01-01T10:00:00".into(),
        ..Default::default()
    };
    assert_eq!(
        crate::calendar::save(&f.svc, key, untitled, None, false)
            .await
            .unwrap_err()
            .kind,
        ErrorKind::InvalidInput
    );
}

/// Unix seconds → "YYYY-MM-DDTHH:MM:SS" (UTC), without a date library.
fn chrono_like(t: i64) -> String {
    let days = t.div_euclid(86_400);
    let secs = t.rem_euclid(86_400);
    // Civil date from days since 1970 (Howard Hinnant's algorithm).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}",
        secs / 3600,
        secs % 3600 / 60,
        secs % 60
    )
}
