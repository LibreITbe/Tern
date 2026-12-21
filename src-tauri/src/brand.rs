//! Opt-in brand logos (BIMI, `Settings::brand_logos`, off by default).
//!
//! A logo is shown only for mail whose DMARC check passed for its From domain
//! (`EmailSummary::brand`, from the server's `Authentication-Results`), and only
//! when that domain (or its organisational domain) enforces DMARC, publishes a
//! `v=BIMI1` record with a certificate, and the certificate is a valid mark
//! certificate for the domain (`tern_smime::vmc`). The logo is the SVG inside
//! the certificate; it reaches the UI as a `data:` URL for an `<img>` (no
//! scripts, no outside loads there).
//!
//! Privacy: the DNS questions go to Quad9 (DNS over HTTPS) and the certificate
//! is fetched from the domain's own server, so both learn that this computer
//! gets mail from the domain. Lookups run in the background when a list shows
//! the mail (never tied to opening it), once a week per domain.

use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use tern_core::health::dns::{RecordType, Resolver, valid_name};
use tern_sync::{Db, with_db};
use tokio::sync::Semaphore;

use crate::accounts::{AccountService, AppEvent, EventSink};
use crate::error::CommandError;

/// Found logos and "no logo" answers are kept this long (seconds).
const MAX_AGE: i64 = 7 * 24 * 3600;
/// After a network failure, don't ask again for this long (seconds).
const RETRY_AFTER_FAILURE: i64 = 3600;
const MAX_CERT_BYTES: usize = 256 * 1024;
const RESOLVER: Resolver = Resolver::Quad9;

static LIMIT: Semaphore = Semaphore::const_new(2);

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

fn data_url(svg: &[u8]) -> String {
    tern_render::data_url("image/svg+xml", svg)
}

/// Logos for these From domains (domain → `data:` URL) from the cache; domains
/// never looked up, or over a week ago, are looked up in the background
/// (`AvatarsChanged` follows when a logo appeared or went away). Nothing while
/// the setting is off.
pub async fn lookup(
    svc: &AccountService,
    domains: Vec<String>,
) -> Result<HashMap<String, String>, CommandError> {
    let mut wanted: Vec<String> = domains
        .iter()
        .map(|d| d.trim().trim_end_matches('.').to_ascii_lowercase())
        .filter(|d| d.contains('.') && valid_name(d))
        .collect();
    wanted.sort();
    wanted.dedup();
    let asked = wanted.clone();
    let cache = with_db(svc.db(), move |s| {
        if !s.settings()?.brand_logos {
            return Ok(None);
        }
        Ok(Some(s.brand_logos(&asked)?))
    })
    .await?;
    let Some(cache) = cache else {
        return Ok(HashMap::new());
    };
    let now = now();
    let mut out = HashMap::new();
    let mut to_fetch = Vec::new();
    let mut had_logo = HashSet::new();
    {
        let mut p = pending().lock().unwrap_or_else(|e| e.into_inner());
        p.failed.retain(|_, at| now - *at < RETRY_AFTER_FAILURE);
        for d in wanted {
            let cached = cache.get(&d);
            if let Some(svg) = cached.and_then(|c| c.svg.as_deref()) {
                out.insert(d.clone(), data_url(svg));
                had_logo.insert(d.clone());
            }
            let fresh = cached.is_some_and(|c| now - c.checked_at < MAX_AGE);
            if !fresh && !p.failed.contains_key(&d) && p.in_flight.insert(d.clone()) {
                to_fetch.push(d);
            }
        }
    }
    if !to_fetch.is_empty() {
        let db = svc.db().clone();
        let events = svc.event_sink();
        tokio::spawn(async move {
            refresh(&db, to_fetch, &had_logo, &events).await;
        });
    }
    Ok(out)
}

#[derive(Debug, PartialEq)]
enum Found {
    Logo(Vec<u8>),
    /// No (usable) logo: remembered.
    Missing,
    /// DNS or network trouble: not remembered.
    Failed,
}

