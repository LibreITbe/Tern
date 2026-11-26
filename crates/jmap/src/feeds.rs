//! Fetching a calendar feed (a subscribed .ics URL). Not JMAP, but the same
//! care as remote images: no cookies, no Referer, short timeouts, a size cap,
//! https only (plain http only to this computer, for tests), and the body
//! must really be iCalendar.

use std::time::Duration;

use crate::JmapError;
use crate::error::chain;

/// Largest feed Tern accepts.
pub const MAX_FEED: usize = 5 * 1024 * 1024;

fn allowed(url: &reqwest::Url) -> bool {
    match url.scheme() {
        "https" => true,
        "http" => matches!(url.host_str(), Some("localhost" | "127.0.0.1" | "[::1]")),
        _ => false,
    }
}

fn refused(msg: &str) -> JmapError {
    JmapError::Rejected(msg.to_owned())
}

/// Download a feed (`url` already checked by `tern_calendar::feed_url`).
/// Errors: `Network` (try again later) or `Rejected` (not a calendar, too
/// big, not allowed).
pub async fn fetch_feed(url: &str) -> Result<Vec<u8>, JmapError> {
    let parsed = reqwest::Url::parse(url).map_err(|_| refused("that address isn't valid"))?;
    if !allowed(&parsed) || !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(refused("use an https:// or webcal:// address"));
    }
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(15))
        .connect_timeout(Duration::from_secs(8))
        // Redirects only to other allowed (https) addresses.
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            if attempt.previous().len() >= 5 || !allowed(attempt.url()) {
                attempt.stop()
            } else {
                attempt.follow()
            }
        }))
        .user_agent("Tern calendar")
        .build()
        .map_err(|e| JmapError::Network(chain(&e)))?;
    let mut resp = client
        .get(parsed)
        .header("accept", "text/calendar, */*;q=0.5")
        .send()
        .await
        .map_err(|e| JmapError::Network(chain(&e)))?;
    let status = resp.status();
    if status.is_redirection() {
        return Err(refused(
            "the calendar address redirects somewhere Tern won't go",
        ));
    }
    if status.as_u16() == 404 || status.as_u16() == 410 {
        return Err(refused("there's no calendar at that address (any more)"));
    }
    if !status.is_success() {
        return Err(JmapError::Network(format!(
            "the calendar's server answered: {status}"
        )));
    }
    if resp.content_length().is_some_and(|l| l as usize > MAX_FEED) {
        return Err(refused("that calendar is too big (more than 5 MB)"));
    }
    let mut data = Vec::new();
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|e| JmapError::Network(chain(&e)))?
    {
        if data.len() + chunk.len() > MAX_FEED {
            return Err(refused("that calendar is too big (more than 5 MB)"));
        }
        data.extend_from_slice(&chunk);
    }
    // Whatever the Content-Type says, the body must be iCalendar.
    let head = String::from_utf8_lossy(&data[..data.len().min(1024)]).into_owned();
    let starts = head
        .trim_start_matches('\u{feff}')
        .trim_start()
        .get(..15)
        .is_some_and(|s| s.eq_ignore_ascii_case("BEGIN:VCALENDAR"));
    if !starts {
        return Err(refused("that address doesn't give a calendar (iCalendar)"));
    }
    Ok(data)
}

#[cfg(test)]
mod tests {
    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    use super::*;

    const ICS: &str = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nEND:VCALENDAR\r\n";

    #[tokio::test]
    async fn fetches_icalendar_and_refuses_everything_else() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/ok.ics"))
            .respond_with(ResponseTemplate::new(200).set_body_string(ICS))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/html"))
            .respond_with(ResponseTemplate::new(200).set_body_string("<html>BEGIN:VCALENDAR"))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/big.ics"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_string(format!("{ICS}{}", "x".repeat(MAX_FEED))),
            )
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/gone"))
            .respond_with(ResponseTemplate::new(404))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/away"))
            .respond_with(
                ResponseTemplate::new(302).insert_header("location", "http://example.com/x.ics"),
            )
            .mount(&server)
            .await;
        let base = server.uri(); // http://127.0.0.1:port
        assert_eq!(
            fetch_feed(&format!("{base}/ok.ics")).await.unwrap(),
            ICS.as_bytes()
        );
        for p in ["/html", "/big.ics", "/gone", "/away"] {
            assert!(
                matches!(
                    fetch_feed(&format!("{base}{p}")).await,
                    Err(JmapError::Rejected(_))
                ),
                "{p}"
            );
        }
        assert!(matches!(
            fetch_feed("http://example.com/x.ics").await,
            Err(JmapError::Rejected(_))
        ));
        assert!(matches!(
            fetch_feed("file:///etc/passwd").await,
            Err(JmapError::Rejected(_))
        ));
    }
}
