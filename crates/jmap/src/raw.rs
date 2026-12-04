//! Raw JMAP method calls, for capabilities `jmap-client` doesn't model.
//! Uses the client's session (API URL) and auth headers, the same request
//! limiter and timeout, and never follows redirects.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::JmapClient;
use crate::error::{JmapError, chain};

const CORE: &str = "urn:ietf:params:jmap:core";
const QUOTA: &str = "urn:ietf:params:jmap:quota";
/// What the account's byte quota covers (Stalwart: mail, files, calendars, contacts).
const QUOTA_KINDS: [&str; 4] = [
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:filenode",
    "urn:ietf:params:jmap:calendars",
    "urn:ietf:params:jmap:contacts",
];

/// Storage use of the account (RFC 9425, the account-wide byte quota).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Quota {
    pub used: u64,
    /// None: the server sets no limit, and `used` is Tern's estimate
    /// (mail + files, see [`JmapClient::mail_size`]).
    pub limit: Option<u64>,
}

/// Emails per `Email/query` page when adding up mail sizes (capped by the
/// session's `maxObjectsInGet`; Stalwart: 500).
const SIZE_PAGE: u64 = 1000;
/// Query + get pairs per request (capped by `maxCallsInRequest`; Stalwart: 16).
const SIZE_PAGES_PER_REQUEST: u64 = 4;
/// Stop adding up after this many emails (an estimate, not an audit).
const SIZE_MAX_EMAILS: u64 = 2_000_000;

impl JmapClient {
    /// Send method calls (name, arguments) in one request; returns each
    /// response's arguments in order. A method-level `error` response becomes
    /// [`JmapError::Rejected`] with the server's type and description.
    pub async fn raw_call(
        &self,
        using: &[&str],
        calls: Vec<(&str, Value)>,
    ) -> Result<Vec<Value>, JmapError> {
        let body = json!({
            "using": using,
            "methodCalls": calls
                .iter()
                .enumerate()
                .map(|(i, (name, args))| json!([name, args, format!("c{i}")]))
                .collect::<Vec<_>>(),
        });
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(self.inner.timeout())
            .default_headers(self.inner.headers().clone())
            .build()
            .map_err(|e| JmapError::Network(chain(&e)))?;
        let api_url = self.inner.session().api_url().to_owned();
        let _permit = self.permit().await;
        let response = http
            .post(api_url)
            .header("content-type", "application/json")
            .body(body.to_string())
            .send()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        let status = response.status();
        let bytes = response
            .bytes()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        if !status.is_success() {
            return Err(JmapError::from_status(
                status.as_u16(),
                &String::from_utf8_lossy(&bytes),
            ));
        }
        parse_responses(&bytes, calls.len())
    }

    /// GET a JSON document from the server (same auth, limiter and timeout).
    pub(crate) async fn raw_get(&self, url: &str) -> Result<Value, JmapError> {
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(self.inner.timeout())
            .default_headers(self.inner.headers().clone())
            .build()
            .map_err(|e| JmapError::Network(chain(&e)))?;
        let _permit = self.permit().await;
        let mut response = http
            .get(url)
            .send()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        // `/.well-known/jmap` redirects to the session: follow once, same host only.
        if response.status().is_redirection() {
            let base = reqwest::Url::parse(url).map_err(|e| JmapError::Server(e.to_string()))?;
            let next = response
                .headers()
                .get(reqwest::header::LOCATION)
                .and_then(|l| l.to_str().ok())
                .and_then(|l| base.join(l).ok())
                .filter(|n| n.host_str() == base.host_str() && n.port() == base.port())
                .ok_or_else(|| JmapError::Server("unexpected redirect".into()))?;
            response = http
                .get(next)
                .send()
                .await
                .map_err(|e| JmapError::Network(chain(&e)))?;
        }
        let status = response.status();
        let bytes = response
            .bytes()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        if !status.is_success() {
            return Err(JmapError::from_status(
                status.as_u16(),
                &String::from_utf8_lossy(&bytes),
            ));
        }
        serde_json::from_slice(&bytes).map_err(|e| JmapError::Server(e.to_string()))
    }

    /// The account's storage quota, if the server sets one (None: unlimited,
    /// or the server doesn't support quotas).
    pub async fn quota(&self) -> Result<Option<Quota>, JmapError> {
        if self.mail_only || !self.inner.session().has_capability(QUOTA) {
            return Ok(None);
        }
        // Stalwart v1.2.3 (verified) lists only the quotas of the data types whose
        // capabilities are in `using` (with just core + quota: none at all), so name
        // every kind the account quota covers that the server offers.
        let session = self.inner.session();
        let mut using = vec![CORE, QUOTA];
        using.extend(
            QUOTA_KINDS
                .into_iter()
                .filter(|c| session.has_capability(c)),
        );
        let args = json!({ "accountId": self.mail_account_id, "ids": null });
        let mut out = self.raw_call(&using, vec![("Quota/get", args)]).await?;
        Ok(pick_quota(&out.remove(0)))
    }

