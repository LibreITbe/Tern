//! Batched delivery: new mail shows (and notifies) only at set times of day.

use chrono::{DateTime, Local, NaiveTime, TimeZone};

/// `HH:MM` → minutes after midnight.
pub fn parse_slot(s: &str) -> Option<u32> {
    let t = NaiveTime::parse_from_str(s.trim(), "%H:%M").ok()?;
    Some(
        t.format("%H").to_string().parse::<u32>().ok()? * 60
            + t.format("%M").to_string().parse::<u32>().ok()?,
    )
}

/// The latest delivery time at or before `now` (unix seconds), in the zone of
/// `now`: today's if one has passed, else yesterday's last. None without slots.
pub fn last_slot_in<Tz: TimeZone>(slots: &[String], now: DateTime<Tz>) -> Option<i64> {
    let mut minutes: Vec<u32> = slots.iter().filter_map(|s| parse_slot(s)).collect();
    if minutes.is_empty() {
        return None;
    }
    minutes.sort_unstable();
    let tz = now.timezone();
    let today = now.date_naive();
    let at = |day: chrono::NaiveDate, m: u32| {
        let naive = day.and_hms_opt(m / 60, m % 60, 0)?;
        tz.from_local_datetime(&naive)
            .earliest()
            .map(|d| d.timestamp())
    };
    let now_ts = now.timestamp();
    minutes
        .iter()
        .rev()
        .filter_map(|&m| at(today, m))
        .find(|&ts| ts <= now_ts)
        .or_else(|| at(today.pred_opt()?, *minutes.last()?))
}

/// Do not disturb: is `now` inside the quiet hours (`from`..`to`, which may pass
/// midnight; equal = never) or, with `weekends`, on a Saturday or Sunday?
pub fn is_quiet_in<Tz: TimeZone>(from: &str, to: &str, weekends: bool, now: DateTime<Tz>) -> bool {
    use chrono::{Datelike, Timelike, Weekday};
    if weekends && matches!(now.weekday(), Weekday::Sat | Weekday::Sun) {
        return true;
    }
    let (Some(from), Some(to)) = (parse_slot(from), parse_slot(to)) else {
        return false;
    };
    let m = now.hour() * 60 + now.minute();
    if from <= to {
        (from..to).contains(&m)
    } else {
        m >= from || m < to
    }
}

/// [`is_quiet_in`] for the computer's own zone.
pub fn is_quiet(from: &str, to: &str, weekends: bool, now: i64) -> bool {
    Local
        .timestamp_opt(now, 0)
        .single()
        .is_some_and(|n| is_quiet_in(from, to, weekends, n))
}

/// [`last_slot_in`] for the computer's own zone.
/// Local "HH:MM" and "YYYY-MM-DD" of a moment (this computer's zone).
pub fn local_hm_date(t: i64) -> (String, String) {
    match Local.timestamp_opt(t, 0).single() {
        Some(d) => (
            d.format("%H:%M").to_string(),
            d.format("%Y-%m-%d").to_string(),
        ),
        None => (String::new(), String::new()),
    }
}

pub fn last_slot(slots: &[String], now: i64) -> Option<i64> {
    last_slot_in(slots, Local.timestamp_opt(now, 0).single()?)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::{FixedOffset, TimeZone};

    #[test]
    fn quiet_hours_pass_midnight_and_cover_weekends() {
        let tz = FixedOffset::east_opt(3600).unwrap();
        // 2026-11-26 is a Thursday.
        let at = |d, h, m| tz.with_ymd_and_hms(2026, 11, d, h, m, 0).unwrap();
        assert!(is_quiet_in("22:00", "07:00", false, at(26, 23, 30)));
        assert!(is_quiet_in("22:00", "07:00", false, at(26, 6, 59)));
        assert!(!is_quiet_in("22:00", "07:00", false, at(26, 7, 0)));
        assert!(!is_quiet_in("22:00", "07:00", false, at(26, 12, 0)));
        assert!(is_quiet_in("12:00", "13:00", false, at(26, 12, 30)));
        assert!(is_quiet_in("22:00", "07:00", true, at(28, 12, 0)));
        assert!(!is_quiet_in("22:00", "07:00", false, at(28, 12, 0)));
        assert!(!is_quiet_in("09:00", "09:00", false, at(26, 9, 0)));
    }

    #[test]
    fn latest_passed_slot() {
        let tz = FixedOffset::east_opt(3600).unwrap();
        let slots = vec!["09:00".to_owned(), "13:00".into(), "17:00".into()];
        let at = |h, m| tz.with_ymd_and_hms(2026, 11, 26, h, m, 0).unwrap();
        assert_eq!(
            last_slot_in(&slots, at(14, 30)),
            Some(at(13, 0).timestamp())
        );
        assert_eq!(last_slot_in(&slots, at(13, 0)), Some(at(13, 0).timestamp()));
        // Before the first slot: yesterday's last.
        let y = tz.with_ymd_and_hms(2026, 11, 25, 17, 0, 0).unwrap();
        assert_eq!(last_slot_in(&slots, at(7, 0)), Some(y.timestamp()));
        assert_eq!(last_slot_in(&[], at(7, 0)), None);
        assert_eq!(parse_slot("9:05"), Some(545));
        assert_eq!(parse_slot("25:00"), None);
    }
}

