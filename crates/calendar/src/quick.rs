//! Quick add: "lunch with Carol friday 12:30" → an event, in English and Dutch.
//!
//! Understood (anywhere in the text): today / tomorrow / the day after tomorrow,
//! weekdays (optionally "next"), dates like `3/12`, `3-12-2026`, `3 dec`, `dec 3`,
//! times like `12:30`, `12.30`, `12u30`, `14u`, `2pm`, `at 3` / `om 3`, ranges
//! (`12:30-13:30`, `from 9 to 11`, `van 9 tot 11`), durations (`for 1h`,
//! `30 min`, `2 uur`) and a place after `@`, ` at ` or ` in `. What's left is the
//! title. No time with a date = all day; nothing at all = the next full hour.

use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime, NaiveTime, Timelike, Weekday};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QuickEvent {
    pub title: String,
    /// Local wall time (`YYYY-MM-DDTHH:MM:SS`).
    pub start: NaiveDateTime,
    pub end: NaiveDateTime,
    pub all_day: bool,
    pub location: Option<String>,
}

pub(crate) fn weekday(w: &str) -> Option<Weekday> {
    Some(match w {
        "mon" | "monday" | "ma" | "maandag" => Weekday::Mon,
        "tue" | "tues" | "tuesday" | "di" | "dinsdag" => Weekday::Tue,
        "wed" | "wednesday" | "wo" | "woensdag" => Weekday::Wed,
        "thu" | "thur" | "thurs" | "thursday" | "do" | "donderdag" => Weekday::Thu,
        "fri" | "friday" | "vr" | "vrijdag" => Weekday::Fri,
        "sat" | "saturday" | "za" | "zaterdag" => Weekday::Sat,
        "sun" | "sunday" | "zo" | "zondag" => Weekday::Sun,
        _ => return None,
    })
}

pub(crate) fn month(w: &str) -> Option<u32> {
    let w = w.trim_end_matches('.');
    Some(match w {
        "jan" | "january" | "januari" => 1,
        "feb" | "february" | "februari" => 2,
        "mar" | "march" | "mrt" | "maart" => 3,
        "apr" | "april" => 4,
        "may" | "mei" => 5,
        "jun" | "june" | "juni" => 6,
        "jul" | "july" | "juli" => 7,
        "aug" | "august" | "augustus" => 8,
        "sep" | "sept" | "september" => 9,
        "oct" | "october" | "okt" | "oktober" => 10,
        "nov" | "november" => 11,
        "dec" | "december" => 12,
        _ => return None,
    })
}

/// `12:30`, `12.30`, `12u30`, `12u`, `14h`, `2pm`, `2:30pm`, `9am`.
pub(crate) fn time(w: &str) -> Option<NaiveTime> {
    let (body, pm, am) = if let Some(b) = w.strip_suffix("pm") {
        (b, true, false)
    } else if let Some(b) = w.strip_suffix("am") {
        (b, false, true)
    } else {
        (w, false, false)
    };
    let (h, m) = if let Some((h, m)) = body.split_once([':', '.', 'u', 'h']) {
        (h, if m.is_empty() { "0" } else { m })
    } else if pm || am || body.ends_with(['u', 'h']) {
        (body.trim_end_matches(['u', 'h']), "0")
    } else {
        return None;
    };
    let (mut h, m): (u32, u32) = (h.parse().ok()?, m.parse().ok()?);
    if !(1..=12).contains(&h) && (pm || am) {
        return None;
    }
    if pm && h < 12 {
        h += 12;
    }
    if am && h == 12 {
        h = 0;
    }
    NaiveTime::from_hms_opt(h, m, 0)
}

/// A bare hour after "at"/"om"/"from"/"van"/"to"/"tot": 1–23 (1–7 = afternoon).
pub(crate) fn bare_hour(w: &str) -> Option<NaiveTime> {
    let h: u32 = w.parse().ok()?;
    let h = match h {
        1..=7 => h + 12,
        8..=23 => h,
        _ => return None,
    };
    NaiveTime::from_hms_opt(h, 0, 0)
}

/// `3/12`, `3-12`, `3/12/2026` (day first).
pub(crate) fn numeric_date(w: &str, today: NaiveDate) -> Option<NaiveDate> {
    let parts: Vec<&str> = w.split(['/', '-']).collect();
    let (d, m, y) = match parts.as_slice() {
        [d, m] => (d.parse().ok()?, m.parse().ok()?, None),
        [d, m, y] => (
            d.parse().ok()?,
            m.parse().ok()?,
            Some(y.parse::<i32>().ok()?),
        ),
        _ => return None,
    };
    with_year(d, m, y, today)
}

