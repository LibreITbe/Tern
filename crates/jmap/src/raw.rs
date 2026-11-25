//! Raw JMAP method calls, for capabilities `jmap-client` doesn't model.
//! Uses the client's session (API URL) and auth headers, the same request
//! limiter and timeout, and never follows redirects.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::JmapClient;
use crate::error::{JmapError, chain};

const CORE: &str = "urn:ietf:params:jmap:core";
const QUOTA: &str = "urn:ietf:params:jmap:quota";

/// Storage use of the account (RFC 9425, the account-wide byte quota).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Quota {
    pub used: u64,
    pub limit: u64,
}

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
        let args = json!({ "accountId": self.mail_account_id, "ids": null });
        let mut out = self
            .raw_call(&[CORE, QUOTA], vec![("Quota/get", args)])
            .await?;
        Ok(pick_quota(&out.remove(0)))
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
                limit,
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
                limit: 40_000_000
            })
        );
        assert_eq!(pick_quota(&json!({"list": []})), None, "no limit set");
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