/// Their morning: the next 09:00 (Mon–Fri) in a zone `offset_minutes` east of UTC,
/// at least 30 minutes from `now` (unix seconds).
pub fn their_morning(now: i64, offset_minutes: i32) -> Option<i64> {
    use chrono::{Datelike, Duration, FixedOffset, Weekday};
    let tz = FixedOffset::east_opt(offset_minutes * 60)?;
    let theirs = tz.timestamp_opt(now, 0).single()?;
    let mut day = theirs.date_naive();
    for _ in 0..8 {
        let at = tz
            .from_local_datetime(&day.and_hms_opt(9, 0, 0)?)
            .single()?;
        let weekend = matches!(day.weekday(), Weekday::Sat | Weekday::Sun);
        if !weekend && at.timestamp() >= now + 30 * 60 {
            return Some(at.timestamp());
        }
        day += Duration::days(1);
    }
    None
}

/// The UTC offset (minutes) in a JMAP date with an offset (`sentAt`, the Date header):
/// `2026-11-26T08:13:00+01:00` → 60, `…Z` → 0.
pub fn utc_offset_minutes(date: &str) -> Option<i32> {
    let d = date.trim();
    if d.ends_with('Z') || d.ends_with('z') {
        return Some(0);
    }
    let tail = d.get(d.len().checked_sub(6)?..)?;
    let sign = match tail.as_bytes()[0] {
        b'+' => 1,
        b'-' => -1,
        _ => return None,
    };
    let (h, m) = tail[1..].split_once(':')?;
    Some(sign * (h.parse::<i32>().ok()? * 60 + m.parse::<i32>().ok()?))
}

#[cfg(test)]
mod morning_tests {
    use super::*;
    use chrono::{FixedOffset, TimeZone};

    #[test]
    fn next_weekday_nine_oclock_in_their_zone() {
        // Thursday 26 Nov 2026 20:00 in Brussels (UTC+1) = 14:00 in New York (UTC-5).
        let now = FixedOffset::east_opt(3600)
            .unwrap()
            .with_ymd_and_hms(2026, 11, 26, 20, 0, 0)
            .unwrap()
            .timestamp();
        let ny = FixedOffset::west_opt(5 * 3600).unwrap();
        assert_eq!(
            their_morning(now, -300),
            Some(
                ny.with_ymd_and_hms(2026, 11, 27, 9, 0, 0)
                    .unwrap()
                    .timestamp()
            )
        );
        // Tokyo (UTC+9): already Friday 04:00 there → Friday 09:00.
        let tokyo = FixedOffset::east_opt(9 * 3600).unwrap();
        assert_eq!(
            their_morning(now, 540),
            Some(
                tokyo
                    .with_ymd_and_hms(2026, 11, 27, 9, 0, 0)
                    .unwrap()
                    .timestamp()
            )
        );
        // Friday evening → Monday.
        let fri = FixedOffset::east_opt(3600)
            .unwrap()
            .with_ymd_and_hms(2026, 11, 27, 20, 0, 0)
            .unwrap()
            .timestamp();
        let be = FixedOffset::east_opt(3600).unwrap();
        assert_eq!(
            their_morning(fri, 60),
            Some(
                be.with_ymd_and_hms(2026, 11, 30, 9, 0, 0)
                    .unwrap()
                    .timestamp()
            )
        );
        assert_eq!(utc_offset_minutes("2026-11-26T08:13:00+01:00"), Some(60));
        assert_eq!(utc_offset_minutes("2026-11-26T08:13:00-05:30"), Some(-330));
        assert_eq!(utc_offset_minutes("2026-11-26T08:13:00Z"), Some(0));
    }
}

/// 1 January 00:00 of `now`'s year in the computer's zone (unix seconds).
pub fn year_start_local(now: i64) -> i64 {
    use chrono::Datelike;
    Local
        .timestamp_opt(now, 0)
        .single()
        .and_then(|d| chrono::NaiveDate::from_ymd_opt(d.year(), 1, 1))
        .and_then(|d| {
            Local
                .from_local_datetime(&d.and_hms_opt(0, 0, 0)?)
                .earliest()
        })
        .map_or(now, |d| d.timestamp())
}

/// The last `n` weeks' Monday 00:00 in the computer's zone (unix seconds), oldest first.
pub fn week_starts(now: i64, n: usize) -> Vec<i64> {
    use chrono::{Datelike, Duration};
    let Some(today) = Local.timestamp_opt(now, 0).single().map(|d| d.date_naive()) else {
        return Vec::new();
    };
    let monday = today - Duration::days(today.weekday().num_days_from_monday() as i64);
    (0..n)
        .rev()
        .filter_map(|i| {
            let day = monday - Duration::weeks(i as i64);
            Local
                .from_local_datetime(&day.and_hms_opt(0, 0, 0)?)
                .earliest()
                .map(|d| d.timestamp())
        })
        .collect()
}
