use serde_json::json;
use wiremock::matchers::{header, method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

use super::*;

fn session_json(base: &str, with_mail: bool) -> serde_json::Value {
    let mut caps = json!({
        "urn:ietf:params:jmap:core": {
            "maxSizeUpload": 50000000, "maxConcurrentUpload": 4,
            "maxSizeRequest": 10000000, "maxConcurrentRequests": 4,
            "maxCallsInRequest": 16, "maxObjectsInGet": 500,
            "maxObjectsInSet": 500, "collationAlgorithms": ["i;ascii-casemap"]
        }
    });
    let mut primary = json!({});
    if with_mail {
        caps["urn:ietf:params:jmap:mail"] = json!({});
        primary["urn:ietf:params:jmap:mail"] = json!("acc1");
    }
    json!({
        "capabilities": caps,
        "accounts": {
            "acc1": {
                "name": "alice@example.com", "isPersonal": true, "isReadOnly": false,
                "accountCapabilities": {}
            }
        },
        "primaryAccounts": primary,
        "username": "alice",
        "apiUrl": format!("{base}/jmap/"),
        "downloadUrl": format!("{base}/jmap/download/{{accountId}}/{{blobId}}/{{name}}?accept={{type}}"),
        "uploadUrl": format!("{base}/jmap/upload/{{accountId}}/"),
        "eventSourceUrl": format!("{base}/jmap/eventsource/?types={{types}}&closeafter={{closeafter}}&ping={{ping}}"),
        "state": "s1"
    })
}

fn basic(user: &str, pw: &str) -> Credentials {
    Credentials::Basic {
        username: user.into(),
        password: Secret::new(pw),
    }
}

async fn server() -> (MockServer, ServerUrl) {
    let mock = MockServer::start().await;
    let url = ServerUrl::parse(&mock.uri()).unwrap();
    (mock, url)
}

#[tokio::test]
async fn discovers_session_with_basic_auth() {
    let (mock, url) = server().await;
    // base64("alice:s3cret")
    Mock::given(method("GET"))
        .and(path("/.well-known/jmap"))
        .and(header("authorization", "Basic YWxpY2U6czNjcmV0"))
        .respond_with(ResponseTemplate::new(200).set_body_json(session_json(&mock.uri(), true)))
        .expect(1)
        .mount(&mock)
        .await;

    let client = JmapClient::connect(&url, &basic("alice", "s3cret"))
        .await
        .unwrap();
    assert_eq!(client.mail_account_id(), "acc1");

    let account = client.account("alice");
    assert_eq!(account.jmap_account_id, "acc1");
    assert_eq!(account.display_name, "alice@example.com");
    assert_eq!(account.api_url, format!("{}/jmap/", mock.uri()));
    assert!(account.capabilities.contains(&CAP_MAIL.to_owned()));
    assert_eq!(account.key, AccountKey::new(&url, "alice"));
}

#[tokio::test]
async fn follows_same_host_redirect() {
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(
            ResponseTemplate::new(307)
                .insert_header("location", format!("{}/jmap/session", mock.uri())),
        )
        .mount(&mock)
        .await;
    Mock::given(path("/jmap/session"))
        .respond_with(ResponseTemplate::new(200).set_body_json(session_json(&mock.uri(), true)))
        .mount(&mock)
        .await;

    JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap();
}

#[tokio::test]
async fn refuses_redirect_to_other_host() {
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(
            ResponseTemplate::new(307).insert_header("location", "https://evil.example/session"),
        )
        .mount(&mock)
        .await;

    let err = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::Network(_)), "{err:?}");
}

#[tokio::test]
async fn wrong_password_is_unauthorized() {
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(401))
        .mount(&mock)
        .await;

    let err = JmapClient::connect(&url, &basic("alice", "wrong"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::Unauthorized), "{err:?}");
}

#[tokio::test]
async fn problem_json_401_is_unauthorized() {
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(
            ResponseTemplate::new(401)
                .insert_header("content-type", "application/problem+json")
                .set_body_string(
                    r#"{"type":"about:blank","status":401,"title":"Unauthorized","detail":"You have to authenticate first."}"#,
                ),
        )
        .mount(&mock)
        .await;

    let err = JmapClient::connect(&url, &basic("alice", "wrong"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::Unauthorized), "{err:?}");
}

