//! OAuth flow against a mock OpenID provider; the test plays the browser.

use serde_json::json;
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

use super::*;

async fn provider() -> (MockServer, Metadata) {
    let mock = MockServer::start().await;
    let base = mock.uri();
    Mock::given(path("/.well-known/openid-configuration"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "issuer": base,
            "authorization_endpoint": format!("{base}/authorize"),
            "token_endpoint": format!("{base}/token"),
            "registration_endpoint": format!("{base}/register"),
            "code_challenge_methods_supported": ["S256"],
        })))
        .mount(&mock)
        .await;
    let meta = discover(&Provider::Oidc {
        issuer: base.clone(),
        client_id: "tern".into(),
    })
    .await
    .unwrap();
    (mock, meta)
}

fn method_for(meta: &Metadata) -> AuthMethod {
    auth_method(meta, "tern", &[MAIL_SCOPE.into(), "openid".into()])
}

fn query(url: &str) -> std::collections::HashMap<String, String> {
    Url::parse(url)
        .unwrap()
        .query_pairs()
        .into_owned()
        .collect()
}

/// What the browser does after the user signs in: follow the redirect.
async fn browser_returns(redirect_uri: &str, params: &[(&str, &str)]) -> reqwest::StatusCode {
    let mut url = Url::parse(redirect_uri).unwrap();
    url.query_pairs_mut().extend_pairs(params);
    reqwest::get(url).await.unwrap().status()
}

async fn mount_token(mock: &MockServer, status: u16, body: serde_json::Value) {
    Mock::given(method("POST"))
        .and(path("/token"))
        .respond_with(ResponseTemplate::new(status).set_body_json(body))
        .mount(mock)
        .await;
}

#[tokio::test]
async fn full_sign_in_with_pkce() {
    let (mock, meta) = provider().await;
    mount_token(
        &mock,
        200,
        json!({"access_token": "acc-1", "refresh_token": "ref-1", "expires_in": 3600, "token_type": "bearer"}),
    )
    .await;
    let pending = begin(&method_for(&meta)).await.unwrap();
    let q = query(&pending.authorize_url);
    assert!(
        pending
            .authorize_url
            .starts_with(&format!("{}/authorize?", mock.uri()))
    );
    assert_eq!(q["response_type"], "code");
    assert_eq!(q["client_id"], "tern");
    assert_eq!(q["code_challenge_method"], "S256");
    assert_eq!(q["scope"], format!("{MAIL_SCOPE} openid"));
    assert!(
        q["redirect_uri"].starts_with("http://127.0.0.1:")
            && q["redirect_uri"].ends_with("/callback")
    );
    assert!(q["state"].len() >= 32);

    let (redirect, state, issuer) = (
        q["redirect_uri"].clone(),
        q["state"].clone(),
        meta.issuer.clone(),
    );
    let browser = tokio::spawn(async move {
        // Browsers also fetch things like the favicon; that must not end the wait.
        let favicon = reqwest::get(redirect.replace("/callback", "/favicon.ico"))
            .await
            .unwrap();
        assert_eq!(favicon.status(), 404);
        browser_returns(
            &redirect,
            &[("code", "the-code"), ("state", &state), ("iss", &issuer)],
        )
        .await
    });
    let tokens = pending.complete(Duration::from_secs(10)).await.unwrap();
    assert_eq!(browser.await.unwrap(), 200);
    assert_eq!(tokens.access.expose(), "acc-1");
    assert_eq!(tokens.refresh.unwrap().expose(), "ref-1");
    assert!(tokens.expires_at.unwrap() > now() + 3500);

    // The token request proves possession of the PKCE verifier for our challenge.
    let req = mock
        .received_requests()
        .await
        .unwrap()
        .into_iter()
        .find(|r| r.url.path() == "/token")
        .unwrap();
    let form: std::collections::HashMap<String, String> = url::form_urlencoded::parse(&req.body)
        .into_owned()
        .collect();
    assert_eq!(form["grant_type"], "authorization_code");
    assert_eq!(form["code"], "the-code");
    assert_eq!(form["redirect_uri"], q["redirect_uri"]);
    assert_eq!(pkce_challenge(&form["code_verifier"]), q["code_challenge"]);
}