    /// The total size of all mail in the account (bytes, as the server counts
    /// `size`): every email, paged `Email/query` + `Email/get` of `size` via a
    /// back-reference, several pages per request. None for shared accounts.
    /// For "used" when the server sets no quota (Stalwart's `Quota/get` then
    /// returns an empty list).
    pub async fn mail_size(&self) -> Result<Option<u64>, JmapError> {
        if self.mail_only {
            return Ok(None);
        }
        let (max_get, max_calls) = match self
            .inner
            .session()
            .capability(jmap_client::URI::Core.as_ref())
        {
            Some(jmap_client::core::session::Capabilities::Core(core)) => (
                core.max_objects_in_get() as u64,
                core.max_calls_in_request() as u64,
            ),
            _ => (SIZE_PAGE, 2),
        };
        let mut walk = SizeWalk::new(SIZE_PAGE.min(max_get).max(1));
        let per_request = SIZE_PAGES_PER_REQUEST.min(max_calls / 2).max(1);
        while !walk.done && walk.covered < SIZE_MAX_EMAILS {
            let mut calls = Vec::new();
            for k in 0..per_request {
                calls.push((
                    "Email/query",
                    json!({
                        "accountId": self.mail_account_id,
                        "position": walk.covered + k * walk.page,
                        "limit": walk.page,
                        "calculateTotal": true,
                    }),
                ));
                calls.push((
                    "Email/get",
                    json!({
                        "accountId": self.mail_account_id,
                        "#ids": {"resultOf": format!("c{}", 2 * k), "name": "Email/query", "path": "/ids"},
                        "properties": ["size"],
                    }),
                ));
            }
            let out = self.raw_call(&[CORE, crate::CAP_MAIL], calls).await?;
            walk.add(&out);
        }
        Ok(Some(walk.bytes))
    }
}

/// Progress of [`JmapClient::mail_size`]: emails counted so far, their bytes.
#[derive(Debug, PartialEq)]
struct SizeWalk {
    covered: u64,
    bytes: u64,
    page: u64,
    done: bool,
}

impl SizeWalk {
    fn new(page: u64) -> Self {
        Self {
            covered: 0,
            bytes: 0,
            page,
            done: false,
        }
    }

    /// Add one request's responses (query, get, query, get, …), pages
    /// starting at `covered`, `covered + page`, … A short page ends the walk,
    /// unless the query's `total` says there's more (the server capped the
    /// page size): then continue from there with that smaller page, and drop
    /// the later pages of this request (they started at the wrong positions).
    fn add(&mut self, responses: &[Value]) {
        for pair in responses.chunks(2) {
            let [query, get] = pair else { break };
            let n = query["ids"].as_array().map_or(0, Vec::len) as u64;
            self.bytes += get["list"]
                .as_array()
                .map_or(0, |l| l.iter().filter_map(|e| e["size"].as_u64()).sum());
            self.covered += n;
            if n < self.page {
                let more = query["total"].as_u64().is_some_and(|t| t > self.covered);
                if n == 0 || !more {
                    self.done = true;
                } else {
                    self.page = n;
                }
                return;
            }
        }
    }
}

fn parse_responses(bytes: &[u8], expected: usize) -> Result<Vec<Value>, JmapError> {
    let value: Value = serde_json::from_slice(bytes)
        .map_err(|e| JmapError::Server(format!("invalid response: {e}")))?;
    let responses = value["methodResponses"]
        .as_array()
        .ok_or_else(|| JmapError::Server("response without methodResponses".into()))?;
    let mut out = Vec::with_capacity(expected);
    let mut seen: Vec<&str> = Vec::with_capacity(expected);
    for r in responses {
        let (name, args) = (r[0].as_str().unwrap_or_default(), r[1].clone());
        // Implicit responses (e.g. the Email/set of `onSuccessUpdateEmail`)
        // repeat their call's id after the call's own response: keep one per call.
        let call_id = r[2].as_str().unwrap_or_default();
        if seen.contains(&call_id) && name != "error" {
            continue;
        }
        seen.push(call_id);
        if name == "error" {
            let kind = args["type"].as_str().unwrap_or("error");
            return Err(JmapError::Rejected(match args["description"].as_str() {
                Some(d) => format!("{kind}: {d}"),
                None => kind.to_owned(),
            }));
        }
        out.push(args);
    }
    if out.len() != expected {
        return Err(JmapError::Server(format!(
            "expected {expected} method responses, got {}",
            out.len()
        )));
    }
    Ok(out)
}

