//! OAuth 2.0 / OpenID Connect sign-in for native apps (RFC 8252): the system
//! browser, a loopback redirect on a random port, PKCE S256, `state` and
//! (RFC 9207) `iss` checks, and refresh tokens.
//!
//! Two kinds of provider:
//! - **Stalwart's built-in OAuth**: metadata at
//!   `/.well-known/oauth-authorization-server` on the mail server; the client
//!   registers itself dynamically (no admin setup).
//! - **Any OpenID provider** (e.g. Authentik): metadata at the issuer's
//!   `/.well-known/openid-configuration`; the client id comes from its admin.
//!
//! Nothing here logs or exposes tokens; they're [`Secret`]s.

use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use ring::rand::{SecureRandom, SystemRandom};
use serde::Deserialize;
use tern_core::{AuthMethod, Secret, ServerUrl};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use url::Url;

/// How long we wait for the user to finish in the browser.
pub const SIGN_IN_TIMEOUT: Duration = Duration::from_secs(5 * 60);
const REDIRECT_PATH: &str = "/callback";
/// Registered once; any port matches at authorization time (RFC 8252 §7.3).
const REGISTERED_REDIRECT: &str = "http://127.0.0.1/callback";
pub const MAIL_SCOPE: &str = "urn:ietf:params:oauth:scope:mail";

#[derive(Debug, thiserror::Error)]
pub enum OAuthError {
    #[error("could not reach the sign-in server: {0}")]
    Network(String),
    #[error("the sign-in server's configuration is invalid: {0}")]
    BadProvider(String),
    #[error("sign-in failed: {0}")]
    Refused(String),
    #[error("sign-in was cancelled in the browser")]
    Denied,
    #[error("sign-in timed out; please try again")]
    Timeout,
    #[error(
        "the sign-in response didn't match this request (possible interference); please try again"
    )]
    StateMismatch,
    /// The refresh token is no longer valid: the user must sign in again.
    #[error("your sign-in has expired; please sign in again")]
    Expired,
}

/// Where to sign in.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Provider {
    /// Stalwart's own OAuth server, on the mail server itself.
    Stalwart { server: ServerUrl },
    /// An OpenID provider such as Authentik, with a client id from its admin.
    Oidc { issuer: String, client_id: String },
}

/// The subset of RFC 8414 / OIDC discovery metadata we use.
#[derive(Debug, Clone, Deserialize)]
pub struct Metadata {
    pub issuer: String,
    pub authorization_endpoint: String,
    pub token_endpoint: String,
    pub registration_endpoint: Option<String>,
    #[serde(default)]
    pub revocation_endpoint: Option<String>,
    #[serde(default)]
    pub code_challenge_methods_supported: Vec<String>,
}

/// Fresh tokens from the token endpoint.
#[derive(Debug, Clone)]
pub struct Tokens {
    pub access: Secret,
    /// Absent if the provider didn't rotate it (keep the old one).
    pub refresh: Option<Secret>,
    /// Unix seconds; None if the provider didn't say.
    pub expires_at: Option<i64>,
}

#[derive(Deserialize)]
struct TokenResponse {
    access_token: String,
    #[serde(default)]
    refresh_token: Option<String>,
    #[serde(default)]
    expires_in: Option<i64>,
}

#[derive(Deserialize)]
struct ErrorResponse {
    error: String,
    #[serde(default)]
    error_description: Option<String>,
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

fn http() -> Result<reqwest::Client, OAuthError> {
    reqwest::Client::builder()
        .timeout(Duration::from_secs(20))
        .connect_timeout(Duration::from_secs(10))
        // Endpoints come from discovery; don't let redirects take tokens elsewhere.
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| OAuthError::Network(e.to_string()))
}

fn net(e: reqwest::Error) -> OAuthError {
    OAuthError::Network(e.without_url().to_string())
}

/// Endpoints must be https, or plain http on loopback (local test servers),
/// with no credentials in the URL.
fn check_endpoint(what: &str, url: &str) -> Result<Url, OAuthError> {
    let u = Url::parse(url).map_err(|_| OAuthError::BadProvider(format!("{what} is not a URL")))?;
    let loopback = matches!(u.host_str(), Some("localhost" | "127.0.0.1" | "[::1]"));
    let ok_scheme = u.scheme() == "https" || (u.scheme() == "http" && loopback);
    if !ok_scheme || !u.username().is_empty() || u.password().is_some() {
        return Err(OAuthError::BadProvider(format!("{what} must use https")));
    }
    Ok(u)
}

