//! Stalwart's own sender lists (`urn:stalwart:jmap`, the account's own objects;
//! v1.2 verified with temporary users):
//!
//! - `x:BlockedSender` (`address`): mail from it goes to Junk with `$junk`, even
//!   when a user Sieve script would file it elsewhere (Tern's screener); the
//!   stored `X-Spam-Status` still says No.
//! - `x:SafeSender` (`address`): never moved to Junk.
//!
//! An address, or a domain written `@example.org` (subdomains included); stored
//! lower-cased; anything else is `invalidProperties` with a readable description.
//! `/get`, `/query` and `/set` work; there is no `/changes`.

use serde::Serialize;
use serde_json::{Value, json};
use tern_core::{SenderEntry, sender_entry};

use crate::health::CAP_STALWART;
use crate::{CAP_CORE, JmapClient, JmapError};

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum SenderList {
    Blocked,
    Safe,
}

impl SenderList {
    fn object(self) -> &'static str {
        match self {
            Self::Blocked => "x:BlockedSender",
            Self::Safe => "x:SafeSender",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ListedSender {
    pub id: String,
    /// "ann@example.org" or "@example.org".
    pub address: String,
}

/// Stalwart's form of a sender entry: an address, or `@domain`.
pub fn stalwart_address(entry: &str) -> Option<String> {
    Some(match sender_entry(entry)? {
        SenderEntry::Address(a) => a,
        SenderEntry::Domain(d) => format!("@{d}"),
    })
}

fn parse(v: &Value) -> Option<ListedSender> {
    Some(ListedSender {
        id: v["id"].as_str()?.to_owned(),
        address: v["address"].as_str()?.to_owned(),
    })
}

impl JmapClient {
    pub async fn sender_list(&self, list: SenderList) -> Result<Vec<ListedSender>, JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    &format!("{}/get", list.object()),
                    json!({"accountId": self.mail_account_id}),
                )],
            )
            .await?;
        let mut out: Vec<ListedSender> = r[0]["list"]
            .as_array()
            .map(|l| l.iter().filter_map(parse).collect())
            .unwrap_or_default();
        out.sort_by(|a, b| a.address.cmp(&b.address));
        Ok(out)
    }

    /// Add entries (already on the list = fine). Returns the server's refusals
    /// ("entry: reason") for the ones it didn't take.
    pub async fn add_senders(
        &self,
        list: SenderList,
        entries: &[String],
    ) -> Result<Vec<String>, JmapError> {
        let present: Vec<String> = self
            .sender_list(list)
            .await?
            .into_iter()
            .map(|s| s.address)
            .collect();
        let mut create = serde_json::Map::new();
        let mut refused = Vec::new();
        for (i, entry) in entries.iter().enumerate() {
            match stalwart_address(entry) {
                Some(a) if present.contains(&a) => {}
                Some(a) => {
                    create.insert(format!("s{i}"), json!({"address": a}));
                }
                None => refused.push(format!("{entry}: not an address or domain")),
            }
        }
        if create.is_empty() {
            return Ok(refused);
        }
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    &format!("{}/set", list.object()),
                    json!({"accountId": self.mail_account_id, "create": create}),
                )],
            )
            .await?;
        if let Some(not) = r[0]["notCreated"].as_object() {
            for (k, e) in not {
                let i: usize = k.trim_start_matches('s').parse().unwrap_or(0);
                let what = entries.get(i).map(String::as_str).unwrap_or_default();
                refused.push(format!(
                    "{what}: {}",
                    e["description"].as_str().unwrap_or("refused")
                ));
            }
        }
        Ok(refused)
    }

    pub async fn remove_sender(&self, list: SenderList, id: &str) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    &format!("{}/set", list.object()),
                    json!({"accountId": self.mail_account_id, "destroy": [id]}),
                )],
            )
            .await?;
        if r[0]["destroyed"]
            .as_array()
            .is_some_and(|d| d.iter().any(|v| v.as_str() == Some(id)))
            || r[0]["notDestroyed"][id]["type"].as_str() == Some("notFound")
        {
            return Ok(());
        }
        Err(JmapError::Rejected(
            r[0]["notDestroyed"][id]["description"]
                .as_str()
                .unwrap_or("the server didn't remove it")
                .to_owned(),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stalwart_forms() {
        assert_eq!(
            stalwart_address(" Ann@Example.org ").as_deref(),
            Some("ann@example.org")
        );
        assert_eq!(
            stalwart_address("@spam.example").as_deref(),
            Some("@spam.example")
        );
        assert_eq!(
            stalwart_address("spam.example").as_deref(),
            Some("@spam.example")
        );
        assert_eq!(stalwart_address("not an address"), None);
    }
}
