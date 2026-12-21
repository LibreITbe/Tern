//! "My server" (Settings › Server): connection, features, TLS certificate,
//! storage, and for administrators Stalwart's management view (domains,
//! queue, reports, disk use). All read-only.
//!
//! DNS checks go to a public DNS-over-HTTPS resolver the user picks, and
//! only when the user asks (the resolver learns which domains are looked up).

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use futures_util::StreamExt;
use serde::Serialize;
use tern_core::health::cert::{CertInfo, check_certificate};
use tern_core::health::dns::{
    RecordType, Records, Resolver, parse_doh, parse_wire, valid_name, wire_query,
};
use tern_core::health::mailauth::{check_dkim, check_dmarc, check_mx, check_spf, dkim_selectors};
use tern_core::health::zone::{Match, ZoneRecord, compare, importance, purpose};
use tern_core::health::{Finding, Level};
use tern_jmap::Quota;
use tern_jmap::health::{AdminOverview, SessionFacts, tls_certificate};
use tern_sync::with_db;

use crate::accounts::{AccountService, ConnStatus};
use crate::error::{CommandError, ErrorKind};

/// Features Tern can use, by capability.
const FEATURES: [(&str, &str); 11] = [
    ("mail", "urn:ietf:params:jmap:mail"),
    ("submission", "urn:ietf:params:jmap:submission"),
    ("calendars", "urn:ietf:params:jmap:calendars"),
    ("contacts", "urn:ietf:params:jmap:contacts"),
    ("files", "urn:ietf:params:jmap:filenode"),
    ("sieve", "urn:ietf:params:jmap:sieve"),
    ("vacation", "urn:ietf:params:jmap:vacationresponse"),
    ("quota", "urn:ietf:params:jmap:quota"),
    ("mdn", "urn:ietf:params:jmap:mdn"),
    ("sharing", "urn:ietf:params:jmap:mail:share"),
    ("websocket", "urn:ietf:params:jmap:websocket"),
];