fn random_b64(bytes: usize) -> Result<String, OAuthError> {
    let mut buf = vec![0u8; bytes];
    SystemRandom::new()
        .fill(&mut buf)
        .map_err(|_| OAuthError::BadProvider("no secure random source".into()))?;
    Ok(base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(buf))
}

/// PKCE (RFC 7636): verifier and its S256 challenge.
pub fn pkce_pair() -> Result<(String, String), OAuthError> {
    let verifier = random_b64(32)?; // 43 chars
    Ok((verifier.clone(), pkce_challenge(&verifier)))
}

pub fn pkce_challenge(verifier: &str) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, verifier.as_bytes());
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(digest.as_ref())
}

/// Fetch the provider's metadata.
pub async fn discover(provider: &Provider) -> Result<Metadata, OAuthError> {
    let client = http()?;
    let urls: Vec<String> = match provider {
        Provider::Stalwart { server } => vec![
            format!("{}/.well-known/oauth-authorization-server", server.as_str()),
            format!("{}/.well-known/openid-configuration", server.as_str()),
        ],
        Provider::Oidc { issuer, .. } => {
            check_endpoint("the issuer", issuer)?;
            vec![format!(
                "{}/.well-known/openid-configuration",
                issuer.trim_end_matches('/')
            )]
        }
    };
    let mut last = OAuthError::BadProvider("no discovery document".into());
    for url in urls {
        match client.get(&url).send().await {
            Ok(r) if r.status().is_success() => {
                let m: Metadata = r
                    .json()
                    .await
                    .map_err(|e| OAuthError::BadProvider(format!("discovery document: {e}")))?;
                check_endpoint("the authorization endpoint", &m.authorization_endpoint)?;
                check_endpoint("the token endpoint", &m.token_endpoint)?;
                if !m.code_challenge_methods_supported.is_empty()
                    && !m
                        .code_challenge_methods_supported
                        .iter()
                        .any(|c| c == "S256")
                {
                    return Err(OAuthError::BadProvider(
                        "the provider doesn't support PKCE (S256)".into(),
                    ));
                }
                if let Provider::Oidc { issuer, .. } = provider
                    && m.issuer.trim_end_matches('/') != issuer.trim_end_matches('/')
                {
                    return Err(OAuthError::BadProvider(
                        "the issuer in the discovery document doesn't match".into(),
                    ));
                }
                return Ok(m);
            }
            Ok(r) => last = OAuthError::BadProvider(format!("{url}: HTTP {}", r.status())),
            Err(e) => last = net(e),
        }
    }
    Err(last)
}

/// Dynamic client registration (RFC 7591) as a public native client.
pub async fn register(metadata: &Metadata, client_name: &str) -> Result<String, OAuthError> {
    let endpoint = metadata.registration_endpoint.as_deref().ok_or_else(|| {
        OAuthError::BadProvider("the server doesn't support app registration".into())
    })?;
    check_endpoint("the registration endpoint", endpoint)?;
    #[derive(Deserialize)]
    struct Registered {
        client_id: String,
    }
    let r = http()?
        .post(endpoint)
        .json(&serde_json::json!({
            "client_name": client_name,
            "redirect_uris": [REGISTERED_REDIRECT],
            "grant_types": ["authorization_code", "refresh_token"],
            "response_types": ["code"],
            "token_endpoint_auth_method": "none",
            "scope": MAIL_SCOPE,
        }))
        .send()
        .await
        .map_err(net)?;
    if !r.status().is_success() {
        let status = r.status();
        let err: Option<ErrorResponse> = r.json().await.ok();
        return Err(OAuthError::Refused(match err {
            Some(e) => e.error_description.unwrap_or(e.error),
            None => format!("app registration failed (HTTP {status})"),
        }));
    }
    Ok(r.json::<Registered>().await.map_err(net)?.client_id)
}

/// Everything needed to talk to the provider later (stored with the account).
pub fn auth_method(metadata: &Metadata, client_id: &str, scopes: &[String]) -> AuthMethod {
    AuthMethod::OAuth {
        issuer: metadata.issuer.clone(),
        authorization_endpoint: metadata.authorization_endpoint.clone(),
        token_endpoint: metadata.token_endpoint.clone(),
        revocation_endpoint: metadata.revocation_endpoint.clone(),
        client_id: client_id.to_owned(),
        scopes: scopes.to_vec(),
    }
}

