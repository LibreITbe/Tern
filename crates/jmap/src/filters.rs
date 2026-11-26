//! Mail filters (JMAP Sieve, RFC 9661) and the out-of-office reply
//! (VacationResponse, RFC 8621 §8).
//!
//! Stalwart treats "out of office on" as "its own `managed` script is
//! active", and only one script can be active. So:
//! - without filters, the out-of-office reply uses the standard
//!   VacationResponse (other clients see it);
//! - with filters, Tern's script "tern" is active and contains the
//!   out-of-office reply too.
//!
//! The "tern" script also keeps disabled rules (in its JSON header) when it
//! isn't needed, then it's stored inactive.

use serde::Serialize;
use serde_json::{Value, json};
use tern_core::{
    Filters, SCREENER_FOLDER, SCRIPT_NAME, Vacation, filters_from_script, sieve_script_fitting,
};

use crate::{JmapClient, JmapError};

const CORE: &str = "urn:ietf:params:jmap:core";
const SIEVE: &str = "urn:ietf:params:jmap:sieve";
const VACATION: &str = "urn:ietf:params:jmap:vacationresponse";
const MAIL: &str = "urn:ietf:params:jmap:mail";

/// Filters as stored on the server, for the settings screen.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FilterState {
    pub filters: Filters,
    /// The server supports filters (Sieve).
    pub filters_supported: bool,
    /// The server supports an out-of-office reply.
    pub vacation_supported: bool,
    /// Another app's active script, which saving Tern's filters replaces.
    pub other_active: Option<String>,
}

#[derive(Debug, Clone)]
struct Script {
    id: String,
    name: String,
    blob_id: String,
    is_active: bool,
}

fn set_failure(r: &Value) -> Option<String> {
    for field in ["notCreated", "notUpdated", "notDestroyed"] {
        if let Some((_, e)) = r[field].as_object().and_then(|m| m.iter().next()) {
            let kind = e["type"].as_str().unwrap_or("error");
            return Some(match e["description"].as_str() {
                Some(d) => format!("{kind}: {d}"),
                None => kind.to_owned(),
            });
        }
    }
    None
}

fn vacation_from(v: &Value) -> Vacation {
    let day = |k: &str| v[k].as_str().and_then(|s| s.get(..10)).map(str::to_owned);
    Vacation {
        enabled: v["isEnabled"].as_bool().unwrap_or(false),
        from_date: day("fromDate"),
        to_date: day("toDate"),
        subject: v["subject"].as_str().unwrap_or_default().to_owned(),
        text: v["textBody"].as_str().unwrap_or_default().to_owned(),
    }
}

impl JmapClient {
    fn has(&self, capability: &str) -> bool {
        self.inner.session().has_capability(capability)
    }

    async fn scripts(&self) -> Result<Vec<Script>, JmapError> {
        let args = json!({ "accountId": self.mail_account_id });
        let r = self
            .raw_call(&[CORE, SIEVE], vec![("SieveScript/get", args)])
            .await?;
        Ok(r[0]["list"]
            .as_array()
            .map(|l| {
                l.iter()
                    .map(|s| Script {
                        id: s["id"].as_str().unwrap_or_default().to_owned(),
                        name: s["name"].as_str().unwrap_or_default().to_owned(),
                        blob_id: s["blobId"].as_str().unwrap_or_default().to_owned(),
                        is_active: s["isActive"].as_bool().unwrap_or(false),
                    })
                    .collect()
            })
            .unwrap_or_default())
    }

    async fn vacation(&self) -> Result<Vacation, JmapError> {
        let args = json!({ "accountId": self.mail_account_id, "ids": ["singleton"] });
        let r = self
            .raw_call(&[CORE, VACATION], vec![("VacationResponse/get", args)])
            .await?;
        Ok(r[0]["list"].get(0).map(vacation_from).unwrap_or_default())
    }

