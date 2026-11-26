//! Mail folder management (`Mailbox/set`) and "mark all as read" over raw
//! calls. Online only: the sync engine refreshes the cache afterwards.

use serde_json::{Value, json};

use crate::{JmapClient, JmapError};

const USING: [&str; 2] = ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"];
/// Emails per `Email/set` (below Stalwart's maxObjectsInSet).
const SET_PAGE: usize = 500;
/// Upper bound for "mark all as read" rounds (SET_PAGE emails each).
const MAX_ROUNDS: usize = 200;

/// Why a Mailbox change failed.
fn set_error(e: &Value) -> JmapError {
    let kind = e["type"].as_str().unwrap_or("error");
    let detail = e["description"]
        .as_str()
        .map(|d| format!(": {d}"))
        .unwrap_or_default();
    match kind {
        "mailboxHasEmail" => JmapError::Rejected("the folder isn't empty".into()),
        "mailboxHasChild" => JmapError::Rejected("the folder has subfolders".into()),
        "forbidden" => JmapError::Rejected("you aren't allowed to change this folder".into()),
        "alreadyExists" => {
            JmapError::Rejected("a folder with that name already exists here".into())
        }
        _ => JmapError::Rejected(format!("could not change the folder: {kind}{detail}")),
    }
}

impl JmapClient {
    async fn mailbox_set(&self, mut args: Value) -> Result<Value, JmapError> {
        args["accountId"] = json!(self.mail_account_id);
        let r = self.raw_call(&USING, vec![("Mailbox/set", args)]).await?;
        for field in ["notCreated", "notUpdated", "notDestroyed"] {
            if let Some((_, e)) = r[0][field].as_object().and_then(|m| m.iter().next()) {
                return Err(set_error(e));
            }
        }
        Ok(r[0].clone())
    }

    /// New mail folder (`parent`: None = top level); returns its id.
    pub async fn create_mailbox(
        &self,
        parent: Option<&str>,
        name: &str,
    ) -> Result<String, JmapError> {
        let r = self
            .mailbox_set(json!({ "create": { "n": { "name": name, "parentId": parent } } }))
            .await?;
        r["created"]["n"]["id"]
            .as_str()
            .map(str::to_owned)
            .ok_or_else(|| JmapError::Server("created mailbox has no id".into()))
    }

    pub async fn rename_mailbox(&self, id: &str, name: &str) -> Result<(), JmapError> {
        self.mailbox_set(json!({ "update": { id: { "name": name } } }))
            .await
            .map(|_| ())
    }

    /// Delete folders, in the order given (children before their parents).
    /// `remove_emails`: also delete mail that is only in these folders (mail
    /// that is in other folders too just leaves these).
    pub async fn destroy_mailboxes(
        &self,
        ids: &[String],
        remove_emails: bool,
    ) -> Result<(), JmapError> {
        self.mailbox_set(json!({ "destroy": ids, "onDestroyRemoveEmails": remove_emails }))
            .await
            .map(|_| ())
    }

    /// Mark every unread email in a folder as read on the server (including
    /// mail that isn't cached). Returns how many were changed.
    pub async fn mark_mailbox_read(&self, mailbox_id: &str) -> Result<u32, JmapError> {
        let account = self.mail_account_id.clone();
        let mut done = 0u32;
        for _ in 0..MAX_ROUNDS {
            let query = json!({
                "accountId": account,
                "filter": { "inMailbox": mailbox_id, "notKeyword": "$seen" },
                "limit": SET_PAGE,
            });
            let r = self.raw_call(&USING, vec![("Email/query", query)]).await?;
            let ids: Vec<&str> = r[0]["ids"]
                .as_array()
                .map(|a| a.iter().filter_map(Value::as_str).collect())
                .unwrap_or_default();
            if ids.is_empty() {
                break;
            }
            let update: serde_json::Map<String, Value> = ids
                .iter()
                .map(|id| ((*id).to_owned(), json!({ "keywords/$seen": true })))
                .collect();
            let set = json!({ "accountId": account, "update": update });
            let r = self.raw_call(&USING, vec![("Email/set", set)]).await?;
            let updated = r[0]["updated"].as_object().map_or(0, |m| m.len());
            done += updated as u32;
            if updated == 0 {
                // Every one refused (e.g. no right to change "seen"): stop
                // instead of asking for the same emails again.
                if let Some((_, e)) = r[0]["notUpdated"].as_object().and_then(|m| m.iter().next()) {
                    return Err(JmapError::Rejected(format!(
                        "could not mark the mail as read: {}",
                        e["description"]
                            .as_str()
                            .or(e["type"].as_str())
                            .unwrap_or("refused")
                    )));
                }
                break;
            }
        }
        Ok(done)
    }
}
