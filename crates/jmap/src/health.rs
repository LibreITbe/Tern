//! What the "My server" health page asks the server: the session document,
//! the TLS certificate, DKIM selectors seen in recent mail, and (for
//! administrators) Stalwart's management API (`urn:stalwart:jmap`), read only.
//!
//! Stalwart v1.2 (verified): every user's session lists `urn:stalwart:jmap`,
//! but `x:Domain/*` answers `forbidden` for non-admins, so admin rights are
//! detected by trying `x:Domain/query`.

use serde::Serialize;
use serde_json::{Value, json};
use tern_core::ServerUrl;
use tern_core::health::cert::{CertInfo, parse_certificate};
use tern_core::health::zone::{ZoneRecord, parse_zone};

use crate::error::{JmapError, chain};
use crate::{CAP_CORE, CAP_MAIL, JmapClient, TIMEOUT};

/// Stalwart's management API capability.
pub const CAP_STALWART: &str = "urn:stalwart:jmap";

/// What the session document says about the server.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionFacts {
    /// Session-wide capabilities plus the mail account's own.
    pub capabilities: Vec<String>,
    /// The server software, if it names itself (Stalwart: in the Sieve
    /// capability's `implementation`, whose version number is stale).
    pub software: Option<String>,
    /// Push over WebSocket offered (Tern uses EventSource either way).
    pub websocket_push: bool,
}

/// Parse a session document (`accountId`: the mail account).
pub fn session_facts(session: &Value, account_id: &str) -> SessionFacts {
    let keys = |v: &Value| -> Vec<String> {
        v.as_object()
            .map(|o| o.keys().cloned().collect())
            .unwrap_or_default()
    };
    let mut capabilities = keys(&session["capabilities"]);
    capabilities.extend(keys(
        &session["accounts"][account_id]["accountCapabilities"],
    ));
    capabilities.sort();
    capabilities.dedup();
    let software = session["capabilities"]["urn:ietf:params:jmap:sieve"]["implementation"]
        .as_str()
        .and_then(|s| s.split_whitespace().next())
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    SessionFacts {
        capabilities,
        software,
        websocket_push: session["capabilities"]["urn:ietf:params:jmap:websocket"]["supportsPush"]
            == true,
    }
}

/// Administrator's view of the server (Stalwart's management API).
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AdminOverview {
    pub domains: Vec<AdminDomain>,
    /// None: the server didn't let us read it.
    pub queue: Option<QueueSummary>,
    pub reports: Option<ReportCounts>,
    pub storage: Option<ServerStorage>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AdminDomain {
    pub name: String,
    /// `@type` of `certificateManagement` ("Manual", "Automatic"…).
    pub certificate_management: String,
    pub dns_management: String,
    pub dkim_management: String,
    /// The records Stalwart expects (`dnsZoneFile`).
    pub zone: Vec<ZoneRecord>,
}

/// The outgoing queue (`x:QueuedMessage`), counted per recipient.
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueSummary {
    pub messages: u64,
    pub scheduled: u64,
    pub temporary_failures: u64,
    pub permanent_failures: u64,
    /// Oldest message still queued (Unix seconds).
    pub oldest: Option<i64>,
    /// Recipient domains with failed attempts (no addresses), most retried first.
    pub failing: Vec<QueueFailure>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct QueueFailure {
    pub domain: String,
    pub status: String,
    pub retries: u64,
    /// The server's reason, as far as the status carries one.
    pub reason: Option<String>,
}

/// Reports other servers sent about the domains (received and stored).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ReportCounts {
    pub dmarc: u64,
    pub tls: u64,
    pub arf: u64,
}

/// Disk use of all accounts (`x:Account` `usedDiskQuota`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerStorage {
    pub used: u64,
    pub accounts: u64,
    /// More accounts than were added up.
    pub partial: bool,
}

/// Messages read from the queue for the summary.
const QUEUE_PAGE: u64 = 200;
const MAX_FAILURES: usize = 10;
/// Accounts per page / pages when adding up disk use.
const ACCOUNT_PAGE: u64 = 500;
const ACCOUNT_PAGES: u64 = 20;
/// Recent emails searched for DKIM-Signature headers.
const DKIM_SAMPLE: u64 = 50;

