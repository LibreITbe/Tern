//! Busy times and finding a slot when everyone is free.

use chrono::{DateTime, Datelike, Local, Timelike, Weekday};
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// A busy period, unix seconds [start, end).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Busy {
    pub start: i64,
    pub end: i64,
}

/// Sorted, with overlapping and touching periods joined; empty ones dropped.
pub fn merge_busy(mut list: Vec<Busy>) -> Vec<Busy> {
    list.retain(|b| b.end > b.start);
    list.sort_by_key(|b| (b.start, b.end));
    let mut out: Vec<Busy> = Vec::with_capacity(list.len());
    for b in list {
        match out.last_mut() {
            Some(last) if b.start <= last.end => last.end = last.end.max(b.end),
            _ => out.push(b),
        }
    }
    out
}

/// The first start ≥ `from` (rounded up to `step`) where [start, start +
/// `duration`) touches no busy period and `allowed` (e.g. working hours)
/// agrees, starting before `until`. `busy` must be merged ([`merge_busy`]).
pub fn free_slot(
    busy: &[Busy],
    from: i64,
    until: i64,
    duration: i64,
    step: i64,
    allowed: impl Fn(i64, i64) -> bool,
) -> Option<i64> {
    let step = step.max(60);
    let duration = duration.max(step);
    let round_up =
        |t: i64| t.div_euclid(step) * step + if t.rem_euclid(step) == 0 { 0 } else { step };
    let mut t = round_up(from);
    // Never loop forever: at most a year of steps.
    let mut guard = 0;
    while t < until && guard < 400_000 {
        guard += 1;
        let end = t + duration;
        match busy.iter().find(|b| b.start < end && b.end > t) {
            Some(b) => t = round_up(b.end).max(t + step),
            None if allowed(t, end) => return Some(t),
            None => t += step,
        }
    }
    None
}

/// Unix seconds as an RFC 3339 UTC time ("2026-12-02T09:00:00Z").
pub fn utc_text(t: i64) -> String {
    DateTime::from_timestamp(t, 0)
        .unwrap_or_default()
        .format("%Y-%m-%dT%H:%M:%SZ")
        .to_string()
}

/// Busy periods from `Principal/getAvailability`'s list (`free` entries left out).
pub fn busy_from_availability(list: &[Value]) -> Vec<Busy> {
    let at = |v: &Value| {
        v.as_str()
            .and_then(|s| DateTime::parse_from_rfc3339(s).ok())
            .map(|t| t.timestamp())
    };
    merge_busy(
        list.iter()
            .filter(|b| b["busyStatus"] != "free")
            .filter_map(|b| {
                Some(Busy {
                    start: at(&b["utcStart"])?,
                    end: at(&b["utcEnd"])?,
                })
            })
            .collect(),
    )
}

/// Busy periods in [from, to) from cached events (server JSON): not free,
/// not cancelled, not all-day, not in a calendar left out of availability
/// (`includeInAvailability: "none"`), and not `skip`ped (e.g. declined).
pub fn busy_from_events(
    events: &[Value],
    calendars: &[Value],
    from: i64,
    to: i64,
    skip: impl Fn(&Value) -> bool,
) -> Vec<Busy> {
    let excluded: Vec<&str> = calendars
        .iter()
        .filter(|c| c["includeInAvailability"] == "none")
        .filter_map(|c| c["id"].as_str())
        .collect();
    let mut out = Vec::new();
    for e in events {
        if e["freeBusyStatus"] == "free"
            || e["status"] == "cancelled"
            || e["showWithoutTime"] == true
            || skip(e)
        {
            continue;
        }
        let in_excluded = e["calendarIds"]
            .as_object()
            .is_some_and(|m| !m.is_empty() && m.keys().all(|k| excluded.contains(&k.as_str())));
        if in_excluded {
            continue;
        }
        for o in crate::occurrences(e, from, to) {
            if o.status != "cancelled" && !o.all_day {
                out.push(Busy {
                    start: o.start_utc,
                    end: o.end_utc,
                });
            }
        }
    }
    merge_busy(out)
}

/// Working hours on this computer: Monday–Friday, 08:00–18:00 local time,
/// start and end on the same day.
pub fn working_hours(start: i64, end: i64) -> bool {
    let (Some(s), Some(e)) = (
        DateTime::from_timestamp(start, 0).map(|t| t.with_timezone(&Local)),
        DateTime::from_timestamp(end - 1, 0).map(|t| t.with_timezone(&Local)),
    ) else {
        return false;
    };
    let weekday = !matches!(s.weekday(), Weekday::Sat | Weekday::Sun);
    weekday && s.date_naive() == e.date_naive() && s.hour() >= 8 && (e.hour() < 18)
}

/// The first slot from `from` (within two weeks, 15-minute steps, working
/// hours) when nobody in `busy` (merged across people) is busy.
pub fn suggest_slot(busy: &[Busy], from: i64, duration: i64) -> Option<i64> {
    free_slot(busy, from, from + 14 * 86_400, duration, 900, working_hours)
}

