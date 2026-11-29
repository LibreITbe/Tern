//! Recovering deleted items (Stalwart Enterprise: `x:ArchivedItem`).
//!
//! From Stalwart v1.2's own schema (`/api/schema`), **not tested against an
//! Enterprise server** (the test server is Community, which answers `forbidden`
//! "only available in the Enterprise edition"). Users have
//! `sysArchivedItemGet/Query/Update/Destroy` on their own items. Items exist only
//! when the admin sets Data retention › `archiveDeletedItemsFor` and restarts the
//! server (seen on the user's Enterprise server: nothing was archived until then);
//! `Email/set destroy` then archives at once. An item has an
//! `@type` (Email, FileNode, CalendarEvent, ContactCard, SieveScript) and
//! `archivedAt`, `archivedUntil`, `status` (`archived` | `requestRestore`); emails
//! add subject/from/receivedAt/size, files name, events title/startTime.
//! Restoring = setting `status: requestRestore` (the server restores it in the
//! background).

use serde::Serialize;
use serde_json::{Value, json};

use crate::health::CAP_STALWART;
use crate::{CAP_CORE, JmapClient, JmapError};

/// At most this many items are listed (newest deletions first).
const MAX_ITEMS: usize = 500;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchivedItem {
    pub id: String,
    /// "Email", "FileNode", "CalendarEvent", "ContactCard", "SieveScript".
    pub kind: String,
    /// Subject / name / title, as the server gives it.
    pub title: String,
    pub from: Option<String>,
    /// Received (mail) or start (event).
    pub date: Option<String>,
    pub size: Option<u64>,
    pub archived_at: Option<String>,
    pub archived_until: Option<String>,
    /// A restore was asked for and hasn't happened yet.
    pub restoring: bool,
}

/// What the account's server offers.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Archive {
    /// The server has no recovery for this user (not Enterprise, or no right).
    Unavailable,
    Items(Vec<ArchivedItem>),
}

fn text(v: &Value, keys: &[&str]) -> Option<String> {
    keys.iter().find_map(|k| {
        v[*k]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    })
}

pub(crate) fn parse(v: &Value) -> Option<ArchivedItem> {
    Some(ArchivedItem {
        id: v["id"].as_str()?.to_owned(),
        kind: text(v, &["@type"]).unwrap_or_else(|| "Email".into()),
        title: text(v, &["subject", "title", "name", "fullName"]).unwrap_or_default(),
        from: text(v, &["from"]),
        date: text(v, &["receivedAt", "startTime", "createdAt"]),
        size: v["size"].as_u64(),
        archived_at: text(v, &["archivedAt"]),
        archived_until: text(v, &["archivedUntil"]),
        restoring: v["status"].as_str() == Some("requestRestore"),
    })
}

/// "forbidden … Enterprise …" / unknown object = no recovery here.
fn unavailable(e: &JmapError) -> bool {
    matches!(e, JmapError::Rejected(m)
        if m.starts_with("forbidden") || m.starts_with("unknownMethod") || m.contains("Enterprise"))
}

impl JmapClient {
    /// The account's archived (deleted) items, newest deletion first.
    pub async fn archived_items(&self) -> Result<Archive, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![
                    ("x:ArchivedItem/query", json!({"accountId": account})),
                    (
                        "x:ArchivedItem/get",
                        json!({"accountId": account, "#ids": {
                            "resultOf": "c0", "name": "x:ArchivedItem/query", "path": "/ids"}}),
                    ),
                ],
            )
            .await;
        let r = match r {
            Ok(r) => r,
            Err(e) if unavailable(&e) => return Ok(Archive::Unavailable),
            Err(e) => return Err(e),
        };
        let mut items: Vec<ArchivedItem> = r[1]["list"]
            .as_array()
            .map(|l| l.iter().filter_map(parse).collect())
            .unwrap_or_default();
        items.sort_by(|a, b| b.archived_at.cmp(&a.archived_at));
        items.truncate(MAX_ITEMS);
        Ok(Archive::Items(items))
    }

    /// Ask the server to put an item back.
    pub async fn restore_archived(&self, id: &str) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &[CAP_CORE, CAP_STALWART],
                vec![(
                    "x:ArchivedItem/set",
                    json!({"accountId": self.mail_account_id,
                           "update": {id: {"status": "requestRestore"}}}),
                )],
            )
            .await?;
        if r[0]["updated"].get(id).is_some() {
            return Ok(());
        }
        let e = &r[0]["notUpdated"][id];
        Err(JmapError::Rejected(format!(
            "{}: {}",
            e["type"].as_str().unwrap_or("error"),
            e["description"]
                .as_str()
                .unwrap_or("the server didn't restore it")
        )))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn items_of_each_kind() {
        let mail = parse(
            &json!({"@type": "Email", "id": "a1", "subject": "Invoice 12",
            "from": "billing@example.com", "receivedAt": "2026-11-20T10:00:00Z", "size": 2048,
            "archivedAt": "2026-11-28T09:00:00Z", "archivedUntil": "2026-12-28T09:00:00Z",
            "status": "archived"}),
        )
        .unwrap();
        assert_eq!(
            (mail.kind.as_str(), mail.title.as_str()),
            ("Email", "Invoice 12")
        );
        assert_eq!(mail.size, Some(2048));
        assert!(!mail.restoring);
        let file = parse(&json!({"@type": "FileNode", "id": "f", "name": "plan.pdf",
            "status": "requestRestore"}))
        .unwrap();
        assert_eq!(file.title, "plan.pdf");
        assert!(file.restoring);
        let event = parse(
            &json!({"@type": "CalendarEvent", "id": "e", "title": "Standup",
            "startTime": "2026-12-01T08:00:00Z"}),
        )
        .unwrap();
        assert_eq!(event.date.as_deref(), Some("2026-12-01T08:00:00Z"));
    }

    #[test]
    fn community_edition_is_unavailable() {
        // What the Community test server answers.
        let e = JmapError::Rejected(
            "forbidden: This feature is only available in the Enterprise edition.".into(),
        );
        assert!(unavailable(&e));
        assert!(!unavailable(&JmapError::Network("down".into())));
    }
}
