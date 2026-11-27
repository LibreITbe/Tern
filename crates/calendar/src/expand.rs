//! The instances of an event in a time window.

use chrono::{DateTime, Local, NaiveDate, NaiveDateTime, Offset, TimeZone, Utc};
use rrule::RRuleSet;
use serde::Serialize;
use serde_json::Value;

use crate::duration::parse_duration;

/// At most this many instances per event and window.
const MAX_INSTANCES: u16 = 2000;
const LOCAL_FORMAT: &str = "%Y-%m-%dT%H:%M:%S";

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Occurrence {
    pub event_id: String,
    /// The instance's original start (local), for recurring events.
    pub recurrence_id: Option<String>,
    /// Unix seconds. For all-day events: local midnight of `start_date`.
    pub start_utc: i64,
    pub end_utc: i64,
    pub all_day: bool,
    /// All-day events: first day and the day after the last (YYYY-MM-DD).
    pub start_date: Option<String>,
    pub end_date: Option<String>,
    pub title: String,
    pub location: String,
    pub status: String,
    pub recurring: bool,
    /// The video call to join, if any (`crate::meeting_link`).
    pub meeting: Option<crate::MeetingLink>,
}

#[derive(Clone, Copy)]
enum Zone {
    Named(chrono_tz::Tz),
    /// Floating times and all-day dates: the computer's own time zone.
    Local,
}

impl Zone {
    fn of(v: &Value) -> Zone {
        if v["showWithoutTime"] == true {
            return Zone::Local;
        }
        match v["timeZone"]
            .as_str()
            .and_then(|t| t.parse::<chrono_tz::Tz>().ok())
        {
            Some(tz) => Zone::Named(tz),
            None => Zone::Local,
        }
    }

    /// Local wall time → unix seconds (DST gaps move forward, overlaps take the first).
    fn utc(self, local: NaiveDateTime) -> i64 {
        fn pick<Tz: TimeZone>(tz: &Tz, t: NaiveDateTime) -> i64 {
            for shift in [0, 1, 2] {
                let candidate = t + chrono::Duration::hours(shift);
                if let Some(dt) = tz.from_local_datetime(&candidate).earliest() {
                    return dt.timestamp();
                }
            }
            t.and_utc().timestamp()
        }
        match self {
            Zone::Named(tz) => pick(&tz, local),
            Zone::Local => pick(&Local, local),
        }
    }

    fn rrule_tzid(self) -> Option<&'static str> {
        match self {
            Zone::Named(tz) => Some(tz.name()),
            Zone::Local => None,
        }
    }
}

pub(crate) fn parse_local(s: &str) -> Option<NaiveDateTime> {
    NaiveDateTime::parse_from_str(s.get(..19)?, LOCAL_FORMAT)
        .ok()
        .or_else(|| {
            NaiveDate::parse_from_str(s.get(..10)?, "%Y-%m-%d")
                .ok()?
                .and_hms_opt(0, 0, 0)
        })
}

/// Local time in a named zone (or floating) → unix seconds.
pub fn utc_of(local: &str, time_zone: Option<&str>) -> Option<i64> {
    let t = parse_local(local)?;
    let zone = match time_zone.and_then(|z| z.parse::<chrono_tz::Tz>().ok()) {
        Some(tz) => Zone::Named(tz),
        None => Zone::Local,
    };
    Some(zone.utc(t))
}

/// A JSCalendar RecurrenceRule as an RFC 5545 RRULE value (for expanding:
/// UNTIL always in UTC).
fn rrule_line(r: &Value, zone: Zone) -> Option<String> {
    rrule_value(r, |u| {
        let utc = DateTime::<Utc>::from_timestamp(zone.utc(u), 0)?;
        Some(utc.format("%Y%m%dT%H%M%SZ").to_string())
    })
}

