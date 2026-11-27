//! JSCalendar → iCalendar (RFC 5545) for exporting a calendar as an .ics
//! file. Stalwart (v1.2) has no JMAP way to hand out iCalendar (events have
//! no blob; only CalDAV, which Tern doesn't speak), so Tern writes it.
//!
//! Covered: title, description, location, start / duration / time zone
//! (TZID with a generated VTIMEZONE), all-day dates, recurrence rules,
//! excluded and changed instances (EXDATE, RECURRENCE-ID components, RDATE
//! for extra dates), alerts (VALARM), organizer and attendees, status,
//! free/busy (TRANSP), keywords (CATEGORIES), privacy (CLASS), priority,
//! sequence; tasks as VTODO. Text is escaped and lines folded at 75 octets.

use chrono::{DateTime, Datelike, NaiveDate, NaiveDateTime, Offset, TimeZone, Utc};
use chrono_tz::{OffsetComponents, OffsetName, Tz};
use serde_json::Value;

use crate::duration::parse_duration;
use crate::expand::{is_rule_instance, parse_local, patched, rrule_value};

const PRODID: &str = "-//Tern//Tern Calendar//EN";

/// Zones written as UTC ("…Z") instead of a TZID.
fn is_utc(zone: &str) -> bool {
    matches!(
        zone,
        "UTC" | "Etc/UTC" | "Etc/GMT" | "GMT" | "Etc/Zulu" | "Zulu" | "Etc/Universal"
    )
}

// --- text ---------------------------------------------------------------------------

/// TEXT value escaping (RFC 5545 §3.3.11).
fn escape_text(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.replace("\r\n", "\n").chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            ';' => out.push_str("\\;"),
            ',' => out.push_str("\\,"),
            '\n' | '\r' => out.push_str("\\n"),
            c if c.is_control() && c != '\t' => {}
            c => out.push(c),
        }
    }
    out
}

/// A parameter value: no quotes or control characters; quoted when it holds
/// `:`, `;` or `,`.
fn param(s: &str) -> String {
    let clean: String = s.chars().filter(|c| *c != '"' && !c.is_control()).collect();
    if clean.contains([':', ';', ',']) {
        format!("\"{clean}\"")
    } else {
        clean
    }
}

/// A URI / cal-address value: one line, nothing else touched.
fn uri(s: &str) -> String {
    s.chars().filter(|c| !c.is_control()).collect()
}

/// Fold a content line at 75 octets (never inside a UTF-8 character).
fn fold(line: &str, out: &mut String) {
    let mut width = 0;
    let mut limit = 75;
    for c in line.chars() {
        let n = c.len_utf8();
        if width + n > limit {
            out.push_str("\r\n ");
            width = 0;
            limit = 74; // the leading space counts
        }
        out.push(c);
        width += n;
    }
    out.push_str("\r\n");
}

struct Writer {
    out: String,
}

impl Writer {
    fn line(&mut self, s: impl AsRef<str>) {
        fold(s.as_ref(), &mut self.out);
    }
    fn text(&mut self, name: &str, value: &str) {
        if !value.is_empty() {
            self.line(format!("{name}:{}", escape_text(value)));
        }
    }
}

// --- dates ----------------------------------------------------------------------------

fn compact(t: NaiveDateTime) -> String {
    t.format("%Y%m%dT%H%M%S").to_string()
}

fn utc_compact(s: &str) -> Option<String> {
    let t = DateTime::parse_from_rfc3339(s).ok()?.with_timezone(&Utc);
    Some(t.format("%Y%m%dT%H%M%SZ").to_string())
}

/// How an event's local times are written.
#[derive(Clone, Copy)]
enum Form<'a> {
    Date,
    Floating,
    Utc,
    Zoned(&'a str),
}

impl<'a> Form<'a> {
    fn of(v: &'a Value) -> Self {
        if v["showWithoutTime"] == true {
            return Form::Date;
        }
        match v["timeZone"].as_str() {
            Some(z) if is_utc(z) => Form::Utc,
            Some(z) if z.parse::<Tz>().is_ok() => Form::Zoned(z),
            _ => Form::Floating,
        }
    }

