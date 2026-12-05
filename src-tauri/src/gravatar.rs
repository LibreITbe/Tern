//! Opt-in Gravatar profile pictures (`Settings::gravatar`, off by default).
//!
//! Privacy: asking Gravatar tells it which addresses this computer writes to,
//! so only people the user has written to or has as contacts are looked up,
//! never arbitrary senders (that would report every newsletter and spam
//! opened). Contact photos win (the UI doesn't ask for contacts with a photo).
//! Pictures are fetched in Rust like remote images (no cookies or referer,
//! short timeouts, size cap, raster sniffed) and reach the UI as `data:` URLs.
//! Answers (404 included) are cached for a week; turning the setting off
//! clears the cache.

use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use futures_util::{StreamExt, stream};
use tern_store::CachedAvatar;
use tern_sync::{Db, with_db};
use tokio::sync::Semaphore;

use crate::accounts::{AccountService, AppEvent, EventSink};
use crate::error::CommandError;

const BASE_URL: &str = "https://gravatar.com/avatar/";
const MAX_BYTES: usize = 1024 * 1024;
const PARALLEL: usize = 4;
/// After a network failure, don't ask again for this long (seconds).
const RETRY_AFTER_FAILURE: i64 = 600;

/// At most `PARALLEL` requests to Gravatar at once, across all lookups.
static LIMIT: Semaphore = Semaphore::const_new(PARALLEL);

#[derive(Default)]
struct Pending {
    in_flight: HashSet<String>,
    failed: HashMap<String, i64>,
}

fn pending() -> &'static Mutex<Pending> {
    static P: OnceLock<Mutex<Pending>> = OnceLock::new();
    P.get_or_init(Default::default)
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

/// Gravatar's key for an address: hex SHA-256 of the trimmed, lower-cased address.
pub fn hash(address: &str) -> String {
    let digest = ring::digest::digest(
        &ring::digest::SHA256,
        address.trim().to_lowercase().as_bytes(),
    );
    digest.as_ref().iter().map(|b| format!("{b:02x}")).collect()
}

fn client() -> Option<reqwest::Client> {
    // No cookie store, no Referer (reqwest sends neither by default); redirects
    // only to https.
    reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .connect_timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::custom(|a| {
            if a.previous().len() < 3 && a.url().scheme() == "https" {
                a.follow()
            } else {
                a.stop()
            }
        }))
        .build()
        .ok()
}

#[derive(Debug, PartialEq)]
enum Fetched {
    Image(&'static str, Vec<u8>),
    /// No (usable) picture: remembered.
    Missing,
    /// Network or server trouble: not remembered.
    Failed,
}

async fn fetch(client: &reqwest::Client, base: &str, hash: &str) -> Fetched {
    let _permit = LIMIT.acquire().await;
    let Ok(mut resp) = client.get(format!("{base}{hash}?s=128&d=404")).send().await else {
        return Fetched::Failed;
    };
    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Fetched::Missing;
    }
    if !resp.status().is_success() {
        return Fetched::Failed;
    }
    if resp
        .content_length()
        .is_some_and(|l| l as usize > MAX_BYTES)
    {
        return Fetched::Missing;
    }
    let mut data = Vec::new();
    loop {
        match resp.chunk().await {
            Ok(Some(chunk)) => {
                if data.len() + chunk.len() > MAX_BYTES {
                    return Fetched::Missing;
                }
                data.extend_from_slice(&chunk);
            }
            Ok(None) => break,
            Err(_) => return Fetched::Failed,
        }
    }
    match crate::remote::sniff_image(&data) {
        Some(mime) => Fetched::Image(mime, data),
        None => Fetched::Missing,
    }
}

fn data_url(c: &CachedAvatar) -> Option<String> {
    let (mime, data) = c.image.as_ref()?;
    crate::remote::sniff_image(data)?;
    Some(tern_render::data_url(mime, data))
}

/// The cached Gravatar picture of one address (raster bytes), only while the setting
/// is on and the address is eligible; nothing is fetched. For notifications.
#[cfg(target_os = "linux")]
pub async fn cached_bytes(svc: &AccountService, address: &str) -> Option<Vec<u8>> {
    let a = address.to_lowercase();
    let c = with_db(svc.db(), move |s| {
        if !s.settings()?.gravatar || s.gravatar_eligible(std::slice::from_ref(&a))?.is_empty() {
            return Ok(None);
        }
        Ok(s.gravatars(&[hash(&a)])?.into_values().next())
    })
    .await
    .ok()??;
    let (_, data) = c.image?;
    crate::remote::sniff_image(&data).map(|_| data)
}

/// Gravatar pictures for these addresses (lower-cased address → `data:` URL)
/// from the cache. Eligible addresses never asked, or asked over a week ago,
/// are fetched in the background; `AvatarsChanged` is sent if that found new
/// pictures. Nothing at all while the setting is off.
pub async fn lookup(
    svc: &AccountService,
    addresses: Vec<String>,
) -> Result<HashMap<String, String>, CommandError> {
    let found = with_db(svc.db(), move |s| {
        if !s.settings()?.gravatar {
            return Ok(Vec::new());
        }
        let eligible = s.gravatar_eligible(&addresses)?;
        let hashes: Vec<String> = eligible.iter().map(|a| hash(a)).collect();
        let cache = s.gravatars(&hashes)?;
        Ok(eligible
            .into_iter()
            .zip(hashes)
            .map(|(a, h)| {
                let c = cache.get(&h).cloned();
                (a, h, c)
            })
            .collect())
    })
    .await?;

    let now = now();
    let mut out = HashMap::new();
    let mut to_fetch = Vec::new();
    let mut had_picture = HashSet::new();
    {
        let mut p = pending().lock().unwrap_or_else(|e| e.into_inner());
        p.failed.retain(|_, at| now - *at < RETRY_AFTER_FAILURE);
        for (address, h, cached) in found {
            if let Some(url) = cached.as_ref().and_then(data_url) {
                out.insert(address, url);
                had_picture.insert(h.clone());
            }
            let fresh = cached.as_ref().is_some_and(|c| c.is_fresh(now));
            if !fresh && !p.failed.contains_key(&h) && p.in_flight.insert(h.clone()) {
                to_fetch.push(h);
            }
        }
    }
    if !to_fetch.is_empty() {
        let db = svc.db().clone();
        let events = svc.event_sink();
        tokio::spawn(async move {
            refresh(&db, BASE_URL, to_fetch, &had_picture, Some(&events)).await;
        });
    }
    Ok(out)
}