/// A JSCalendar RecurrenceRule as an RRULE value; `until` writes the
/// (local) UNTIL time.
pub(crate) fn rrule_value(
    r: &Value,
    until: impl Fn(NaiveDateTime) -> Option<String>,
) -> Option<String> {
    let freq = r["frequency"].as_str()?.to_uppercase();
    let mut parts = vec![format!("FREQ={freq}")];
    if let Some(i) = r["interval"].as_u64().filter(|i| *i > 1) {
        parts.push(format!("INTERVAL={i}"));
    }
    if let Some(c) = r["count"].as_u64() {
        parts.push(format!("COUNT={c}"));
    } else if let Some(u) = r["until"].as_str().and_then(parse_local) {
        parts.push(format!("UNTIL={}", until(u)?));
    }
    if let Some(days) = r["byDay"].as_array().filter(|d| !d.is_empty()) {
        let list: Vec<String> = days
            .iter()
            .filter_map(|d| {
                let day = d["day"].as_str()?.to_uppercase();
                Some(match d["nthOfPeriod"].as_i64() {
                    Some(n) => format!("{n}{day}"),
                    None => day,
                })
            })
            .collect();
        parts.push(format!("BYDAY={}", list.join(",")));
    }
    for (key, name) in [
        ("byMonthDay", "BYMONTHDAY"),
        ("byYearDay", "BYYEARDAY"),
        ("byWeekNo", "BYWEEKNO"),
        ("byHour", "BYHOUR"),
        ("byMinute", "BYMINUTE"),
        ("bySecond", "BYSECOND"),
        ("bySetPosition", "BYSETPOS"),
    ] {
        if let Some(list) = r[key].as_array().filter(|l| !l.is_empty()) {
            let nums: Vec<String> = list
                .iter()
                .filter_map(|n| n.as_i64().map(|n| n.to_string()))
                .collect();
            parts.push(format!("{name}={}", nums.join(",")));
        }
    }
    if let Some(months) = r["byMonth"].as_array().filter(|l| !l.is_empty()) {
        // JSCalendar months are strings ("3", or "3L" for leap months, which we skip).
        let nums: Vec<String> = months
            .iter()
            .filter_map(|m| m.as_str()?.parse::<u32>().ok().map(|n| n.to_string()))
            .collect();
        if !nums.is_empty() {
            parts.push(format!("BYMONTH={}", nums.join(",")));
        }
    }
    if let Some(w) = r["firstDayOfWeek"].as_str() {
        parts.push(format!("WKST={}", w.to_uppercase()));
    }
    Some(parts.join(";"))
}

/// The local start times (as strings) of all instances in [from, to) of the rules.
fn rule_starts(
    v: &Value,
    start: NaiveDateTime,
    zone: Zone,
    from: i64,
    to: i64,
    duration: i64,
) -> Vec<String> {
    let dtstart = start.format("%Y%m%dT%H%M%S");
    let mut text = match zone.rrule_tzid() {
        Some(tz) => format!("DTSTART;TZID={tz}:{dtstart}"),
        None => format!("DTSTART:{dtstart}"),
    };
    let mut any = false;
    for r in &crate::recurrence_rules(v) {
        if let Some(line) = rrule_line(r, zone) {
            text.push_str(&format!("\nRRULE:{line}"));
            any = true;
        }
    }
    for r in v["excludedRecurrenceRules"]
        .as_array()
        .into_iter()
        .flatten()
    {
        if let Some(line) = rrule_line(r, zone) {
            text.push_str(&format!("\nEXRULE:{line}"));
        }
    }
    if !any {
        return vec![start.format(LOCAL_FORMAT).to_string()];
    }
    let Ok(set) = text.parse::<RRuleSet>() else {
        // A rule we can't read: show the first instance only.
        return vec![start.format(LOCAL_FORMAT).to_string()];
    };
    let tz = match zone {
        Zone::Named(t) => rrule::Tz::Tz(t),
        Zone::Local => rrule::Tz::LOCAL,
    };
    let after = DateTime::<Utc>::from_timestamp(from - duration.max(0) - 1, 0)
        .unwrap_or_default()
        .with_timezone(&tz);
    let before = DateTime::<Utc>::from_timestamp(to, 0)
        .unwrap_or_default()
        .with_timezone(&tz);
    set.after(after)
        .before(before)
        .all(MAX_INSTANCES)
        .dates
        .into_iter()
        .map(|d| d.naive_local().format(LOCAL_FORMAT).to_string())
        .collect()
}

fn occurrence(
    v: &Value,
    event_id: &str,
    recurrence_id: Option<String>,
    recurring: bool,
) -> Option<Occurrence> {
    let zone = Zone::of(v);
    let start = parse_local(v["start"].as_str()?)?;
    let duration = v["duration"]
        .as_str()
        .and_then(parse_duration)
        .unwrap_or(0)
        .max(0);
    let all_day = v["showWithoutTime"] == true;
    let start_utc = zone.utc(start);
    let (start_date, end_date) = if all_day {
        let days = ((duration + 86_399) / 86_400).max(1);
        let first = start.date();
        let after_last = first + chrono::Duration::days(days);
        (
            Some(first.format("%Y-%m-%d").to_string()),
            Some(after_last.format("%Y-%m-%d").to_string()),
        )
    } else {
        (None, None)
    };
    let end_utc = if all_day {
        let d = NaiveDate::parse_from_str(end_date.as_deref()?, "%Y-%m-%d")
            .ok()?
            .and_hms_opt(0, 0, 0)?;
        zone.utc(d)
    } else {
        start_utc + duration
    };
    Some(Occurrence {
        event_id: event_id.to_owned(),
        recurrence_id,
        start_utc,
        end_utc,
        all_day,
        start_date,
        end_date,
        title: v["title"].as_str().unwrap_or_default().to_owned(),
        location: v["locations"]
            .as_object()
            .and_then(|m| m.values().find_map(|l| l["name"].as_str()))
            .unwrap_or_default()
            .to_owned(),
        status: v["status"].as_str().unwrap_or("confirmed").to_owned(),
        recurring,
        meeting: crate::meeting_link(v),
    })
}