    async fn set_vacation(&self, v: &Vacation) -> Result<(), JmapError> {
        let day = |d: &Option<String>, time: &str| d.as_ref().map(|d| format!("{d}T{time}Z"));
        let patch = json!({
            "isEnabled": v.enabled,
            "fromDate": day(&v.from_date, "00:00:00"),
            "toDate": day(&v.to_date, "23:59:59"),
            "subject": if v.subject.trim().is_empty() { Value::Null } else { json!(v.subject.trim()) },
            "textBody": if v.text.trim().is_empty() { Value::Null } else { json!(v.text.trim()) },
            "htmlBody": null,
        });
        let args = json!({ "accountId": self.mail_account_id, "update": { "singleton": patch } });
        let r = self
            .raw_call(&[CORE, VACATION], vec![("VacationResponse/set", args)])
            .await?;
        match set_failure(&r[0]) {
            Some(reason) => Err(JmapError::Rejected(reason)),
            None => Ok(()),
        }
    }

    pub async fn load_filters(&self) -> Result<FilterState, JmapError> {
        let (filters_supported, vacation_supported) = (self.has(SIEVE), self.has(VACATION));
        let mut filters = Filters::default();
        let mut ours_active = false;
        let mut other_active = None;
        if filters_supported {
            let scripts = self.scripts().await?;
            if let Some(ours) = scripts.iter().find(|s| s.name == SCRIPT_NAME) {
                let bytes = self.download(&ours.blob_id).await?;
                filters = filters_from_script(&String::from_utf8_lossy(&bytes)).unwrap_or_default();
                ours_active = ours.is_active;
            }
            other_active = scripts
                .iter()
                .find(|s| s.is_active && s.name != SCRIPT_NAME && s.name != "managed")
                .map(|s| s.name.clone());
        }
        // Our active script holds the out-of-office reply; otherwise the server's setting does.
        if !ours_active && vacation_supported {
            filters.vacation = self.vacation().await?;
        }
        Ok(FilterState {
            filters,
            filters_supported,
            vacation_supported,
            other_active,
        })
    }

    /// Store the filters. `own_addresses` limit the out-of-office reply to
    /// mail sent to this account.
    pub async fn save_filters(
        &self,
        filters: &Filters,
        own_addresses: &[String],
    ) -> Result<(), JmapError> {
        self.save_filters_with(filters, own_addresses, &[])
            .await
            .map(|_| ())
    }

    /// The Screener folder: the stored id if it still exists, else a top-level
    /// folder of that name, else a new one. Returns (id, name).
    async fn screener_mailbox(&self, id: &str) -> Result<(String, String), JmapError> {
        let boxes = crate::MailServer::mailboxes(self).await?.list;
        if let Some(m) = boxes
            .iter()
            .find(|m| !id.is_empty() && m.id == id)
            .or_else(|| {
                boxes.iter().find(|m| {
                    m.parent_id.is_none()
                        && m.role.is_none()
                        && m.name.eq_ignore_ascii_case(SCREENER_FOLDER)
                })
            })
        {
            return Ok((m.id.clone(), m.name.clone()));
        }
        let r = self
            .raw_call(
                &[CORE, MAIL],
                vec![(
                    "Mailbox/set",
                    json!({"accountId": self.mail_account_id,
                        "create": {"scr": {"name": SCREENER_FOLDER, "parentId": null}}}),
                )],
            )
            .await?;
        let created = r[0]["created"]["scr"]["id"]
            .as_str()
            // Created meanwhile by another device?
            .or_else(|| r[0]["notCreated"]["scr"]["existingId"].as_str());
        match created {
            Some(id) => Ok((id.to_owned(), SCREENER_FOLDER.to_owned())),
            None => Err(JmapError::Rejected(set_failure(&r[0]).unwrap_or_else(
                || "the Screener folder couldn't be created".into(),
            ))),
        }
    }

    /// The server's script size limit (`maxSizeScript`; Stalwart: 512 KiB, verified).
    async fn max_script_size(&self) -> usize {
        let fallback = 64 * 1024;
        match self.raw_get(self.inner.session_url()).await {
            Ok(session) => session["accounts"][&self.mail_account_id]["accountCapabilities"][SIEVE]
                ["maxSizeScript"]
                .as_u64()
                .map_or(fallback, |n| n as usize),
            Err(_) => fallback,
        }
    }

