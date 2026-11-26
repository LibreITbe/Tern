//! The mail server's logo as the account's icon. Stalwart (Enterprise
//! branding) serves it at `/logo.svg` on its own host; the Community edition
//! has none (a redirect to `/logo.svg/`, then 404).
//!
//! Fetched in Rust and handed to the UI as a `data:` URL, cached in SQLite
//! (also "no logo") and asked again at most once a day. Raster images are
//! sniffed like remote mail images; SVG is accepted too, but the UI only ever
//! shows it in an `<img>` (no scripts, no external loads there).

use std::time::{Duration, SystemTime, UNIX_EPOCH};

use reqwest::Url;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;
use crate::remote::sniff_image;

const MAX_LOGO: usize = 512 * 1024;
const MAX_REDIRECTS: usize = 3;
/// Ask the server again after this long (seconds).
const REFRESH_EVERY: i64 = 24 * 60 * 60;
/// Don't retry a failed fetch more often than this.
const RETRY_EVERY: Duration = Duration::from_secs(10 * 60);

#[derive(Debug, PartialEq, Eq)]
enum Fetched {
    Logo(String),
    /// The server answered, without a usable logo.
    None,
    /// Network trouble or a server error: keep what's cached.
    Unreachable,
}

/// The cached logo of `key` (a `data:` URL). With `refresh`, and when the
/// last check is a day old and the account is connected, ask the server first.
pub async fn account_logo(
    svc: &AccountService,
    key: &str,
    refresh: bool,
) -> Result<Option<String>, CommandError> {
    let account = svc.require(key).await?;
    let k = key.to_owned();
    let cached = with_db(svc.db(), move |s| s.account_logo(&k)).await?;
    let now = now_secs();
    let due = cached
        .as_ref()
        .is_none_or(|c| now - c.checked_at >= REFRESH_EVERY || c.checked_at > now);
    if !(refresh
        && due
        && svc.engine(key).is_some()
        && svc.throttle(&format!("logo/{key}"), RETRY_EVERY))
    {
        return Ok(cached.and_then(|c| c.data_url));
    }
    // A shared account lives on its owner's server: ask that one.
    let server = match &account.shared_from {
        Some(parent) => svc
            .require(parent.as_str())
            .await
            .map(|p| p.server)
            .unwrap_or(account.server),
        None => account.server,
    };
    let data_url = match fetch(server.as_str()).await {
        Fetched::Unreachable => return Ok(cached.and_then(|c| c.data_url)),
        Fetched::None => None,
        Fetched::Logo(url) => Some(url),
    };
    let (k, d) = (key.to_owned(), data_url.clone());
    with_db(svc.db(), move |s| s.put_account_logo(&k, d.as_deref(), now)).await?;
    Ok(data_url)
}

fn now_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Redirects stay on the server's own host (never https → http), at most 3.
fn redirect_allowed(origin: &Url, to: &Url, hops: usize) -> bool {
    hops <= MAX_REDIRECTS
        && to.host_str().is_some()
        && to.host_str() == origin.host_str()
        && matches!(to.scheme(), "http" | "https")
        && !(origin.scheme() == "https" && to.scheme() == "http")
}

fn client() -> Option<reqwest::Client> {
    // No cookie store, no Referer (reqwest sends neither by default), short timeouts.
    reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .connect_timeout(Duration::from_secs(6))
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            let hops = attempt.previous().len();
            let allowed = attempt
                .previous()
                .first()
                .is_some_and(|origin| redirect_allowed(origin, attempt.url(), hops));
            if allowed {
                attempt.follow()
            } else {
                attempt.stop()
            }
        }))
        .build()
        .ok()
}

