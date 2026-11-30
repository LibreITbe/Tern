//! Dates in a mail ("Thursday at 3 pm", "on 12 December", "morgen om 10u"),
//! offered as "Add to calendar". English and Dutch, using quick add's word
//! lists; read relative to when the mail was sent. Only clear mentions count:
//! a weekday or month written out, today/tomorrow, or a full numeric date;
//! quoted replies and forwarded headers are skipped, and so are dates already
//! past.

use chrono::{DateTime, Datelike, Duration, Local, NaiveDate, NaiveDateTime, NaiveTime, TimeZone};
use serde::Serialize;

use crate::quick::{bare_hour, month, time, weekday};

/// A day and month (maybe a year). Without a year, a date up to three months
/// before the mail means that past date (skipped later), else the next one.
fn with_year(d: u32, m: u32, y: Option<i32>, base: NaiveDate) -> Option<NaiveDate> {
    if let Some(y) = y {
        return NaiveDate::from_ymd_opt(y, m, d);
    }
    let this = NaiveDate::from_ymd_opt(base.year(), m, d)?;
    if this >= base || base - this <= Duration::days(92) {
        Some(this)
    } else {
        NaiveDate::from_ymd_opt(base.year() + 1, m, d)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DateMention {
    /// The words as written (for the chip).
    pub phrase: String,
    /// Unix seconds; all-day: local midnight of the day.
    pub start_utc: i64,
    pub end_utc: i64,
    pub all_day: bool,
}

/// The start of an older message (a reply's attribution line, a forwarded or
/// Outlook-style header): everything after it is skipped.
pub(crate) fn older_starts(line: &str) -> bool {
    let lower = line.trim().to_lowercase();
    lower.ends_with("wrote:")
        || lower.ends_with("schreef:")
        || lower.contains("original message")
        || lower.contains("oorspronkelijk bericht")
        || lower.contains("forwarded message")
        || lower.contains("doorgestuurd bericht")
        || ["from:", "van:", "sent:", "verzonden:"]
            .iter()
            .any(|p| lower.starts_with(p))
}

fn clean(w: &str) -> String {
    w.to_lowercase()
        .trim_matches(|c: char| matches!(c, ',' | '.' | ';' | '!' | '?' | '(' | ')' | '"' | '\''))
        .to_owned()
}

/// A full weekday name (the short Dutch ones are ordinary words: "do", "ma"…).
fn weekday_word(w: &str) -> Option<chrono::Weekday> {
    (w.len() >= 6 || matches!(w, "monday" | "friday" | "sunday")).then(|| weekday(w))?
}

/// The date the words at `i` name, and how many words that took.
fn date_at(words: &[String], i: usize, base: NaiveDate) -> Option<(NaiveDate, usize)> {
    let w = words[i].as_str();
    let next = words.get(i + 1).map(String::as_str);
    let after = |wd: chrono::Weekday, from: NaiveDate, skip_today: bool| {
        let ahead = (7 + wd.num_days_from_monday() as i64
            - from.weekday().num_days_from_monday() as i64)
            % 7;
        from + Duration::days(if ahead == 0 && skip_today { 7 } else { ahead })
    };
    match w {
        "today" | "vandaag" => return Some((base, 1)),
        "tomorrow" | "morgen" => return Some((base + Duration::days(1), 1)),
        "overmorgen" => return Some((base + Duration::days(2), 1)),
        _ => {}
    }
    if matches!(w, "next" | "volgende" | "komende")
        && let Some(wd) = next.and_then(weekday_word)
    {
        return Some((after(wd, base, true), 2));
    }
    if let Some(wd) = weekday_word(w) {
        // "Thursday 3 December": the explicit date wins.
        if let Some((d, n)) = (i + 1 < words.len())
            .then(|| date_at(words, i + 1, base))
            .flatten()
            .filter(|(d, _)| d.weekday() == wd)
        {
            return Some((d, n + 1));
        }
        return Some((after(wd, base, false), 1));
    }
    if let (Some(m), Some(d)) = (
        month(w),
        next.and_then(|n| {
            n.trim_end_matches(['s', 't', 'h', 'n', 'd', 'r'])
                .parse::<u32>()
                .ok()
        }),
    ) {
        // "December 3", "Dec 3rd" (+ year)
        let year = words
            .get(i + 2)
            .and_then(|y| y.parse::<i32>().ok())
            .filter(|y| *y > 1900);
        return with_year(d, m, year, base).map(|x| (x, if year.is_some() { 3 } else { 2 }));
    }
    let day = w
        .trim_end_matches(['s', 't', 'h', 'n', 'd', 'r', 'e'])
        .parse::<u32>()
        .ok();
    if let (Some(d), Some(m)) = (day, next.and_then(month)) {
        // "3 December", "3rd of"… (+ year)
        let year = words
            .get(i + 2)
            .and_then(|y| y.parse::<i32>().ok())
            .filter(|y| *y > 1900);
        return with_year(d, m, year, base).map(|x| (x, if year.is_some() { 3 } else { 2 }));
    }
    // Numeric dates only with a year: 3/12/2026, 03-12-2026, 2026-12-03.
    let parts: Vec<&str> = w.split(['/', '-']).collect();
    if let [a, b, c] = parts.as_slice() {
        let (a, b, c): (u32, u32, i32) = (a.parse().ok()?, b.parse().ok()?, c.parse().ok()?);
        if a > 1900 {
            return NaiveDate::from_ymd_opt(a as i32, b, c as u32).map(|d| (d, 1));
        }
        if c > 1900 {
            return NaiveDate::from_ymd_opt(c, b, a).map(|d| (d, 1));
        }
    }
    None
}

/// A time at `i`: "15:00", "3pm", "at 3", "om 10u", "10:00-11:30", "from 9
/// to 11"; with the end time if given, and how many words it took.
fn time_at(words: &[String], i: usize) -> Option<(NaiveTime, Option<NaiveTime>, usize)> {
    let w = words.get(i)?.as_str();
    let next = words.get(i + 1).map(String::as_str);
    let end_after = |k: usize| -> Option<NaiveTime> {
        let a = words.get(k)?.as_str();
        if matches!(a, "to" | "till" | "until" | "tot" | "-" | "–") {
            words
                .get(k + 1)
                .and_then(|n| time(n).or_else(|| bare_hour(n)))
        } else {
            None
        }
    };
    if let Some((a, b)) = w.split_once(['-', '–'])
        && let (Some(s), Some(e)) = (time(a), time(b).or_else(|| bare_hour(b)))
    {
        return Some((s, Some(e), 1));
    }
    let (start, n) = if let Some(t) = time(w) {
        (t, 1)
    } else if matches!(w, "at" | "om" | "from" | "van" | "vanaf")
        && let Some(t) = next.and_then(|n| time(n).or_else(|| bare_hour(n)))
    {
        (t, 2)
    } else {
        return None;
    };
    match end_after(i + n) {
        Some(e) => Some((start, Some(e), n + 2)),
        None => Some((start, None, n)),
    }
}

/// The local calendar day of unix time `t` ("2026-12-04").
pub fn local_date(t: i64) -> Option<String> {
    DateTime::from_timestamp(t, 0).map(|d| d.with_timezone(&Local).format("%Y-%m-%d").to_string())
}

/// Up to `max` dates mentioned in `text`, read relative to `sent` (unix
/// seconds) and left out when before `now`'s day.
pub fn find_dates(text: &str, sent: i64, now: i64, max: usize) -> Vec<DateMention> {
    find_dates_with(text, sent, now, max, false)
}

/// `find_dates`; `keep_sent_day`: also the day the mail was sent without a time
/// ("I'll send it today" is a promise's due date, not a newsletter's own date).
pub(crate) fn find_dates_with(
    text: &str,
    sent: i64,
    now: i64,
    max: usize,
    keep_sent_day: bool,
) -> Vec<DateMention> {
    let local = |t: i64| -> Option<NaiveDateTime> {
        DateTime::from_timestamp(t, 0).map(|d| d.with_timezone(&Local).naive_local())
    };
    let (Some(base), Some(today)) = (local(sent), local(now)) else {
        return Vec::new();
    };
    let (base, today) = (base.date(), today.date());
    let to_utc = |t: NaiveDateTime| {
        Local
            .from_local_datetime(&t)
            .earliest()
            .map(|d| d.timestamp())
    };
    let mut out: Vec<DateMention> = Vec::new();
    let lines = text
        .lines()
        .take_while(|l| !older_starts(l))
        .filter(|l| !l.trim_start().starts_with('>'))
        .take(400);
    for line in lines {
        // "3:00 PM" (also with a narrow no-break space, as calendar servers write it)
        // is one time: "pm"/"am" joins the number before it.
        let mut raw: Vec<String> = Vec::new();
        let mut words: Vec<String> = Vec::new();
        for r in line.split_whitespace() {
            let w = clean(r);
            let meridiem = matches!(w.as_str(), "am" | "pm" | "a.m" | "p.m");
            match words.last_mut() {
                Some(prev) if meridiem && prev.ends_with(|c: char| c.is_ascii_digit()) => {
                    prev.push_str(if w.starts_with('p') { "pm" } else { "am" });
                    if let Some(last) = raw.last_mut() {
                        last.push(' ');
                        last.push_str(r);
                    }
                }
                _ => {
                    raw.push(r.to_owned());
                    words.push(w);
                }
            }
        }
        let mut i = 0;
        while i < words.len() && out.len() < max {
            let Some((day, n)) = date_at(&words, i, base) else {
                i += 1;
                continue;
            };
            // A time right after the date ("Thursday at 3"), or just before it
            // ("at 15:00 on Thursday").
            let mut used = (i, i + n);
            let mut when = None;
            // Right after it, maybe past a part of the day ("tomorrow morning
            // at 9"), not past a comma or the end of the sentence.
            for k in (i + n)..(i + n + 3).min(words.len()) {
                if raw[k - 1].ends_with([',', '.', ';', '?', '!', ':']) {
                    break;
                }
                if let Some((s, e, len)) = time_at(&words, k) {
                    when = Some((s, e));
                    used.1 = k + len;
                    break;
                }
                const PART: &[&str] = &[
                    "morning",
                    "afternoon",
                    "evening",
                    "ochtend",
                    "voormiddag",
                    "middag",
                    "namiddag",
                    "avond",
                    "'s",
                ];
                if !PART.contains(&words[k].as_str()) {
                    break;
                }
            }
            if when.is_none() {
                // Only right before it: "at 15:00 on Thursday", "om 10u op dinsdag".
                for k in i.saturating_sub(4)..i {
                    let Some((s, e, len)) = time_at(&words, k) else {
                        continue;
                    };
                    let gap = &words[(k + len).min(i)..i];
                    let joined = gap
                        .iter()
                        .all(|g| matches!(g.as_str(), "on" | "op" | "the"));
                    let sentence_end = raw[k..i].iter().any(|r| r.ends_with(['.', '?', '!']));
                    if k + len <= i && gap.len() <= 1 && joined && !sentence_end {
                        when = Some((s, e));
                        used.0 = k;
                        break;
                    }
                }
            }
            i += n;
            if day < today || day > today + Duration::days(730) {
                continue;
            }
            // The day the mail was sent, without a time ("today", a
            // newsletter's own date): nothing to plan.
            if when.is_none() && day == base && !keep_sent_day {
                continue;
            }
            let (start, end, all_day) = match when {
                Some((s, e)) => {
                    let start = day.and_time(s);
                    let end = e
                        .map(|e| day.and_time(e))
                        .filter(|e| *e > start)
                        .unwrap_or(start + Duration::hours(1));
                    (start, end, false)
                }
                None => {
                    let start = day.and_hms_opt(0, 0, 0).expect("midnight");
                    (start, start + Duration::days(1), true)
                }
            };
            let (Some(start_utc), Some(end_utc)) = (to_utc(start), to_utc(end)) else {
                continue;
            };
            if out
                .iter()
                .any(|m| m.start_utc == start_utc && m.all_day == all_day)
            {
                continue;
            }
            let phrase: String = raw[used.0..used.1.min(raw.len())]
                .join(" ")
                .trim_end_matches([',', '.', ';', ':', '!', '?'])
                .chars()
                .take(60)
                .collect();
            out.push(DateMention {
                phrase,
                start_utc,
                end_utc,
                all_day,
            });
        }
        if out.len() >= max {
            break;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(y: i32, m: u32, d: u32, h: u32, min: u32) -> i64 {
        Local
            .with_ymd_and_hms(y, m, d, h, min, 0)
            .earliest()
            .unwrap()
            .timestamp()
    }

    #[test]
    fn finds_dates_and_times() {
        // Friday 27 November 2026, 10:00.
        let sent = at(2026, 11, 27, 10, 0);
        let found = find_dates(
            "Hi Alice,\n\nCan we meet Thursday at 3pm? Otherwise 3 December 2026 from 10:00 to 11:30.\nThanks",
            sent,
            sent,
            3,
        );
        assert_eq!(found.len(), 2, "{found:?}");
        assert_eq!(found[0].phrase, "Thursday at 3pm");
        assert_eq!(found[0].start_utc, at(2026, 12, 3, 15, 0));
        assert_eq!(found[0].end_utc, at(2026, 12, 3, 16, 0));
        assert_eq!(found[1].start_utc, at(2026, 12, 3, 10, 0));
        assert_eq!(found[1].end_utc, at(2026, 12, 3, 11, 30));

        let nl = find_dates(
            "Zullen we morgen om 10u afspreken? Of volgende dinsdag.",
            sent,
            sent,
            3,
        );
        assert_eq!(nl[0].start_utc, at(2026, 11, 28, 10, 0));
        assert!(!nl[0].all_day);
        assert!(nl[1].all_day);
        assert_eq!(nl[1].start_utc, at(2026, 12, 1, 0, 0));

        let numeric = find_dates(
            "Deadline: 15/01/2027, kickoff at 14:00 on 2027-01-04",
            sent,
            sent,
            3,
        );
        assert_eq!(numeric[0].start_utc, at(2027, 1, 15, 0, 0));
        assert_eq!(numeric[1].start_utc, at(2027, 1, 4, 14, 0));
    }

    #[test]
    fn am_and_pm_as_separate_words() {
        let sent = at(2026, 11, 27, 10, 0);
        // As Stalwart writes invitations: a narrow no-break space before "PM".
        let found = find_dates(
            "Invitation: Roadmap review (video) @ Tuesday, December 1, 2026 at 3:00\u{202f}PM (Europe/Amsterdam)",
            sent,
            sent,
            3,
        );
        assert_eq!(found[0].start_utc, at(2026, 12, 1, 15, 0), "{found:?}");
        let found = find_dates("Lunch on Thursday at 12:30 p.m., OK?", sent, sent, 3);
        assert_eq!(found[0].start_utc, at(2026, 12, 3, 12, 30), "{found:?}");
        // Sent on a Friday: "Friday" is that day.
        let found = find_dates("Call Friday 9 am", sent, sent, 3);
        assert_eq!(found[0].start_utc, at(2026, 11, 27, 9, 0), "{found:?}");
        assert_eq!(found[0].phrase, "Friday 9 am");
    }

    #[test]
    fn more_forms() {
        let sent = at(2026, 11, 27, 10, 0);
        let f = find_dates(
            "Tomorrow morning at 9 works. Thursday 3 December at 15:00 too.",
            sent,
            sent,
            3,
        );
        assert_eq!(f[0].phrase, "Tomorrow morning at 9");
        assert_eq!(f[0].start_utc, at(2026, 11, 28, 9, 0));
        assert_eq!(f[1].phrase, "Thursday 3 December at 15:00");
        assert_eq!(f[1].start_utc, at(2026, 12, 3, 15, 0));
        let nl = find_dates("Kan het om 14u op woensdag?", sent, sent, 3);
        assert_eq!(nl[0].phrase, "om 14u op woensdag");
        assert_eq!(nl[0].start_utc, at(2026, 12, 2, 14, 0));
    }

    #[test]
    fn leaves_out_noise() {
        let sent = at(2026, 11, 27, 10, 0);
        // Short Dutch weekday words, bare numbers, quotes, old dates.
        let text = "Ik do het zo. Room 3/12. 1/2 cup.\n> Can we meet Thursday at 3?\nOn Thu, 26 Nov 2026 at 10:00, Bob wrote:\nIt was on 2 November.";
        assert_eq!(find_dates(text, sent, sent, 3), vec![]);
        // Read relative to when the mail was sent, skipped once past.
        let old = at(2026, 11, 2, 9, 0);
        assert_eq!(find_dates("see you tomorrow", old, sent, 3), vec![]);
        assert_eq!(find_dates("see you tomorrow", sent, sent, 3).len(), 1);
        // The mail's own day without a time: nothing to plan.
        assert_eq!(
            find_dates("Today, Friday 27 November: our gift guide", sent, sent, 3),
            vec![]
        );
        assert_eq!(
            find_dates("Today at 16:00 in room 2", sent, sent, 3).len(),
            1
        );
    }
}
