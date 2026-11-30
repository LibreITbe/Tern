//! Searching in plain words: "from bob last week with pdf" / "van bob vorige week
//! met bijlage" → `from:bob after:2026-11-23 before:2026-11-30 has:attachment pdf`,
//! the syntax `tern_core::parse_search` reads. English and Dutch, with quick add's
//! word lists.
//!
//! Understood:
//! - people: `from X` / `van X`, `to X` / `aan X` / `naar X` (X a name or address,
//!   not a small word like "the" or "de");
//! - periods: today, yesterday, this/last week, month, year, `last N days`,
//!   `in november [2025]`, `on monday`, a weekday on its own (the last one), and
//!   `since` / `after` / `before` + a weekday, month, `3 dec`, `3/12/2026` or
//!   `2026-12-03` (Dutch: vandaag, gisteren, deze/vorige week, afgelopen N dagen,
//!   op maandag, sinds, na, vóór);
//! - `with attachment(s)` / `met bijlage(n)`; `with pdf` = an attachment + "pdf";
//! - unread / ongelezen, flagged / starred / gemarkeerd.
//!
//! Anything else stays as words. Filler ("mails", "berichten", "show me") is
//! dropped only when something was understood. `None` = nothing to rewrite.

use chrono::{Datelike, Duration, NaiveDate};

use crate::quick::{month, numeric_date, weekday};

/// Words that can't be the person after "from"/"to" ("to the office").
const SMALL: &[&str] = &[
    "the", "a", "an", "this", "that", "my", "me", "last", "next", "all", "any", "do", "be", "go",
    "see", "get", "make", "de", "het", "een", "deze", "dit", "die", "mijn", "mij", "me", "vorige",
    "volgende", "alle", "elk", "te", "om",
];

/// Dropped when the query was understood ("show me mails from bob").
const FILLER: &[&str] = &[
    "mail",
    "mails",
    "email",
    "emails",
    "e-mail",
    "e-mails",
    "message",
    "messages",
    "show",
    "find",
    "me",
    "all",
    "bericht",
    "berichten",
    "toon",
    "zoek",
    "alle",
    "de",
    "the",
    "with",
    "met",
];

#[derive(Default)]
struct Out {
    from: Vec<String>,
    to: Vec<String>,
    after: Option<NaiveDate>,
    before: Option<NaiveDate>,
    attachment: bool,
    unread: bool,
    flagged: bool,
    words: Vec<String>,
    understood: bool,
}

fn monday_of(d: NaiveDate) -> NaiveDate {
    d - Duration::days(d.weekday().num_days_from_monday() as i64)
}

fn month_start(y: i32, m: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, 1).expect("valid month")
}

fn next_month(d: NaiveDate) -> NaiveDate {
    if d.month() == 12 {
        month_start(d.year() + 1, 1)
    } else {
        month_start(d.year(), d.month() + 1)
    }
}

/// The most recent `month` (this year if it has started, else last year).
fn last_month_named(m: u32, today: NaiveDate) -> NaiveDate {
    let y = if m <= today.month() {
        today.year()
    } else {
        today.year() - 1
    };
    month_start(y, m)
}

fn last_weekday(w: chrono::Weekday, today: NaiveDate) -> NaiveDate {
    let back =
        (7 + today.weekday().num_days_from_monday() as i64 - w.num_days_from_monday() as i64) % 7;
    today - Duration::days(back)
}

/// A single day at `words[i..]`: (day, tokens used). Weekdays and day+month look
/// back (the last such day); ISO and numeric dates are as written.
fn day_at(words: &[String], i: usize, today: NaiveDate) -> Option<(NaiveDate, usize)> {
    let w = words.get(i)?.as_str();
    if let Ok(d) = NaiveDate::parse_from_str(w, "%Y-%m-%d") {
        return Some((d, 1));
    }
    if let Some(d) = numeric_date(w, today) {
        // Without a year, a date after today means last year.
        let d = if d > today && !w.matches(['/', '-']).count().eq(&2) {
            d.with_year(d.year() - 1)?
        } else {
            d
        };
        return Some((d, 1));
    }
    if w.len() > 2
        && let Some(wd) = weekday(w)
    {
        return Some((last_weekday(wd, today), 1));
    }
    let day: Option<u32> = w.parse().ok().filter(|d| (1..=31).contains(d));
    if let (Some(d), Some(m)) = (day, words.get(i + 1).and_then(|x| month(x))) {
        let year = words
            .get(i + 2)
            .and_then(|y| y.parse::<i32>().ok())
            .filter(|y| (1990..=2100).contains(y));
        let mut date = NaiveDate::from_ymd_opt(year.unwrap_or(today.year()), m, d)?;
        if year.is_none() && date > today {
            date = date.with_year(date.year() - 1)?;
        }
        return Some((date, if year.is_some() { 3 } else { 2 }));
    }
    if let (Some(m), Some(d)) = (
        month(w),
        words.get(i + 1).and_then(|x| x.parse::<u32>().ok()),
    ) {
        let mut date = NaiveDate::from_ymd_opt(today.year(), m, d)?;
        if date > today {
            date = date.with_year(date.year() - 1)?;
        }
        return Some((date, 2));
    }
    None
}

