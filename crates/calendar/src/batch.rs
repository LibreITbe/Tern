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

/// [`last_slot_in`] for the computer's own zone.
pub fn last_slot(slots: &[String], now: i64) -> Option<i64> {
    last_slot_in(slots, Local.timestamp_opt(now, 0).single()?)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::{FixedOffset, TimeZone};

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
