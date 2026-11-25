//! Sharing a mail folder with other users (JMAP Sharing, RFC 9670 + mail:share).
//!
//! Stalwart (verified): `shareWith` is keyed by the other user's principal
//! id (= their account id); finding that id by address (`Principal/query`)
//! is refused ("forbidden") unless the admin allows directory queries.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{JmapClient, JmapError};

const USING: [&str; 5] = [
    "urn:ietf:params:jmap:core",
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:principals",
    "urn:ietf:params:jmap:mail:share",
    "urn:ietf:params:jmap:calendars",
];

/// What is shared: a mail folder or a calendar.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ShareKind {
    Mailbox,
    Calendar,
}

impl ShareKind {
    fn object(self) -> &'static str {
        match self {
            ShareKind::Mailbox => "Mailbox",
            ShareKind::Calendar => "Calendar",
        }
    }
}

/// What someone may do with a shared folder.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Access {
    /// Read and mark as read.
    Read,
    /// Also add, remove, flag and file messages.
    Organize,
}

impl Access {
    pub fn rights(self, kind: ShareKind) -> Value {
        let organize = self == Access::Organize;
        if kind == ShareKind::Calendar {
            // "Organise" = may add and change events.
            return json!({
                "mayReadFreeBusy": true,
                "mayReadItems": true,
                "mayWriteAll": organize,
                "mayWriteOwn": organize,
                "mayUpdatePrivate": false,
                "mayRSVP": organize,
                "mayShare": false,
                "mayDelete": false,
            });
        }
        json!({
            "mayReadItems": true,
            "maySetSeen": true,
            "mayAddItems": organize,
            "mayRemoveItems": organize,
            "maySetKeywords": organize,
            "mayCreateChild": false,
            "mayRename": false,
            "mayDelete": false,
            "maySubmit": false,
            "mayShare": false,
        })
    }

    fn from_rights(r: &Value) -> Access {
        if r["mayAddItems"] == true || r["mayRemoveItems"] == true || r["mayWriteAll"] == true {
            Access::Organize
        } else {
            Access::Read
        }
    }
}

/// One person a folder is shared with.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Share {
    pub principal_id: String,
    /// Their name or address, when the server tells (else the id).
    pub name: String,
    pub access: Access,
}

impl JmapClient {
    /// The other user's principal id for an address. `Rejected` when the
    /// server doesn't allow looking people up.
    pub async fn find_principal(&self, email: &str) -> Result<Option<String>, JmapError> {
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Principal/query",
                    json!({"accountId": self.mail_account_id, "filter": {"email": email.trim()}}),
                )],
            )
            .await
            .map_err(|e| match e {
                JmapError::Rejected(m) if m.starts_with("forbidden") => JmapError::Rejected(
                    "Your mail server doesn't allow looking people up, so folders can't be \
                     shared from here. An administrator can allow principal queries."
                        .into(),
                ),
                other => other,
            })?;
        Ok(r[0]["ids"][0].as_str().map(str::to_owned))
    }

    /// Who a folder is shared with.
    pub async fn mailbox_shares(&self, mailbox_id: &str) -> Result<Vec<Share>, JmapError> {
        self.shares(ShareKind::Mailbox, mailbox_id).await
    }

    /// Who a folder or calendar is shared with.
    pub async fn shares(&self, kind: ShareKind, id: &str) -> Result<Vec<Share>, JmapError> {
        let r = self
            .raw_call(
                &USING,
                vec![(
                    &format!("{}/get", kind.object()),
                    json!({"accountId": self.mail_account_id, "ids": [id],
                        "properties": ["shareWith"]}),
                )],
            )
            .await?;
        let Some(with) = r[0]["list"][0]["shareWith"].as_object() else {
            return Ok(Vec::new());
        };
        let ids: Vec<&String> = with.keys().collect();
        // Names if the server lets us see them (it may not).
        let names = self
            .raw_call(
                &USING,
                vec![(
                    "Principal/get",
                    json!({"accountId": self.mail_account_id, "ids": ids,
                        "properties": ["name", "email"]}),
                )],
            )
            .await
            .ok()
            .and_then(|r| r[0]["list"].as_array().cloned())
            .unwrap_or_default();
        let mut shares: Vec<Share> = with
            .iter()
            .map(|(id, rights)| Share {
                principal_id: id.clone(),
                name: names
                    .iter()
                    .find(|p| p["id"] == id.as_str())
                    .and_then(|p| p["email"].as_str().or(p["name"].as_str()))
                    .unwrap_or(id)
                    .to_owned(),
                access: Access::from_rights(rights),
            })
            .collect();
        shares.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(shares)
    }

    /// Share a folder with someone (`access`), or stop sharing (`None`).
    pub async fn set_mailbox_share(
        &self,
        mailbox_id: &str,
        principal_id: &str,
        access: Option<Access>,
    ) -> Result<(), JmapError> {
        self.set_share(ShareKind::Mailbox, mailbox_id, principal_id, access)
            .await
    }

    /// Share a folder or calendar with someone (`access`), or stop (`None`).
    pub async fn set_share(
        &self,
        kind: ShareKind,
        id: &str,
        principal_id: &str,
        access: Option<Access>,
    ) -> Result<(), JmapError> {
        let rights = access.map_or(Value::Null, |a| a.rights(kind));
        let r = self
            .raw_call(
                &USING,
                vec![(
                    &format!("{}/set", kind.object()),
                    json!({"accountId": self.mail_account_id,
                        "update": {id: {format!("shareWith/{principal_id}"): rights}}}),
                )],
            )
            .await?;
        if let Some((_, e)) = r[0]["notUpdated"].as_object().and_then(|m| m.iter().next()) {
            return Err(JmapError::Rejected(
                e["description"]
                    .as_str()
                    .or(e["type"].as_str())
                    .unwrap_or("refused")
                    .to_owned(),
            ));
        }
        Ok(())
    }
}
