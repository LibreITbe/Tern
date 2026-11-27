//! Birthdays from contacts as a computed, read-only calendar: the days a birthday
//! falls on in a range, in the computer's zone (all-day, like the
//! calendar's own all-day events). 29 February is kept on 28 February in other years.

use chrono::{Datelike, Local, NaiveDate, TimeZone};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BirthdayDay {
    pub date: NaiveDate,
    /// Local midnight and the next one (unix seconds).
    pub start: i64,
    pub end: i64,
    /// The age turned that day, when the birth year is known.
    pub age: Option<u32>,
}

/// Birthday days that overlap `from`..`to` (unix seconds) in `tz`.
pub fn birthday_days_in<Tz: TimeZone>(
    tz: &Tz,
    year: Option<u32>,
    month: u32,
    day: u32,
    from: i64,
    to: i64,
) -> Vec<BirthdayDay> {
    let (Some(a), Some(b)) = (
        tz.timestamp_opt(from, 0).single(),
        tz.timestamp_opt(to, 0).single(),
    ) else {
        return Vec::new();
    };
    let midnight = |d: NaiveDate| {
        tz.from_local_datetime(&d.and_hms_opt(0, 0, 0)?)
            .earliest()
            .map(|t| t.timestamp())
    };
    let mut out = Vec::new();
    for y in a.year()..=b.year() {
        if year.is_some_and(|born| (y as i64) < born as i64) {
            continue;
        }
        let date = NaiveDate::from_ymd_opt(y, month, day).or_else(|| {
            ((month, day) == (2, 29))
                .then(|| NaiveDate::from_ymd_opt(y, 2, 28))
                .flatten()
        });
        let Some(date) = date else {
            continue;
        };
        let (Some(start), Some(end)) = (midnight(date), date.succ_opt().and_then(midnight)) else {
            continue;
        };
        if end > from && start < to {
            out.push(BirthdayDay {
                date,
                start,
                end,
                age: year.map(|born| (y as u32).saturating_sub(born)),
            });
        }
    }
    out
}

/// [`birthday_days_in`] in the computer's zone.
pub fn birthday_days(
    year: Option<u32>,
    month: u32,
    day: u32,
    from: i64,
    to: i64,
) -> Vec<BirthdayDay> {
    birthday_days_in(&Local, year, month, day, from, to)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::FixedOffset;

    #[test]
    fn days_in_a_range() {
        let tz = FixedOffset::east_opt(3600).unwrap();
        let ts = |y, m, d| tz.with_ymd_and_hms(y, m, d, 0, 0, 0).unwrap().timestamp();
        let days = birthday_days_in(&tz, Some(1990), 5, 12, ts(2026, 1, 1), ts(2028, 1, 1));
        assert_eq!(days.len(), 2);
        assert_eq!(days[0].date, NaiveDate::from_ymd_opt(2026, 5, 12).unwrap());
        assert_eq!(days[0].age, Some(36));
        assert_eq!(days[0].end - days[0].start, 86_400);
        // 29 February in a non-leap year; no year = no age.
        let leap = birthday_days_in(&tz, None, 2, 29, ts(2027, 2, 1), ts(2027, 3, 1));
        assert_eq!(leap[0].date, NaiveDate::from_ymd_opt(2027, 2, 28).unwrap());
        assert_eq!(leap[0].age, None);
        // Not before birth.
        assert!(birthday_days_in(&tz, Some(2030), 1, 1, ts(2026, 1, 1), ts(2027, 1, 1)).is_empty());
    }
}