impl JmapClient {
    /// The session document as the server sends it now.
    pub async fn session_facts(&self) -> Result<SessionFacts, JmapError> {
        let session = self.raw_get(self.inner.session_url()).await?;
        Ok(session_facts(&session, &self.mail_account_id))
    }

    /// Stalwart's management view, if this login may read it (None: not an
    /// administrator, or not Stalwart). Parts the login may not read are None.
    pub async fn admin_overview(&self) -> Result<Option<AdminOverview>, JmapError> {
        if self.mail_only {
            return Ok(None);
        }
        let using = [CAP_CORE, CAP_STALWART];
        let domains = match self
            .raw_call(
                &using,
                vec![
                    ("x:Domain/query", json!({})),
                    (
                        "x:Domain/get",
                        json!({
                            "#ids": {"resultOf": "c0", "name": "x:Domain/query", "path": "/ids"},
                            "properties": ["name", "certificateManagement", "dnsManagement",
                                "dkimManagement", "dnsZoneFile"],
                        }),
                    ),
                ],
            )
            .await
        {
            Ok(r) => r[1]["list"]
                .as_array()
                .into_iter()
                .flatten()
                .map(admin_domain)
                .collect(),
            // forbidden (not an admin), unknownMethod (not Stalwart), …
            Err(JmapError::Rejected(_)) => return Ok(None),
            Err(e) => return Err(e),
        };
        Ok(Some(AdminOverview {
            domains,
            queue: optional(self.queue_summary().await)?,
            reports: optional(self.report_counts().await)?,
            storage: optional(self.server_storage().await)?,
        }))
    }

    async fn queue_summary(&self) -> Result<QueueSummary, JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![
                    (
                        "x:QueuedMessage/query",
                        json!({"calculateTotal": true, "limit": QUEUE_PAGE}),
                    ),
                    (
                        "x:QueuedMessage/get",
                        json!({
                            "#ids": {"resultOf": "c0", "name": "x:QueuedMessage/query", "path": "/ids"},
                            "properties": ["createdAt", "recipients"],
                        }),
                    ),
                ],
            )
            .await?;
        Ok(summarize_queue(&r[0], &r[1]))
    }

    async fn report_counts(&self) -> Result<ReportCounts, JmapError> {
        let q = || json!({"calculateTotal": true, "limit": 1});
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![
                    ("x:DmarcExternalReport/query", q()),
                    ("x:TlsExternalReport/query", q()),
                    ("x:ArfExternalReport/query", q()),
                ],
            )
            .await?;
        let total = |v: &Value| v["total"].as_u64().unwrap_or(0);
        Ok(ReportCounts {
            dmarc: total(&r[0]),
            tls: total(&r[1]),
            arf: total(&r[2]),
        })
    }

    async fn server_storage(&self) -> Result<ServerStorage, JmapError> {
        let mut out = ServerStorage {
            used: 0,
            accounts: 0,
            partial: false,
        };
        for page in 0..ACCOUNT_PAGES {
            let r = self
                .raw_call(
                    &[CAP_CORE, CAP_STALWART],
                    vec![
                        (
                            "x:Account/query",
                            json!({"position": page * ACCOUNT_PAGE, "limit": ACCOUNT_PAGE,
                                "calculateTotal": true}),
                        ),
                        (
                            "x:Account/get",
                            // Only the counter: never credentials or settings.
                            json!({
                                "#ids": {"resultOf": "c0", "name": "x:Account/query", "path": "/ids"},
                                "properties": ["usedDiskQuota"],
                            }),
                        ),
                    ],
                )
                .await?;
            let list = r[1]["list"].as_array().cloned().unwrap_or_default();
            out.accounts += list.len() as u64;
            out.used += list
                .iter()
                .filter_map(|a| a["usedDiskQuota"].as_u64())
                .sum::<u64>();
            let total = r[0]["total"].as_u64().unwrap_or(0);
            if list.is_empty() || out.accounts >= total {
                return Ok(out);
            }
        }
        out.partial = true;
        Ok(out)
    }

    /// The `DKIM-Signature` headers of the most recent emails (any folder):
    /// mail from the user's own domain that went through the internet
    /// carries the selectors the server signs with.
    pub async fn recent_dkim_signatures(&self) -> Result<Vec<String>, JmapError> {
        if self.mail_only {
            return Ok(Vec::new());
        }
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_MAIL],
                vec![
                    (
                        "Email/query",
                        json!({"accountId": self.mail_account_id, "limit": DKIM_SAMPLE,
                            "sort": [{"property": "receivedAt", "isAscending": false}]}),
                    ),
                    (
                        "Email/get",
                        json!({
                            "accountId": self.mail_account_id,
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                            "properties": ["header:DKIM-Signature:asText:all"],
                        }),
                    ),
                ],
            )
            .await?;
        Ok(r[1]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .flat_map(|e| {
                e["header:DKIM-Signature:asText:all"]
                    .as_array()
                    .cloned()
                    .unwrap_or_default()
            })
            .filter_map(|h| h.as_str().map(str::to_owned))
            .collect())
    }
}