/// Network checks (session, certificate, admin view) are redone after this
/// long, or on "Check again".
const PROBE_EVERY: i64 = 6 * 3600;
const DOH_TIMEOUT: Duration = Duration::from_secs(10);
/// Lookups in flight at once.
const DOH_PARALLEL: usize = 6;
const MAX_DOMAINS: usize = 20;
/// Tried when no DKIM selector is known (each is one more lookup).
const COMMON_SELECTORS: [&str; 6] = ["default", "mail", "dkim", "selector1", "selector2", "s1"];

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Feature {
    id: &'static str,
    available: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HealthReport {
    /// When the network checks ran (Unix seconds).
    checked_at: i64,
    server: String,
    status: ConnStatus,
    last_sync: Option<i64>,
    software: Option<String>,
    features: Vec<Feature>,
    websocket_push: bool,
    /// certNone (plain http), certValid, certExpiresSoon, certExpired, certError…
    tls: Finding,
    certificate: Option<CertInfo>,
    quota: Option<Quota>,
    storage: Option<Finding>,
    /// The account's own mail domain (for the DNS check).
    domain: Option<String>,
    admin: Option<AdminOverview>,
    queue: Option<Finding>,
    /// What needs attention (warnings and problems, worst first): the
    /// account menu shows the first.
    alerts: Vec<Finding>,
}

/// Results of the network checks of one account.
#[derive(Clone)]
struct Probe {
    at: i64,
    facts: Option<SessionFacts>,
    tls: Result<Option<CertInfo>, String>,
    admin: Option<AdminOverview>,
}

fn probes() -> &'static Mutex<HashMap<String, Probe>> {
    static P: OnceLock<Mutex<HashMap<String, Probe>>> = OnceLock::new();
    P.get_or_init(Default::default)
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// The health report of an own account. `refresh`: redo the network checks
/// now (otherwise at most every six hours, or when they ran offline).
pub async fn report(
    svc: &AccountService,
    account: &str,
    refresh: bool,
) -> Result<HealthReport, CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "shared accounts have no server page of their own",
        ));
    }
    let engine = svc.engine(account);
    let cached = probes().lock().unwrap().get(account).cloned();
    let stale = cached
        .as_ref()
        .is_none_or(|p| now() - p.at > PROBE_EVERY || (p.facts.is_none() && engine.is_some()));
    let probe = match cached {
        Some(p) if !refresh && !stale => p,
        _ => {
            let (facts, admin) = match &engine {
                Some(e) => (
                    e.server().session_facts().await.ok(),
                    e.server().admin_overview().await.ok().flatten(),
                ),
                None => (None, None),
            };
            let tls = tls_certificate(&acc.server)
                .await
                .map_err(|e| e.to_string());
            let p = Probe {
                at: now(),
                facts,
                tls,
                admin,
            };
            probes()
                .lock()
                .unwrap()
                .insert(account.to_owned(), p.clone());
            p
        }
    };

    let capabilities = probe
        .facts
        .as_ref()
        .map_or(&acc.capabilities, |f| &f.capabilities);
    let features = FEATURES
        .iter()
        .map(|(id, cap)| Feature {
            id,
            available: capabilities.iter().any(|c| c == cap),
        })
        .collect();
    let (tls, certificate) = match &probe.tls {
        Ok(None) => (Finding::new(Level::Info, "certNone"), None),
        Ok(Some(c)) => (check_certificate(c, now()), Some(c.clone())),
        Err(e) => (
            Finding::new(Level::Problem, "certError").with(e.clone()),
            None,
        ),
    };
    let quota = svc.quota(account).await;
    let storage = quota.map(storage_finding);
    let queue = probe
        .admin
        .as_ref()
        .and_then(|a| a.queue.as_ref())
        .map(queue_finding);
    let status = svc
        .statuses()
        .get(account)
        .cloned()
        .unwrap_or(ConnStatus::Stopped);
    let mut alerts: Vec<Finding> = [Some(&tls), storage.as_ref(), queue.as_ref()]
        .into_iter()
        .flatten()
        .filter(|f| f.level >= Level::Warning)
        // A failed handshake while offline is the connection's problem, shown there.
        .filter(|f| !(f.code == "certError" && status != ConnStatus::Online))
        .cloned()
        .collect();
    alerts.sort_by_key(|f| std::cmp::Reverse(f.level));
    Ok(HealthReport {
        checked_at: probe.at,
        server: acc.server.as_str().to_owned(),
        status,
        last_sync: engine.as_ref().and_then(|e| e.last_synced()),
        software: probe.facts.as_ref().and_then(|f| f.software.clone()),
        websocket_push: probe.facts.as_ref().is_some_and(|f| f.websocket_push),
        features,
        tls,
        certificate,
        quota,
        storage,
        domain: own_domain(svc, account, &acc.username).await,
        admin: probe.admin,
        queue,
        alerts,
    })
}

fn storage_finding(q: Quota) -> Finding {
    let Some(limit) = q.limit.filter(|l| *l > 0) else {
        return Finding::new(Level::Info, "storageNoLimit");
    };
    let share = q.used as f64 / limit as f64;
    let percent = format!("{}", (share * 100.0).round() as u64);
    if share >= 0.95 {
        Finding::new(Level::Problem, "storageFull").with(percent)
    } else if share >= 0.85 {
        Finding::new(Level::Warning, "storageAlmostFull").with(percent)
    } else {
        Finding::new(Level::Ok, "storageOk").with(percent)
    }
}