async fn refresh(db: &Db, domains: Vec<String>, had_logo: &HashSet<String>, events: &EventSink) {
    let Some(http) = client() else {
        return;
    };
    let mut results = Vec::new();
    for d in domains {
        let found = {
            let _permit = LIMIT.acquire().await;
            find(&http, &d).await
        };
        results.push((d, found));
    }
    let now = now();
    {
        let mut p = pending().lock().unwrap_or_else(|e| e.into_inner());
        for (d, f) in &results {
            p.in_flight.remove(d);
            if *f == Found::Failed {
                p.failed.insert(d.clone(), now);
            }
        }
    }
    let changed = results.iter().any(|(d, f)| match f {
        Found::Logo(_) => true,
        Found::Missing => had_logo.contains(d),
        Found::Failed => false,
    });
    let stored = with_db(db, move |s| {
        if !s.settings()?.brand_logos {
            return Ok(false);
        }
        for (d, f) in &results {
            match f {
                Found::Logo(svg) => s.put_brand_logo(d, Some(svg), now)?,
                Found::Missing => s.put_brand_logo(d, None, now)?,
                Found::Failed => {}
            }
        }
        Ok(true)
    })
    .await
    .unwrap_or(false);
    if stored && changed {
        events(AppEvent::AvatarsChanged);
    }
}

fn client() -> Option<reqwest::Client> {
    // No cookies, no Referer; redirects only to https.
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

async fn txt(http: &reqwest::Client, name: &str) -> Result<Vec<String>, ()> {
    crate::health::lookup(http, RESOLVER, name, RecordType::Txt)
        .await
        .map_err(|_| ())
}

/// The whole check for one From domain.
async fn find(http: &reqwest::Client, domain: &str) -> Found {
    let org = tern_render::registrable_domain(domain);
    let sub = org != domain;

    // DMARC must be enforced (the domain's own policy, else the organisation's
    // policy for subdomains).
    let Ok(mut dmarc) = txt(http, &format!("_dmarc.{domain}")).await else {
        return Found::Failed;
    };
    let mut from_org = false;
    if dmarc
        .iter()
        .all(|t| !t.trim_start().to_ascii_lowercase().starts_with("v=dmarc1"))
        && sub
    {
        let Ok(o) = txt(http, &format!("_dmarc.{org}")).await else {
            return Found::Failed;
        };
        dmarc = o;
        from_org = true;
    }
    if !tern_smime::vmc::dmarc_enforced(&dmarc, from_org) {
        return Found::Missing;
    }

    // The BIMI record: the domain's own, else the organisational domain's.
    let Ok(own) = txt(http, &format!("default._bimi.{domain}")).await else {
        return Found::Failed;
    };
    let mut record = tern_smime::vmc::bimi_record(&own);
    if record.is_none() && sub {
        let Ok(o) = txt(http, &format!("default._bimi.{org}")).await else {
            return Found::Failed;
        };
        record = tern_smime::vmc::bimi_record(&o);
    }
    let Some(url) = record.and_then(|r| r.authority) else {
        return Found::Missing;
    };
    let pem = match fetch_cert(http, &url).await {
        Ok(Some(p)) => p,
        Ok(None) => return Found::Missing,
        Err(()) => return Found::Failed,
    };
    match tern_smime::vmc::verify_vmc(&pem, domain, &org, now()) {
        Ok(svg) => Found::Logo(svg),
        Err(_) => Found::Missing,
    }
}

/// The certificate file; `Ok(None)` when the server says it isn't there or it's too big.
async fn fetch_cert(http: &reqwest::Client, url: &str) -> Result<Option<Vec<u8>>, ()> {
    let Ok(parsed) = reqwest::Url::parse(url) else {
        return Ok(None);
    };
    if parsed.scheme() != "https" {
        return Ok(None);
    }
    let mut resp = http.get(parsed).send().await.map_err(|_| ())?;
    let status = resp.status();
    if status.is_server_error() {
        return Err(());
    }
    if !status.is_success() {
        return Ok(None);
    }
    if resp
        .content_length()
        .is_some_and(|l| l as usize > MAX_CERT_BYTES)
    {
        return Ok(None);
    }
    let mut data = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(|_| ())? {
        if data.len() + chunk.len() > MAX_CERT_BYTES {
            return Ok(None);
        }
        data.extend_from_slice(&chunk);
    }
    Ok(Some(data))
}

/// The setting was turned off: forget recent failures too.
pub fn forget_failures() {
    let mut p = pending().lock().unwrap_or_else(|e| e.into_inner());
    p.failed.clear();
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Real lookups over the internet (Quad9, the companies' servers).
    #[tokio::test]
    #[ignore]
    async fn finds_real_logos() {
        let http = client().unwrap();
        assert!(matches!(find(&http, "paypal.com").await, Found::Logo(_)));
        // A subdomain uses the organisation's record and certificate.
        assert!(matches!(
            find(&http, "mail.paypal.com").await,
            Found::Logo(_)
        ));
        // BIMI record without a certificate.
        assert_eq!(find(&http, "google.com").await, Found::Missing);
        assert_eq!(find(&http, "example.com").await, Found::Missing);
    }
}