/// `<base>/logo.svg` as a `data:` URL, if it is an image.
async fn fetch(base: &str) -> Fetched {
    let Ok(url) = Url::parse(&format!("{}/logo.svg", base.trim_end_matches('/'))) else {
        return Fetched::None;
    };
    let Some(client) = client() else {
        return Fetched::Unreachable;
    };
    let mut resp = match client.get(url).send().await {
        Ok(r) => r,
        Err(_) => return Fetched::Unreachable,
    };
    let status = resp.status();
    if status.is_server_error() || status == reqwest::StatusCode::TOO_MANY_REQUESTS {
        return Fetched::Unreachable;
    }
    if !status.is_success() || resp.content_length().is_some_and(|l| l as usize > MAX_LOGO) {
        return Fetched::None;
    }
    let mut data = Vec::new();
    loop {
        match resp.chunk().await {
            Ok(Some(chunk)) => {
                if data.len() + chunk.len() > MAX_LOGO {
                    return Fetched::None;
                }
                data.extend_from_slice(&chunk);
            }
            Ok(None) => break,
            Err(_) => return Fetched::Unreachable,
        }
    }
    match logo_type(&data) {
        Some(mime) => Fetched::Logo(tern_render::data_url(mime, &data)),
        None => Fetched::None,
    }
}

/// The image type from the bytes (the server's content type is ignored).
fn logo_type(data: &[u8]) -> Option<&'static str> {
    sniff_image(data).or_else(|| is_svg(data).then_some("image/svg+xml"))
}

/// An SVG document: optional BOM, whitespace, `<?xml …?>`, comments and a
/// doctype (without internal subset), then the `<svg` root element.
fn is_svg(data: &[u8]) -> bool {
    let mut s = data.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(data);
    loop {
        s = s.trim_ascii_start();
        let skip = if let Some(rest) = s.strip_prefix(b"<?xml") {
            after(rest, b"?>")
        } else if let Some(rest) = s.strip_prefix(b"<!--") {
            after(rest, b"-->")
        } else if s.len() >= 9 && s[..9].eq_ignore_ascii_case(b"<!doctype") {
            let rest = &s[9..];
            let end = rest.iter().position(|&b| b == b'>');
            match end {
                // An internal subset could declare entities: not a logo.
                Some(end) if !rest[..end].contains(&b'[') => Some(&rest[end + 1..]),
                _ => return false,
            }
        } else {
            break;
        };
        match skip {
            Some(rest) => s = rest,
            None => return false,
        }
    }
    s.strip_prefix(b"<svg").is_some_and(|rest| {
        matches!(
            rest.first(),
            Some(b' ' | b'\t' | b'\r' | b'\n' | b'>' | b'/')
        )
    })
}