fn queue_finding(q: &tern_jmap::health::QueueSummary) -> Finding {
    if q.permanent_failures > 0 {
        Finding::new(Level::Warning, "queueBounced").with(q.permanent_failures.to_string())
    } else if q.temporary_failures > 0 {
        Finding::new(Level::Warning, "queueRetrying").with(q.temporary_failures.to_string())
    } else if q.oldest.is_some_and(|t| now() - t > 24 * 3600) {
        Finding::new(Level::Warning, "queueOld").with(q.messages.to_string())
    } else if q.messages > 0 {
        Finding::new(Level::Ok, "queueBusy").with(q.messages.to_string())
    } else {
        Finding::new(Level::Ok, "queueEmpty")
    }
}

/// The domain of the login, or of the first sending address.
async fn own_domain(svc: &AccountService, account: &str, username: &str) -> Option<String> {
    let domain = |a: &str| {
        a.rsplit_once('@')
            .map(|(_, d)| d.trim().to_ascii_lowercase())
            .filter(|d| valid_name(d))
    };
    if let Some(d) = domain(username) {
        return Some(d);
    }
    let key = account.to_owned();
    let ids = with_db(svc.db(), move |s| s.identities(&key)).await.ok()?;
    ids.iter().find_map(|i| domain(&i.email))
}

// --- DNS -------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DnsReport {
    resolver: Resolver,
    checked_at: i64,
    own: Option<OwnDomain>,
    /// Administrators: every domain's expected records against DNS.
    domains: Vec<DomainDns>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OwnDomain {
    domain: String,
    spf: Finding,
    dkim: Finding,
    dmarc: Finding,
    mx: Finding,
    /// DKIM selectors looked up.
    selectors: Vec<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DomainDns {
    name: String,
    records: Vec<RecordCheck>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordCheck {
    name: String,
    rtype: RecordType,
    expected: String,
    live: Vec<String>,
    status: Match,
    level: Level,
    purpose: &'static str,
    error: Option<String>,
}

type Lookups = HashMap<(String, RecordType), Result<Records, String>>;

/// Look the account's domain (and, for administrators, every domain's
/// expected records) up through `resolver`. `selector`: a DKIM selector the
/// user typed.
pub async fn check_dns(
    svc: &AccountService,
    account: &str,
    resolver: Resolver,
    selector: Option<String>,
) -> Result<DnsReport, CommandError> {
    let acc = svc.require(account).await?;
    let engine = svc.engine(account);
    let cached = probes()
        .lock()
        .unwrap()
        .get(account)
        .and_then(|p| p.admin.clone());
    let admin = match cached {
        Some(a) => Some(a),
        None => match &engine {
            Some(e) => e.server().admin_overview().await?,
            None => None,
        },
    };
    let domains: Vec<(String, Vec<ZoneRecord>)> = admin
        .iter()
        .flat_map(|a| &a.domains)
        .filter(|d| valid_name(&d.name))
        .take(MAX_DOMAINS)
        .map(|d| {
            let zone = d
                .zone
                .iter()
                .filter(|r| valid_name(&r.name))
                .cloned()
                .collect();
            (d.name.to_ascii_lowercase(), zone)
        })
        .collect();

    let domain = own_domain(svc, account, &acc.username).await;
    // DKIM selectors: the server's own (admin), seen in mail, typed by the user.
    let mut selectors: Vec<String> = Vec::new();
    if let Some(d) = &domain {
        let suffix = format!("._domainkey.{d}");
        for (_, zone) in &domains {
            for r in zone {
                if let Some(s) = r.name.strip_suffix(&suffix) {
                    selectors.push(s.to_owned());
                }
            }
        }
        if let Some(e) = &engine
            && let Ok(headers) = e.server().recent_dkim_signatures().await
        {
            selectors.extend(dkim_selectors(&headers, d));
        }
    }
    if let Some(s) = selector.map(|s| s.trim().to_ascii_lowercase())
        && !s.is_empty()
    {
        if !valid_name(&s) || s.contains("_domainkey") {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                "not a valid DKIM selector",
            ));
        }
        selectors.push(s);
    }
    let mut seen = std::collections::HashSet::new();
    selectors.retain(|s| seen.insert(s.clone()));
    let known = !selectors.is_empty();
    if !known {
        selectors = COMMON_SELECTORS.iter().map(|s| s.to_string()).collect();
    }

    let mut wanted: Vec<(String, RecordType)> = Vec::new();
    if let Some(d) = &domain {
        wanted.push((d.clone(), RecordType::Txt));
        wanted.push((format!("_dmarc.{d}"), RecordType::Txt));
        wanted.push((d.clone(), RecordType::Mx));
        for s in &selectors {
            wanted.push((format!("{s}._domainkey.{d}"), RecordType::Txt));
        }
    }
    for (_, zone) in &domains {
        wanted.extend(zone.iter().map(|r| (r.name.clone(), r.rtype)));
    }
    wanted.sort_by(|a, b| (&a.0, a.1.code()).cmp(&(&b.0, b.1.code())));
    wanted.dedup();
    let found = lookup_all(resolver, wanted).await?;

    let own = domain.map(|d| {
        let get = |name: &str, t: RecordType| found.get(&(name.to_owned(), t)).cloned();
        let judged = |r: Option<Result<Records, String>>, f: fn(&[String]) -> Finding| match r {
            Some(Ok(records)) => f(&records),
            Some(Err(e)) => Finding::new(Level::Warning, "dnsError").with(e),
            None => Finding::new(Level::Warning, "dnsError"),
        };
        let mut dkim_found = Vec::new();
        let mut dkim_error = None;
        for s in &selectors {
            match get(&format!("{s}._domainkey.{d}"), RecordType::Txt) {
                Some(Ok(r)) => dkim_found.push((s.clone(), r)),
                Some(Err(e)) => dkim_error = Some(e),
                None => {}
            }
        }
        let dkim = match dkim_error {
            Some(e) if dkim_found.is_empty() => Finding::new(Level::Warning, "dnsError").with(e),
            _ => check_dkim(&dkim_found, known),
        };
        OwnDomain {
            spf: judged(get(&d, RecordType::Txt), check_spf),
            dmarc: judged(get(&format!("_dmarc.{d}"), RecordType::Txt), check_dmarc),
            mx: judged(get(&d, RecordType::Mx), check_mx),
            dkim,
            selectors: if known { selectors.clone() } else { Vec::new() },
            domain: d,
        }
    });
    let domains = domains
        .into_iter()
        .map(|(name, zone)| DomainDns {
            name,
            records: zone
                .iter()
                .map(|r| record_check(r, found.get(&(r.name.clone(), r.rtype))))
                .collect(),
        })
        .collect();
    Ok(DnsReport {
        resolver,
        checked_at: now(),
        own,
        domains,
    })
}

