//! App passwords (Stalwart's `x:AppPassword`, `urn:stalwart:jmap`).
//!
//! Stalwart v1.2 (verified): a user may list, create and delete their *own* app
//! passwords. Create returns the secret once (`created.<id>.secret`, 40 chars);
//! `get` shows it as `****` afterwards. Fields: description, createdAt (UTC),
//! expiresAt (null = never), permissions (`{"@type": "Inherit"}`), allowedIps.

use serde::Serialize;
use serde_json::{Value, json};
use tern_core::Secret;

use crate::health::CAP_STALWART;
use crate::{JmapClient, JmapError};

const CORE: &str = "urn:ietf:params:jmap:core";

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AppPassword {
    pub id: String,
    pub description: String,
    /// RFC 3339 UTC.
    pub created_at: Option<String>,
    pub expires_at: Option<String>,
}

/// A new app password: the secret is shown to the user once.
pub struct NewAppPassword {
    pub id: String,
    pub secret: Secret,
}

fn parse(v: &Value) -> Option<AppPassword> {
    Some(AppPassword {
        id: v["id"].as_str()?.to_owned(),
        description: v["description"].as_str().unwrap_or_default().to_owned(),
        created_at: v["createdAt"].as_str().map(str::to_owned),
        expires_at: v["expiresAt"].as_str().map(str::to_owned),
    })
}

impl JmapClient {
    pub async fn app_passwords(&self) -> Result<Vec<AppPassword>, JmapError> {
        let r = self
            .raw_call(
                &[CORE, CAP_STALWART],
                vec![(
                    "x:AppPassword/get",
                    json!({"accountId": self.mail_account_id,
                           "properties": ["id", "description", "createdAt", "expiresAt"]}),
                )],
            )
            .await?;
        let mut list: Vec<AppPassword> = r[0]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(parse)
            .collect();
        list.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        Ok(list)
    }

    pub async fn create_app_password(
        &self,
        description: &str,
    ) -> Result<NewAppPassword, JmapError> {
        let r = self
            .raw_call(
                &[CORE, CAP_STALWART],
                vec![(
                    "x:AppPassword/set",
                    json!({"accountId": self.mail_account_id,
                           "create": {"p": {"description": description}}}),
                )],
            )
            .await?;
        let created = &r[0]["created"]["p"];
        match (created["id"].as_str(), created["secret"].as_str()) {
            (Some(id), Some(secret)) => Ok(NewAppPassword {
                id: id.to_owned(),
                secret: Secret::new(secret.to_owned()),
            }),
            _ => Err(JmapError::Rejected(
                r[0]["notCreated"]["p"]["description"]
                    .as_str()
                    .unwrap_or("the server didn't create the app password")
                    .to_owned(),
            )),
        }
    }

    pub async fn delete_app_password(&self, id: &str) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &[CORE, CAP_STALWART],
                vec![(
                    "x:AppPassword/set",
                    json!({"accountId": self.mail_account_id, "destroy": [id]}),
                )],
            )
            .await?;
        if r[0]["destroyed"]
            .as_array()
            .is_some_and(|d| d.iter().any(|x| x == id))
        {
            Ok(())
        } else {
            Err(JmapError::Rejected(
                "the server didn't delete the app password".into(),
            ))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_stalwart_app_passwords() {
        let v = json!({"description": "phone", "secret": "****", "createdAt": "2026-11-26T18:12:05Z",
                       "expiresAt": null, "permissions": {"@type": "Inherit"}, "allowedIps": {}, "id": "b"});
        assert_eq!(
            parse(&v),
            Some(AppPassword {
                id: "b".into(),
                description: "phone".into(),
                created_at: Some("2026-11-26T18:12:05Z".into()),
                expires_at: None,
            })
        );
    }
}
