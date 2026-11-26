//! Storage quota (RFC 9425) via raw JMAP calls, against the real Stalwart.

use serde_json::{Value, json};
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient, Quota};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn alice() -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: "alice@tern.test".into(),
            password: Secret::new("alice-test-pw"),
        },
    )
    .await
    .unwrap()
}

/// Stalwart's management API (admin account from docker-compose).
async fn admin(calls: Value) -> Value {
    reqwest::Client::new()
        .post(format!("{}/jmap/", url()))
        .basic_auth("admin", Some("tern-admin-pw"))
        .json(&json!({"using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"], "methodCalls": calls}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap()
}

async fn set_alice_quota(quotas: Value) {
    let accounts = admin(json!([["x:Account/get", {"ids": null}, "0"]])).await;
    let id = accounts["methodResponses"][0][1]["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|a| a["name"] == "alice")
        .unwrap()["id"]
        .clone();
    let r = admin(
        json!([["x:Account/set", {"update": {id.as_str().unwrap(): {"quotas": quotas}}}, "0"]]),
    )
    .await;
    assert!(r["methodResponses"][0][1]["notUpdated"].is_null(), "{r}");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn quota_is_reported_when_the_server_sets_one() {
    let c = alice().await;
    set_alice_quota(json!({})).await;
    // Stalwart: no limit → `Quota/get` returns an empty list.
    assert_eq!(c.quota().await.unwrap(), None, "no limit by default");
    // Tern then adds up the mail itself.
    let mail = c.mail_size().await.unwrap().expect("own account");
    assert!(mail > 0, "seeded mail takes space");

    set_alice_quota(json!({"maxDiskQuota": 50_000_000})).await;
    let q: Quota = c.quota().await.unwrap().expect("limit set");
    assert_eq!(q.limit, Some(50_000_000));
    assert!(q.used > 0, "seeded mail takes space");
    eprintln!("quota used {} bytes, mail sizes add up to {mail}", q.used);

    // Leave the seeded account as it was.
    set_alice_quota(json!({})).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn raw_calls_report_method_errors() {
    let err = alice()
        .await
        .raw_call(
            &["urn:ietf:params:jmap:core"],
            vec![("Nope/get", json!({}))],
        )
        .await
        .unwrap_err();
    assert!(
        matches!(err, tern_jmap::JmapError::Rejected(ref m) if m.contains("unknownMethod")),
        "{err:?}"
    );
}
