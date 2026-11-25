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
    let mock = MockServer::start().await;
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
        .respond_with(ResponseTemplate::new(200).set_body_json(session))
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
    matches!(e, AppEvent::Status { status } if f(status))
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
    assert_eq!(f.svc.current().await.unwrap(), Some(acc.clone()));
    assert_eq!(
        f.secrets.get(&acc.key).unwrap(),
        Some(Secret::new("s3cret"))
    );
    assert!(f.svc.has_session().await);

    // The login's client is reused: Connected -> Online without another discovery...
    wait_for(&f.events, |e| is_status(e, |s| *s == ConnStatus::Online)).await;
    // ...then the first sync fails against this fake server, so we go offline and retry.
    wait_for(&f.events, |e| {
        is_status(e, |s| matches!(s, ConnStatus::Offline { .. }))
    })
    .await;
    assert!(f.svc.engine().is_none());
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
    assert_eq!(f.svc.current().await.unwrap(), None);
    assert!(!f.svc.has_session().await);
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
async fn second_login_is_refused() {
    let f = fixture().await;
    login(&f).await;
    let err = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("s3cret"))
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::AlreadySignedIn);
}

#[tokio::test]
async fn start_after_restart_uses_keyring_secret() {
    let f = fixture().await;
    let acc = login(&f).await;

    // Simulate an app restart: fresh service over the same database and keyring.
    let events = Arc::new(StdMutex::new(Vec::new()));
    let svc2 = new_service(&f.db, &f.secrets, &events);
    assert_eq!(
        svc2.start().await.unwrap(),
        acc,
        "returns the cached account at once"
    );
    assert!(svc2.has_session().await);
    wait_for(&events, |e| is_status(e, |s| *s == ConnStatus::Online)).await;
    // Starting twice keeps the one session.
    svc2.start().await.unwrap();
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
    svc2.start().await.unwrap();
    wait_for(
        &events,
        |e| matches!(e, AppEvent::AuthFailed { error } if error.kind == ErrorKind::Unauthorized),
    )
    .await;
    assert_eq!(svc2.status(), ConnStatus::Stopped);
}

#[tokio::test]
async fn start_without_secret_needs_login() {
    let f = fixture().await;
    let acc = login(&f).await;
    f.secrets.delete(&acc.key).unwrap();
    let svc2 = new_service(&f.db, &f.secrets, &Arc::new(StdMutex::new(Vec::new())));
    assert_eq!(svc2.start().await.unwrap_err().kind, ErrorKind::NeedsLogin);
    assert!(!svc2.has_session().await);
}

#[tokio::test]
async fn start_without_account_needs_login() {
    let f = fixture().await;
    assert_eq!(f.svc.start().await.unwrap_err().kind, ErrorKind::NeedsLogin);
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

    f.svc.logout().await.unwrap();
    assert!(!f.svc.has_session().await);
    assert_eq!(f.svc.status(), ConnStatus::Stopped);
    assert_eq!(f.svc.current().await.unwrap(), None);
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
    f.svc.logout().await.unwrap();
}

#[test]
fn legacy_accounts_json_is_migrated_once() {
    let dir: PathBuf = std::env::temp_dir().join(format!("tern-legacy-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let file = AccountsFile::new(dir.join("accounts.json"));
    let server = ServerUrl::parse("mail.example.com").unwrap();
    let account = Account {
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
        };
        s.replace_mailboxes(&key, &[inbox], "m0").unwrap();
        let email = tern_core::EmailSummary {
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
        };
        s.apply_email_changes(&key, &[email], &[], Some("e0"))
            .unwrap();
    }
    f.events.lock().unwrap().clear();

    crate::actions::perform(
        &f.svc,
        crate::actions::Action::MarkRead {
            thread_ids: vec!["t1".into()],
            mailbox_id: "inbox".into(),
            seen: true,
        },
    )
    .await
    .unwrap();

    assert_eq!(
        f.svc.pending_count().await.unwrap(),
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

    let r = crate::search::search(&f.svc, "quarter", None, 0, 20)
        .await
        .unwrap();
    assert!(r.offline);
    assert_eq!(
        r.items.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(),
        ["e1"]
    );
    assert_eq!(r.total, Some(1));

    let empty = crate::search::search(&f.svc, "   ", None, 0, 20)
        .await
        .unwrap();
    assert!(empty.items.is_empty());
}

// --- OAuth sign-in ------------------------------------------------------------

use wiremock::matchers::{body_string_contains, method};

/// A mock OpenID provider + JMAP server in one; JMAP only accepts the bearer
/// tokens it's told about.
async fn oauth_server(valid_access: &[&str]) -> MockServer {
    let mock = MockServer::start().await;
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
        f.svc.current().await.unwrap().unwrap().auth,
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
    svc2.start().await.unwrap();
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
    svc2.start().await.unwrap();
    wait_for(
        &events,
        |e| matches!(e, AppEvent::AuthFailed { error } if error.message.contains("sign in again")),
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
    assert_eq!(f.svc.current().await.unwrap(), None, "nothing stored");
}