    /// `NAME;params:value` for a local date-time.
    fn prop(self, name: &str, t: NaiveDateTime) -> String {
        match self {
            Form::Date => format!("{name};VALUE=DATE:{}", t.format("%Y%m%d")),
            Form::Floating => format!("{name}:{}", compact(t)),
            Form::Utc => format!("{name}:{}Z", compact(t)),
            Form::Zoned(z) => format!("{name};TZID={}:{}", param(z), compact(t)),
        }
    }

    /// An RRULE UNTIL (UTC for zoned times, as RFC 5545 requires).
    fn until(self, t: NaiveDateTime) -> Option<String> {
        Some(match self {
            Form::Date => t.format("%Y%m%d").to_string(),
            Form::Floating => compact(t),
            Form::Utc => format!("{}Z", compact(t)),
            Form::Zoned(z) => {
                let tz: Tz = z.parse().ok()?;
                let utc = tz.from_local_datetime(&t).earliest()?.with_timezone(&Utc);
                utc.format("%Y%m%dT%H%M%SZ").to_string()
            }
        })
    }
}

// --- time zones -------------------------------------------------------------------

/// Offset as "+HHMM" (or "+HHMMSS").
fn offset_text(secs: i32) -> String {
    let sign = if secs < 0 { '-' } else { '+' };
    let a = secs.abs();
    let (h, m, s) = (a / 3600, a / 60 % 60, a % 60);
    if s == 0 {
        format!("{sign}{h:02}{m:02}")
    } else {
        format!("{sign}{h:02}{m:02}{s:02}")
    }
}

struct Observance {
    /// Local wall time (in the old offset) when it starts.
    start: NaiveDateTime,
    from: i32,
    to: i32,
    dst: bool,
    name: Option<String>,
}

