//! Bringing iCalendar in: events the server parsed (`CalendarEvent/parse`)
//! made ready to create, plans for an import or a subscription refresh, and
//! subscription URLs.
//!
//! Stalwart (v1.2, verified): an event UID is unique per *account* (a second
//! event with the same UID in any calendar is refused: `invalidProperties`
//! "An event with UID … already exists"), and parsed events carry a single
//! `recurrenceRule` object, which Tern turns into `recurrenceRules`.

use serde::Serialize;
use serde_json::{Map, Value, json};

/// A subscribed calendar's description starts with this, then the feed URL.
/// Readable in other apps, and how every Tern finds its subscriptions.
pub const FEED_PREFIX: &str = "Subscribed calendar: ";

/// Fields the server manages, or that only matter in an iTIP message.
const META: &[&str] = &[
    "id",
    "uid",
    "calendarIds",
    "baseEventId",
    "blobId",
    "method",
    "iCalendar",
    "isDraft",
    "isOrigin",
    "created",
    "updated",
    "version",
    // Stalwart counts updates itself.
    "sequence",
    "useDefaultAlerts",
    "mayInviteSelf",
    "mayInviteOthers",
    "hideAttendees",
    "utcStart",
    "utcEnd",
];

/// FNV-1a: a stable stand-in UID for events without one.
fn fnv(s: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in s.bytes() {
        h ^= u64::from(b);
        h = h.wrapping_mul(0x0100_0000_01b3);
    }
    h
}

/// A parsed event, ready to create: no server/iTIP fields or empty values,
/// `recurrenceRule` → `recurrenceRules`, and a UID (made from its content
/// when the file has none, so importing it again finds it).
pub fn normalize_parsed(parsed: &Value) -> Value {
    let mut v = parsed.clone();
    let Some(o) = v.as_object_mut() else {
        return v;
    };
    o.retain(|k, val| !val.is_null() && (k == "uid" || !META.contains(&k.as_str())));
    // Stalwart keeps iCalendar details it couldn't convert in nested
    // `iCalendar` objects (e.g. an alarm's DESCRIPTION) but doesn't store them.
    strip_icalendar(&mut v);
    let Some(o) = v.as_object_mut() else {
        return v;
    };
    if let Some(mut rule) = o.remove("recurrenceRule").filter(Value::is_object) {
        let has_list = o
            .get("recurrenceRules")
            .and_then(Value::as_array)
            .is_some_and(|l| !l.is_empty());
        if !has_list {
            rule["@type"] = json!("RecurrenceRule");
            o.insert("recurrenceRules".into(), json!([rule]));
        }
    }
    let has_uid = o
        .get("uid")
        .and_then(Value::as_str)
        .is_some_and(|u| !u.trim().is_empty());
    if !has_uid {
        let key = format!(
            "{}|{}|{}|{}",
            o.get("title").and_then(Value::as_str).unwrap_or_default(),
            o.get("start").and_then(Value::as_str).unwrap_or_default(),
            o.get("duration")
                .and_then(Value::as_str)
                .unwrap_or_default(),
            o.get("timeZone")
                .and_then(Value::as_str)
                .unwrap_or_default(),
        );
        o.insert("uid".into(), json!(format!("tern-{:016x}", fnv(&key))));
    }
    v
}

fn strip_icalendar(v: &mut Value) {
    match v {
        Value::Object(o) => {
            o.remove("iCalendar");
            o.values_mut().for_each(strip_icalendar);
        }
        Value::Array(a) => a.iter_mut().for_each(strip_icalendar),
        _ => {}
    }
}

/// The content of an event (what an import or refresh compares and sets).
fn content(v: &Value) -> Map<String, Value> {
    v.as_object()
        .map(|o| {
            o.iter()
                .filter(|(k, val)| !val.is_null() && !META.contains(&k.as_str()))
                .map(|(k, val)| (k.clone(), val.clone()))
                .collect()
        })
        .unwrap_or_default()
}

/// The patch making `existing` (server JSON) hold `new`'s content: changed
/// fields set, fields `new` doesn't have removed. Empty when they match.
pub fn replace_patch(existing: &Value, new: &Value) -> Map<String, Value> {
    let (old, new) = (content(existing), content(new));
    let mut p = Map::new();
    for (k, v) in &new {
        if old.get(k) != Some(v) {
            p.insert(k.clone(), v.clone());
        }
    }
    for k in old.keys() {
        if !new.contains_key(k) {
            p.insert(k.clone(), Value::Null);
        }
    }
    p
}

/// What an import or refresh is for.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlanMode {
    /// Into a calendar of mine: an event already in the account (same UID,
    /// any calendar) is updated where it is.
    Import,
    /// A subscription refresh: the calendar becomes the feed. Events that
    /// left the feed are deleted; a UID that lives in another calendar is
    /// skipped (UIDs are unique per account).
    Feed,
}