/// A period at `words[i..]`: (from, until exclusive, tokens used).
fn period_at(
    words: &[String],
    i: usize,
    today: NaiveDate,
) -> Option<(NaiveDate, Option<NaiveDate>, usize)> {
    let w = words[i].as_str();
    let next = words.get(i + 1).map(String::as_str).unwrap_or("");
    let day = Duration::days(1);
    match (w, next) {
        ("today", _) | ("vandaag", _) => return Some((today, None, 1)),
        ("yesterday", _) | ("gisteren", _) => return Some((today - day, Some(today), 1)),
        ("this" | "deze", "week") => return Some((monday_of(today), None, 2)),
        ("last" | "vorige" | "afgelopen", "week") => {
            let m = monday_of(today);
            return Some((m - Duration::days(7), Some(m), 2));
        }
        ("this" | "deze", "month" | "maand") => {
            return Some((month_start(today.year(), today.month()), None, 2));
        }
        ("last" | "vorige" | "afgelopen", "month" | "maand") => {
            let this = month_start(today.year(), today.month());
            let prev = (this - day).with_day(1)?;
            return Some((prev, Some(this), 2));
        }
        ("this" | "dit", "year" | "jaar") => return Some((month_start(today.year(), 1), None, 2)),
        ("last" | "vorig", "year" | "jaar") => {
            return Some((
                month_start(today.year() - 1, 1),
                Some(month_start(today.year(), 1)),
                2,
            ));
        }
        _ => {}
    }
    // last / past / afgelopen N days|weeks / dagen|weken
    if matches!(w, "last" | "past" | "afgelopen") {
        if let (Ok(n), Some(unit)) = (next.parse::<i64>(), words.get(i + 2)) {
            let days = match unit.as_str() {
                "day" | "days" | "dag" | "dagen" => n,
                "week" | "weeks" | "weken" => n * 7,
                "month" | "months" | "maand" | "maanden" => n * 30,
                _ => return None,
            };
            if (1..=3650).contains(&days) {
                return Some((today - Duration::days(days), None, 3));
            }
        }
        return None;
    }
    // in november [2025]
    if matches!(w, "in") {
        if let Some(m) = month(next) {
            let year = words
                .get(i + 2)
                .and_then(|y| y.parse::<i32>().ok())
                .filter(|y| (1990..=2100).contains(y));
            let start = match year {
                Some(y) => month_start(y, m),
                None => last_month_named(m, today),
            };
            return Some((
                start,
                Some(next_month(start)),
                if year.is_some() { 3 } else { 2 },
            ));
        }
        return None;
    }
    // on monday / op maandag / on 3 dec
    if matches!(w, "on" | "op") {
        let (d, n) = day_at(words, i + 1, today)?;
        return Some((d, Some(d + day), n + 1));
    }
    // A weekday written out on its own: that day (the last one).
    if w.len() > 3
        && let Some(wd) = weekday(w)
    {
        let d = last_weekday(wd, today);
        return Some((d, Some(d + day), 1));
    }
    None
}

/// [`natural_search`] against the computer's local today.
pub fn natural_search_now(input: &str) -> Option<String> {
    natural_search(input, chrono::Local::now().date_naive())
}