fn record_check(r: &ZoneRecord, live: Option<&Result<Records, String>>) -> RecordCheck {
    let (live, error) = match live {
        Some(Ok(l)) => (l.clone(), None),
        Some(Err(e)) => (Vec::new(), Some(e.clone())),
        None => (Vec::new(), Some("DNS lookup failed".to_owned())),
    };
    let status = compare(r, &live);
    RecordCheck {
        name: r.name.clone(),
        rtype: r.rtype,
        expected: r.value.clone(),
        level: match (&error, status) {
            (Some(_), _) => Level::Warning,
            (None, Match::Same) => Level::Ok,
            // A record that is there but differs may be deliberate (e.g. an
            // SPF that also allows another provider).
            (None, Match::Different) => importance(r).min(Level::Warning),
            (None, Match::Missing) => importance(r),
        },
        purpose: purpose(r),
        status,
        live,
        error,
    }
}

async fn lookup_all(
    resolver: Resolver,
    wanted: Vec<(String, RecordType)>,
) -> Result<Lookups, CommandError> {
    let http = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(DOH_TIMEOUT)
        .build()
        .map_err(|e| CommandError::new(ErrorKind::Internal, e.to_string()))?;
    let http = &http;
    Ok(futures_util::stream::iter(wanted)
        .map(|(name, t)| async move {
            let r = lookup(http, resolver, &name, t).await;
            ((name, t), r)
        })
        .buffer_unordered(DOH_PARALLEL)
        .collect()
        .await)
}