/// The zone's offsets in [from_year, to_year]: the one at the start, then
/// every change (found day by day, then to the second).
fn observances(tz: Tz, from_year: i32, to_year: i32) -> Vec<Observance> {
    let at = |t: i64| {
        let o = tz.offset_from_utc_datetime(
            &DateTime::<Utc>::from_timestamp(t, 0)
                .unwrap_or_default()
                .naive_utc(),
        );
        (
            o.fix().local_minus_utc(),
            !o.dst_offset().is_zero(),
            o.abbreviation().map(str::to_owned),
        )
    };
    let year_start = |y: i32| {
        NaiveDate::from_ymd_opt(y, 1, 1)
            .and_then(|d| d.and_hms_opt(0, 0, 0))
            .map(|d| d.and_utc().timestamp())
            .unwrap_or_default()
    };
    let (start, end) = (year_start(from_year), year_start(to_year + 1));
    let first = at(start);
    let mut out = vec![Observance {
        start: DateTime::<Utc>::from_timestamp(start + first.0 as i64, 0)
            .unwrap_or_default()
            .naive_utc(),
        from: first.0,
        to: first.0,
        dst: first.1,
        name: first.2.clone(),
    }];
    let mut current = first;
    let mut t = start;
    while t < end {
        let next = (t + 86_400).min(end);
        let o = at(next);
        if o.0 != current.0 || o.1 != current.1 {
            // The first second with the new offset, in (t, next].
            let (mut lo, mut hi) = (t, next);
            while hi - lo > 1 {
                let mid = lo + (hi - lo) / 2;
                if at(mid).0 == current.0 && at(mid).1 == current.1 {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            let new = at(hi);
            out.push(Observance {
                start: DateTime::<Utc>::from_timestamp(hi + current.0 as i64, 0)
                    .unwrap_or_default()
                    .naive_utc(),
                from: current.0,
                to: new.0,
                dst: new.1,
                name: new.2.clone(),
            });
            current = new;
        }
        t = next;
    }
    out
}

fn write_vtimezone(w: &mut Writer, zone: &str, from_year: i32, to_year: i32) {
    let Ok(tz) = zone.parse::<Tz>() else {
        return;
    };
    w.line("BEGIN:VTIMEZONE");
    w.line(format!("TZID:{}", param(zone)));
    for o in observances(tz, from_year, to_year) {
        let kind = if o.dst { "DAYLIGHT" } else { "STANDARD" };
        w.line(format!("BEGIN:{kind}"));
        w.line(format!("DTSTART:{}", compact(o.start)));
        w.line(format!("TZOFFSETFROM:{}", offset_text(o.from)));
        w.line(format!("TZOFFSETTO:{}", offset_text(o.to)));
        if let Some(n) = o.name.filter(|n| !n.is_empty()) {
            w.line(format!("TZNAME:{}", escape_text(&n)));
        }
        w.line(format!("END:{kind}"));
    }
    w.line("END:VTIMEZONE");
}

// --- events -------------------------------------------------------------------------

fn address(p: &Value) -> Option<String> {
    let a = p["calendarAddress"]
        .as_str()
        .or_else(|| p["sendTo"]["imip"].as_str())
        .map(str::to_owned)
        .or_else(|| p["email"].as_str().map(|e| format!("mailto:{e}")))?;
    Some(if a.contains(':') {
        a
    } else {
        format!("mailto:{a}")
    })
}

fn write_participants(w: &mut Writer, v: &Value) {
    let parts = v["participants"].as_object();
    let organizer = v["organizerCalendarAddress"]
        .as_str()
        .map(str::to_owned)
        .or_else(|| {
            parts?
                .values()
                .find(|p| p["roles"]["owner"] == true)
                .and_then(address)
        });
    if let Some(org) = &organizer {
        let name = parts.and_then(|m| {
            m.values()
                .find(|p| address(p).is_some_and(|a| a.eq_ignore_ascii_case(org)))
                .and_then(|p| p["name"].as_str())
        });
        let cn = name.map_or(String::new(), |n| format!(";CN={}", param(n)));
        w.line(format!("ORGANIZER{cn}:{}", uri(org)));
    }
    let Some(parts) = parts else { return };
    for p in parts.values() {
        let Some(addr) = address(p) else { continue };
        let roles = &p["roles"];
        let is_organizer = organizer
            .as_ref()
            .is_some_and(|o| o.eq_ignore_ascii_case(&addr));
        if is_organizer && roles["attendee"] != true && roles["chair"] != true {
            continue; // only the organizer, already written
        }
        let role = if roles["chair"] == true || roles["owner"] == true {
            "CHAIR"
        } else if roles["optional"] == true {
            "OPT-PARTICIPANT"
        } else if roles["informational"] == true {
            "NON-PARTICIPANT"
        } else {
            "REQ-PARTICIPANT"
        };
        let mut line = String::from("ATTENDEE");
        if let Some(n) = p["name"].as_str().filter(|n| !n.is_empty()) {
            line.push_str(&format!(";CN={}", param(n)));
        }
        line.push_str(&format!(";ROLE={role}"));
        let status = p["participationStatus"]
            .as_str()
            .unwrap_or("needs-action")
            .to_uppercase();
        line.push_str(&format!(";PARTSTAT={}", param(&status)));
        if p["expectReply"] == true {
            line.push_str(";RSVP=TRUE");
        }
        line.push_str(&format!(":{}", uri(&addr)));
        w.line(line);
    }
}

fn write_alerts(w: &mut Writer, v: &Value) {
    let Some(alerts) = v["alerts"].as_object() else {
        return;
    };
    let title = v["title"].as_str().filter(|t| !t.is_empty());
    for a in alerts.values() {
        let t = &a["trigger"];
        let trigger = match t["@type"].as_str() {
            Some("AbsoluteTrigger") => match t["when"].as_str().and_then(utc_compact) {
                Some(when) => format!("TRIGGER;VALUE=DATE-TIME:{when}"),
                None => continue,
            },
            _ => {
                let Some(offset) = t["offset"].as_str().filter(|o| parse_duration(o).is_some())
                else {
                    continue;
                };
                if t["relativeTo"] == "end" {
                    format!("TRIGGER;RELATED=END:{offset}")
                } else {
                    format!("TRIGGER:{offset}")
                }
            }
        };
        w.line("BEGIN:VALARM");
        w.line("ACTION:DISPLAY");
        w.line(trigger);
        w.text("DESCRIPTION", title.unwrap_or("Reminder"));
        w.line("END:VALARM");
    }
}

/// The parts every component shares (UID, stamps, texts, people, alerts…).
fn write_common(w: &mut Writer, v: &Value, uid: &str, now: &str) {
    w.text("UID", uid);
    let stamp = v["updated"].as_str().and_then(utc_compact);
    w.line(format!("DTSTAMP:{}", stamp.as_deref().unwrap_or(now)));
    if let Some(c) = v["created"].as_str().and_then(utc_compact) {
        w.line(format!("CREATED:{c}"));
    }
    if let Some(s) = &stamp {
        w.line(format!("LAST-MODIFIED:{s}"));
    }
    if let Some(n) = v["sequence"].as_u64().filter(|n| *n > 0) {
        w.line(format!("SEQUENCE:{n}"));
    }
    w.text("SUMMARY", v["title"].as_str().unwrap_or_default());
    w.text("DESCRIPTION", v["description"].as_str().unwrap_or_default());
    if let Some(loc) = v["locations"]
        .as_object()
        .and_then(|m| m.values().find_map(|l| l["name"].as_str()))
    {
        w.text("LOCATION", loc);
    }
    // RFC 7986 CONFERENCE for web calls (video calls Tern adds, dial-ins of others).
    if let Some(m) = v["virtualLocations"].as_object() {
        for l in m.values() {
            let Some(link) = l["uri"].as_str().and_then(crate::safe_link) else {
                continue;
            };
            let features: Vec<&str> = ["audio", "video", "screen", "chat"]
                .into_iter()
                .filter(|f| l["features"][*f] == true)
                .collect();
            let mut line = String::from("CONFERENCE;VALUE=URI");
            if !features.is_empty() {
                let list: Vec<String> = features.iter().map(|f| f.to_uppercase()).collect();
                line.push_str(&format!(";FEATURE={}", list.join(",")));
            }
            if let Some(name) = l["name"].as_str().filter(|n| !n.is_empty()) {
                line.push_str(&format!(";LABEL={}", param(name)));
            }
            line.push(':');
            line.push_str(&link);
            w.line(line);
        }
    }
    let keywords: Vec<String> = v["keywords"]
        .as_object()
        .map(|m| m.keys().map(|k| escape_text(k)).collect())
        .unwrap_or_default();
    if !keywords.is_empty() {
        w.line(format!("CATEGORIES:{}", keywords.join(",")));
    }
    match v["privacy"].as_str() {
        Some("private") => w.line("CLASS:PRIVATE"),
        Some("secret") => w.line("CLASS:CONFIDENTIAL"),
        _ => {}
    }
    if let Some(p) = v["priority"].as_u64().filter(|p| (1..=9).contains(p)) {
        w.line(format!("PRIORITY:{p}"));
    }
    write_participants(w, v);
}

/// One VEVENT: the series (`recurrence_id` None) or a changed instance.
fn write_event(
    w: &mut Writer,
    v: &Value,
    uid: &str,
    now: &str,
    recurrence_id: Option<(&str, Form)>,
) {
    let form = Form::of(v);
    let Some(start) = v["start"].as_str().and_then(parse_local) else {
        return;
    };
    let duration = v["duration"]
        .as_str()
        .filter(|d| parse_duration(d).is_some());
    w.line("BEGIN:VEVENT");
    write_common(w, v, uid, now);
    if let Some((rid, rid_form)) = recurrence_id
        && let Some(t) = parse_local(rid)
    {
        w.line(rid_form.prop("RECURRENCE-ID", t));
    }
    w.line(form.prop("DTSTART", start));
    match form {
        Form::Date => {
            let secs = duration.and_then(parse_duration).unwrap_or(86_400);
            let days = ((secs + 86_399) / 86_400).max(1);
            w.line(form.prop("DTEND", start + chrono::Duration::days(days)));
        }
        _ => {
            if let Some(d) = duration {
                w.line(format!("DURATION:{d}"));
            }
        }
    }
    if recurrence_id.is_none() {
        for r in crate::recurrence_rules(v) {
            if let Some(rule) = rrule_value(&r, |u| form.until(u)) {
                w.line(format!("RRULE:{rule}"));
            }
        }
        if let Some(overrides) = v["recurrenceOverrides"].as_object() {
            for (rid, patch) in overrides {
                let Some(t) = parse_local(rid) else { continue };
                if patch["excluded"] == true {
                    w.line(form.prop("EXDATE", t));
                } else if !is_rule_instance(v, rid) {
                    w.line(form.prop("RDATE", t));
                }
            }
        }
    }
    if let Some(st @ ("confirmed" | "tentative" | "cancelled")) = v["status"].as_str() {
        w.line(format!("STATUS:{}", st.to_uppercase()));
    }
    w.line(if v["freeBusyStatus"] == "free" {
        "TRANSP:TRANSPARENT"
    } else {
        "TRANSP:OPAQUE"
    });
    write_alerts(w, v);
    w.line("END:VEVENT");
}

fn write_task(w: &mut Writer, v: &Value, uid: &str, now: &str) {
    let form = Form::of(v);
    w.line("BEGIN:VTODO");
    write_common(w, v, uid, now);
    if let Some(t) = v["start"].as_str().and_then(parse_local) {
        w.line(form.prop("DTSTART", t));
    }
    if let Some(t) = v["due"].as_str().and_then(parse_local) {
        w.line(form.prop("DUE", t));
    }
    match v["progress"].as_str() {
        Some("completed") => {
            w.line("STATUS:COMPLETED");
            w.line("PERCENT-COMPLETE:100");
        }
        Some("in-process") => w.line("STATUS:IN-PROCESS"),
        Some("cancelled") => w.line("STATUS:CANCELLED"),
        _ => w.line("STATUS:NEEDS-ACTION"),
    }
    write_alerts(w, v);
    w.line("END:VTODO");
}

fn years(v: &Value, range: &mut Option<(i32, i32)>) {
    let mut see = |s: Option<&str>| {
        if let Some(y) = s.and_then(parse_local).map(|t| t.year()) {
            *range = Some(match *range {
                Some((a, b)) => (a.min(y), b.max(y)),
                None => (y, y),
            });
        }
    };
    see(v["start"].as_str());
    see(v["due"].as_str());
    if let Some(o) = v["recurrenceOverrides"].as_object() {
        for (rid, patch) in o {
            see(Some(rid));
            see(patch["start"].as_str());
        }
    }
}

/// A whole calendar as an iCalendar document (CRLF lines). `events` are
/// the server's JSCalendar objects; `now` (unix seconds) stamps the ones
/// without an `updated` time.
pub fn export_calendar(name: &str, events: &[Value], now: i64) -> String {
    let now_text = DateTime::<Utc>::from_timestamp(now, 0)
        .unwrap_or_default()
        .format("%Y%m%dT%H%M%SZ")
        .to_string();
    let mut w = Writer { out: String::new() };
    w.line("BEGIN:VCALENDAR");
    w.line("VERSION:2.0");
    w.line(format!("PRODID:{PRODID}"));
    w.line("CALSCALE:GREGORIAN");
    w.text("X-WR-CALNAME", name);

    // Every named zone in use, with its offsets over the years the events span
    // (recurring ones run on: a few years past today).
    let mut zones: Vec<&str> = Vec::new();
    let mut range = None;
    for v in events {
        if v["showWithoutTime"] != true
            && let Some(z) = v["timeZone"].as_str()
            && !is_utc(z)
            && z.parse::<Tz>().is_ok()
            && !zones.contains(&z)
        {
            zones.push(z);
        }
        years(v, &mut range);
    }
    zones.sort_unstable();
    let this_year = DateTime::<Utc>::from_timestamp(now, 0)
        .unwrap_or_default()
        .year();
    let (first, last) = range.unwrap_or((this_year, this_year));
    let from = (first - 1).max(1900);
    let to = (last.max(this_year) + 5).min(from + 80);
    for z in zones {
        write_vtimezone(&mut w, z, from, to);
    }

    for v in events {
        let uid = v["uid"]
            .as_str()
            .filter(|u| !u.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| format!("{}@tern", v["id"].as_str().unwrap_or("event")));
        if crate::is_task(v) {
            write_task(&mut w, v, &uid, &now_text);
            continue;
        }
        write_event(&mut w, v, &uid, &now_text, None);
        let form = Form::of(v);
        if let Some(overrides) = v["recurrenceOverrides"].as_object() {
            for (rid, patch) in overrides {
                if patch["excluded"] == true {
                    continue;
                }
                let mut instance = patched(v, patch, rid);
                if let Some(o) = instance.as_object_mut() {
                    o.remove("recurrenceRules");
                    o.remove("recurrenceRule");
                    o.remove("recurrenceOverrides");
                }
                write_event(&mut w, &instance, &uid, &now_text, Some((rid, form)));
            }
        }
    }
    w.line("END:VCALENDAR");
    w.out
}

/// Does this look like iCalendar (whatever the server called it)?
pub fn looks_like_icalendar(data: &[u8]) -> bool {
    let head = &data[..data.len().min(1024)];
    let text = String::from_utf8_lossy(head);
    text.trim_start_matches('\u{feff}')
        .trim_start()
        .get(..15)
        .is_some_and(|s| s.eq_ignore_ascii_case("BEGIN:VCALENDAR"))
}

/// The calendar's own name (`X-WR-CALNAME`), if the file has one.
pub fn calendar_name(data: &[u8]) -> Option<String> {
    let text = String::from_utf8_lossy(&data[..data.len().min(64 * 1024)]);
    let unfolded = text
        .replace("\r\n ", "")
        .replace("\r\n\t", "")
        .replace("\n ", "");
    let line = unfolded.lines().find(|l| {
        let u = l.to_ascii_uppercase();
        u.starts_with("X-WR-CALNAME:") || u.starts_with("X-WR-CALNAME;")
    })?;
    let (_, value) = line.split_once(':')?;
    let mut out = String::new();
    let mut chars = value.trim_end_matches('\r').chars();
    while let Some(c) = chars.next() {
        match (c, c == '\\') {
            (_, true) => match chars.next() {
                Some('n' | 'N') => out.push(' '),
                Some(other) => out.push(other),
                None => {}
            },
            (c, _) if !c.is_control() => out.push(c),
            _ => {}
        }
    }
    let name: String = out.trim().chars().take(100).collect();
    (!name.is_empty()).then_some(name)
}

/// How many events (and tasks) a file holds: distinct UIDs of VEVENT/VTODO
/// components (changed instances share their series' UID). A quick look
/// before importing; the server does the real parsing.
pub fn count_events(data: &[u8]) -> usize {
    let text = String::from_utf8_lossy(data);
    // Unfold first (a UID may be folded).
    let unfolded = text
        .replace("\r\n ", "")
        .replace("\r\n\t", "")
        .replace("\n ", "");
    let mut uids: Vec<&str> = Vec::new();
    let mut without_uid = 0;
    let (mut depth, mut uid_seen) = (0u32, false);
    for line in unfolded.lines() {
        let line = line.trim_end_matches('\r');
        let upper = line.to_ascii_uppercase();
        if upper == "BEGIN:VEVENT" || upper == "BEGIN:VTODO" {
            depth += 1;
            uid_seen = false;
        } else if (upper == "END:VEVENT" || upper == "END:VTODO") && depth > 0 {
            depth -= 1;
            if !uid_seen {
                without_uid += 1;
            }
        } else if depth > 0 && (upper.starts_with("UID:") || upper.starts_with("UID;")) {
            uid_seen = true;
            let value = line.split_once(':').map_or("", |(_, v)| v.trim());
            if !uids.contains(&value) {
                uids.push(value);
            }
        }
    }
    uids.len() + without_uid
}

#[cfg(test)]
mod tests;
