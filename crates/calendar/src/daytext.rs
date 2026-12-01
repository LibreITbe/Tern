//! Calendar days written in invoices and contracts: "15/12/2026", "15-12-26",
//! "2026-12-15", "15 december 2026", "December 15, 2026", "15 déc. 2026",
//! "15. Dezember 2026". Day first for numbers (Europe). Days, not times: a
//! due date is a day wherever you are.

use chrono::NaiveDate;

const MONTHS: &[(&str, u32)] = &[
    ("januari", 1),
    ("january", 1),
    ("janvier", 1),
    ("januar", 1),
    ("jan", 1),
    ("februari", 2),
    ("february", 2),
    ("février", 2),
    ("fevrier", 2),
    ("februar", 2),
    ("feb", 2),
    ("fév", 2),
    ("fev", 2),
    ("maart", 3),
    ("march", 3),
    ("mars", 3),
    ("märz", 3),
    ("marz", 3),
    ("mrt", 3),
    ("mar", 3),
    ("april", 4),
    ("avril", 4),
    ("apr", 4),
    ("avr", 4),
    ("mei", 5),
    ("may", 5),
    ("mai", 5),
    ("juni", 6),
    ("june", 6),
    ("juin", 6),
    ("jun", 6),
    ("juli", 7),
    ("july", 7),
    ("juillet", 7),
    ("jul", 7),
    ("juil", 7),
    ("augustus", 8),
    ("august", 8),
    ("août", 8),
    ("aout", 8),
    ("aug", 8),
    ("september", 9),
    ("septembre", 9),
    ("sept", 9),
    ("sep", 9),
    ("oktober", 10),
    ("october", 10),
    ("octobre", 10),
    ("okt", 10),
    ("oct", 10),
    ("november", 11),
    ("novembre", 11),
    ("nov", 11),
    ("december", 12),
    ("décembre", 12),
    ("decembre", 12),
    ("dezember", 12),
    ("dec", 12),
    ("déc", 12),
    ("dez", 12),
];

fn month_of(word: &str) -> Option<u32> {
    let w = word.trim_end_matches('.').to_lowercase();
    MONTHS.iter().find(|(name, _)| *name == w).map(|(_, m)| *m)
}

fn year_of(s: &str) -> Option<i32> {
    let y: i32 = s.parse().ok()?;
    match s.len() {
        2 => Some(2000 + y),
        4 if (1990..=2100).contains(&y) => Some(y),
        _ => None,
    }
}

/// Words split on whitespace and commas, with their byte offsets.
fn words(text: &str) -> Vec<(usize, &str)> {
    let mut out = Vec::new();
    let mut start = None;
    for (i, c) in text.char_indices() {
        let sep = c.is_whitespace() || c == ',';
        match (sep, start) {
            (false, None) => start = Some(i),
            (true, Some(s)) => {
                out.push((s, &text[s..i]));
                start = None;
            }
            _ => {}
        }
    }
    if let Some(s) = start {
        out.push((s, &text[s..]));
    }
    out
}

/// A numeric date in one word: d/m/y, d-m-y, d.m.y (2- or 4-digit year) or y-m-d.
fn numeric(word: &str) -> Option<NaiveDate> {
    let w = word.trim_matches(|c: char| !c.is_ascii_alphanumeric());
    let parts: Vec<&str> = w.split(['/', '-', '.']).collect();
    if parts.len() != 3
        || parts
            .iter()
            .any(|p| p.is_empty() || !p.chars().all(|c| c.is_ascii_digit()))
    {
        return None;
    }
    let (d, m, y) = if parts[0].len() == 4 {
        (parts[2], parts[1], parts[0])
    } else {
        (parts[0], parts[1], parts[2])
    };
    NaiveDate::from_ymd_opt(year_of(y)?, m.parse().ok()?, d.parse().ok()?)
}

/// The first date in `text` (any form above), with where it ends.
pub fn first_day(text: &str) -> Option<(NaiveDate, usize)> {
    let w = words(text);
    for (i, (at, word)) in w.iter().enumerate() {
        if let Some(d) = numeric(word) {
            return Some((d, at + word.len()));
        }
        let clean = |s: &str| s.trim_matches(|c: char| !c.is_alphanumeric()).to_owned();
        // "15 december 2026" / "15. Dezember 2026" / "1er janvier 2027"
        let day = clean(word)
            .trim_end_matches("er")
            .trim_end_matches("st")
            .trim_end_matches("nd")
            .trim_end_matches("rd")
            .trim_end_matches("th")
            .parse::<u32>()
            .ok();
        if let (Some(day), Some((_, m)), Some((ye, y))) = (day, w.get(i + 1), w.get(i + 2))
            && let (Some(month), Some(year)) = (month_of(&clean(m)), year_of(&clean(y)))
            && let Some(d) = NaiveDate::from_ymd_opt(year, month, day)
        {
            return Some((d, ye + y.len()));
        }
        // "December 15, 2026"
        if let (Some(month), Some((_, dw)), Some((ye, y))) =
            (month_of(&clean(word)), w.get(i + 1), w.get(i + 2))
            && let (Ok(day), Some(year)) = (clean(dw).parse::<u32>(), year_of(&clean(y)))
            && let Some(d) = NaiveDate::from_ymd_opt(year, month, day)
        {
            return Some((d, ye + y.len()));
        }
    }
    None
}

/// The date written right after a keyword in `text` (within `reach` bytes of
/// it, the next line included): the first keyword that has one wins.
pub fn day_after(text: &str, keywords: &[&str], reach: usize) -> Option<NaiveDate> {
    let lower = text.to_lowercase();
    for k in keywords {
        let mut from = 0;
        while let Some(i) = lower[from..].find(k) {
            let start = from + i + k.len();
            let mut end = (start + reach).min(text.len());
            while !text.is_char_boundary(end) {
                end -= 1;
            }
            if text.is_char_boundary(start)
                && let Some((d, _)) = first_day(&text[start..end])
            {
                return Some(d);
            }
            from = start;
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn forms() {
        for (text, want) in [
            ("op 15/12/2026.", d(2026, 12, 15)),
            ("15-12-26", d(2026, 12, 15)),
            ("15.12.2026", d(2026, 12, 15)),
            ("2026-12-15", d(2026, 12, 15)),
            ("15 december 2026", d(2026, 12, 15)),
            ("December 15, 2026", d(2026, 12, 15)),
            ("le 15 déc. 2026", d(2026, 12, 15)),
            ("15. Dezember 2026", d(2026, 12, 15)),
            ("1er janvier 2027", d(2027, 1, 1)),
        ] {
            assert_eq!(first_day(text).map(|x| x.0), Some(want), "{text}");
        }
        assert_eq!(first_day("31/02/2026 and 12:30"), None);
        assert_eq!(first_day("version 1.2.3"), None);
    }

    #[test]
    fn after_a_keyword() {
        let text = "Factuurdatum: 01/12/2026\nVervaldatum:\n31/12/2026";
        assert_eq!(day_after(text, &["vervaldatum"], 40), Some(d(2026, 12, 31)));
        assert_eq!(day_after(text, &["due date"], 40), None);
    }
}
