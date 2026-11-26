//! JMAP Calendars (draft; Stalwart's implementation) over raw calls.
//! Events are JSCalendar JSON, interpreted by `tern-calendar`.

use serde_json::{Map, Value, json};

use crate::server::{Changes, Snapshot};
use crate::{JmapClient, JmapError};

pub(crate) const CALENDARS: &str = "urn:ietf:params:jmap:calendars";
const PARSE: &str = "urn:ietf:params:jmap:calendars:parse";
const USING: [&str; 2] = ["urn:ietf:params:jmap:core", CALENDARS];
const PAGE: usize = 200;
/// Events per `CalendarEvent/set` in imports (Stalwart: `maxObjectsInSet` 500).
const SET_CHUNK: usize = 100;
const PRINCIPALS: &str = "urn:ietf:params:jmap:principals";
const AVAILABILITY: &str = "urn:ietf:params:jmap:principals:availability";

/// What a batch of event changes did (per-item refusals don't fail the batch).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct EventBatch {
    pub created: usize,
    pub updated: usize,
    pub destroyed: usize,
    /// Creates refused because the UID is already in the account
    /// (indexes into the `create` list).
    pub uid_taken: Vec<usize>,
    /// Other refusals ("type: description").
    pub errors: Vec<String>,
}

fn set_error(e: &Value) -> JmapError {
    let kind = e["type"].as_str().unwrap_or("error");
    JmapError::Rejected(match e["description"].as_str() {
        Some(d) => format!("{kind}: {d}"),
        None => kind.to_owned(),
    })
}

impl JmapClient {
    pub fn supports_calendars(&self) -> bool {
        if self.mail_only {
            // A shared account: only if calendars are shared through it.
            return self.shared_calendars;
        }
        self.inner.session().has_capability(CALENDARS)
    }

    fn calendars_account(&self) -> String {
        if self.mail_only {
            return self.mail_account_id.clone();
        }
        self.inner
            .session()
            .primary_accounts()
            .find(|(cap, _)| cap.as_str() == CALENDARS)
            .map(|(_, id)| id.to_owned())
            .unwrap_or_else(|| self.mail_account_id.clone())
    }

    /// A shared account without shared calendars answers
    /// `accountNotSupportedByMethod` (Stalwart lists the capability anyway).
    fn nothing_shared(&self, e: &JmapError) -> bool {
        self.mail_only
            && matches!(e, JmapError::Rejected(m) if m.starts_with("accountNotSupportedByMethod"))
    }

    pub async fn calendars(&self) -> Result<Vec<Value>, JmapError> {
        let args = json!({ "accountId": self.calendars_account() });
        let r = match self.raw_call(&USING, vec![("Calendar/get", args)]).await {
            Err(e) if self.nothing_shared(&e) => return Ok(Vec::new()),
            other => other?,
        };
        Ok(r[0]["list"].as_array().cloned().unwrap_or_default())
    }

    /// Every event (base events with their rules and overrides), paged.
    pub async fn all_events(&self) -> Result<Snapshot<Value>, JmapError> {
        let account = self.calendars_account();
        let (mut list, mut state) = (Vec::new(), String::new());
        loop {
            let query = json!({ "accountId": account, "position": list.len(), "limit": PAGE });
            let get = json!({
                "accountId": account,
                "#ids": { "resultOf": "c0", "name": "CalendarEvent/query", "path": "/ids" },
            });
            let r = match self
                .raw_call(
                    &USING,
                    vec![("CalendarEvent/query", query), ("CalendarEvent/get", get)],
                )
                .await
            {
                Err(e) if self.nothing_shared(&e) => break,
                other => other?,
            };
            if state.is_empty() {
                state = r[1]["state"].as_str().unwrap_or_default().to_owned();
            }
            let n = r[0]["ids"].as_array().map_or(0, Vec::len);
            list.extend(r[1]["list"].as_array().cloned().unwrap_or_default());
            if n < PAGE {
                break;
            }
        }
        Ok(Snapshot { state, list })
    }