/// A sign-in in progress: the URL to open and the listener waiting for the redirect.
pub struct PendingSignIn {
    pub authorize_url: String,
    listener: TcpListener,
    redirect_uri: String,
    state: String,
    verifier: String,
    issuer: String,
    token_endpoint: String,
    client_id: String,
}

impl std::fmt::Debug for PendingSignIn {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PendingSignIn")
            .field("redirect_uri", &self.redirect_uri)
            .finish_non_exhaustive()
    }
}

/// Start a sign-in: bind the loopback listener and build the authorize URL.
pub async fn begin(method: &AuthMethod) -> Result<PendingSignIn, OAuthError> {
    let AuthMethod::OAuth {
        issuer,
        authorization_endpoint,
        token_endpoint,
        client_id,
        scopes,
        ..
    } = method
    else {
        return Err(OAuthError::BadProvider("not an OAuth account".into()));
    };
    let listener = TcpListener::bind(("127.0.0.1", 0))
        .await
        .map_err(|e| OAuthError::Network(format!("could not open a local port: {e}")))?;
    let port = listener
        .local_addr()
        .map_err(|e| OAuthError::Network(e.to_string()))?
        .port();
    let redirect_uri = format!("http://127.0.0.1:{port}{REDIRECT_PATH}");
    let (verifier, challenge) = pkce_pair()?;
    let state = random_b64(24)?;

    let mut url = check_endpoint("the authorization endpoint", authorization_endpoint)?;
    url.query_pairs_mut()
        .append_pair("response_type", "code")
        .append_pair("client_id", client_id)
        .append_pair("redirect_uri", &redirect_uri)
        .append_pair("state", &state)
        .append_pair("code_challenge", &challenge)
        .append_pair("code_challenge_method", "S256")
        .append_pair("scope", &scopes.join(" "));
    Ok(PendingSignIn {
        authorize_url: url.into(),
        listener,
        redirect_uri,
        state,
        verifier,
        issuer: issuer.clone(),
        token_endpoint: token_endpoint.clone(),
        client_id: client_id.clone(),
    })
}

const DONE_PAGE: &str = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Tern</title></head>\
<body style=\"font-family:system-ui,sans-serif;text-align:center;padding-top:4rem\">\
<h1>You're signed in</h1><p>You can close this tab and return to Tern.</p></body></html>";
const FAIL_PAGE: &str = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Tern</title></head>\
<body style=\"font-family:system-ui,sans-serif;text-align:center;padding-top:4rem\">\
<h1>Sign-in didn't complete</h1><p>Return to Tern for details.</p></body></html>";

async fn respond(stream: &mut tokio::net::TcpStream, status: &str, body: &str) {
    let response = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\n\
         Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(response.as_bytes()).await;
    let _ = stream.shutdown().await;
}

/// Parse `GET /callback?query HTTP/1.1` into its query parameters.
fn callback_params(request: &str) -> Option<Vec<(String, String)>> {
    let line = request.lines().next()?;
    let mut parts = line.split(' ');
    if parts.next()? != "GET" {
        return None;
    }
    let target = parts.next()?;
    let url = Url::parse(&format!("http://127.0.0.1{target}")).ok()?;
    (url.path() == REDIRECT_PATH).then(|| url.query_pairs().into_owned().collect())
}

impl PendingSignIn {
    /// Wait for the browser to come back, check it, and exchange the code.
    pub async fn complete(self, timeout: Duration) -> Result<Tokens, OAuthError> {
        let params = tokio::time::timeout(timeout, self.wait_for_callback())
            .await
            .map_err(|_| OAuthError::Timeout)??;
        let get = |k: &str| params.iter().find(|(n, _)| n == k).map(|(_, v)| v.as_str());

        if get("state") != Some(self.state.as_str()) {
            return Err(OAuthError::StateMismatch);
        }
        // RFC 9207: if the provider names itself, it must be the one we asked.
        if let Some(iss) = get("iss")
            && iss.trim_end_matches('/') != self.issuer.trim_end_matches('/')
        {
            return Err(OAuthError::StateMismatch);
        }
        if let Some(error) = get("error") {
            return Err(if error == "access_denied" {
                OAuthError::Denied
            } else {
                OAuthError::Refused(get("error_description").unwrap_or(error).to_owned())
            });
        }
        let code =
            get("code").ok_or_else(|| OAuthError::Refused("no authorization code".into()))?;
        token_request(
            &self.token_endpoint,
            &[
                ("grant_type", "authorization_code"),
                ("code", code),
                ("redirect_uri", &self.redirect_uri),
                ("client_id", &self.client_id),
                ("code_verifier", &self.verifier),
            ],
        )
        .await
    }

