//! Stalwart's masked addresses (`x:MaskedEmail`, the account's own objects;
//! v1.2 verified with temporary users): the server makes a real address
//! (`<prefix>.<random>@<domain>`, or a longer random one without a prefix);
//! mail to it arrives as usual with that address in To. Switched off
//! (`enable: false`), mail to it isn't delivered at all; destroy removes it;
//! `expiresAt` can only be set on create.

use serde::Serialize;
use serde_json::{Value, json};

use crate::health::CAP_STALWART;
use crate::{CAP_CORE, JmapClient, JmapError};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MaskedEmail {
    pub id: String,
    pub email: String,
    pub description: String,
    pub for_domain: Option<String>,
    pub enabled: bool,
    pub created_at: Option<String>,
    pub expires_at: Option<String>,
}

fn text(v: &Value, k: &str) -> Option<String> {
    v[k].as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

pub(crate) fn parse(v: &Value) -> Option<MaskedEmail> {
    Some(MaskedEmail {
        id: v["id"].as_str()?.to_owned(),
        email: v["email"].as_str()?.to_lowercase(),
        description: text(v, "description").unwrap_or_default(),
        for_domain: text(v, "forDomain"),
        enabled: v["enable"].as_bool().unwrap_or(true),
        created_at: text(v, "createdAt"),
        expires_at: text(v, "expiresAt"),
    })
}

/// A readable start for the address from its description ("My Webshop!" →
/// "mywebshop"): ASCII letters and digits only, at most 16; None when nothing
/// is left (the server then makes a fully random address).
pub fn masked_prefix(description: &str) -> Option<String> {
    let p: String = description
        .chars()
        .filter_map(|c| {
            let c = c.to_ascii_lowercase();
            c.is_ascii_alphanumeric().then_some(c)
        })
        .take(16)
        .collect();
    (!p.is_empty()).then_some(p)
}

impl JmapClient {
    pub async fn masked_emails(&self) -> Result<Vec<MaskedEmail>, JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    "x:MaskedEmail/get",
                    json!({"accountId": self.mail_account_id}),
                )],
            )
            .await?;
        let mut list: Vec<MaskedEmail> = r[0]["list"]
            .as_array()
            .map(|l| l.iter().filter_map(parse).collect())
            .unwrap_or_default();
        list.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        Ok(list)
    }

    /// Make a new masked address; returns it (with the server-made address).
    pub async fn create_masked_email(
        &self,
        description: &str,
        for_domain: Option<&str>,
        expires_at: Option<&str>,
    ) -> Result<MaskedEmail, JmapError> {
        let mut create = json!({ "description": description.trim() });
        if let Some(p) = masked_prefix(description) {
            create["emailPrefix"] = json!(p);
        }
        if let Some(d) = for_domain.map(str::trim).filter(|d| !d.is_empty()) {
            create["forDomain"] = json!(d);
        }
        if let Some(e) = expires_at {
            create["expiresAt"] = json!(e);
        }
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![
                    (
                        "x:MaskedEmail/set",
                        json!({"accountId": self.mail_account_id, "create": {"m": create}}),
                    ),
                    (
                        "x:MaskedEmail/get",
                        json!({"accountId": self.mail_account_id, "#ids": {
                            "resultOf": "c0", "name": "x:MaskedEmail/set", "path": "/created/m/id"}}),
                    ),
                ],
            )
            .await?;
        if let Some(e) = r[0]["notCreated"].get("m") {
            return Err(JmapError::Rejected(format!(
                "{}: {}",
                e["type"].as_str().unwrap_or("error"),
                e["description"].as_str().unwrap_or("refused")
            )));
        }
        r[1]["list"]
            .as_array()
            .and_then(|l| l.first())
            .and_then(parse)
            .ok_or_else(|| JmapError::Server("the new masked address wasn't returned".into()))
    }

    pub async fn set_masked_enabled(&self, id: &str, enabled: bool) -> Result<(), JmapError> {
        self.masked_set(json!({"update": {id: {"enable": enabled}}}), id, "updated")
            .await
    }

    pub async fn delete_masked_email(&self, id: &str) -> Result<(), JmapError> {
        self.masked_set(json!({"destroy": [id]}), id, "destroyed")
            .await
    }

    async fn masked_set(&self, mut args: Value, id: &str, done: &str) -> Result<(), JmapError> {
        args["accountId"] = json!(self.mail_account_id);
        let r = self
            .raw_call(&[CAP_CORE, CAP_STALWART], vec![("x:MaskedEmail/set", args)])
            .await?;
        let ok = match &r[0][done] {
            Value::Array(a) => a.iter().any(|v| v.as_str() == Some(id)),
            Value::Object(o) => o.contains_key(id),
            _ => false,
        };
        if ok {
            return Ok(());
        }
        let e = ["notUpdated", "notDestroyed"]
            .iter()
            .find_map(|k| r[0][*k].get(id))
            .cloned()
            .unwrap_or(Value::Null);
        Err(JmapError::Rejected(
            e["description"]
                .as_str()
                .unwrap_or("the server didn't confirm the change")
                .to_owned(),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prefixes() {
        assert_eq!(masked_prefix("My Webshop!").as_deref(), Some("mywebshop"));
        assert_eq!(masked_prefix("Bücherei 24").as_deref(), Some("bcherei24"));
        assert_eq!(masked_prefix("€€€"), None);
        assert_eq!(
            masked_prefix("a very long description indeed")
                .unwrap()
                .len(),
            16
        );
    }

    #[test]
    fn as_stalwart_returns_it() {
        let m = parse(&json!({"enable": true, "url": null,
            "email": "shop.a5hbe4htgmn64my7f196zury@tern.test", "description": "Webshop",
            "forDomain": "https://shop.example", "createdAt": "2026-11-29T11:07:03Z",
            "createdBy": null, "expiresAt": null, "id": "jq9qr9arleaa"}))
        .unwrap();
        assert!(m.enabled);
        assert_eq!(m.for_domain.as_deref(), Some("https://shop.example"));
        assert_eq!(m.expires_at, None);
    }
}
