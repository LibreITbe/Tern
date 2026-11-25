//! Login against a real Stalwart, seeded by `tests/seed.sh`.
//! Run with `scripts/integration.sh` (starts, seeds and stops the container).

use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient, JmapError};

fn server() -> ServerUrl {
    let url = std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into());
    ServerUrl::parse(&url).unwrap()
}

fn basic(user: &str, pw: &str) -> Credentials {
    Credentials::Basic {
        username: user.into(),
        password: Secret::new(pw),
    }
}

async fn login(user: &str, pw: &str) -> Result<JmapClient, JmapError> {
    JmapClient::connect(&server(), &basic(user, pw)).await
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn password_login_discovers_mail_account() {
    let client = login("alice@tern.test", "alice-test-pw").await.unwrap();
    let account = client.account("alice@tern.test");
    assert_eq!(account.display_name, "alice@tern.test");
    assert!(!account.jmap_account_id.is_empty());
    assert!(
        account.api_url.starts_with(server().as_str()),
        "{}",
        account.api_url
    );
    assert!(
        account
            .capabilities
            .iter()
            .any(|c| c == tern_jmap::CAP_MAIL)
    );
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn wrong_password_is_unauthorized() {
    let err = login("alice@tern.test", "wrong").await.unwrap_err();
    assert!(matches!(err, JmapError::Unauthorized), "{err:?}");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn local_part_only_is_unauthorized() {
    // Stalwart wants the full address as login name.
    let err = login("alice", "alice-test-pw").await.unwrap_err();
    assert!(matches!(err, JmapError::Unauthorized), "{err:?}");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn totp_account_reports_two_factor_required() {
    let err = login("bob@tern.test", "bob-test-pw").await.unwrap_err();
    assert!(matches!(err, JmapError::TwoFactorRequired), "{err:?}");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn totp_account_signs_in_with_app_password() {
    let app_pw = std::env::var("BOB_APP_PASSWORD")
        .expect("BOB_APP_PASSWORD not set; run via scripts/integration.sh");
    let client = login("bob@tern.test", &app_pw).await.unwrap();
    assert_eq!(
        client.account("bob@tern.test").display_name,
        "bob@tern.test"
    );
}
