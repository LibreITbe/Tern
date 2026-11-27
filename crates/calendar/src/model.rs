//! Tern's view of calendars and events, and the JSON going to the server.

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

use crate::duration::{format_duration, parse_duration};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Calendar {
    pub id: String,
    pub name: String,
    pub color: Option<String>,
    pub is_default: bool,
    pub sort_order: u32,
    pub may_write: bool,
    pub is_visible: bool,
    /// A subscribed feed's URL (read-only in Tern: the feed rewrites it).
    pub subscription: Option<String>,
}

pub fn calendar_from_json(v: &Value) -> Calendar {
    let subscription = crate::subscription_url(v["description"].as_str());
    Calendar {
        id: v["id"].as_str().unwrap_or_default().to_owned(),
        name: v["name"].as_str().unwrap_or("Calendar").to_owned(),
        color: v["color"].as_str().map(str::to_owned),
        is_default: v["isDefault"].as_bool().unwrap_or(false),
        sort_order: v["sortOrder"].as_u64().unwrap_or(0) as u32,
        may_write: v["myRights"]["mayWriteAll"].as_bool().unwrap_or(true) && subscription.is_none(),
        is_visible: v["isVisible"].as_bool().unwrap_or(true),
        subscription,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum Role {
    /// The organizer.
    Owner,
    #[default]
    Required,
    Optional,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "kebab-case")]
pub enum ParticipationStatus {
    #[default]
    NeedsAction,
    Accepted,
    Declined,
    Tentative,
    Delegated,
}

impl ParticipationStatus {
    fn as_str(self) -> &'static str {
        match self {
            Self::NeedsAction => "needs-action",
            Self::Accepted => "accepted",
            Self::Declined => "declined",
            Self::Tentative => "tentative",
            Self::Delegated => "delegated",
        }
    }
    fn parse(s: &str) -> Self {
        match s {
            "accepted" => Self::Accepted,
            "declined" => Self::Declined,
            "tentative" => Self::Tentative,
            "delegated" => Self::Delegated,
            _ => Self::NeedsAction,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Participant {
    /// Key in the event's map (None for a new one).
    #[serde(default)]
    pub key: Option<String>,
    pub name: String,
    pub email: String,
    pub role: Role,
    pub status: ParticipationStatus,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Alert {
    #[serde(default)]
    pub key: Option<String>,
    /// Before the start (negative: after).
    pub minutes_before: i64,
}

/// A repeat rule Tern can edit. Rules it can't edit are kept as they are
/// (`Event::recurrence_custom`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Recurrence {
    /// "daily", "weekly", "monthly" or "yearly".
    pub frequency: String,
    pub interval: u32,
    pub count: Option<u32>,
    /// Last day (YYYY-MM-DD, in the event's time zone).
    pub until: Option<String>,
    /// Weekdays ("mo", "tu", …) for weekly rules.
    #[serde(default)]
    pub by_day: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Event {
    /// Server id ("" for a new event).
    pub id: String,
    pub uid: String,
    pub calendar_ids: Vec<String>,
    pub title: String,
    pub description: String,
    pub location: String,
    /// The video call's link (the first web `virtualLocations` entry; "" = none).
    pub video_call: String,
    /// Local start "YYYY-MM-DDTHH:MM:SS" in `time_zone` (None: floating).
    pub start: String,
    pub time_zone: Option<String>,
    /// An all-day event (dates, no times).
    pub all_day: bool,
    pub duration_secs: i64,
    pub recurrence: Option<Recurrence>,
    /// Repeats by rules Tern can't edit (they're kept).
    pub recurrence_custom: bool,
    /// Some instances were moved, changed or removed.
    pub has_overrides: bool,
    pub alerts: Vec<Alert>,
    pub use_default_alerts: bool,
    pub participants: Vec<Participant>,
    /// The organizer's address (from `organizerCalendarAddress`, without "mailto:").
    pub organizer: Option<String>,
    /// "confirmed", "tentative" or "cancelled".
    pub status: String,
    /// Shows as busy (vs free) for availability.
    pub busy: bool,
}

fn mailto(addr: &str) -> String {
    let a = addr.trim();
    if a.to_lowercase().starts_with("mailto:") {
        a.to_owned()
    } else {
        format!("mailto:{a}")
    }
}

fn strip_mailto(s: &str) -> String {
    s.strip_prefix("mailto:")
        .or_else(|| s.strip_prefix("MAILTO:"))
        .unwrap_or(s)
        .to_owned()
}

fn participant_email(p: &Value) -> Option<String> {
    p["calendarAddress"]
        .as_str()
        .map(strip_mailto)
        .or_else(|| p["sendTo"]["imip"].as_str().map(strip_mailto))
        .or_else(|| p["email"].as_str().map(str::to_owned))
}

fn recurrence_from(event: &Value) -> (Option<Recurrence>, bool) {
    let list = crate::recurrence_rules(event);
    if list.is_empty() {
        return (None, false);
    }
    let r = &list[0];
    let simple_keys = [
        "@type",
        "frequency",
        "interval",
        "count",
        "until",
        "byDay",
        "rscale",
        "skip",
        "firstDayOfWeek",
    ];
    let editable = list.len() == 1
        && r.as_object()
            .is_some_and(|o| o.keys().all(|k| simple_keys.contains(&k.as_str())))
        && r["byDay"]
            .as_array()
            .is_none_or(|d| d.iter().all(|x| x["nthOfPeriod"].is_null()))
        && (r["byDay"].is_null() || r["frequency"] == "weekly");
    let frequency = r["frequency"].as_str().unwrap_or("daily").to_owned();
    let rec = Recurrence {
        frequency,
        interval: r["interval"].as_u64().unwrap_or(1) as u32,
        count: r["count"].as_u64().map(|c| c as u32),
        until: r["until"]
            .as_str()
            .and_then(|u| u.get(..10))
            .map(str::to_owned),
        by_day: r["byDay"]
            .as_array()
            .map(|d| {
                d.iter()
                    .filter_map(|x| x["day"].as_str().map(str::to_owned))
                    .collect()
            })
            .unwrap_or_default(),
    };
    (Some(rec), !editable)
}

/// Tern's view of a server event.
pub fn event_from_json(v: &Value) -> Event {
    let (recurrence, recurrence_custom) = recurrence_from(v);
    let alerts = v["alerts"]
        .as_object()
        .map(|m| {
            m.iter()
                .filter_map(|(k, a)| {
                    if a["trigger"]["@type"] != "OffsetTrigger" && a["trigger"]["offset"].is_null()
                    {
                        return None;
                    }
                    if a["trigger"]["relativeTo"] == "end" {
                        return None;
                    }
                    let secs = parse_duration(a["trigger"]["offset"].as_str()?)?;
                    Some(Alert {
                        key: Some(k.clone()),
                        minutes_before: -secs / 60,
                    })
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    let mut alerts = alerts;
    alerts.sort_by_key(|a| -a.minutes_before);
    let mut participants: Vec<Participant> = v["participants"]
        .as_object()
        .map(|m| {
            m.iter()
                .filter_map(|(k, p)| {
                    let roles = &p["roles"];
                    let role = if roles["owner"] == true || roles["chair"] == true {
                        Role::Owner
                    } else if roles["optional"] == true {
                        Role::Optional
                    } else {
                        Role::Required
                    };
                    Some(Participant {
                        key: Some(k.clone()),
                        name: p["name"].as_str().unwrap_or_default().to_owned(),
                        email: participant_email(p)?,
                        role,
                        status: ParticipationStatus::parse(
                            p["participationStatus"].as_str().unwrap_or_default(),
                        ),
                    })
                })
                .collect()
        })
        .unwrap_or_default();
    participants.sort_by(|a, b| {
        (a.role != Role::Owner)
            .cmp(&(b.role != Role::Owner))
            .then(a.email.cmp(&b.email))
    });
    let organizer = v["organizerCalendarAddress"]
        .as_str()
        .map(strip_mailto)
        .or_else(|| {
            participants
                .iter()
                .find(|p| p.role == Role::Owner)
                .map(|p| p.email.clone())
        });
    Event {
        id: v["id"].as_str().unwrap_or_default().to_owned(),
        uid: v["uid"].as_str().unwrap_or_default().to_owned(),
        calendar_ids: v["calendarIds"]
            .as_object()
            .map(|m| {
                m.iter()
                    .filter(|(_, on)| **on == json!(true))
                    .map(|(k, _)| k.clone())
                    .collect()
            })
            .unwrap_or_default(),
        title: v["title"].as_str().unwrap_or_default().to_owned(),
        description: v["description"].as_str().unwrap_or_default().to_owned(),
        location: v["locations"]
            .as_object()
            .and_then(|m| m.values().find_map(|l| l["name"].as_str()))
            .unwrap_or_default()
            .to_owned(),
        video_call: crate::meeting::virtual_location(v)
            .map(|(_, url)| url)
            .unwrap_or_default(),
        start: v["start"].as_str().unwrap_or_default().to_owned(),
        time_zone: v["timeZone"].as_str().map(str::to_owned),
        all_day: v["showWithoutTime"].as_bool().unwrap_or(false),
        duration_secs: v["duration"].as_str().and_then(parse_duration).unwrap_or(0),
        recurrence,
        recurrence_custom,
        has_overrides: v["recurrenceOverrides"]
            .as_object()
            .is_some_and(|m| !m.is_empty()),
        alerts,
        use_default_alerts: v["useDefaultAlerts"].as_bool().unwrap_or(false),
        participants,
        organizer,
        status: v["status"].as_str().unwrap_or("confirmed").to_owned(),
        busy: v["freeBusyStatus"].as_str() != Some("free"),
    }
}

fn rule_json(r: &Recurrence, time_zone_end: &str) -> Value {
    let mut rule = json!({ "@type": "RecurrenceRule", "frequency": r.frequency });
    if r.interval > 1 {
        rule["interval"] = json!(r.interval);
    }
    if let Some(c) = r.count {
        rule["count"] = json!(c);
    } else if let Some(u) = &r.until {
        // The whole last day.
        rule["until"] = json!(format!("{u}{time_zone_end}"));
    }
    if r.frequency == "weekly" && !r.by_day.is_empty() {
        rule["byDay"] = Value::Array(
            r.by_day
                .iter()
                .map(|d| json!({ "@type": "NDay", "day": d }))
                .collect(),
        );
    }
    rule
}

fn alerts_json(alerts: &[Alert]) -> Value {
    let mut map = Map::new();
    for (i, a) in alerts.iter().enumerate() {
        let key = a.key.clone().unwrap_or_else(|| format!("a{}", i + 1));
        map.insert(
            key,
            json!({ "@type": "Alert", "action": "display",
                    "trigger": { "@type": "OffsetTrigger", "offset": format_duration(-a.minutes_before * 60) } }),
        );
    }
    Value::Object(map)
}

fn participants_json(original: Option<&Value>, list: &[Participant]) -> Value {
    let mut map = Map::new();
    let mut n = 1;
    for p in list {
        let base = p
            .key
            .as_ref()
            .and_then(|k| original.and_then(|o| o[k].as_object()))
            .cloned();
        let key = match (&p.key, &base) {
            (Some(k), Some(_)) => k.clone(),
            _ => loop {
                let k = format!("p{n}");
                n += 1;
                if original.is_none_or(|o| o[&k].is_null())
                    && !list.iter().any(|x| x.key.as_deref() == Some(&k))
                {
                    break k;
                }
            },
        };
        let mut entry = base.unwrap_or_default();
        entry.insert("@type".into(), json!("Participant"));
        if !p.name.trim().is_empty() {
            entry.insert("name".into(), json!(p.name.trim()));
        }
        entry.insert("calendarAddress".into(), json!(mailto(&p.email)));
        entry.remove("sendTo");
        let roles = match p.role {
            Role::Owner => json!({ "owner": true, "attendee": true }),
            Role::Required => json!({ "attendee": true }),
            Role::Optional => json!({ "attendee": true, "optional": true }),
        };
        entry.insert("roles".into(), roles);
        entry.insert("participationStatus".into(), json!(p.status.as_str()));
        if p.role != Role::Owner && p.status == ParticipationStatus::NeedsAction {
            entry.insert("expectReply".into(), json!(true));
        }
        map.insert(key, Value::Object(entry));
    }
    Value::Object(map)
}

/// A JSCalendar virtual location for a video call.
fn video_location(url: &str) -> Value {
    json!({
        "@type": "VirtualLocation",
        "name": "Video call",
        "uri": url,
        "features": { "video": true, "audio": true, "screen": true, "chat": true },
    })
}

/// The JSON for a new event in `calendar`. With attendees, `own_email`
/// becomes the organizer (replies go there).
pub fn card_for_new_event(e: &Event, calendar: &str, own_email: Option<&str>) -> Value {
    let mut v = json!({
        "@type": "Event",
        "calendarIds": { calendar: true },
        "title": e.title.trim(),
        "start": e.start,
        "duration": format_duration(e.duration_secs.max(0)),
        "showWithoutTime": e.all_day,
        "freeBusyStatus": if e.busy { "busy" } else { "free" },
    });
    let o = v.as_object_mut().expect("object");
    if let Some(tz) = e.time_zone.as_ref().filter(|_| !e.all_day) {
        o.insert("timeZone".into(), json!(tz));
    }
    if !e.description.trim().is_empty() {
        o.insert("description".into(), json!(e.description.trim()));
    }
    if !e.location.trim().is_empty() {
        o.insert(
            "locations".into(),
            json!({ "l1": { "@type": "Location", "name": e.location.trim() } }),
        );
    }
    if let Some(url) = crate::meeting::safe_link(&e.video_call) {
        o.insert(
            "virtualLocations".into(),
            json!({ "v1": video_location(&url) }),
        );
    }
    if let Some(r) = &e.recurrence {
        o.insert(
            "recurrenceRules".into(),
            json!([rule_json(
                r,
                if e.all_day { "T00:00:00" } else { "T23:59:59" }
            )]),
        );
    }
    if !e.alerts.is_empty() {
        o.insert("alerts".into(), alerts_json(&e.alerts));
    }
    let attendees: Vec<&Participant> = e
        .participants
        .iter()
        .filter(|p| p.role != Role::Owner)
        .collect();
    if !attendees.is_empty()
        && let Some(me) = own_email
    {
        let mut all = vec![Participant {
            key: None,
            name: String::new(),
            email: me.to_owned(),
            role: Role::Owner,
            status: ParticipationStatus::Accepted,
        }];
        all.extend(attendees.into_iter().cloned());
        o.insert("participants".into(), participants_json(None, &all));
        o.insert("replyTo".into(), json!({ "imip": mailto(me) }));
    }
    v
}

/// The patch turning `server` into `edited` (Tern's fields, only what changed).
pub fn event_patch(server: &Value, edited: &Event) -> Map<String, Value> {
    let before = event_from_json(server);
    let e = edited;
    let mut p = Map::new();
    let mut set = |k: &str, v: Value| {
        p.insert(k.into(), v);
    };
    if e.title.trim() != before.title {
        set("title", json!(e.title.trim()));
    }
    if e.description.trim() != before.description.trim() {
        set("description", json!(e.description.trim()));
    }
    if e.location.trim() != before.location {
        let key = server["locations"]
            .as_object()
            .and_then(|m| m.keys().next().cloned())
            .unwrap_or_else(|| "l1".into());
        set(
            "locations",
            if e.location.trim().is_empty() {
                Value::Null
            } else {
                json!({ key: { "@type": "Location", "name": e.location.trim() } })
            },
        );
    }
    let call = crate::meeting::safe_link(&e.video_call).unwrap_or_default();
    if call != before.video_call {
        match crate::meeting::virtual_location(server) {
            // Only that entry: other virtual locations (phone dial-ins…) stay.
            Some((key, _)) => set(
                &format!("virtualLocations/{key}"),
                if call.is_empty() {
                    Value::Null
                } else {
                    video_location(&call)
                },
            ),
            None if !call.is_empty() => {
                if server["virtualLocations"].is_object() {
                    set("virtualLocations/tern-video", video_location(&call));
                } else {
                    set("virtualLocations", json!({ "v1": video_location(&call) }));
                }
            }
            None => {}
        }
    }
    if e.start != before.start {
        set("start", json!(e.start));
    }
    if e.all_day != before.all_day {
        set("showWithoutTime", json!(e.all_day));
    }
    let tz = if e.all_day { None } else { e.time_zone.clone() };
    if tz != before.time_zone {
        set("timeZone", tz.map(Value::String).unwrap_or(Value::Null));
    }
    if e.duration_secs != before.duration_secs {
        set("duration", json!(format_duration(e.duration_secs.max(0))));
    }
    if !before.recurrence_custom && e.recurrence != before.recurrence {
        set(
            "recurrenceRules",
            match &e.recurrence {
                Some(r) => json!([rule_json(
                    r,
                    if e.all_day { "T00:00:00" } else { "T23:59:59" }
                )]),
                None => Value::Null,
            },
        );
        if server.get("recurrenceRule").is_some_and(|r| !r.is_null()) {
            // Stalwart's single-rule form (from iCalendar): replaced by the list.
            set("recurrenceRule", Value::Null);
        }
    }
    if e.alerts != before.alerts {
        set(
            "alerts",
            if e.alerts.is_empty() {
                Value::Null
            } else {
                alerts_json(&e.alerts)
            },
        );
        set("useDefaultAlerts", json!(false));
    }
    if e.participants != before.participants {
        set(
            "participants",
            if e.participants.is_empty() {
                Value::Null
            } else {
                participants_json(server.get("participants"), &e.participants)
            },
        );
    }
    if e.status != before.status && !e.status.is_empty() {
        set("status", json!(e.status));
    }
    if e.busy != before.busy {
        set(
            "freeBusyStatus",
            json!(if e.busy { "busy" } else { "free" }),
        );
    }
    if e.calendar_ids != before.calendar_ids && !e.calendar_ids.is_empty() {
        set(
            "calendarIds",
            Value::Object(
                e.calendar_ids
                    .iter()
                    .map(|c| (c.clone(), json!(true)))
                    .collect(),
            ),
        );
    }
    p
}

/// Answer an invitation: set our participant's status. None if we aren't
/// invited (no participant with one of `own_addresses`).
pub fn rsvp_patch(
    server: &Value,
    own_addresses: &[String],
    status: ParticipationStatus,
) -> Option<Map<String, Value>> {
    let lower: Vec<String> = own_addresses.iter().map(|a| a.to_lowercase()).collect();
    let (key, _) = server["participants"]
        .as_object()?
        .iter()
        .find(|(_, p)| participant_email(p).is_some_and(|e| lower.contains(&e.to_lowercase())))?;
    let mut p = Map::new();
    p.insert(
        format!("participants/{key}/participationStatus"),
        json!(status.as_str()),
    );
    Some(p)
}

#[cfg(test)]
mod tests;