#[tokio::test]
async fn wrong_state_or_issuer_is_rejected() {
    let (_mock, meta) = provider().await;
    for (state_ok, iss) in [(false, None), (true, Some("https://evil.example"))] {
        let pending = begin(&method_for(&meta)).await.unwrap();
        let q = query(&pending.authorize_url);
        let redirect = q["redirect_uri"].clone();
        let state = if state_ok {
            q["state"].clone()
        } else {
            "forged".into()
        };
        tokio::spawn(async move {
            let mut p = vec![("code", "c".to_string()), ("state", state)];
            if let Some(i) = iss {
                p.push(("iss", i.to_string()));
            }
            let p: Vec<(&str, &str)> = p.iter().map(|(k, v)| (*k, v.as_str())).collect();
            browser_returns(&redirect, &p).await
        });
        assert!(matches!(
            pending.complete(Duration::from_secs(10)).await,
            Err(OAuthError::StateMismatch)
        ));
    }
}

#[tokio::test]
async fn user_denial_and_timeout() {
    let (_mock, meta) = provider().await;
    let pending = begin(&method_for(&meta)).await.unwrap();
    let q = query(&pending.authorize_url);
    let (redirect, state) = (q["redirect_uri"].clone(), q["state"].clone());
    tokio::spawn(async move {
        browser_returns(&redirect, &[("error", "access_denied"), ("state", &state)]).await
    });
    assert!(matches!(
        pending.complete(Duration::from_secs(10)).await,
        Err(OAuthError::Denied)
    ));

    let pending = begin(&method_for(&meta)).await.unwrap();
    assert!(matches!(
        pending.complete(Duration::from_millis(200)).await,
        Err(OAuthError::Timeout)
    ));
}

#[tokio::test]
async fn refresh_rotates_and_detects_expiry() {
    let (mock, meta) = provider().await;
    mount_token(
        &mock,
        200,
        json!({"access_token": "acc-2", "refresh_token": "ref-2", "expires_in": 60}),
    )
    .await;
    let t = refresh(&method_for(&meta), &Secret::new("ref-1"))
        .await
        .unwrap();
    assert_eq!(
        (t.access.expose(), t.refresh.unwrap().expose()),
        ("acc-2", "ref-2")
    );

    let (mock, meta) = provider().await;
    mount_token(
        &mock,
        400,
        json!({"error": "invalid_grant", "error_description": "revoked"}),
    )
    .await;
    assert!(matches!(
        refresh(&method_for(&meta), &Secret::new("ref-1")).await,
        Err(OAuthError::Expired)
    ));
}

#[tokio::test]
async fn dynamic_registration_as_public_native_client() {
    let (mock, meta) = provider().await;
    Mock::given(method("POST"))
        .and(path("/register"))
        .respond_with(ResponseTemplate::new(201).set_body_json(json!({"client_id": "swc1.abc"})))
        .mount(&mock)
        .await;
    assert_eq!(register(&meta, "Tern").await.unwrap(), "swc1.abc");
    let req = mock
        .received_requests()
        .await
        .unwrap()
        .into_iter()
        .find(|r| r.url.path() == "/register")
        .unwrap();
    let body: serde_json::Value = serde_json::from_slice(&req.body).unwrap();
    assert_eq!(body["token_endpoint_auth_method"], "none");
    assert_eq!(body["redirect_uris"], json!(["http://127.0.0.1/callback"]));
}

#[tokio::test]
async fn insecure_or_mismatched_providers_are_refused() {
    assert!(matches!(
        discover(&Provider::Oidc {
            issuer: "http://auth.example.com".into(),
            client_id: "x".into()
        })
        .await,
        Err(OAuthError::BadProvider(_))
    ));
    assert!(check_endpoint("x", "https://user:pw@a.example/token").is_err());
    assert!(check_endpoint("x", "http://127.0.0.1:9/token").is_ok());

    // Issuer in the document must be the one we asked for.
    let mock = MockServer::start().await;
    Mock::given(path("/.well-known/openid-configuration"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "issuer": "https://other.example",
            "authorization_endpoint": format!("{}/authorize", mock.uri()),
            "token_endpoint": format!("{}/token", mock.uri()),
        })))
        .mount(&mock)
        .await;
    assert!(matches!(
        discover(&Provider::Oidc {
            issuer: mock.uri(),
            client_id: "x".into()
        })
        .await,
        Err(OAuthError::BadProvider(_))
    ));
}

#[test]
fn pkce_matches_rfc7636_example() {
    // RFC 7636, appendix B.
    assert_eq!(
        pkce_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    );
    let (v, c) = pkce_pair().unwrap();
    assert_eq!(v.len(), 43);
    assert_eq!(pkce_challenge(&v), c);
}

#[test]
fn tokens_never_show_in_debug_output() {
    let t = Tokens {
        access: Secret::new("very-secret-access"),
        refresh: Some(Secret::new("very-secret-refresh")),
        expires_at: None,
    };
    let dbg = format!("{t:?}");
    assert!(!dbg.contains("very-secret"));
}