/// What follows the first `needle` in `hay`.
fn after<'a>(hay: &'a [u8], needle: &[u8]) -> Option<&'a [u8]> {
    hay.windows(needle.len())
        .position(|w| w == needle)
        .map(|i| &hay[i + needle.len()..])
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::matchers::path;
    use wiremock::{Mock, MockServer, ResponseTemplate};

    #[test]
    fn sniffs_svg_and_raster() {
        assert!(is_svg(b"<svg xmlns=\"http://www.w3.org/2000/svg\"/>"));
        assert!(is_svg(
            b"\xEF\xBB\xBF \n<?xml version=\"1.0\"?>\n<!-- logo -->\n<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"x.dtd\">\n<svg>"
        ));
        assert!(!is_svg(b"<!DOCTYPE svg [<!ENTITY a \"b\">]><svg>"));
        assert!(!is_svg(b"<!DOCTYPE html><html><body>Sign in</body></html>"));
        assert!(!is_svg(b"<svgfoo>"));
        assert!(!is_svg(b"<!-- never closed <svg>"));
        assert!(!is_svg(b"hello <svg>"));
        assert!(!is_svg(b""));
        assert_eq!(logo_type(b"\x89PNG\r\n\x1a\n"), Some("image/png"));
        assert_eq!(logo_type(b"<svg>"), Some("image/svg+xml"));
        assert_eq!(logo_type(b"<html>"), None);
    }

    #[test]
    fn redirects_stay_on_the_same_host() {
        let origin = Url::parse("https://mail.example.com/logo.svg").unwrap();
        let u = |s: &str| Url::parse(s).unwrap();
        assert!(redirect_allowed(
            &origin,
            &u("https://mail.example.com/logo.svg/"),
            1
        ));
        assert!(redirect_allowed(
            &origin,
            &u("https://mail.example.com:8443/x"),
            3
        ));
        assert!(!redirect_allowed(
            &origin,
            &u("https://mail.example.com/x"),
            4
        ));
        assert!(!redirect_allowed(
            &origin,
            &u("https://cdn.example.com/logo.svg"),
            1
        ));
        assert!(!redirect_allowed(
            &origin,
            &u("http://mail.example.com/logo.svg"),
            1
        ));
        let local = Url::parse("http://127.0.0.1:18080/logo.svg").unwrap();
        assert!(redirect_allowed(
            &local,
            &u("https://127.0.0.1/logo.svg"),
            1
        ));
        assert!(!redirect_allowed(
            &local,
            &u("http://localhost/logo.svg"),
            1
        ));
    }

    #[tokio::test]
    async fn fetches_logo_as_data_url() {
        let server = MockServer::start().await;
        Mock::given(path("/logo.svg"))
            .respond_with(
                ResponseTemplate::new(200)
                    .insert_header("content-type", "text/plain")
                    .set_body_bytes(b"<svg xmlns=\"http://www.w3.org/2000/svg\"/>".to_vec()),
            )
            .mount(&server)
            .await;
        let Fetched::Logo(url) = fetch(&server.uri()).await else {
            panic!("no logo");
        };
        assert!(url.starts_with("data:image/svg+xml;base64,"));
    }

    #[tokio::test]
    async fn follows_same_host_redirect_then_404_is_no_logo() {
        let server = MockServer::start().await;
        Mock::given(path("/logo.svg"))
            .respond_with(ResponseTemplate::new(302).insert_header("location", "/logo.svg/"))
            .mount(&server)
            .await;
        Mock::given(path("/logo.svg/"))
            .respond_with(ResponseTemplate::new(404))
            .expect(1)
            .mount(&server)
            .await;
        assert_eq!(fetch(&server.uri()).await, Fetched::None);
    }

    #[tokio::test]
    async fn does_not_follow_redirects_to_other_hosts() {
        let server = MockServer::start().await;
        let elsewhere = server.uri().replace("127.0.0.1", "localhost") + "/other.svg";
        Mock::given(path("/logo.svg"))
            .respond_with(ResponseTemplate::new(302).insert_header("location", elsewhere.as_str()))
            .mount(&server)
            .await;
        Mock::given(path("/other.svg"))
            .respond_with(ResponseTemplate::new(200).set_body_string("<svg>"))
            .expect(0)
            .mount(&server)
            .await;
        assert_eq!(fetch(&server.uri()).await, Fetched::None);
    }

    #[tokio::test]
    async fn login_pages_and_server_errors() {
        let server = MockServer::start().await;
        Mock::given(path("/logo.svg"))
            .respond_with(ResponseTemplate::new(200).set_body_string("<!DOCTYPE html><html>"))
            .mount(&server)
            .await;
        assert_eq!(fetch(&server.uri()).await, Fetched::None);

        let down = MockServer::start().await;
        Mock::given(path("/logo.svg"))
            .respond_with(ResponseTemplate::new(503))
            .mount(&down)
            .await;
        assert_eq!(fetch(&down.uri()).await, Fetched::Unreachable);
    }

    #[tokio::test]
    async fn oversized_logo_is_refused() {
        let server = MockServer::start().await;
        let mut big = b"\x89PNG\r\n\x1a\n".to_vec();
        big.resize(MAX_LOGO + 1, 0);
        Mock::given(path("/logo.svg"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(big))
            .mount(&server)
            .await;
        assert_eq!(fetch(&server.uri()).await, Fetched::None);
    }
}
