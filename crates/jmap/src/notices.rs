//! What others did with this account's things: sharing changes
//! (`ShareNotification`, RFC 9670) and events others created, changed or removed
//! in calendars this user shares or sees (`CalendarEventNotification`, JMAP
//! Calendars). Stalwart v1.2 (verified): both are listed per account;
//! ShareNotification needs the principals capability, CalendarEventNotification
//! the calendars one. A share notification's `name` may be empty, and for mail
//! folders `changedBy` is always the server's "Recovery admin account" (even when
//! the owner shared it; calendars name the right person): the owner is
//! `objectAccountId`, whose name the session's account list has.

use serde_json::{Value, json};

use crate::{CAP_CORE, JmapClient, JmapError};

const PRINCIPALS: &str = "urn:ietf:params:jmap:principals";
const CALENDARS: &str = "urn:ietf:params:jmap:calendars";

/// Who did it.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Actor {
    pub name: String,
    pub email: String,
    pub principal_id: String,
}

/// Someone shared (or stopped sharing) something with this user.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ShareNotice {
    pub id: String,
    pub created: String,
    pub by: Actor,
    /// "Mailbox", "Calendar", "AddressBook", "FileNode", …
    pub object_type: String,
    /// The object's name, when the server gives one.
    pub name: String,
    /// The account the object lives in (= its owner's principal on Stalwart).
    pub owner_account: String,
    /// Could read before / can read now.
    pub could_read: bool,
    pub can_read: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EventChange {
    Created,
    Updated,
    Destroyed,
}

/// Someone created, changed or removed an event in a calendar this user has.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EventNotice {
    pub id: String,
    pub created: String,
    pub by: Actor,
    pub change: EventChange,
    pub title: String,
    /// The event's start as stored (local date-time, no zone), if known.
    pub start: Option<String>,
}

fn actor(v: &Value) -> Actor {
    let s = |k: &str| v[k].as_str().unwrap_or_default().trim().to_owned();
    Actor {
        name: s("name"),
        email: s("email"),
        principal_id: s("principalId"),
    }
}

/// Any "read" right (mail: mayReadItems; calendars: mayReadItems /
/// mayReadFreeBusy; address books: mayRead).
fn readable(rights: &Value) -> bool {
    ["mayReadItems", "mayRead", "mayReadFreeBusy"]
        .iter()
        .any(|k| rights[*k].as_bool() == Some(true))
}

pub(crate) fn parse_share(v: &Value) -> Option<ShareNotice> {
    Some(ShareNotice {
        id: v["id"].as_str()?.to_owned(),
        created: v["created"].as_str().unwrap_or_default().to_owned(),
        by: actor(&v["changedBy"]),
        object_type: v["objectType"].as_str().unwrap_or_default().to_owned(),
        name: v["name"].as_str().unwrap_or_default().trim().to_owned(),
        owner_account: v["objectAccountId"].as_str().unwrap_or_default().to_owned(),
        could_read: readable(&v["oldRights"]),
        can_read: readable(&v["newRights"]),
    })
}

pub(crate) fn parse_event(v: &Value) -> Option<EventNotice> {
    let change = match v["type"].as_str()? {
        "created" => EventChange::Created,
        "updated" => EventChange::Updated,
        "destroyed" => EventChange::Destroyed,
        _ => return None,
    };
    let event = &v["event"];
    Some(EventNotice {
        id: v["id"].as_str()?.to_owned(),
        created: v["created"].as_str().unwrap_or_default().to_owned(),
        by: actor(&v["changedBy"]),
        change,
        title: event["title"]
            .as_str()
            .unwrap_or_default()
            .trim()
            .to_owned(),
        start: event["start"].as_str().map(str::to_owned),
    })
}

impl JmapClient {
    /// Share notifications of this account (empty when the server has none or
    /// lacks the capability).
    pub async fn share_notices(&self) -> Result<Vec<ShareNotice>, JmapError> {
        if self.mail_only || !self.inner.session().has_capability(PRINCIPALS) {
            return Ok(Vec::new());
        }
        let r = self
            .raw_call(
                &[CAP_CORE, PRINCIPALS],
                vec![(
                    "ShareNotification/get",
                    json!({ "accountId": self.mail_account_id }),
                )],
            )
            .await?;
        Ok(r[0]["list"]
            .as_array()
            .map(|l| l.iter().filter_map(parse_share).collect())
            .unwrap_or_default())
    }

    /// Calendar event notifications of this account.
    pub async fn event_notices(&self) -> Result<Vec<EventNotice>, JmapError> {
        if self.mail_only || !self.supports_calendars() {
            return Ok(Vec::new());
        }
        let r = self
            .raw_call(
                &[CAP_CORE, CALENDARS],
                vec![(
                    "CalendarEventNotification/get",
                    json!({
                        "accountId": self.own_principal_id(),
                        "properties": ["id", "created", "changedBy", "type", "event"],
                    }),
                )],
            )
            .await?;
        Ok(r[0]["list"]
            .as_array()
            .map(|l| l.iter().filter_map(parse_event).collect())
            .unwrap_or_default())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn share_notifications_as_stalwart_sends_them() {
        // Stalwart v1.2: a folder of support@ shared with alice (seen 2026-11-29).
        let v = json!({
            "id": "jq9n1jsepyaa", "name": "",
            "changedBy": {"principalId": "d333333", "name": "Recovery admin account", "email": "admin"},
            "created": "2026-11-29T10:44:14Z", "objectAccountId": "d", "objectId": "a",
            "objectType": "Mailbox",
            "oldRights": {"mayReadItems": false, "mayAddItems": false},
            "newRights": {"mayReadItems": true, "mayAddItems": true}
        });
        let n = parse_share(&v).unwrap();
        assert_eq!(n.object_type, "Mailbox");
        assert_eq!(n.by.name, "Recovery admin account");
        assert!(!n.could_read && n.can_read);
        assert_eq!(n.name, "");
        // Taken away.
        let gone = json!({"id": "x", "objectType": "Calendar",
            "oldRights": {"mayReadFreeBusy": true}, "newRights": {}});
        let n = parse_share(&gone).unwrap();
        assert!(n.could_read && !n.can_read);
    }

    #[test]
    fn event_notifications() {
        let v = json!({
            "id": "b", "created": "2026-11-29T10:44:07Z",
            "changedBy": {"name": "bob@tern.test", "email": "bob@tern.test", "principalId": "c"},
            "type": "created", "calendarEventId": "ce",
            "event": {"title": "Planning session", "start": "2026-12-05T11:00:00"}
        });
        let n = parse_event(&v).unwrap();
        assert_eq!(n.change, EventChange::Created);
        assert_eq!(n.title, "Planning session");
        assert_eq!(n.start.as_deref(), Some("2026-12-05T11:00:00"));
        assert_eq!(n.by.email, "bob@tern.test");
        assert!(parse_event(&json!({"id": "c", "type": "other"})).is_none());
    }
}
