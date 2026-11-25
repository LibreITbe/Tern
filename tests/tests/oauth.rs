//! OAuth sign-in against the real Stalwart (milestone 8). The test plays the
//! browser: it drives Stalwart's sign-in page API (`/api/auth`, what the
//! login page's script calls), including the TOTP step for bob, then follows
//! the redirect to Tern's loopback listener.

use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use serde_json::{Value, json};
use tern_auth::oauth::{self, OAuthError, Provider};
use tern_core::{AuthMethod, Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};

fn base() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

fn server() -> ServerUrl {
    ServerUrl::parse(&base()).unwrap()
}

/// RFC 6238 TOTP (SHA-1, 6 digits, 30 s) for the seeded secret of bob.
fn totp(secret_b32: &str) -> String {
    let alphabet = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    let mut bits = 0u64;
    let mut n = 0;
    let mut key = Vec::new();
    for c in secret_b32.bytes() {
        let v = alphabet.iter().position(|a| *a == c).unwrap() as u64;
        bits = (bits << 5) | v;
        n += 5;
        if n >= 8 {
            key.push((bits >> (n - 8)) as u8);
            n -= 8;
        }
    }
    let counter = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
        / 30;
    let tag = ring::hmac::sign(
        &ring::hmac::Key::new(ring::hmac::HMAC_SHA1_FOR_LEGACY_USE_ONLY, &key),
        &counter.to_be_bytes(),
    );
    let h = tag.as_ref();
    let o = (h[19] & 0x0f) as usize;
    let code = u32::from_be_bytes([h[o] & 0x7f, h[o + 1], h[o + 2], h[o + 3]]) % 1_000_000;
    format!("{code:06}")
}

async fn api_auth(body: Value) -> Value {
    reqwest::Client::new()
        .post(format!("{}/api/auth", base()))
        .json(&body)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap()
}

/// What the user does in the browser: sign in (with a one-time code if asked),
/// allow access, and get redirected to Tern.
async fn browser(authorize_url: String, user: &str, password: &str, totp_secret: Option<&str>) {
    let query = url::Url::parse(&authorize_url)
        .unwrap()
        .query()
        .unwrap()
        .to_owned();
    let mut sign_in =
        json!({"type": "authCode", "accountName": user, "accountSecret": password, "query": query});
    let mut r = api_auth(sign_in.clone()).await;
    if r["type"] == "mfaRequired" {
        sign_in["mfaToken"] = json!(totp(
            totp_secret.expect("2FA asked for an account without TOTP")
        ));
        r = api_auth(sign_in).await;
    }
    if r["type"] == "consentRequired" {
        r = api_auth(
            json!({"type": "authConsent", "token": r["token"], "query": query, "consent": true}),
        )
        .await;
    }
    assert_eq!(r["type"], "authenticated", "{r}");
    let location = r["location"].as_str().unwrap();
    assert!(location.starts_with("http://127.0.0.1:"), "{location}");
    let page = reqwest::get(location).await.unwrap();
    assert!(page.text().await.unwrap().contains("signed in"));
}

async fn sign_in(
    user: &str,
    password: &str,
    totp_secret: Option<&'static str>,
) -> (AuthMethod, oauth::Tokens) {
    let provider = Provider::Stalwart { server: server() };
    let meta = oauth::discover(&provider).await.unwrap();
    let client_id = oauth::register(&meta, "Tern tests").await.unwrap();
    assert!(client_id.starts_with("swc1."));
    let method = oauth::auth_method(&meta, &client_id, &[oauth::MAIL_SCOPE.into()]);
    let pending = oauth::begin(&method).await.unwrap();
    let (u, p) = (user.to_owned(), password.to_owned());
    let b = tokio::spawn(browser(
        pending.authorize_url.clone(),
        Box::leak(u.into_boxed_str()),
        Box::leak(p.into_boxed_str()),
        totp_secret,
    ));
    let tokens = pending.complete(Duration::from_secs(30)).await.unwrap();
    b.await.unwrap();
    (method, tokens)
}

async fn jmap(access: &Secret) -> Result<JmapClient, tern_jmap::JmapError> {
    JmapClient::connect(&server(), &Credentials::Bearer(access.clone())).await
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn sign_in_with_stalwart_oauth_and_use_jmap() {
    let (method, tokens) = sign_in("alice@tern.test", "alice-test-pw", None).await;
    assert!(
        tokens.refresh.is_some(),
        "Stalwart always issues a refresh token"
    );
    assert!(tokens.expires_at.is_some());
    let client = jmap(&tokens.access).await.unwrap();
    assert_eq!(client.username(), "alice@tern.test");

    // Refresh: a new access token that works, and a rotated refresh token.
    let old_refresh = tokens.refresh.unwrap();
    let fresh = oauth::refresh(&method, &old_refresh).await.unwrap();
    let new_refresh = fresh.refresh.clone().expect("rotated");
    assert_ne!(new_refresh, old_refresh);
    jmap(&fresh.access).await.unwrap();
    // The rotated one keeps working.
    oauth::refresh(&method, &new_refresh).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn two_factor_accounts_sign_in_through_the_browser() {
    // bob has TOTP: basic auth is refused (402), the browser flow works.
    let (_, tokens) = sign_in(
        "bob@tern.test",
        "bob-test-pw",
        Some("JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"),
    )
    .await;
    let client = jmap(&tokens.access).await.unwrap();
    assert_eq!(client.username(), "bob@tern.test");
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn garbage_refresh_tokens_mean_sign_in_again() {
    let provider = Provider::Stalwart { server: server() };
    let meta = oauth::discover(&provider).await.unwrap();
    let client_id = oauth::register(&meta, "Tern tests").await.unwrap();
    let method = oauth::auth_method(&meta, &client_id, &[oauth::MAIL_SCOPE.into()]);
    let bogus = Secret::new(format!(
        "sw1.{}",
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode([7u8; 32])
    ));
    assert!(matches!(
        oauth::refresh(&method, &bogus).await,
        Err(OAuthError::Expired)
    ));
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn revoked_refresh_tokens_stop_working() {
    let (method, tokens) = sign_in("alice@tern.test", "alice-test-pw", None).await;
    let refresh = tokens.refresh.unwrap();
    oauth::revoke(&method, &refresh).await.unwrap();
    assert!(matches!(
        oauth::refresh(&method, &refresh).await,
        Err(OAuthError::Expired)
    ));
}
