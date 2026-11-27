//! One-click unsubscribe from mailing lists. The UI always asks first; Rust
//! picks the method from the cached `List-Unsubscribe` info
//! ([`tern_core::unsubscribe_method`]):
//! - RFC 8058 one-click: an HTTPS POST of `List-Unsubscribe=One-Click` (no
//!   cookies, no Referer, 15 s timeout, no redirects);
//! - a `mailto:`: a message sent from the account (subject/body from the link);
//! - only a web page: opened in the system browser (Tern never fetches it).

use std::time::Duration;

use serde::Serialize;
use tern_core::{Address, UnsubscribeMethod};
use tern_jmap::{Hold, OutgoingMessage};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Outcome {
    /// The list was told (POST accepted or message sent).
    Unsubscribed,
    /// The unsubscribe page was opened in the browser; the user finishes there.
    PageOpened,
}

fn failed(message: impl Into<String>) -> CommandError {
    CommandError::new(ErrorKind::Rejected, message)
}

/// POST `List-Unsubscribe=One-Click` (RFC 8058). `https_only` is off only in
/// tests (the mock server speaks plain HTTP).
pub(crate) async fn post_one_click(url: &str, https_only: bool) -> Result<(), CommandError> {
    let parsed = reqwest::Url::parse(url).map_err(|_| failed("not a valid unsubscribe link"))?;
    if https_only && parsed.scheme() != "https" {
        return Err(failed("one-click unsubscribe needs an https link"));
    }
    // No cookie store, no Referer (reqwest sends neither by default); RFC 8058
    // says not to follow redirects to other content.
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(15))
        .connect_timeout(Duration::from_secs(8))
        .redirect(reqwest::redirect::Policy::none())
        .https_only(https_only)
        .build()
        .map_err(|e| CommandError::new(ErrorKind::Internal, e.to_string()))?;
    let resp = client
        .post(parsed)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .body("List-Unsubscribe=One-Click")
        .send()
        .await
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Network,
                format!(
                    "the list's server didn't answer: {}",
                    if e.is_timeout() {
                        "timeout"
                    } else {
                        "no connection"
                    }
                ),
            )
        })?;
    let status = resp.status();
    if status.is_success() || status.is_redirection() {
        Ok(())
    } else {
        Err(failed(format!(
            "the list's server refused to unsubscribe: {}",
            status.as_u16()
        )))
    }
}

/// Unsubscribe from the list the email came from (the UI has confirmed).
pub async fn unsubscribe(
    svc: &AccountService,
    account: &str,
    email_id: &str,
) -> Result<Outcome, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let (k, id) = (key.clone(), email_id.to_owned());
    let info = with_db(svc.db(), move |s| s.unsubscribe_info(&k, &id)).await?;
    let method = info
        .as_ref()
        .and_then(tern_core::unsubscribe_method)
        .ok_or_else(|| failed("this message has no unsubscribe link"))?;
    match method {
        UnsubscribeMethod::OneClick { url } => {
            post_one_click(&url, true).await?;
            Ok(Outcome::Unsubscribed)
        }
        UnsubscribeMethod::OpenPage { url } => {
            tauri_plugin_opener::open_url(url, None::<&str>)
                .map_err(|e| CommandError::new(ErrorKind::Internal, e.to_string()))?;
            Ok(Outcome::PageOpened)
        }
        UnsubscribeMethod::Mailto { to, subject, body } => {
            let engine = svc
                .engine(account)
                .ok_or_else(|| CommandError::new(ErrorKind::NotConnected, "you're offline"))?;
            let (k, id) = (key.clone(), email_id.to_owned());
            let (identities, received) = with_db(svc.db(), move |s| {
                // The reader has the body cached when the button is shown.
                let to: Vec<String> = s
                    .body(&k, &id)?
                    .map(|b| {
                        b.to.iter()
                            .chain(&b.cc)
                            .map(|a| a.email.to_lowercase())
                            .collect()
                    })
                    .unwrap_or_default();
                Ok((s.identities(&k)?, to))
            })
            .await?;
            // Leave from the address the list writes to, if it's one of ours.
            let identity = identities
                .iter()
                .find(|i| received.contains(&i.email.to_lowercase()))
                .or_else(|| identities.first())
                .ok_or_else(|| failed("no sending address"))?;
            let msg = OutgoingMessage {
                from: Address {
                    name: (!identity.name.is_empty()).then(|| identity.name.clone()),
                    email: identity.email.clone(),
                },
                to: vec![Address {
                    name: None,
                    email: to,
                }],
                cc: vec![],
                bcc: vec![],
                reply_to: vec![],
                subject,
                html: format!("<p>{}</p>", escape_html(&body)),
                text: body,
                inline: vec![],
                attachments: vec![],
                in_reply_to: vec![],
                references: vec![],
                request_receipt: false,
                follow_up_at: None,
            };
            engine
                .server()
                .send(&msg, &identity.id, None, Hold::Now)
                .await?;
            Ok(Outcome::Unsubscribed)
        }
    }
}

fn escape_html(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('\n', "<br>")
}

#[cfg(test)]
mod tests {
    use wiremock::matchers::{body_string, header, method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    use super::*;

    #[tokio::test]
    async fn one_click_posts_the_rfc_8058_body() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/unsub/123"))
            .and(header("content-type", "application/x-www-form-urlencoded"))
            .and(body_string("List-Unsubscribe=One-Click"))
            .respond_with(ResponseTemplate::new(200))
            .expect(1)
            .mount(&server)
            .await;
        let url = format!("{}/unsub/123", server.uri());
        post_one_click(&url, false).await.unwrap();
        let req = &server.received_requests().await.unwrap()[0];
        assert!(req.headers.get("cookie").is_none());
        assert!(req.headers.get("referer").is_none());
    }

    #[tokio::test]
    async fn one_click_reports_refusals_and_needs_https() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .respond_with(ResponseTemplate::new(500))
            .mount(&server)
            .await;
        let url = format!("{}/unsub", server.uri());
        let err = post_one_click(&url, false).await.unwrap_err();
        assert_eq!(err.kind, ErrorKind::Rejected);
        // Plain http is refused before anything is sent.
        let err = post_one_click(&url, true).await.unwrap_err();
        assert_eq!(err.kind, ErrorKind::Rejected);
        assert_eq!(server.received_requests().await.unwrap().len(), 1);
    }
}