/// The rewritten query, or `None` when nothing in `input` was understood (or it
/// already uses operators or quotes: then it's meant literally).
pub fn natural_search(input: &str, today: NaiveDate) -> Option<String> {
    if input.contains(':') || input.contains('"') {
        return None;
    }
    let originals: Vec<&str> = input.split_whitespace().collect();
    let words: Vec<String> = originals
        .iter()
        .map(|w| {
            w.trim_matches(|c: char| matches!(c, ',' | '?' | '!' | ';'))
                .to_lowercase()
        })
        .collect();
    let mut o = Out::default();
    let mut i = 0;
    while i < words.len() {
        let w = words[i].as_str();
        let next = words.get(i + 1).map(String::as_str);
        // People
        if matches!(w, "from" | "van" | "to" | "aan" | "naar")
            && let Some(x) = next.filter(|x| {
                !SMALL.contains(x)
                    && day_at(&words, i + 1, today).is_none()
                    && x.chars().any(char::is_alphabetic)
            })
        {
            if matches!(w, "from" | "van") {
                o.from.push(x.to_owned())
            } else {
                o.to.push(x.to_owned())
            }
            o.understood = true;
            i += 2;
            continue;
        }
        // since / after / na / sinds X — before / vóór / voor X
        if matches!(
            w,
            "since" | "after" | "sinds" | "na" | "before" | "vóór" | "voor"
        ) {
            let at = if matches!(next, Some("de" | "the")) {
                i + 2
            } else {
                i + 1
            };
            let found = day_at(&words, at, today).or_else(|| {
                // A month alone: its first day.
                words
                    .get(at)
                    .and_then(|m| month(m))
                    .map(|m| (last_month_named(m, today), 1))
            });
            if let Some((d, n)) = found {
                if matches!(w, "before" | "vóór" | "voor") {
                    o.before = Some(d)
                } else {
                    o.after = Some(d)
                }
                o.understood = true;
                i = at + n;
                continue;
            }
        }
        if let Some((from, until, n)) = period_at(&words, i, today) {
            o.after = Some(from);
            o.before = until;
            o.understood = true;
            i += n;
            continue;
        }
        // with attachment(s) / met bijlage(n) / with (a) pdf
        if matches!(w, "with" | "met") {
            let at = if matches!(next, Some("a" | "an" | "een")) {
                i + 2
            } else {
                i + 1
            };
            match words.get(at).map(String::as_str) {
                Some("attachment" | "attachments" | "bijlage" | "bijlagen" | "attachement") => {
                    o.attachment = true;
                    o.understood = true;
                    i = at + 1;
                    continue;
                }
                Some(
                    kind @ ("pdf" | "pdfs" | "photo" | "photos" | "foto" | "fotos" | "foto's"
                    | "image" | "images" | "invoice" | "factuur"),
                ) => {
                    o.attachment = true;
                    o.understood = true;
                    o.words.push(kind.trim_end_matches('s').to_owned());
                    i = at + 1;
                    continue;
                }
                _ => {}
            }
        }
        match w {
            "unread" | "ongelezen" => {
                o.unread = true;
                o.understood = true;
            }
            "flagged" | "starred" | "gemarkeerd" | "gemarkeerde" => {
                o.flagged = true;
                o.understood = true;
            }
            _ => o.words.push(originals[i].to_owned()),
        }
        i += 1;
    }
    if !o.understood {
        return None;
    }
    let mut parts: Vec<String> = Vec::new();
    for f in &o.from {
        parts.push(format!("from:{f}"));
    }
    for t in &o.to {
        parts.push(format!("to:{t}"));
    }
    if let Some(d) = o.after {
        parts.push(format!("after:{}", d.format("%Y-%m-%d")));
    }
    if let Some(d) = o.before {
        parts.push(format!("before:{}", d.format("%Y-%m-%d")));
    }
    if o.attachment {
        parts.push("has:attachment".into());
    }
    if o.unread {
        parts.push("is:unread".into());
    }
    if o.flagged {
        parts.push("is:flagged".into());
    }
    parts.extend(
        o.words
            .into_iter()
            .filter(|w| !FILLER.contains(&w.to_lowercase().as_str())),
    );
    Some(parts.join(" "))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Monday 30 November 2026.
    fn today() -> NaiveDate {
        NaiveDate::from_ymd_opt(2026, 11, 30).unwrap()
    }
    fn n(s: &str) -> Option<String> {
        natural_search(s, today())
    }

    #[test]
    fn people_periods_and_attachments() {
        assert_eq!(
            n("from bob last week with pdf").as_deref(),
            Some("from:bob after:2026-11-23 before:2026-11-30 has:attachment pdf")
        );
        assert_eq!(
            n("van bob vorige week met bijlage").as_deref(),
            Some("from:bob after:2026-11-23 before:2026-11-30 has:attachment")
        );
        assert_eq!(
            n("mails to carol@tern.test yesterday").as_deref(),
            Some("to:carol@tern.test after:2026-11-29 before:2026-11-30")
        );
        assert_eq!(
            n("unread from Lars").as_deref(),
            Some("from:lars is:unread")
        );
        assert_eq!(
            n("gemarkeerde berichten van eva deze maand").as_deref(),
            Some("from:eva after:2026-11-01 is:flagged")
        );
    }

    #[test]
    fn months_weekdays_and_ranges() {
        assert_eq!(
            n("invoice in december").as_deref(),
            Some("after:2025-12-01 before:2026-01-01 invoice")
        );
        assert_eq!(
            n("in november 2025 roadmap").as_deref(),
            Some("after:2025-11-01 before:2025-12-01 roadmap")
        );
        assert_eq!(
            n("roadmap since friday").as_deref(),
            Some("after:2026-11-27 roadmap")
        );
        assert_eq!(
            n("offerte sinds 3 nov").as_deref(),
            Some("after:2026-11-03 offerte")
        );
        assert_eq!(
            n("before 2026-10-01 contract").as_deref(),
            Some("before:2026-10-01 contract")
        );
        assert_eq!(
            n("photos last 10 days").as_deref(),
            Some("after:2026-11-20 photos")
        );
        assert_eq!(
            n("op vrijdag van carol").as_deref(),
            Some("from:carol after:2026-11-27 before:2026-11-28")
        );
        assert_eq!(
            n("vorig jaar").as_deref(),
            Some("after:2025-01-01 before:2026-01-01")
        );
    }

    #[test]
    fn plain_words_and_operators_are_left_alone() {
        assert_eq!(n("quarterly report"), None);
        assert_eq!(n("from:bob report"), None);
        assert_eq!(n("\"from the board\""), None);
        // "from" followed by a small word isn't a person.
        assert_eq!(n("a letter from the board"), None);
        assert_eq!(n("how to do it"), None);
        // "with" without an attachment word is just a word.
        assert_eq!(n("lunch with carol"), None);
    }
}
