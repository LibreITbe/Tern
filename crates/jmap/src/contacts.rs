//! JMAP for Contacts (RFC 9610) over raw calls: address books, cards
//! (JSContact JSON, interpreted by `tern_core::contact`) and their changes.

use std::collections::HashMap;

use serde_json::{Map, Value, json};
use tern_core::{AddressBook, address_book_from_json};

use crate::server::{Changes, Snapshot};
use crate::{JmapClient, JmapError};

pub(crate) const CONTACTS: &str = "urn:ietf:params:jmap:contacts";
const CONTACTS_PARSE: &str = "urn:ietf:params:jmap:contacts:parse";
const USING: [&str; 2] = ["urn:ietf:params:jmap:core", CONTACTS];
/// Cards per request (below Stalwart's maxObjectsInGet).
const PAGE: usize = 200;

/// Contact changes to send in one `ContactCard/set`.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct CardSet {
    /// New cards by creation id.
    pub create: Vec<(String, Value)>,
    /// Patches by card id.
    pub update: Vec<(String, Map<String, Value>)>,
    pub destroy: Vec<String>,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct CardSetResult {
    /// Creation id → the full new card (what was sent, plus the server's id/uid).
    pub created: HashMap<String, Value>,
    /// Creation id or card id → why the server refused.
    pub failed: HashMap<String, String>,
}

fn set_error(e: &Value) -> String {
    let kind = e["type"].as_str().unwrap_or("error");
    match e["description"].as_str() {
        Some(d) => format!("{kind}: {d}"),
        None => kind.to_owned(),
    }
}

fn changes_error(e: JmapError) -> JmapError {
    match e {
        JmapError::Rejected(m) if m.starts_with("cannotCalculateChanges") => {
            JmapError::CannotCalculateChanges
        }
        other => other,
    }
}

impl JmapClient {
    pub fn supports_contacts(&self) -> bool {
        !self.mail_only && self.inner.session().has_capability(CONTACTS)
    }

    fn contacts_account(&self) -> String {
        self.inner
            .session()
            .primary_accounts()
            .find(|(cap, _)| cap.as_str() == CONTACTS)
            .map(|(_, id)| id.to_owned())
            .unwrap_or_else(|| self.mail_account_id.clone())
    }

    pub async fn address_books(&self) -> Result<Vec<AddressBook>, JmapError> {
        let args = json!({ "accountId": self.contacts_account() });
        let r = self
            .raw_call(&USING, vec![("AddressBook/get", args)])
            .await?;
        Ok(r[0]["list"]
            .as_array()
            .map(|l| l.iter().map(address_book_from_json).collect())
            .unwrap_or_default())
    }

    /// Every card, paged (query + get by back-reference).
    pub async fn all_cards(&self) -> Result<Snapshot<Value>, JmapError> {
        let account = self.contacts_account();
        let mut list = Vec::new();
        let mut state = String::new();
        loop {
            let query = json!({ "accountId": account, "position": list.len(), "limit": PAGE });
            let get = json!({
                "accountId": account,
                "#ids": { "resultOf": "c0", "name": "ContactCard/query", "path": "/ids" },
            });
            let r = self
                .raw_call(
                    &USING,
                    vec![("ContactCard/query", query), ("ContactCard/get", get)],
                )
                .await?;
            let page = r[1]["list"].as_array().cloned().unwrap_or_default();
            if state.is_empty() {
                // The state from the first page: later changes are replayed.
                state = r[1]["state"].as_str().unwrap_or_default().to_owned();
            }
            let n = r[0]["ids"].as_array().map_or(0, Vec::len);
            list.extend(page);
            if n < PAGE {
                break;
            }
        }
        Ok(Snapshot { state, list })
    }

    async fn get_cards(&self, ids: &[String]) -> Result<Vec<Value>, JmapError> {
        let mut out = Vec::new();
        for chunk in ids.chunks(PAGE) {
            let args = json!({ "accountId": self.contacts_account(), "ids": chunk });
            let r = self
                .raw_call(&USING, vec![("ContactCard/get", args)])
                .await?;
            out.extend(r[0]["list"].as_array().cloned().unwrap_or_default());
        }
        Ok(out)
    }