    /// Serve the loopback port until the real callback arrives (browsers
    /// also ask for things like /favicon.ico).
    async fn wait_for_callback(&self) -> Result<Vec<(String, String)>, OAuthError> {
        loop {
            let (mut stream, _) = self
                .listener
                .accept()
                .await
                .map_err(|e| OAuthError::Network(e.to_string()))?;
            let mut buf = vec![0u8; 8192];
            let mut len = 0;
            // Read the request head (bounded; one slow client can't block us forever).
            let read = tokio::time::timeout(Duration::from_secs(5), async {
                while len < buf.len() {
                    match stream.read(&mut buf[len..]).await {
                        Ok(0) | Err(_) => break,
                        Ok(n) => {
                            len += n;
                            if buf[..len].windows(4).any(|w| w == b"\r\n\r\n") {
                                break;
                            }
                        }
                    }
                }
            })
            .await;
            if read.is_err() {
                continue;
            }
            let request = String::from_utf8_lossy(&buf[..len]);
            match callback_params(&request) {
                Some(params) => {
                    let ok = params.iter().any(|(k, _)| k == "code");
                    respond(
                        &mut stream,
                        "200 OK",
                        if ok { DONE_PAGE } else { FAIL_PAGE },
                    )
                    .await;
                    return Ok(params);
                }
                None => respond(&mut stream, "404 Not Found", "").await,
            }
        }
    }
}

async fn token_request(endpoint: &str, form: &[(&str, &str)]) -> Result<Tokens, OAuthError> {
    check_endpoint("the token endpoint", endpoint)?;
    let r = http()?
        .post(endpoint)
        .header("Accept", "application/json")
        .form(form)
        .send()
        .await
        .map_err(net)?;
    let status = r.status();
    if !status.is_success() {
        let err: Option<ErrorResponse> = r.json().await.ok();
        return Err(match err {
            Some(e) if e.error == "invalid_grant" => OAuthError::Expired,
            Some(e) => OAuthError::Refused(e.error_description.unwrap_or(e.error)),
            None if status.is_server_error() => OAuthError::Network(format!("HTTP {status}")),
            None => OAuthError::Refused(format!("HTTP {status}")),
        });
    }
    let t: TokenResponse = r
        .json()
        .await
        .map_err(|e| OAuthError::BadProvider(format!("token response: {e}")))?;
    Ok(Tokens {
        access: Secret::new(t.access_token),
        refresh: t.refresh_token.map(Secret::new),
        expires_at: t.expires_in.map(|s| now() + s),
    })
}

/// New tokens from a refresh token. [`OAuthError::Expired`] means sign in again.
pub async fn refresh(method: &AuthMethod, refresh_token: &Secret) -> Result<Tokens, OAuthError> {
    let AuthMethod::OAuth {
        token_endpoint,
        client_id,
        ..
    } = method
    else {
        return Err(OAuthError::BadProvider("not an OAuth account".into()));
    };
    token_request(
        token_endpoint,
        &[
            ("grant_type", "refresh_token"),
            ("refresh_token", refresh_token.expose()),
            ("client_id", client_id),
        ],
    )
    .await
}

/// Revoke a token (RFC 7009), e.g. the refresh token on sign-out.
/// Best effort: providers without a revocation endpoint are skipped.
pub async fn revoke(method: &AuthMethod, token: &Secret) -> Result<(), OAuthError> {
    let AuthMethod::OAuth {
        revocation_endpoint: Some(endpoint),
        client_id,
        ..
    } = method
    else {
        return Ok(());
    };
    check_endpoint("the revocation endpoint", endpoint)?;
    let r = http()?
        .post(endpoint)
        .form(&[
            ("token", token.expose()),
            ("token_type_hint", "refresh_token"),
            ("client_id", client_id),
        ])
        .send()
        .await
        .map_err(net)?;
    if r.status().is_success() {
        Ok(())
    } else {
        Err(OAuthError::Refused(format!(
            "revocation failed (HTTP {})",
            r.status()
        )))
    }
}

#[cfg(test)]
mod tests;