/// The changes an import or refresh makes.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ImportPlan {
    /// New events (with `calendarIds` set).
    pub create: Vec<Value>,
    /// (event id, patch).
    pub update: Vec<(String, Map<String, Value>)>,
    pub destroy: Vec<String>,
    pub unchanged: usize,
    pub skipped: usize,
}

/// Plan bringing `parsed` (already [`normalize_parsed`]) into `calendar`.
/// `existing`: the account's events (server JSON), at least those with the
/// same UIDs and, for a feed, all of the calendar's.
pub fn plan_import(
    existing: &[Value],
    parsed: &[Value],
    calendar: &str,
    mode: PlanMode,
) -> ImportPlan {
    let mut plan = ImportPlan::default();
    let in_calendar = |e: &Value| e["calendarIds"][calendar] == true;
    let mut seen: Vec<&str> = Vec::new();
    for new in parsed {
        let uid = new["uid"].as_str().unwrap_or_default();
        if seen.contains(&uid) {
            plan.skipped += 1; // the same event twice in one file
            continue;
        }
        seen.push(uid);
        let found = existing
            .iter()
            .filter(|e| e["uid"] == uid)
            .find(|e| mode == PlanMode::Import || in_calendar(e))
            .or_else(|| existing.iter().find(|e| e["uid"] == uid));
        match found {
            Some(e) if mode == PlanMode::Feed && !in_calendar(e) => plan.skipped += 1,
            Some(e) => {
                let patch = replace_patch(e, new);
                if patch.is_empty() {
                    plan.unchanged += 1;
                } else {
                    plan.update
                        .push((e["id"].as_str().unwrap_or_default().to_owned(), patch));
                }
            }
            None => {
                let mut v = new.clone();
                v["calendarIds"] = json!({ calendar: true });
                plan.create.push(v);
            }
        }
    }
    if mode == PlanMode::Feed {
        plan.destroy = existing
            .iter()
            .filter(|e| in_calendar(e))
            .filter(|e| !seen.contains(&e["uid"].as_str().unwrap_or_default()))
            .filter_map(|e| e["id"].as_str().map(str::to_owned))
            .collect();
    }
    plan
}

/// What an import or refresh did, for the UI.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportSummary {
    pub created: usize,
    pub updated: usize,
    pub unchanged: usize,
    pub deleted: usize,
    /// Left out: the same UID twice in the file, or (feeds) a UID that
    /// belongs to another calendar of the account.
    pub skipped: usize,
    /// Refused by the server (the first few reasons in `errors`).
    pub failed: usize,
    pub errors: Vec<String>,
}

/// A feed address as typed → the https URL to fetch. `webcal://` and
/// `webcals://` become https; plain http is only allowed for this computer
/// (tests). Errors are messages for the user.
pub fn feed_url(input: &str) -> Result<String, &'static str> {
    let s = input.trim();
    if s.is_empty() {
        return Err("enter the calendar's address");
    }
    if s.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err("that address isn't valid");
    }
    let lower = s.to_ascii_lowercase();
    let rest_at = |p: &str| s.get(p.len()..).unwrap_or_default();
    let (https, rest) = if lower.starts_with("webcals://") {
        (true, rest_at("webcals://"))
    } else if lower.starts_with("webcal://") {
        (true, rest_at("webcal://"))
    } else if lower.starts_with("https://") {
        (true, rest_at("https://"))
    } else if lower.starts_with("http://") {
        (false, rest_at("http://"))
    } else {
        return Err("use an https:// or webcal:// address");
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    if authority.contains('@') {
        return Err("addresses with a user name or password aren't supported");
    }
    let host = match authority.strip_prefix('[') {
        Some(v6) => v6.split(']').next().unwrap_or_default(),
        None => authority.split(':').next().unwrap_or_default(),
    };
    if host.is_empty() {
        return Err("that address isn't valid");
    }
    if !https && !matches!(host, "localhost" | "127.0.0.1" | "::1") {
        return Err("use an https:// or webcal:// address");
    }
    Ok(format!("{}://{rest}", if https { "https" } else { "http" }))
}

/// The description that marks a calendar as a subscription to `url`.
pub fn feed_description(url: &str) -> String {
    format!("{FEED_PREFIX}{url}")
}

/// The feed URL of a subscribed calendar (from its description), if it is one.
pub fn subscription_url(description: Option<&str>) -> Option<String> {
    let rest = description?.strip_prefix(FEED_PREFIX)?;
    let url = rest.lines().next()?.trim();
    feed_url(url).ok()
}

#[cfg(test)]
mod tests;
