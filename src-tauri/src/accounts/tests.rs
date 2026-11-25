use std::path::PathBuf;

use serde_json::json;
use tern_auth::MemoryStore;
use wiremock::matchers::{header, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

use super::*;

const ALICE_S3CRET: &str = "Basic YWxpY2U6czNjcmV0"; // base64("alice:s3cret")

struct Fixture {
    mock: MockServer,
    secrets: Arc<MemoryStore>,
    svc: AccountService,
    dir: PathBuf,
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

async fn fixture(name: &str) -> Fixture {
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

    let dir = std::env::temp_dir().join(format!("tern-app-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let secrets = Arc::new(MemoryStore::default());
    let svc = AccountService::new(
        AccountsFile::new(dir.join("accounts.json")),
        secrets.clone(),
    );
    Fixture {
        mock,
        secrets,
        svc,
        dir,
    }
}

#[tokio::test]
async fn login_stores_account_and_secret() {
    let f = fixture("login").await;
    let acc = f
        .svc
        .login_basic(&f.mock.uri(), " alice ", Secret::new("s3cret"))
        .await
        .unwrap();
    assert_eq!(acc.username, "alice");
    assert_eq!(acc.jmap_account_id, "acc1");
    assert!(f.svc.is_connected().await);
    assert_eq!(f.svc.current().await.unwrap(), Some(acc.clone()));
    assert_eq!(
        f.secrets.get(&acc.key).unwrap(),
        Some(Secret::new("s3cret"))
    );

    // The accounts file must never contain the password.
    let raw = std::fs::read_to_string(f.dir.join("accounts.json")).unwrap();
    assert!(!raw.contains("s3cret"));
}

#[tokio::test]
async fn wrong_password_stores_nothing() {
    let f = fixture("wrongpw").await;
    let err = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("nope"))
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::Unauthorized);
    assert_eq!(f.svc.current().await.unwrap(), None);
    assert!(!f.dir.join("accounts.json").exists());
    assert!(!f.svc.is_connected().await);
}

#[tokio::test]
async fn validates_input_before_network() {
    let f = fixture("input").await;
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
    let f = fixture("second").await;
    f.svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("s3cret"))
        .await
        .unwrap();
    let err = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("s3cret"))
        .await
        .unwrap_err();
    assert_eq!(err.kind, ErrorKind::AlreadySignedIn);
}

#[tokio::test]
async fn reconnect_uses_keyring_secret() {
    let f = fixture("reconnect").await;
    let acc = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("s3cret"))
        .await
        .unwrap();

    // Simulate an app restart: fresh service over the same file and keyring.
    let svc2 = AccountService::new(
        AccountsFile::new(f.dir.join("accounts.json")),
        f.secrets.clone(),
    );
    assert!(!svc2.is_connected().await);
    assert_eq!(svc2.connect().await.unwrap(), acc);
    assert!(svc2.is_connected().await);
}

#[tokio::test]
async fn reconnect_without_secret_needs_login() {
    let f = fixture("nosecret").await;
    let acc = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("s3cret"))
        .await
        .unwrap();
    f.secrets.delete(&acc.key).unwrap();
    assert_eq!(
        f.svc.connect().await.unwrap_err().kind,
        ErrorKind::NeedsLogin
    );
}

#[tokio::test]
async fn reconnect_without_account_needs_login() {
    let f = fixture("noaccount").await;
    assert_eq!(
        f.svc.connect().await.unwrap_err().kind,
        ErrorKind::NeedsLogin
    );
}

#[tokio::test]
async fn logout_removes_everything() {
    let f = fixture("logout").await;
    let acc = f
        .svc
        .login_basic(&f.mock.uri(), "alice", Secret::new("s3cret"))
        .await
        .unwrap();
    f.svc.logout().await.unwrap();
    assert!(!f.svc.is_connected().await);
    assert_eq!(f.svc.current().await.unwrap(), None);
    assert_eq!(f.secrets.get(&acc.key).unwrap(), None);
    // Logging out twice is fine.
    f.svc.logout().await.unwrap();
}