/// The leaf certificate the server presents (None: plain http, e.g. a local
/// test server). An invalid certificate fails the handshake: that error.
pub async fn tls_certificate(server: &ServerUrl) -> Result<Option<CertInfo>, JmapError> {
    let url = reqwest::Url::parse(server.as_str()).map_err(|e| JmapError::Server(e.to_string()))?;
    if url.scheme() != "https" {
        return Ok(None);
    }
    let http = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(TIMEOUT)
        .tls_info(true)
        .build()
        .map_err(|e| JmapError::Network(chain(&e)))?;
    let target = url
        .join("/.well-known/jmap")
        .map_err(|e| JmapError::Server(e.to_string()))?;
    let response = http
        .head(target)
        .send()
        .await
        .map_err(|e| JmapError::Network(chain(&e)))?;
    let der = response
        .extensions()
        .get::<reqwest::tls::TlsInfo>()
        .and_then(|i| i.peer_certificate())
        .ok_or_else(|| JmapError::Server("the server sent no certificate".into()))?;
    parse_certificate(der)
        .map(Some)
        .ok_or_else(|| JmapError::Server("unreadable certificate".into()))
}

/// A part the login may not read (method error) is None.
fn optional<T>(r: Result<T, JmapError>) -> Result<Option<T>, JmapError> {
    match r {
        Ok(v) => Ok(Some(v)),
        Err(JmapError::Rejected(_)) => Ok(None),
        Err(e) => Err(e),
    }
}

fn type_of(v: &Value) -> String {
    v["@type"].as_str().unwrap_or_default().to_owned()
}

fn admin_domain(d: &Value) -> AdminDomain {
    AdminDomain {
        name: d["name"].as_str().unwrap_or_default().to_owned(),
        certificate_management: type_of(&d["certificateManagement"]),
        dns_management: type_of(&d["dnsManagement"]),
        dkim_management: type_of(&d["dkimManagement"]),
        zone: parse_zone(d["dnsZoneFile"].as_str().unwrap_or_default()),
    }
}

/// Count a queue page (`x:QueuedMessage/query` + `get`). Stalwart v1.2
/// (verified): `recipients` maps each address to `{retryCount, queueName,
/// status: {"@type": "Scheduled" | "Completed" | "TemporaryFailure" |
/// "PermanentFailure", …}}`. Only recipient domains leave this function.
pub fn summarize_queue(query: &Value, get: &Value) -> QueueSummary {
    let list = get["list"].as_array().cloned().unwrap_or_default();
    let mut s = QueueSummary {
        messages: query["total"].as_u64().unwrap_or(list.len() as u64),
        ..Default::default()
    };
    for m in &list {
        if let Some(created) = m["createdAt"].as_str() {
            let t = tern_core::parse_utc(created);
            s.oldest = Some(s.oldest.map_or(t, |o| o.min(t)));
        }
        for (address, r) in m["recipients"].as_object().into_iter().flatten() {
            let status = type_of(&r["status"]);
            match status.as_str() {
                "TemporaryFailure" => s.temporary_failures += 1,
                "PermanentFailure" => s.permanent_failures += 1,
                "Completed" => {}
                _ => s.scheduled += 1,
            }
            let retries = r["retryCount"].as_u64().unwrap_or(0);
            if status.ends_with("Failure") || retries > 0 {
                let domain = address.rsplit_once('@').map_or("", |(_, d)| d);
                s.failing.push(QueueFailure {
                    domain: domain.to_ascii_lowercase(),
                    status,
                    retries,
                    reason: reason(&r["status"]),
                });
            }
        }
    }
    s.failing.sort_by_key(|f| std::cmp::Reverse(f.retries));
    let mut seen = std::collections::HashSet::new();
    s.failing.retain(|f| seen.insert(f.domain.clone()));
    s.failing.truncate(MAX_FAILURES);
    s
}