    /// Changes since `since`, with created/updated cards fetched.
    pub async fn card_changes(&self, since: &str) -> Result<Changes<Value>, JmapError> {
        let account = self.contacts_account();
        let mut state = since.to_owned();
        let (mut changed, mut destroyed) = (Vec::<String>::new(), Vec::<String>::new());
        loop {
            let args = json!({ "accountId": account, "sinceState": state, "maxChanges": 500 });
            let r = self
                .raw_call(&USING, vec![("ContactCard/changes", args)])
                .await
                .map_err(changes_error)?;
            let ids = |k: &str| -> Vec<String> {
                r[0][k]
                    .as_array()
                    .map(|a| {
                        a.iter()
                            .filter_map(|v| v.as_str().map(str::to_owned))
                            .collect()
                    })
                    .unwrap_or_default()
            };
            for id in ids("created").into_iter().chain(ids("updated")) {
                destroyed.retain(|d| d != &id);
                if !changed.contains(&id) {
                    changed.push(id);
                }
            }
            for id in ids("destroyed") {
                changed.retain(|c| c != &id);
                destroyed.push(id);
            }
            state = r[0]["newState"].as_str().unwrap_or_default().to_owned();
            if !r[0]["hasMoreChanges"].as_bool().unwrap_or(false) {
                break;
            }
        }
        Ok(Changes {
            new_state: state,
            has_more: false,
            changed: self.get_cards(&changed).await?,
            destroyed,
        })
    }

    pub fn supports_contacts_parse(&self) -> bool {
        self.supports_contacts() && self.inner.session().has_capability(CONTACTS_PARSE)
    }

    /// vCard text (one file, any number of cards, vCard 3.0 or 4.0) → the
    /// server's JSContact cards (`ContactCard/parse` on an uploaded blob).
    /// Stalwart turns `data:` photos into blobs only when the card is created.
    pub async fn parse_vcards(&self, data: Vec<u8>) -> Result<Vec<Value>, JmapError> {
        let blob = self.upload(data, "text/vcard").await?;
        let args = json!({ "accountId": self.contacts_account(), "blobIds": [blob] });
        let r = self
            .raw_call(
                &["urn:ietf:params:jmap:core", CONTACTS, CONTACTS_PARSE],
                vec![("ContactCard/parse", args)],
            )
            .await?;
        match r[0]["parsed"][&blob].as_array() {
            Some(cards) => Ok(cards.clone()),
            None => Err(JmapError::Rejected(
                "the file holds no contacts Tern can read".into(),
            )),
        }
    }

    pub async fn set_cards(&self, set: &CardSet) -> Result<CardSetResult, JmapError> {
        let mut args = json!({ "accountId": self.contacts_account() });
        if !set.create.is_empty() {
            args["create"] = Value::Object(set.create.iter().cloned().collect());
        }
        if !set.update.is_empty() {
            args["update"] = Value::Object(
                set.update
                    .iter()
                    .map(|(id, p)| (id.clone(), Value::Object(p.clone())))
                    .collect(),
            );
        }
        if !set.destroy.is_empty() {
            args["destroy"] = json!(set.destroy);
        }
        let r = self
            .raw_call(&USING, vec![("ContactCard/set", args)])
            .await?;
        let mut out = CardSetResult::default();
        for (key, card) in &set.create {
            if let Some(info) = r[0]["created"][key].as_object() {
                let mut full = card.clone();
                for (k, v) in info {
                    full[k] = v.clone();
                }
                out.created.insert(key.clone(), full);
            }
        }
        for field in ["notCreated", "notUpdated", "notDestroyed"] {
            if let Some(m) = r[0][field].as_object() {
                for (id, e) in m {
                    // A card that's already gone counts as done.
                    if field == "notDestroyed" && e["type"] == "notFound" {
                        continue;
                    }
                    out.failed.insert(id.clone(), set_error(e));
                }
            }
        }
        Ok(out)
    }
}