/// One DNS-over-HTTPS (JSON) lookup.
pub(crate) async fn lookup(
    http: &reqwest::Client,
    resolver: Resolver,
    name: &str,
    rtype: RecordType,
) -> Result<Records, String> {
    const MAX_ANSWER: usize = 256 * 1024;
    let wire = resolver.wire_format();
    let url = if wire {
        reqwest::Url::parse_with_params(resolver.endpoint(), &[("dns", wire_query(name, rtype))])
    } else {
        reqwest::Url::parse_with_params(
            resolver.endpoint(),
            &[("name", name), ("type", rtype.name())],
        )
    }
    .map_err(|e| e.to_string())?;
    let accept = if wire {
        "application/dns-message"
    } else {
        "application/dns-json"
    };
    let response = http
        .get(url)
        .header("accept", accept)
        .send()
        .await
        .map_err(|e| format!("DNS lookup failed: {e}"))?;
    if !response.status().is_success() {
        return Err(format!(
            "DNS lookup failed: HTTP {}",
            response.status().as_u16()
        ));
    }
    let bytes = response
        .bytes()
        .await
        .map_err(|e| format!("DNS lookup failed: {e}"))?;
    if bytes.len() > MAX_ANSWER {
        return Err("DNS lookup failed: answer too large".into());
    }
    if wire {
        parse_wire(&bytes, rtype)
    } else {
        parse_doh(&bytes, rtype)
    }
}

// --- commands --------------------------------------------------------------------

#[tauri::command]
pub async fn server_health(
    svc: tauri::State<'_, AccountService>,
    account: String,
    refresh: bool,
) -> Result<HealthReport, CommandError> {
    report(&svc, &account, refresh).await
}

/// Only on the user's request: asks the chosen public resolver.
#[tauri::command]
pub async fn check_server_dns(
    svc: tauri::State<'_, AccountService>,
    account: String,
    resolver: Resolver,
    selector: Option<String>,
) -> Result<DnsReport, CommandError> {
    check_dns(&svc, &account, resolver, selector).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn storage_levels() {
        let q = |used, limit| storage_finding(Quota { used, limit });
        assert_eq!(q(10, Some(100)).code, "storageOk");
        assert_eq!(q(90, Some(100)).level, Level::Warning);
        assert_eq!(q(99, Some(100)).code, "storageFull");
        assert_eq!(q(99, None).code, "storageNoLimit");
    }

    #[test]
    fn record_levels() {
        let spf = ZoneRecord {
            name: "example.org".into(),
            rtype: RecordType::Txt,
            value: "v=spf1 mx -all".into(),
        };
        let missing = record_check(&spf, Some(&Ok(vec![])));
        assert_eq!(
            (missing.status, missing.level),
            (Match::Missing, Level::Problem)
        );
        let other = record_check(&spf, Some(&Ok(vec!["v=spf1 include:x -all".into()])));
        assert_eq!(
            (other.status, other.level),
            (Match::Different, Level::Warning)
        );
        let failed = record_check(&spf, Some(&Err("DNS lookup failed: SERVFAIL".into())));
        assert_eq!(failed.level, Level::Warning);
        assert!(failed.error.is_some());
    }

    #[test]
    fn queue_levels() {
        let mut q = tern_jmap::health::QueueSummary::default();
        assert_eq!(queue_finding(&q).code, "queueEmpty");
        q.messages = 2;
        q.oldest = Some(now() - 3 * 24 * 3600);
        assert_eq!(queue_finding(&q).code, "queueOld");
        q.temporary_failures = 1;
        assert_eq!(queue_finding(&q).code, "queueRetrying");
        q.permanent_failures = 1;
        assert_eq!(queue_finding(&q).level, Level::Warning);
    }
}