/// The account-wide byte quota from a `Quota/get` response (the smallest
/// one if there are several; a soft limit counts when there's no hard one).
fn pick_quota(get: &Value) -> Option<Quota> {
    get["list"]
        .as_array()?
        .iter()
        .filter(|q| q["resourceType"] == "octets" && q["scope"] == "account")
        .filter_map(|q| {
            let limit = q["hardLimit"]
                .as_u64()
                .or_else(|| q["softLimit"].as_u64())?;
            Some(Quota {
                used: q["used"].as_u64().unwrap_or(0),
                limit: Some(limit),
            })
        })
        .min_by_key(|q| q.limit)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_the_account_byte_quota() {
        let get = json!({"list": [
            {"resourceType": "count", "scope": "account", "used": 3, "hardLimit": 100},
            {"resourceType": "octets", "scope": "domain", "used": 9, "hardLimit": 10},
            {"resourceType": "octets", "scope": "account", "used": 3158, "hardLimit": 50000000},
            {"resourceType": "octets", "scope": "account", "used": 3158, "softLimit": 40000000, "hardLimit": null},
        ]});
        assert_eq!(
            pick_quota(&get),
            Some(Quota {
                used: 3158,
                limit: Some(40_000_000)
            })
        );
        assert_eq!(pick_quota(&json!({"list": []})), None, "no limit set");
    }

    fn page(ids: usize, total: u64, size: u64) -> [Value; 2] {
        let ids: Vec<String> = (0..ids).map(|i| format!("e{i}")).collect();
        let list: Vec<Value> = ids
            .iter()
            .map(|id| json!({"id": id, "size": size}))
            .collect();
        [
            json!({"ids": ids, "total": total, "position": 0}),
            json!({"list": list, "notFound": []}),
        ]
    }

    #[test]
    fn mail_sizes_are_added_up_page_by_page() {
        let mut walk = SizeWalk::new(3);
        // Two full pages in one request: not done yet.
        walk.add(&[page(3, 7, 10), page(3, 7, 10)].concat());
        assert_eq!((walk.covered, walk.bytes, walk.done), (6, 60, false));
        // A short page that reaches the total ends it; later pages are ignored.
        walk.add(&[page(1, 7, 5), page(3, 7, 99)].concat());
        assert_eq!((walk.covered, walk.bytes, walk.done), (7, 65, true));

        // No total (calculateTotal unsupported): a short page ends it too.
        let mut walk = SizeWalk::new(3);
        walk.add(&[json!({"ids": ["a"]}), json!({"list": [{"size": 4}]})]);
        assert_eq!((walk.covered, walk.bytes, walk.done), (1, 4, true));

        // An empty account.
        let mut walk = SizeWalk::new(3);
        walk.add(&page(0, 0, 0));
        assert_eq!((walk.covered, walk.bytes, walk.done), (0, 0, true));
    }

    #[test]
    fn a_capped_page_size_continues_with_the_smaller_page() {
        let mut walk = SizeWalk::new(5);
        // The server returned 2 of 5 asked for, with 6 in total: the second
        // page (asked at position 5) would leave a gap, so it's dropped.
        walk.add(&[page(2, 6, 1), page(2, 6, 1)].concat());
        assert_eq!(
            walk,
            SizeWalk {
                covered: 2,
                bytes: 2,
                page: 2,
                done: false
            }
        );
        walk.add(&[page(2, 6, 1), page(2, 6, 1)].concat());
        assert_eq!((walk.covered, walk.bytes, walk.done), (6, 6, false));
        walk.add(&page(0, 6, 0));
        assert!(walk.done);
    }

    #[test]
    fn implicit_responses_are_skipped() {
        let r = br#"{"methodResponses": [
            ["MDN/send", {"sent": {}}, "c0"],
            ["Email/set", {"updated": {"e1": null}}, "c0"],
            ["Email/get", {"list": []}, "c1"]]}"#;
        assert_eq!(
            parse_responses(r, 2).unwrap(),
            [json!({"sent": {}}), json!({"list": []})]
        );
    }

    #[test]
    fn method_errors_and_counts_are_checked() {
        let ok =
            br#"{"methodResponses": [["Quota/get", {"list": []}, "c0"]], "sessionState": "x"}"#;
        assert_eq!(parse_responses(ok, 1).unwrap(), [json!({"list": []})]);
        assert!(matches!(parse_responses(ok, 2), Err(JmapError::Server(_))));
        let err = br#"{"methodResponses": [["error", {"type": "unknownMethod", "description": "nope"}, "c0"]]}"#;
        assert!(
            matches!(parse_responses(err, 1), Err(JmapError::Rejected(m)) if m == "unknownMethod: nope")
        );
        assert!(matches!(
            parse_responses(b"<html>", 1),
            Err(JmapError::Server(_))
        ));
    }
}