/// Apply a recurrence override (a patch) to the base event.
pub(crate) fn patched(base: &Value, patch: &Value, recurrence_id: &str) -> Value {
    let mut v = base.clone();
    // An instance starts at its recurrence id unless the override moves it.
    v["start"] = Value::String(recurrence_id.to_owned());
    if let Some(m) = patch.as_object() {
        for (path, value) in m {
            let parts: Vec<&str> = path.split('/').collect();
            let mut target = &mut v;
            for p in &parts[..parts.len() - 1] {
                target = &mut target[*p];
            }
            let last = parts[parts.len() - 1];
            if value.is_null() {
                if let Some(o) = target.as_object_mut() {
                    o.remove(last);
                }
            } else {
                target[last] = value.clone();
            }
        }
    }
    v
}

/// Is `recurrence_id` (local start) one of the instances the event's rules
/// make? (Overrides for other dates are extra instances: RDATE.)
pub(crate) fn is_rule_instance(event: &Value, recurrence_id: &str) -> bool {
    let (Some(start), Some(rid)) = (
        event["start"].as_str().and_then(parse_local),
        parse_local(recurrence_id),
    ) else {
        return false;
    };
    let zone = Zone::of(event);
    let at = zone.utc(rid);
    let rid = rid.format(LOCAL_FORMAT).to_string();
    rule_starts(event, start, zone, at, at + 1, 0).contains(&rid)
}

/// Instances of `event` (server JSON) overlapping [from, to) (unix seconds),
/// sorted by start.
pub fn occurrences(event: &Value, from: i64, to: i64) -> Vec<Occurrence> {
    if crate::is_task(event) {
        return vec![]; // tasks are listed on their own, by due date
    }
    let id = event["id"].as_str().unwrap_or_default();
    let Some(start) = event["start"].as_str().and_then(parse_local) else {
        return vec![];
    };
    let zone = Zone::of(event);
    let duration = event["duration"]
        .as_str()
        .and_then(parse_duration)
        .unwrap_or(0);
    let overrides = event["recurrenceOverrides"].as_object();
    let recurring =
        !crate::recurrence_rules(event).is_empty() || overrides.is_some_and(|o| !o.is_empty());
    if !recurring {
        return occurrence(event, id, None, false)
            .filter(|o| {
                o.end_utc > from && o.start_utc < to
                    || o.start_utc == o.end_utc && o.start_utc >= from && o.start_utc < to
            })
            .into_iter()
            .collect();
    }
    let mut ids = rule_starts(event, start, zone, from, to, duration);
    // Overrides for dates outside the rules are extra instances (RDATE).
    if let Some(o) = overrides {
        for rid in o.keys() {
            if !ids.contains(rid) {
                ids.push(rid.clone());
            }
        }
    }
    let mut out: Vec<Occurrence> = ids
        .into_iter()
        .filter_map(|rid| {
            let patch = overrides.and_then(|o| o.get(&rid));
            if patch.is_some_and(|p| p["excluded"] == true) {
                return None;
            }
            let v = match patch {
                Some(p) => patched(event, p, &rid),
                None => {
                    let mut v = event.clone();
                    v["start"] = Value::String(rid.clone());
                    v
                }
            };
            occurrence(&v, id, Some(rid), true)
        })
        .filter(|o| {
            o.end_utc > from && o.start_utc < to
                || o.start_utc == o.end_utc && o.start_utc >= from && o.start_utc < to
        })
        .collect();
    out.sort_by_key(|o| o.start_utc);
    out
}

/// Seconds east of UTC in `zone` at `utc` (for tests and display).
#[allow(dead_code)]
pub(crate) fn offset_at(zone: &str, utc: i64) -> Option<i32> {
    let tz: chrono_tz::Tz = zone.parse().ok()?;
    let dt = DateTime::<Utc>::from_timestamp(utc, 0)?.with_timezone(&tz);
    Some(dt.offset().fix().local_minus_utc())
}

#[cfg(test)]
mod tests;