    pub async fn event_changes(&self, since: &str) -> Result<Changes<Value>, JmapError> {
        let account = self.calendars_account();
        let mut state = since.to_owned();
        let (mut changed, mut destroyed) = (Vec::<String>::new(), Vec::<String>::new());
        loop {
            let args = json!({ "accountId": account, "sinceState": state, "maxChanges": 500 });
            let r = self
                .raw_call(&USING, vec![("CalendarEvent/changes", args)])
                .await
                .map_err(|e| match e {
                    JmapError::Rejected(m) if m.starts_with("cannotCalculateChanges") => {
                        JmapError::CannotCalculateChanges
                    }
                    // Nothing shared (any more): start over with an empty list.
                    e if self.nothing_shared(&e) => JmapError::CannotCalculateChanges,
                    other => other,
                })?;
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
        let mut events = Vec::new();
        for chunk in changed.chunks(PAGE) {
            let args = json!({ "accountId": account, "ids": chunk });
            let r = self
                .raw_call(&USING, vec![("CalendarEvent/get", args)])
                .await?;
            events.extend(r[0]["list"].as_array().cloned().unwrap_or_default());
        }
        Ok(Changes {
            new_state: state,
            has_more: false,
            changed: events,
            destroyed,
        })
    }

    async fn event_set(&self, mut args: Value, scheduling: bool) -> Result<Value, JmapError> {
        args["accountId"] = json!(self.calendars_account());
        args["sendSchedulingMessages"] = json!(scheduling);
        let r = self
            .raw_call(&USING, vec![("CalendarEvent/set", args)])
            .await?;
        for field in ["notCreated", "notUpdated", "notDestroyed"] {
            if let Some((_, e)) = r[0][field].as_object().and_then(|m| m.iter().next()) {
                return Err(set_error(e));
            }
        }
        Ok(r[0].clone())
    }

    /// Create an event; `scheduling` sends invitations to its participants.
    pub async fn create_event(&self, event: Value, scheduling: bool) -> Result<String, JmapError> {
        let r = self
            .event_set(json!({ "create": { "e": event } }), scheduling)
            .await?;
        Ok(r["created"]["e"]["id"]
            .as_str()
            .unwrap_or_default()
            .to_owned())
    }

    /// Patch an event; `scheduling` tells participants (or the organizer, for a reply).
    pub async fn update_event(
        &self,
        id: &str,
        patch: Map<String, Value>,
        scheduling: bool,
    ) -> Result<(), JmapError> {
        self.event_set(json!({ "update": { id: patch } }), scheduling)
            .await
            .map(|_| ())
    }

    /// Delete an event; `scheduling` cancels it for participants.
    pub async fn destroy_event(&self, id: &str, scheduling: bool) -> Result<(), JmapError> {
        self.event_set(json!({ "destroy": [id] }), scheduling)
            .await
            .map(|_| ())
    }

    /// Events in an iCalendar blob (e.g. an invitation attached to a mail),
    /// with their iTIP `method` ("request", "reply", "cancel", …).
    pub async fn parse_events(&self, blob_id: &str) -> Result<Vec<Value>, JmapError> {
        let args = json!({ "accountId": self.calendars_account(), "blobIds": [blob_id] });
        let r = self
            .raw_call(
                &["urn:ietf:params:jmap:core", CALENDARS, PARSE],
                vec![("CalendarEvent/parse", args)],
            )
            .await?;
        Ok(r[0]["parsed"][blob_id]
            .as_array()
            .cloned()
            .unwrap_or_default())
    }

    /// Create a calendar; returns its id.
    pub async fn create_calendar(
        &self,
        name: &str,
        color: Option<&str>,
        description: Option<&str>,
    ) -> Result<String, JmapError> {
        let mut cal = json!({ "name": name, "isSubscribed": true, "isVisible": true });
        if let Some(c) = color {
            cal["color"] = json!(c);
        }
        if let Some(d) = description {
            cal["description"] = json!(d);
        }
        let args = json!({ "accountId": self.calendars_account(), "create": { "k": cal } });
        let r = self.raw_call(&USING, vec![("Calendar/set", args)]).await?;
        if let Some(e) = r[0]["notCreated"]["k"].as_object() {
            return Err(set_error(&Value::Object(e.clone())));
        }
        r[0]["created"]["k"]["id"]
            .as_str()
            .map(str::to_owned)
            .ok_or_else(|| JmapError::Server("the calendar wasn't created".into()))
    }

    /// Delete a calendar with its events (Stalwart refuses a non-empty one
    /// without `onDestroyRemoveEvents`).
    pub async fn destroy_calendar(&self, id: &str) -> Result<(), JmapError> {
        let args = json!({ "accountId": self.calendars_account(), "destroy": [id],
                           "onDestroyRemoveEvents": true });
        let r = self.raw_call(&USING, vec![("Calendar/set", args)]).await?;
        match r[0]["notDestroyed"][id].as_object() {
            Some(e) if e["type"] != "notFound" => Err(set_error(&Value::Object(e.clone()))),
            _ => Ok(()),
        }
    }

    /// Upload iCalendar data and let the server read it (JSCalendar events,
    /// with their overrides folded in).
    pub async fn parse_ics(&self, data: Vec<u8>) -> Result<Vec<Value>, JmapError> {
        let blob = self.upload(data, "text/calendar").await?;
        self.parse_events(&blob).await
    }

    /// Create, change and delete events, in chunks, without telling anyone
    /// (no scheduling messages). A refused item is reported, not fatal.
    pub async fn apply_events(
        &self,
        create: &[Value],
        update: &[(String, Map<String, Value>)],
        destroy: &[String],
    ) -> Result<EventBatch, JmapError> {
        let mut out = EventBatch::default();
        let account = self.calendars_account();
        let note = |out: &mut EventBatch, e: &Value| {
            out.errors.push(match e["description"].as_str() {
                Some(d) => format!("{}: {d}", e["type"].as_str().unwrap_or("error")),
                None => e["type"].as_str().unwrap_or("error").to_owned(),
            });
        };
        for (n, chunk) in create.chunks(SET_CHUNK).enumerate() {
            let map: Map<String, Value> = chunk
                .iter()
                .enumerate()
                .map(|(i, v)| (format!("i{}", n * SET_CHUNK + i), v.clone()))
                .collect();
            let args = json!({ "accountId": account, "create": map,
                               "sendSchedulingMessages": false });
            let r = self
                .raw_call(&USING, vec![("CalendarEvent/set", args)])
                .await?;
            out.created += r[0]["created"].as_object().map_or(0, Map::len);
            for (k, e) in r[0]["notCreated"].as_object().into_iter().flatten() {
                let i: usize = k[1..].parse().unwrap_or_default();
                let taken = e["type"] == "invalidProperties"
                    && e["description"]
                        .as_str()
                        .is_some_and(|d| d.contains("already exists"));
                if taken {
                    out.uid_taken.push(i);
                } else {
                    note(&mut out, e);
                }
            }
        }
        for chunk in update.chunks(SET_CHUNK) {
            let map: Map<String, Value> = chunk
                .iter()
                .map(|(id, p)| (id.clone(), Value::Object(p.clone())))
                .collect();
            let args = json!({ "accountId": account, "update": map,
                               "sendSchedulingMessages": false });
            let r = self
                .raw_call(&USING, vec![("CalendarEvent/set", args)])
                .await?;
            out.updated += r[0]["updated"].as_object().map_or(0, Map::len);
            for e in r[0]["notUpdated"]
                .as_object()
                .into_iter()
                .flatten()
                .map(|(_, e)| e)
            {
                note(&mut out, e);
            }
        }
        for chunk in destroy.chunks(SET_CHUNK) {
            let args = json!({ "accountId": account, "destroy": chunk,
                               "sendSchedulingMessages": false });
            let r = self
                .raw_call(&USING, vec![("CalendarEvent/set", args)])
                .await?;
            out.destroyed += r[0]["destroyed"].as_array().map_or(0, Vec::len);
            for e in r[0]["notDestroyed"]
                .as_object()
                .into_iter()
                .flatten()
                .map(|(_, e)| e)
            {
                if e["type"] != "notFound" {
                    note(&mut out, e);
                }
            }
        }
        Ok(out)
    }

    /// The account's events with these UIDs (straight from the server).
    pub async fn events_by_uid(&self, uids: &[String]) -> Result<Vec<Value>, JmapError> {
        let account = self.calendars_account();
        let mut out = Vec::new();
        // A query + get pair per UID, 8 pairs per request (maxCallsInRequest 16).
        for chunk in uids.chunks(8) {
            let mut calls = Vec::new();
            for (i, uid) in chunk.iter().enumerate() {
                calls.push((
                    "CalendarEvent/query",
                    json!({ "accountId": account, "filter": { "uid": uid } }),
                ));
                calls.push((
                    "CalendarEvent/get",
                    json!({ "accountId": account,
                            "#ids": { "resultOf": format!("c{}", 2 * i),
                                      "name": "CalendarEvent/query", "path": "/ids" } }),
                ));
            }
            let r = self.raw_call(&USING, calls).await?;
            for pair in r.chunks(2) {
                if let Some(list) = pair.get(1).and_then(|g| g["list"].as_array()) {
                    out.extend(list.iter().cloned());
                }
            }
        }
        Ok(out)
    }

    /// This user's principal id (Stalwart: the calendars account id).
    pub fn own_principal_id(&self) -> String {
        self.calendars_account()
    }

    pub fn supports_availability(&self) -> bool {
        !self.mail_only && self.inner.session().has_capability(AVAILABILITY)
    }

    /// Busy times of a principal in [utc_start, utc_end) (RFC 3339 UTC):
    /// the server's `list` (`utcStart`, `utcEnd`, `busyStatus`).
    ///
    /// Stalwart (verified): works for any user's principal id without any
    /// sharing (no event details for others); finding the id by address
    /// needs directory queries, which are off by default.
    pub async fn availability(
        &self,
        principal_id: &str,
        utc_start: &str,
        utc_end: &str,
    ) -> Result<Vec<Value>, JmapError> {
        let args = json!({ "accountId": self.calendars_account(), "id": principal_id,
                           "utcStart": utc_start, "utcEnd": utc_end });
        let r = self
            .raw_call(
                &[
                    "urn:ietf:params:jmap:core",
                    CALENDARS,
                    PRINCIPALS,
                    AVAILABILITY,
                ],
                vec![("Principal/getAvailability", args)],
            )
            .await?;
        Ok(r[0]["list"].as_array().cloned().unwrap_or_default())
    }
}