/// A day and month (and maybe year); without a year, the next such date from today.
pub(crate) fn with_year(d: u32, m: u32, y: Option<i32>, today: NaiveDate) -> Option<NaiveDate> {
    match y {
        Some(y) => NaiveDate::from_ymd_opt(if y < 100 { 2000 + y } else { y }, m, d),
        None => {
            let this = NaiveDate::from_ymd_opt(today.year(), m, d)?;
            if this >= today {
                Some(this)
            } else {
                NaiveDate::from_ymd_opt(today.year() + 1, m, d)
            }
        }
    }
}

/// `1h`, `90m`, `30min`, followed or not by a unit word.
fn duration(n: &str, unit: Option<&str>) -> Option<Duration> {
    let (num, unit) = match unit {
        Some(u) => (n, u),
        None => {
            let i = n.find(|c: char| !c.is_ascii_digit() && c != '.')?;
            (&n[..i], &n[i..])
        }
    };
    let v: f64 = num.parse().ok()?;
    let minutes = match unit {
        "h" | "hr" | "hrs" | "hour" | "hours" | "u" | "uur" => v * 60.0,
        "m" | "min" | "mins" | "minute" | "minutes" | "minuten" => v,
        _ => return None,
    };
    (minutes > 0.0 && minutes <= 24.0 * 60.0).then(|| Duration::minutes(minutes.round() as i64))
}

impl QuickEvent {
    /// Start and end as `YYYY-MM-DDTHH:MM:SS` (local wall time).
    pub fn times(&self) -> (String, String) {
        let f = |d: &NaiveDateTime| d.format("%Y-%m-%dT%H:%M:%S").to_string();
        (f(&self.start), f(&self.end))
    }
}

/// [`parse_quick_event`] at the computer's local time now.
pub fn parse_quick_event_now(text: &str) -> QuickEvent {
    parse_quick_event(text, chrono::Local::now().naive_local())
}