#[tokio::test]
async fn stalwart_mfa_required_is_two_factor() {
    // Verbatim response of Stalwart v1.2 for a TOTP account with the right password.
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(
            ResponseTemplate::new(402)
                .insert_header("content-type", "application/problem+json")
                .set_body_string(
                    r#"{"type":"about:blank","status":402,"title":"MFA code required","detail":"This account requires multi-factor authentication. Alternatively, you can use an app password if your account has one."}"#,
                ),
        )
        .mount(&mock)
        .await;

    let err = JmapClient::connect(&url, &basic("bob", "pw"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::TwoFactorRequired), "{err:?}");
}

#[tokio::test]
async fn missing_endpoint_is_not_jmap() {
    let (_mock, url) = server().await;
    let err = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::NotJmap(_)), "{err:?}");
}

#[tokio::test]
async fn garbage_response_is_not_jmap() {
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(200).set_body_string("<html>hello</html>"))
        .mount(&mock)
        .await;

    let err = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::NotJmap(_)), "{err:?}");
}

#[tokio::test]
async fn server_without_mail_is_rejected() {
    let (mock, url) = server().await;
    Mock::given(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(200).set_body_json(session_json(&mock.uri(), false)))
        .mount(&mock)
        .await;

    let err = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::NoMailAccount), "{err:?}");
}

#[tokio::test]
async fn unreachable_server_is_network_error() {
    // Port 9 (discard) on loopback: nothing listens there in test environments.
    let url = ServerUrl::parse("http://127.0.0.1:9").unwrap();
    let err = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap_err();
    assert!(matches!(err, JmapError::Network(_)), "{err:?}");
}

#[test]
fn credentials_debug_is_redacted() {
    let dbg = format!("{:?}", basic("alice", "s3cret"));
    assert!(!dbg.contains("s3cret"));
}

/// Stalwart (v1.2, seen on a phone whose cache was older than the server's data):
/// a page query anchored on an email that no longer exists fails with
/// `anchorNotFound`, and the three calls built on it with `invalidResultReference`.
/// The sync engine falls back to a position on `AnchorNotFound`, so that must be
/// the error reported (it was the last call's, and the sync stopped for 5 min).
#[tokio::test]
async fn a_missing_page_anchor_is_reported_as_such() {
    let (mock, url) = server().await;
    Mock::given(method("GET"))
        .and(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(200).set_body_json(session_json(&mock.uri(), true)))
        .mount(&mock)
        .await;
    let invalid = json!({"type": "invalidResultReference"});
    Mock::given(method("POST"))
        .and(path("/jmap/"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "methodResponses": [
                ["error", {"type": "anchorNotFound"}, "s0"],
                ["error", invalid, "s1"],
                ["error", invalid, "s2"],
                ["error", invalid, "s3"]
            ],
            "sessionState": "s1"
        })))
        .mount(&mock)
        .await;
    let client = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap();
    let page = client
        .query_mailbox("inbox", &PageStart::After("gone".into()), 50)
        .await;
    assert!(matches!(page, Err(JmapError::AnchorNotFound)), "{page:?}");
}

/// Stalwart answers `Foo/changes` from a state it no longer knows (a device that
/// was away too long, or a server whose data was recreated) with
/// `cannotCalculateChanges`; the gets built on it then fail with
/// `invalidResultReference`. The engine resyncs on the first one only.
#[tokio::test]
async fn lost_change_state_is_reported_as_such() {
    let (mock, url) = server().await;
    Mock::given(method("GET"))
        .and(path("/.well-known/jmap"))
        .respond_with(ResponseTemplate::new(200).set_body_json(session_json(&mock.uri(), true)))
        .mount(&mock)
        .await;
    let invalid = json!({"type": "invalidResultReference"});
    Mock::given(method("POST"))
        .and(path("/jmap/"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "methodResponses": [
                ["error", {"type": "cannotCalculateChanges"}, "s0"],
                ["error", invalid, "s1"],
                ["error", invalid, "s2"]
            ],
            "sessionState": "s1"
        })))
        .mount(&mock)
        .await;
    let client = JmapClient::connect(&url, &basic("alice", "pw"))
        .await
        .unwrap();
    for result in [
        client.mailbox_changes("old").await.map(|_| ()),
        client.email_changes("old", 100).await.map(|_| ()),
        client.thread_changes("old", 100).await.map(|_| ()),
    ] {
        assert!(
            matches!(result, Err(JmapError::CannotCalculateChanges)),
            "{result:?}"
        );
    }
}