/// Free times to propose in a mail: up to `count` slots of `duration` in
/// working hours from `from` on (within three weeks, on the half hour), at
/// most one per morning and one per afternoon, so they spread over days.
pub fn propose_slots(busy: &[Busy], from: i64, duration: i64, count: usize) -> Vec<i64> {
    use chrono::{Duration, TimeZone};
    let until = from + 21 * 86_400;
    let local_at = |t: i64| DateTime::from_timestamp(t, 0).map(|d| d.with_timezone(&Local));
    let mut out = Vec::new();
    let mut t = from;
    while out.len() < count {
        let Some(slot) = free_slot(busy, t, until, duration, 1800, working_hours) else {
            break;
        };
        out.push(slot);
        let Some(at) = local_at(slot) else { break };
        // Next: this afternoon (13:00) after a morning slot, else tomorrow 08:00.
        let next = if at.hour() < 12 {
            at.date_naive().and_hms_opt(13, 0, 0)
        } else {
            (at.date_naive() + Duration::days(1)).and_hms_opt(8, 0, 0)
        };
        let Some(n) = next.and_then(|n| Local.from_local_datetime(&n).earliest()) else {
            break;
        };
        t = n.timestamp().max(slot + duration);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn b(start: i64, end: i64) -> Busy {
        Busy { start, end }
    }

    #[test]
    fn proposals_spread_over_half_days() {
        use chrono::TimeZone;
        let at = |d: u32, h: u32, m: u32| {
            Local
                .with_ymd_and_hms(2026, 11, d, h, m, 0)
                .earliest()
                .unwrap()
                .timestamp()
        };
        // Monday 30 November 07:10; busy 08:00–10:00 and all Tuesday morning.
        let busy = merge_busy(vec![b(at(30, 8, 0), at(30, 10, 0)), {
            let s = at(30, 8, 0) + 86_400;
            b(s, s + 4 * 3600)
        }]);
        let got = propose_slots(&busy, at(30, 7, 10), 3600, 4);
        let want = [
            at(30, 10, 0),
            at(30, 13, 0),
            at(30, 12, 0) + 86_400,
            at(30, 8, 0) + 2 * 86_400,
        ];
        assert_eq!(got, want);
        assert!(propose_slots(&busy, at(30, 7, 10), 3600, 0).is_empty());
    }

    #[test]
    fn availability_lists() {
        let list = serde_json::json!([
            {"utcStart": "2026-12-02T09:00:00Z", "utcEnd": "2026-12-02T11:00:00Z", "busyStatus": "confirmed"},
            {"utcStart": "2026-12-02T10:30:00Z", "utcEnd": "2026-12-02T12:00:00Z", "busyStatus": "tentative"},
            {"utcStart": "2026-12-02T14:00:00Z", "utcEnd": "2026-12-02T15:00:00Z", "busyStatus": "free"},
            {"utcStart": "bad", "utcEnd": "2026-12-02T15:00:00Z"}
        ]);
        let got = busy_from_availability(list.as_array().unwrap());
        assert_eq!(got, [b(1_796_202_000, 1_796_212_800)]);
    }

    #[test]
    fn busy_from_cached_events() {
        let ev = |id: &str, extra: Value| {
            let mut v = serde_json::json!({"id": id, "@type": "Event", "calendarIds": {"c": true},
                "start": "2026-12-02T09:00:00", "timeZone": "Etc/UTC", "duration": "PT1H"});
            for (k, x) in extra.as_object().unwrap() {
                v[k] = x.clone();
            }
            v
        };
        let events = [
            ev("busy", serde_json::json!({})),
            ev("free", serde_json::json!({"freeBusyStatus": "free"})),
            ev("cancelled", serde_json::json!({"status": "cancelled"})),
            ev(
                "allday",
                serde_json::json!({"showWithoutTime": true, "duration": "P1D"}),
            ),
            ev("hidden", serde_json::json!({"calendarIds": {"h": true}})),
            ev(
                "declined",
                serde_json::json!({"start": "2026-12-02T15:00:00"}),
            ),
        ];
        let cals = [serde_json::json!({"id": "h", "includeInAvailability": "none"})];
        let got = busy_from_events(&events, &cals, 1_796_169_600, 1_796_256_000, |e| {
            e["id"] == "declined"
        });
        assert_eq!(got, [b(1_796_202_000, 1_796_205_600)]);
    }

    #[test]
    fn utc_texts() {
        assert_eq!(utc_text(0), "1970-01-01T00:00:00Z");
        assert_eq!(utc_text(1_796_202_000), "2026-12-02T09:00:00Z");
    }

    #[test]
    fn merging() {
        assert_eq!(
            merge_busy(vec![b(50, 60), b(0, 10), b(5, 20), b(20, 30), b(40, 40)]),
            [b(0, 30), b(50, 60)]
        );
    }

    #[test]
    fn first_free_slot() {
        let h = 3600;
        let busy = merge_busy(vec![
            b(9 * h, 10 * h),
            b(10 * h, 11 * h + 900),
            b(13 * h, 14 * h),
        ]);
        // From 9:00, one hour: 11:15 is the end of the busy run, rounded up to 11:30.
        assert_eq!(
            free_slot(&busy, 9 * h, 24 * h, h, 1800, |_, _| true),
            Some(11 * h + 1800)
        );
        // Two hours don't fit before 13:00: after it.
        assert_eq!(
            free_slot(&busy, 9 * h, 24 * h, 2 * h, 1800, |_, _| true),
            Some(14 * h)
        );
        // Working hours until 14:00 only: nothing.
        assert_eq!(
            free_slot(&busy, 9 * h, 24 * h, 2 * h, 1800, |_, e| e <= 14 * h),
            None
        );
        // Already free.
        assert_eq!(
            free_slot(&busy, 7 * h + 1, 24 * h, h, 900, |_, _| true),
            Some(7 * h + 900)
        );
    }
}
