//! Sending identities: list (with reply-to and BCC), create, change, delete.
//!
//! Stalwart v1.2 (verified with a temporary user): a user may create identities
//! for their own address and aliases (another address: `invalidProperties`
//! "E-mail address not configured for this account."), change name / replyTo /
//! bcc, and delete them; every identity reports `mayDelete: true`. Each address
//! of the account has an identity of its own from the start.

use serde_json::{Value, json};
use tern_core::{Address, Identity};

use crate::{JmapClient, JmapError};

const CORE: &str = "urn:ietf:params:jmap:core";
const MAIL: &str = "urn:ietf:params:jmap:mail";
const SUBMISSION: &str = "urn:ietf:params:jmap:submission";

/// What the user edits (name, address for new ones, reply-to, BCC).
#[derive(Debug, Clone, PartialEq, Eq, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IdentityEdit {
    /// None: a new identity.
    pub id: Option<String>,
    pub name: String,
    pub email: String,
    #[serde(default)]
    pub reply_to: Vec<Address>,
    #[serde(default)]
    pub bcc: Vec<Address>,
}

fn addresses(v: &Value) -> Vec<Address> {
    v.as_array()
        .into_iter()
        .flatten()
        .filter_map(|a| {
            Some(Address {
                name: a["name"]
                    .as_str()
                    .filter(|n| !n.is_empty())
                    .map(str::to_owned),
                email: a["email"].as_str()?.to_owned(),
            })
        })
        .collect()
}

fn address_json(list: &[Address]) -> Value {
    if list.is_empty() {
        return Value::Null;
    }
    Value::Array(
        list.iter()
            .map(|a| json!({"name": a.name, "email": a.email}))
            .collect(),
    )
}

pub(crate) fn parse_identity(v: &Value) -> Option<Identity> {
    Some(Identity {
        id: v["id"].as_str()?.to_owned(),
        name: v["name"].as_str().unwrap_or_default().to_owned(),
        email: v["email"].as_str().unwrap_or_default().to_owned(),
        text_signature: v["textSignature"].as_str().unwrap_or_default().to_owned(),
        html_signature: v["htmlSignature"].as_str().unwrap_or_default().to_owned(),
        reply_to: addresses(&v["replyTo"]),
        bcc: addresses(&v["bcc"]),
        may_delete: v["mayDelete"].as_bool().unwrap_or(true),
    })
}

fn refused(v: &Value, what: &str) -> JmapError {
    JmapError::Rejected(
        v["description"]
            .as_str()
            .or(v["type"].as_str())
            .map_or_else(|| what.to_owned(), |d| format!("{what}: {d}")),
    )
}

impl JmapClient {
    /// The account's identities (none for shared accounts: those send as the parent).
    pub async fn identities(&self) -> Result<Vec<Identity>, JmapError> {
        if self.mail_only {
            return Ok(Vec::new());
        }
        let r = self
            .raw_call(
                &[CORE, MAIL, SUBMISSION],
                vec![("Identity/get", json!({"accountId": self.mail_account_id}))],
            )
            .await?;
        Ok(r[0]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(parse_identity)
            .collect())
    }

    /// Create or change an identity; returns its id.
    pub async fn save_identity(&self, edit: &IdentityEdit) -> Result<String, JmapError> {
        let mut fields = json!({
            "name": edit.name.trim(),
            "replyTo": address_json(&edit.reply_to),
            "bcc": address_json(&edit.bcc),
        });
        let (args, key) = match &edit.id {
            Some(id) => (
                json!({"accountId": self.mail_account_id, "update": {id: fields}}),
                id.clone(),
            ),
            None => {
                fields["email"] = json!(edit.email.trim());
                (
                    json!({"accountId": self.mail_account_id, "create": {"i": fields}}),
                    "i".to_owned(),
                )
            }
        };
        let r = self
            .raw_call(&[CORE, MAIL, SUBMISSION], vec![("Identity/set", args)])
            .await?;
        match &edit.id {
            Some(id) if r[0]["updated"].get(id).is_some() => Ok(id.clone()),
            Some(_) => Err(refused(
                &r[0]["notUpdated"][&key],
                "the identity couldn't be saved",
            )),
            None => r[0]["created"]["i"]["id"]
                .as_str()
                .map(str::to_owned)
                .ok_or_else(|| {
                    refused(&r[0]["notCreated"]["i"], "the identity couldn't be created")
                }),
        }
    }

    pub async fn delete_identity(&self, id: &str) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &[CORE, MAIL, SUBMISSION],
                vec![(
                    "Identity/set",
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
            Err(refused(
                &r[0]["notDestroyed"][id],
                "the identity couldn't be deleted",
            ))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identities_read_reply_to_and_bcc() {
        let v = json!({"id": "d", "name": "Alias", "email": "a@x", "replyTo": [{"name": null, "email": "r@x"}],
                       "bcc": null, "textSignature": "", "htmlSignature": "", "mayDelete": true});
        let i = parse_identity(&v).unwrap();
        assert_eq!(
            i.reply_to,
            [Address {
                name: None,
                email: "r@x".into()
            }]
        );
        assert!(i.bcc.is_empty() && i.may_delete);
        assert_eq!(address_json(&[]), Value::Null);
    }
}