/// A failure status's explanation: its text fields (not verified against a
/// real failure: the shape of the details isn't documented).
fn reason(status: &Value) -> Option<String> {
    fn texts(v: &Value, out: &mut Vec<String>) {
        match v {
            Value::String(s) => out.push(s.clone()),
            Value::Number(n) => out.push(n.to_string()),
            Value::Object(o) => o
                .iter()
                .filter(|(k, _)| *k != "@type")
                .for_each(|(_, v)| texts(v, out)),
            Value::Array(a) => a.iter().for_each(|v| texts(v, out)),
            _ => {}
        }
    }
    let mut out = Vec::new();
    texts(status, &mut out);
    let text: String = out.join(" ").chars().take(300).collect();
    (!text.is_empty()).then_some(text)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn facts_from_a_stalwart_session() {
        let session = json!({
            "capabilities": {
                "urn:ietf:params:jmap:core": {}, "urn:ietf:params:jmap:mail": {},
                "urn:ietf:params:jmap:sieve": {"implementation": "Stalwart v1.0.0"},
                "urn:ietf:params:jmap:websocket": {"url": "wss://x/jmap/ws", "supportsPush": true}
            },
            "accounts": {"b": {"accountCapabilities": {
                "urn:ietf:params:jmap:mail": {}, "urn:ietf:params:jmap:mail:share": {},
                "urn:stalwart:jmap": {}}}}
        });
        let f = session_facts(&session, "b");
        assert_eq!(f.software.as_deref(), Some("Stalwart"));
        assert!(f.websocket_push);
        assert!(
            f.capabilities
                .contains(&"urn:ietf:params:jmap:mail:share".to_string())
        );
        assert_eq!(
            f.capabilities.iter().filter(|c| *c == CAP_MAIL).count(),
            1,
            "deduplicated"
        );
        let bare = session_facts(&json!({}), "b");
        assert_eq!((bare.software, bare.websocket_push), (None, false));
    }

    #[test]
    fn queue_is_counted_per_recipient_without_addresses() {
        // The scheduled message is a recorded v1.2 answer; the failures are made up.
        let query = json!({"ids": ["q1", "q2"], "total": 2});
        let get = json!({"list": [
            {"id": "q1", "createdAt": "2026-11-26T11:50:18Z", "recipients": {
                "probe@example.invalid": {"retryCount": 0, "queueName": "remote",
                    "status": {"@type": "Scheduled"}}}},
            {"id": "q2", "createdAt": "2026-11-25T08:00:00Z", "recipients": {
                "a@Slow.example": {"retryCount": 4,
                    "status": {"@type": "TemporaryFailure", "reason": "Connection refused"}},
                "b@gone.example": {"retryCount": 1,
                    "status": {"@type": "PermanentFailure", "code": 550}},
                "c@done.example": {"retryCount": 0, "status": {"@type": "Completed"}}}}
        ]});
        let s = summarize_queue(&query, &get);
        assert_eq!(
            (
                s.messages,
                s.scheduled,
                s.temporary_failures,
                s.permanent_failures
            ),
            (2, 1, 1, 1)
        );
        assert_eq!(s.oldest, Some(tern_core::parse_utc("2026-11-25T08:00:00Z")));
        assert_eq!(s.failing.len(), 2);
        assert_eq!(s.failing[0].domain, "slow.example");
        assert_eq!(s.failing[0].reason.as_deref(), Some("Connection refused"));
        assert_eq!(s.failing[1].reason.as_deref(), Some("550"));
        let text = serde_json::to_string(&s).unwrap();
        assert!(!text.contains('@'), "no addresses: {text}");
    }

    #[test]
    fn domains_carry_their_zone() {
        let d = admin_domain(&json!({
            "name": "tern.test",
            "certificateManagement": {"@type": "Manual"},
            "dnsManagement": {"@type": "Manual"},
            "dkimManagement": {"@type": "Automatic", "selectorTemplate": "v{version}"},
            "dnsZoneFile": "tern.test. IN TXT \"v=spf1 mx -all\"\ntern.test. IN MX 10 mail.tern.test.\n"
        }));
        assert_eq!(d.certificate_management, "Manual");
        assert_eq!(d.dkim_management, "Automatic");
        assert_eq!(d.zone.len(), 2);
    }
}