/// Ask Gravatar about these hashes and cache the answers (unless the setting
/// was turned off meanwhile). True if a picture appeared or went away.
async fn refresh(
    db: &Db,
    base: &str,
    hashes: Vec<String>,
    had_picture: &HashSet<String>,
    events: Option<&EventSink>,
) -> bool {
    let results: Vec<(String, Fetched)> = match client() {
        Some(client) => {
            stream::iter(hashes.clone())
                .map(|h| {
                    let client = client.clone();
                    async move {
                        let f = fetch(&client, base, &h).await;
                        (h, f)
                    }
                })
                .buffer_unordered(PARALLEL)
                .collect()
                .await
        }
        None => hashes
            .iter()
            .map(|h| (h.clone(), Fetched::Failed))
            .collect(),
    };
    let now = now();
    {
        let mut p = pending().lock().unwrap_or_else(|e| e.into_inner());
        for (h, f) in &results {
            p.in_flight.remove(h);
            if *f == Fetched::Failed {
                p.failed.insert(h.clone(), now);
            }
        }
    }
    let changed = results.iter().any(|(h, f)| match f {
        Fetched::Image(..) => true,
        Fetched::Missing => had_picture.contains(h),
        Fetched::Failed => false,
    });
    let stored = with_db(db, move |s| {
        if !s.settings()?.gravatar {
            return Ok(false);
        }
        for (h, f) in &results {
            match f {
                Fetched::Image(mime, data) => s.put_gravatar(h, now, Some((mime, data)))?,
                Fetched::Missing => s.put_gravatar(h, now, None)?,
                Fetched::Failed => {}
            }
        }
        Ok(true)
    })
    .await
    .unwrap_or(false);
    let changed = stored && changed;
    if changed && let Some(events) = events {
        events(AppEvent::AvatarsChanged);
    }
    changed
}

/// The setting was turned off: forget recent failures too.
pub fn forget_failures() {
    let mut p = pending().lock().unwrap_or_else(|e| e.into_inner());
    p.failed.clear();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use tern_core::Settings;
    use tern_store::Store;
    use wiremock::matchers::{method, path, query_param};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    const PNG: &[u8] = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR";

    #[test]
    fn hashes_like_gravatar() {
        // Gravatar's documented example.
        assert_eq!(
            hash(" MyEmailAddress@example.com "),
            "84059b07d4be67b806386c0aad8070a23f18836bbaae342275dc0a83414c32ee"
        );
    }

    fn db(gravatar: bool) -> Db {
        let s = Store::open_in_memory().unwrap();
        s.save_settings(&Settings {
            gravatar,
            ..Settings::default()
        })
        .unwrap();
        Arc::new(std::sync::Mutex::new(s))
    }

    async fn cached(db: &Db, h: &str) -> Option<CachedAvatar> {
        let h = h.to_owned();
        with_db(db, move |s| {
            Ok(s.gravatars(std::slice::from_ref(&h))?.remove(&h))
        })
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn picture_becomes_data_url_and_404_is_remembered() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/avatar/aaa"))
            .and(query_param("d", "404"))
            .and(query_param("s", "128"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(PNG))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/avatar/bbb"))
            .respond_with(ResponseTemplate::new(404))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/avatar/ccc"))
            .respond_with(ResponseTemplate::new(200).set_body_string("<svg></svg>"))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/avatar/ddd"))
            .respond_with(ResponseTemplate::new(503))
            .mount(&server)
            .await;
        let base = format!("{}/avatar/", server.uri());
        let db = db(true);
        let hashes = ["aaa", "bbb", "ccc", "ddd"].map(String::from).to_vec();
        assert!(refresh(&db, &base, hashes, &HashSet::new(), None).await);

        let a = cached(&db, "aaa").await.unwrap();
        assert_eq!(
            data_url(&a).unwrap(),
            tern_render::data_url("image/png", PNG)
        );
        let b = cached(&db, "bbb").await.unwrap();
        assert_eq!(b.image, None, "404: negative entry");
        assert_eq!(cached(&db, "ccc").await.unwrap().image, None, "not raster");
        assert!(cached(&db, "ddd").await.is_none(), "failures aren't cached");

        // Only a 404 for an address without a picture before: nothing changed.
        assert!(!refresh(&db, &base, vec!["bbb".into()], &HashSet::new(), None).await);
        forget_failures();
    }

    #[tokio::test]
    async fn nothing_is_stored_once_the_setting_is_off() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(PNG))
            .mount(&server)
            .await;
        let base = format!("{}/avatar/", server.uri());
        let db = db(false);
        assert!(!refresh(&db, &base, vec!["eee".into()], &HashSet::new(), None).await);
        assert!(cached(&db, "eee").await.is_none());
    }
}