pub fn parse_quick_event(text: &str, now: NaiveDateTime) -> QuickEvent {
    let today = now.date();
    // Place: after "@", or the last " at "/" in " whose rest has no digits.
    let mut text = text.trim().to_owned();
    let mut location = None;
    if let Some(i) = text.find(" @") {
        location = Some(text[i + 2..].trim().to_owned());
        text.truncate(i);
    } else {
        let lower = text.to_lowercase();
        let cut = [" at ", " in ", " bij "]
            .iter()
            .filter_map(|k| lower.rfind(k).map(|i| (i, k.len())))
            .max();
        if let Some((i, len)) = cut {
            let rest = text[i + len..].trim();
            if !rest.is_empty()
                && !rest.chars().any(|c| c.is_ascii_digit())
                && rest.split_whitespace().all(|w| {
                    weekday(&w.to_lowercase()).is_none()
                        && !matches!(
                            w.to_lowercase().as_str(),
                            "today" | "tomorrow" | "vandaag" | "morgen" | "noon" | "middag"
                        )
                })
            {
                location = Some(rest.to_owned());
                text.truncate(i);
            }
        }
    }

    let words: Vec<String> = text.split_whitespace().map(str::to_owned).collect();
    let lower: Vec<String> = words
        .iter()
        .map(|w| w.to_lowercase().trim_end_matches([',', '.']).to_owned())
        .collect();
    let mut used = vec![false; words.len()];
    let mut date: Option<NaiveDate> = None;
    let mut start: Option<NaiveTime> = None;
    let mut end: Option<NaiveTime> = None;
    let mut length: Option<Duration> = None;

    let mut i = 0;
    while i < lower.len() {
        let w = lower[i].as_str();
        let next = lower.get(i + 1).map(String::as_str);
        let take = |n: usize, used: &mut Vec<bool>| (i..i + n).for_each(|k| used[k] = true);
        if matches!(w, "today" | "vandaag") {
            date = Some(today);
            take(1, &mut used);
        } else if matches!(w, "tomorrow" | "morgen") {
            date = Some(today + Duration::days(1));
            take(1, &mut used);
        } else if w == "overmorgen" {
            date = Some(today + Duration::days(2));
            take(1, &mut used);
        } else if matches!(w, "next" | "volgende") && next.and_then(weekday).is_some() {
            let wd = weekday(next.unwrap()).unwrap();
            let ahead = (7 + wd.num_days_from_monday() as i64
                - today.weekday().num_days_from_monday() as i64)
                % 7;
            date = Some(today + Duration::days(if ahead == 0 { 7 } else { ahead }));
            take(2, &mut used);
            i += 1;
        } else if let Some(wd) = weekday(w) {
            let ahead = (7 + wd.num_days_from_monday() as i64
                - today.weekday().num_days_from_monday() as i64)
                % 7;
            date = Some(today + Duration::days(ahead));
            take(1, &mut used);
        } else if let (Some(m), Some(d)) = (month(w), next.and_then(|n| n.parse::<u32>().ok())) {
            date = with_year(d, m, None, today);
            take(2, &mut used);
            i += 1;
        } else if let (Ok(d), Some(m)) = (w.parse::<u32>(), next.and_then(month)) {
            let year = lower
                .get(i + 2)
                .and_then(|y| y.parse::<i32>().ok())
                .filter(|y| *y > 1900);
            date = with_year(d, m, year, today);
            let n = if year.is_some() { 3 } else { 2 };
            take(n, &mut used);
            i += n - 1;
        } else if w.contains(['/', '-']) && !w.contains(':') && numeric_date(w, today).is_some() {
            date = numeric_date(w, today);
            take(1, &mut used);
        } else if let Some((a, b)) = w
            .split_once('-')
            .filter(|_| w.contains(':') || w.contains('.'))
        {
            // 12:30-13:30
            if let (Some(s), Some(e)) = (
                time(a).or_else(|| bare_hour(a)),
                time(b).or_else(|| bare_hour(b)),
            ) {
                start = Some(s);
                end = Some(e);
                take(1, &mut used);
            }
        } else if let Some(t) = time(w) {
            if start.is_none() {
                start = Some(t)
            } else {
                end = Some(t)
            }
            take(1, &mut used);
        } else if matches!(w, "at" | "om" | "from" | "van")
            && next
                .and_then(|n| time(n).or_else(|| bare_hour(n)))
                .is_some()
        {
            start = next.and_then(|n| time(n).or_else(|| bare_hour(n)));
            take(2, &mut used);
            i += 1;
        } else if matches!(w, "to" | "till" | "until" | "tot")
            && start.is_some()
            && next
                .and_then(|n| time(n).or_else(|| bare_hour(n)))
                .is_some()
        {
            end = next.and_then(|n| time(n).or_else(|| bare_hour(n)));
            take(2, &mut used);
            i += 1;
        } else if matches!(w, "for" | "voor")
            && next
                .and_then(|n| {
                    duration(n, lower.get(i + 2).map(String::as_str)).or_else(|| duration(n, None))
                })
                .is_some()
        {
            let n = next.unwrap();
            if let Some(d) = duration(n, lower.get(i + 2).map(String::as_str)) {
                length = Some(d);
                take(3, &mut used);
                i += 2;
            } else {
                length = duration(n, None);
                take(2, &mut used);
                i += 1;
            }
        } else if let Some(d) = duration(w, next).filter(|_| w.chars().all(|c| c.is_ascii_digit()))
        {
            length = Some(d);
            take(2, &mut used);
            i += 1;
        } else if let Some(d) =
            duration(w, None).filter(|_| w.chars().next().is_some_and(|c| c.is_ascii_digit()))
        {
            length = Some(d);
            take(1, &mut used);
        }
        i += 1;
    }

    // A weekday that is today but whose time has passed: next week.
    if let (Some(d), Some(t)) = (date, start)
        && d == today
        && t < now.time()
        && lower
            .iter()
            .zip(&used)
            .any(|(w, u)| *u && weekday(w).is_some())
    {
        date = Some(d + Duration::days(7));
    }

    // Connector words left at the ends of the title ("on", "op", "at", …).
    const GLUE: &[&str] = &[
        "on", "op", "at", "om", "from", "van", "the", "de", "het", "next", "volgende", "and", "en",
    ];
    let mut title_words: Vec<&str> = words
        .iter()
        .zip(&used)
        .filter(|(_, u)| !**u)
        .map(|(w, _)| w.as_str())
        .collect();
    while title_words
        .last()
        .is_some_and(|w| GLUE.contains(&w.to_lowercase().as_str()))
    {
        title_words.pop();
    }
    while title_words
        .first()
        .is_some_and(|w| GLUE.contains(&w.to_lowercase().as_str()) && title_words.len() > 1)
    {
        title_words.remove(0);
    }
    let title = title_words.join(" ").trim_matches([',', ' ']).to_owned();

    match (date, start) {
        (Some(d), None) if end.is_none() && length.is_none() => QuickEvent {
            title,
            start: d.and_hms_opt(0, 0, 0).unwrap(),
            end: (d + Duration::days(1)).and_hms_opt(0, 0, 0).unwrap(),
            all_day: true,
            location,
        },
        _ => {
            let start = match (date, start) {
                (d, Some(t)) => d.unwrap_or(today).and_time(t),
                (Some(d), None) => d.and_hms_opt(9, 0, 0).unwrap(),
                (None, None) => {
                    now.date().and_hms_opt(now.hour(), 0, 0).unwrap() + Duration::hours(1)
                }
            };
            let end = match (end, length) {
                (Some(e), _) => {
                    let e = start.date().and_time(e);
                    if e > start { e } else { e + Duration::days(1) }
                }
                (None, Some(l)) => start + l,
                (None, None) => start + Duration::hours(1),
            };
            QuickEvent {
                title,
                start,
                end,
                all_day: false,
                location,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Thursday 26 November 2026, 10:15.
    fn now() -> NaiveDateTime {
        NaiveDate::from_ymd_opt(2026, 11, 26)
            .unwrap()
            .and_hms_opt(10, 15, 0)
            .unwrap()
    }
    fn at(d: u32, m: u32, h: u32, min: u32) -> NaiveDateTime {
        NaiveDate::from_ymd_opt(2026, m, d)
            .unwrap()
            .and_hms_opt(h, min, 0)
            .unwrap()
    }
    fn q(s: &str) -> QuickEvent {
        parse_quick_event(s, now())
    }

    #[test]
    fn english() {
        let e = q("Lunch with Carol friday 12:30");
        assert_eq!(
            (e.title.as_str(), e.start, e.end, e.all_day),
            (
                "Lunch with Carol",
                at(27, 11, 12, 30),
                at(27, 11, 13, 30),
                false
            )
        );
        let e = q("Dentist tomorrow at 3 for 30 min");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            ("Dentist", at(27, 11, 15, 0), at(27, 11, 15, 30))
        );
        let e = q("Team offsite 3 dec");
        assert_eq!(
            (e.title.as_str(), e.all_day, e.start),
            ("Team offsite", true, at(3, 12, 0, 0))
        );
        let e = q("Review 2pm-3:30pm");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            ("Review", at(26, 11, 14, 0), at(26, 11, 15, 30))
        );
        let e = q("Call with New York office monday from 9 to 11");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            (
                "Call with New York office",
                at(30, 11, 9, 0),
                at(30, 11, 11, 0)
            )
        );
        let e = q("Drinks friday 18:00 @ Café de Kas");
        assert_eq!(
            (e.title.as_str(), e.location.as_deref()),
            ("Drinks", Some("Café de Kas"))
        );
        let e = q("Workshop on 15/1 at Room Kestrel");
        assert_eq!(
            (e.title.as_str(), e.all_day, e.location.as_deref()),
            ("Workshop", true, Some("Room Kestrel"))
        );
        assert_eq!(
            q("Workshop on 15/1").start.date(),
            NaiveDate::from_ymd_opt(2027, 1, 15).unwrap()
        );
    }

    #[test]
    fn dutch() {
        let e = q("Lunch met Carol vrijdag 12u30");
        assert_eq!(
            (e.title.as_str(), e.start),
            ("Lunch met Carol", at(27, 11, 12, 30))
        );
        let e = q("Tandarts morgen om 9 voor 45 min");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            ("Tandarts", at(27, 11, 9, 0), at(27, 11, 9, 45))
        );
        let e = q("Vergadering 4 december van 14u tot 16u");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            ("Vergadering", at(4, 12, 14, 0), at(4, 12, 16, 0))
        );
        let e = q("Etentje zaterdag 19:00 bij Lisa");
        assert_eq!(
            (e.title.as_str(), e.location.as_deref(), e.start),
            ("Etentje", Some("Lisa"), at(28, 11, 19, 0))
        );
        let e = q("Sport overmorgen 2 uur");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            ("Sport", at(28, 11, 9, 0), at(28, 11, 11, 0))
        );
    }

    #[test]
    fn defaults() {
        let e = q("Think about the plan");
        assert_eq!(
            (e.title.as_str(), e.start, e.end),
            ("Think about the plan", at(26, 11, 11, 0), at(26, 11, 12, 0))
        );
        // Today's weekday with a time already passed: next week.
        assert_eq!(q("Standup thursday 9:00").start, at(3, 12, 9, 0));
        assert_eq!(q("Standup thursday 11:00").start, at(26, 11, 11, 0));
        // An end before the start crosses midnight.
        let e = q("Night shift today 22:00-02:00");
        assert_eq!(e.end, at(27, 11, 2, 0));
    }
}
