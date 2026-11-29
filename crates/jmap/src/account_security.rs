//! The user's own sign-in settings on Stalwart (`urn:stalwart:jmap`, the account's
//! own objects; Stalwart v1.2, verified with a temporary user):
//!
//! - `x:AccountPassword` (singleton): `secret` (shown as `****`), `currentSecret`
//!   (required to change the password or two-step verification: "Current secret
//!   must be provided…", wrong = `forbidden` "Current secret is incorrect."; at
//!   least 8 characters = `invalidProperties`), `otpAuth` (`{}` when off).
//!   Two-step verification is changed on the server's own page, not here: Stalwart
//!   doesn't check the first code when it's switched on, and once on, password
//!   sign-ins need the code (HTTP 402), so a slip would lock the user out.
//! - `x:OAuthGrant`: apps signed in through the browser (clientName, clientKind,
//!   createdAt, lastUsedAt, remoteIp, clientId); destroying one signs it out.
//! - `x:Passkey`: description, createdAt; creating needs WebAuthn (server page).

use serde::Serialize;
use serde_json::{Value, json};
use tern_core::Secret;

use crate::health::CAP_STALWART;
use crate::{CAP_CORE, JmapClient, JmapError};

/// What the account page shows.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SecurityOverview {
    /// Two-step verification is on (None: the server didn't say).
    pub two_factor: Option<bool>,
    pub grants: Vec<OAuthGrant>,
    pub passkeys: Vec<Passkey>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OAuthGrant {
    pub id: String,
    pub client_name: String,
    pub client_id: String,
    /// "registered" | "dynamic" | "metadataDocument" | "firstParty".
    pub client_kind: String,
    pub created_at: Option<String>,
    pub last_used_at: Option<String>,
    pub remote_ip: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Passkey {
    pub id: String,
    pub description: String,
    pub created_at: Option<String>,
}

fn text(v: &Value, k: &str) -> Option<String> {
    v[k].as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

pub(crate) fn parse_grant(v: &Value) -> Option<OAuthGrant> {
    Some(OAuthGrant {
        id: v["id"].as_str()?.to_owned(),
        client_name: text(v, "clientName").unwrap_or_default(),
        client_id: text(v, "clientId").unwrap_or_default(),
        client_kind: text(v, "clientKind").unwrap_or_default(),
        created_at: text(v, "createdAt"),
        last_used_at: text(v, "lastUsedAt"),
        remote_ip: text(v, "remoteIp"),
    })
}

pub(crate) fn parse_passkey(v: &Value) -> Option<Passkey> {
    Some(Passkey {
        id: v["id"].as_str()?.to_owned(),
        description: text(v, "description").unwrap_or_default(),
        created_at: text(v, "createdAt"),
    })
}

/// `otpAuth` is `{}` when two-step verification is off.
pub(crate) fn two_factor(password: &Value) -> Option<bool> {
    let otp = password.get("otpAuth")?;
    Some(otp.as_object().is_some_and(|o| {
        o.values()
            .any(|v| v.as_str().is_some_and(|s| !s.is_empty()) || v.is_object())
    }))
}

impl JmapClient {
    /// Two-step verification status, browser sign-ins and passkeys.
    pub async fn security_overview(&self) -> Result<SecurityOverview, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![
                    (
                        "x:AccountPassword/get",
                        json!({"accountId": account, "properties": ["otpAuth"]}),
                    ),
                    ("x:OAuthGrant/get", json!({"accountId": account})),
                    ("x:Passkey/get", json!({"accountId": account})),
                ],
            )
            .await?;
        let list = |v: &Value| v["list"].as_array().cloned().unwrap_or_default();
        let mut grants: Vec<OAuthGrant> = list(&r[1]).iter().filter_map(parse_grant).collect();
        grants.sort_by(|a, b| b.last_used_at.cmp(&a.last_used_at));
        Ok(SecurityOverview {
            two_factor: list(&r[0]).first().and_then(two_factor),
            grants,
            passkeys: list(&r[2]).iter().filter_map(parse_passkey).collect(),
        })
    }

    /// Change the account password (the current one is required).
    pub async fn change_password(&self, current: &Secret, new: &Secret) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    "x:AccountPassword/set",
                    json!({"accountId": self.mail_account_id, "update": {"singleton": {
                        "currentSecret": current.expose(),
                        "secret": new.expose(),
                    }}}),
                )],
            )
            .await?;
        set_result(&r[0], "singleton", "updated")
    }

    /// Sign an app out (its refresh tokens stop working).
    pub async fn revoke_grant(&self, id: &str) -> Result<(), JmapError> {
        self.destroy_own("x:OAuthGrant/set", id).await
    }

    pub async fn delete_passkey(&self, id: &str) -> Result<(), JmapError> {
        self.destroy_own("x:Passkey/set", id).await
    }

    async fn destroy_own(&self, method: &str, id: &str) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    method,
                    json!({"accountId": self.mail_account_id, "destroy": [id]}),
                )],
            )
            .await?;
        set_result(&r[0], id, "destroyed")
    }
}

/// A `/set` response: done, or the server's reason (type: description).
fn set_result(r: &Value, id: &str, done: &str) -> Result<(), JmapError> {
    let ok = match &r[done] {
        Value::Array(ids) => ids.iter().any(|v| v.as_str() == Some(id)),
        Value::Object(map) => map.contains_key(id),
        _ => false,
    };
    if ok {
        return Ok(());
    }
    let not = ["notUpdated", "notDestroyed", "notCreated"]
        .iter()
        .find_map(|k| r[*k].get(id));
    Err(JmapError::Rejected(match not {
        Some(e) => {
            let kind = e["type"].as_str().unwrap_or("error");
            match e["description"].as_str() {
                Some(d) => format!("{kind}: {d}"),
                None => kind.to_owned(),
            }
        }
        None => "the server didn't confirm the change".into(),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn two_factor_status() {
        // Stalwart v1.2 with two-step verification off.
        assert_eq!(
            two_factor(&json!({"secret": "****", "otpAuth": {}})),
            Some(false)
        );
        assert_eq!(
            two_factor(&json!({"otpAuth": {"otpUrl": "****"}})),
            Some(true)
        );
        assert_eq!(two_factor(&json!({"secret": "****"})), None);
    }

    #[test]
    fn set_results() {
        assert!(
            set_result(
                &json!({"updated": {"singleton": null}}),
                "singleton",
                "updated"
            )
            .is_ok()
        );
        assert!(set_result(&json!({"destroyed": ["g1"]}), "g1", "destroyed").is_ok());
        // As Stalwart answers a wrong current password.
        let wrong = json!({"notUpdated": {"singleton": {"type": "forbidden",
            "description": "Current secret is incorrect."}}});
        let err = set_result(&wrong, "singleton", "updated").unwrap_err();
        assert_eq!(
            err.to_string(),
            "the server refused the change: forbidden: Current secret is incorrect."
        );
    }

    #[test]
    fn grants_and_passkeys() {
        let g = parse_grant(
            &json!({"id": "g", "clientName": "Tern", "clientKind": "dynamic",
            "clientId": "swc1.abc", "createdAt": "2026-11-29T10:00:00Z", "remoteIp": "127.0.0.1"}),
        )
        .unwrap();
        assert_eq!(
            (g.client_name.as_str(), g.client_kind.as_str()),
            ("Tern", "dynamic")
        );
        assert_eq!(g.last_used_at, None);
        let p = parse_passkey(&json!({"id": "p", "description": "Laptop"})).unwrap();
        assert_eq!(p.description, "Laptop");
    }
}