    /// [`Self::save_filters`] with the screener's known people (contacts,
    /// people written to; most relevant first, trimmed to fit the server's
    /// size limit). Creates the Screener folder when the screener is on.
    /// Returns the filters as saved (with the folder filled in).
    pub async fn save_filters_with(
        &self,
        filters: &Filters,
        own_addresses: &[String],
        known: &[String],
    ) -> Result<Filters, JmapError> {
        let mut filters = filters.clone();
        if filters.screener.enabled && self.has(SIEVE) {
            let (id, name) = self.screener_mailbox(&filters.screener.mailbox_id).await?;
            filters.screener.mailbox_id = id;
            filters.screener.mailbox_name = name;
        }
        let filters = &filters;
        if !self.has(SIEVE) {
            if filters.needs_script() {
                return Err(JmapError::Rejected(
                    "this server doesn't support filters".into(),
                ));
            }
            self.set_vacation(&filters.vacation).await?;
            return Ok(filters.clone());
        }
        let scripts = self.scripts().await?;
        let ours = scripts.iter().find(|s| s.name == SCRIPT_NAME);
        let active = filters.needs_script();
        let max = self.max_script_size().await;
        let (text, _) = sieve_script_fitting(filters, own_addresses, known, max);
        let blob = self.upload(text.into_bytes(), "application/sieve").await?;
        let mut args = json!({ "accountId": self.mail_account_id });
        match ours {
            Some(s) => args["update"] = json!({ s.id.clone(): { "blobId": blob } }),
            None => args["create"] = json!({ "t": { "name": SCRIPT_NAME, "blobId": blob } }),
        }
        if active {
            args["onSuccessActivateScript"] = json!(ours.map_or("#t".to_owned(), |s| s.id.clone()));
        } else if ours.is_some_and(|s| s.is_active) {
            args["onSuccessDeactivateScript"] = json!(true);
        }
        let r = self
            .raw_call(&[CORE, SIEVE], vec![("SieveScript/set", args)])
            .await?;
        if let Some(reason) = set_failure(&r[0]) {
            return Err(JmapError::Rejected(reason));
        }
        if !active && self.has(VACATION) {
            // No filters: the server's own out-of-office setting (which on
            // Stalwart activates its script when switched on).
            self.set_vacation(&filters.vacation).await?;
        }
        Ok(filters.clone())
    }

    /// Ids of the emails from exactly `address` (the From address, not a
    /// display name or a longer address containing it), optionally only in
    /// `mailbox` and / or only unread. For "also apply to existing mail" when
    /// a rule is made from a message; at most `MAX` emails.
    pub async fn emails_from(
        &self,
        address: &str,
        mailbox: Option<&str>,
        unread_only: bool,
    ) -> Result<Vec<String>, JmapError> {
        const PAGE: usize = 250;
        const MAX: usize = 2000;
        let address = address.trim().to_lowercase();
        let mut filter = json!({ "from": address });
        if let Some(m) = mailbox {
            filter["inMailbox"] = json!(m);
        }
        if unread_only {
            filter["notKeyword"] = json!("$seen");
        }
        let mut out = Vec::new();
        let mut position = 0;
        loop {
            let r = self
                .raw_call(
                    &[CORE, MAIL],
                    vec![
                        (
                            "Email/query",
                            json!({"accountId": self.mail_account_id, "filter": filter,
                                   "sort": [{"property": "receivedAt", "isAscending": false}],
                                   "position": position, "limit": PAGE}),
                        ),
                        (
                            "Email/get",
                            json!({"accountId": self.mail_account_id,
                                   "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                                   "properties": ["from"]}),
                        ),
                    ],
                )
                .await?;
            let found = r[0]["ids"].as_array().map_or(0, Vec::len);
            for e in r[1]["list"].as_array().into_iter().flatten() {
                // The query matches text in the header: keep exact senders only.
                let exact = e["from"].as_array().into_iter().flatten().any(|f| {
                    f["email"]
                        .as_str()
                        .is_some_and(|a| a.trim().eq_ignore_ascii_case(&address))
                });
                if exact && let Some(id) = e["id"].as_str() {
                    out.push(id.to_owned());
                }
            }
            position += found;
            if found < PAGE || position >= MAX {
                return Ok(out);
            }
        }
    }
}
