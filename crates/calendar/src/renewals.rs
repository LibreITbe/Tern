//! Contracts and subscriptions that renew or end: the date, whether it renews
//! by itself, the notice period, and so the last day to cancel. Read from
//! contracts and order confirmations (mail text and attachments), Dutch,
//! English, French and German. Only actionable when a date was found.

use chrono::{Duration, Months, NaiveDate};
use serde::Serialize;

use crate::daytext::day_after;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Renewal {
    /// When it ends or renews, "YYYY-MM-DD".
    pub date: String,
    /// It renews by itself unless cancelled.
    pub automatic: bool,
    /// The notice period in days (months counted as calendar months for `cancel_by`).
    pub notice_days: Option<u32>,
    /// The last day to cancel ("YYYY-MM-DD"): `date` minus the notice period.
    pub cancel_by: Option<String>,
    /// The sentence it came from (≤ 200 chars), to show.
    pub phrase: String,
}

const DATE_WORDS: &[&str] = &[
    "stilzwijgend verlengd tot",
    "stilzwijgend verlengd op",
    "automatisch verlengd op",
    "wordt verlengd op",
    "verlengd tot",
    "verlengd op",
    "vernieuwd op",
    "vernieuwingsdatum",
    "verlengingsdatum",
    "einddatum",
    "eindigt op",
    "loopt tot",
    "looptijd tot",
    "geldig tot",
    "vervalt op",
    "renews automatically on",
    "will renew on",
    "renews on",
    "renewal date",
    "next renewal",
    "auto-renews on",
    "end date",
    "ends on",
    "expires on",
    "expiry date",
    "expiration date",
    "valid until",
    "runs until",
    "term ends",
    "reconduction le",
    "renouvelé le",
    "date d'échéance du contrat",
    "date de fin",
    "valable jusqu'au",
    "jusqu'au",
    "verlängert sich am",
    "endet am",
    "läuft bis",
    "gültig bis",
    "vertragsende",
];
const AUTOMATIC: &[&str] = &[
    "stilzwijgend",
    "automatisch verlengd",
    "wordt automatisch",
    "renews automatically",
    "automatically renew",
    "auto-renew",
    "will renew",
    "tacite reconduction",
    "reconduit tacitement",
    "verlängert sich automatisch",
    "verlängert sich",
];
const NOTICE: &[&str] = &[
    "opzegtermijn",
    "opzeggingstermijn",
    "notice period",
    "notice of",
    "préavis",
    "kündigungsfrist",
    "ten minste",
    "minstens",
    "at least",
    "au moins",
    "spätestens",
];

fn number_word(w: &str) -> Option<u32> {
    if let Ok(n) = w.parse() {
        return Some(n);
    }
    Some(match w {
        "een" | "één" | "one" | "a" | "un" | "une" | "einen" | "einem" | "eine" => 1,
        "twee" | "two" | "deux" | "zwei" => 2,
        "drie" | "three" | "trois" | "drei" => 3,
        "vier" | "four" | "quatre" => 4,
        "zes" | "six" | "sechs" => 6,
        "twaalf" | "twelve" | "douze" | "zwölf" => 12,
        _ => return None,
    })
}

/// (amount, unit in days or months): "3 maanden" → (3, months).
fn notice(text: &str) -> Option<(u32, bool)> {
    let lower = text.to_lowercase();
    for k in NOTICE {
        let Some(i) = lower.find(k) else { continue };
        let window: String = lower[i + k.len()..].chars().take(70).collect();
        let words: Vec<&str> = window
            .split(|c: char| c.is_whitespace() || matches!(c, ',' | ':' | '(' | ')'))
            .filter(|w| !w.is_empty())
            .collect();
        for (j, w) in words.iter().enumerate() {
            let Some(n) = number_word(w) else { continue };
            let Some(unit) = words.get(j + 1) else {
                continue;
            };
            let months = ["maand", "month", "mois", "monat"]
                .iter()
                .any(|u| unit.starts_with(u));
            let weeks = ["we", "wo", "sem"].iter().any(|u| unit.starts_with(u));
            let days = ["dag", "day", "jour", "tag"]
                .iter()
                .any(|u| unit.starts_with(u));
            if months || weeks || days {
                return Some(if months {
                    (n, true)
                } else if weeks {
                    (n * 7, false)
                } else {
                    (n, false)
                });
            }
        }
    }
    None
}

/// The sentence around byte `at`.
fn sentence_at(text: &str, at: usize) -> String {
    let start = text[..at].rfind(['.', '\n']).map_or(0, |i| i + 1);
    let end = text[at..].find(['\n']).map_or(text.len(), |i| at + i);
    let s = text[start..end]
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    s.chars().take(200).collect()
}

/// When a contract renews or ends, and when to cancel; None without a date.
pub fn parse_renewal(text: &str) -> Option<Renewal> {
    let date = day_after(text, DATE_WORDS, 50)?;
    let lower = text.to_lowercase();
    let automatic = AUTOMATIC.iter().any(|k| lower.contains(k));
    let at = DATE_WORDS
        .iter()
        .filter_map(|k| lower.find(k))
        .min()
        .unwrap_or(0);
    let found = notice(text);
    let cancel_by = found.and_then(|(n, months)| {
        if months {
            date.checked_sub_months(Months::new(n))
        } else {
            date.checked_sub_signed(Duration::days(i64::from(n)))
        }
    });
    let fmt = |d: NaiveDate| d.format("%Y-%m-%d").to_string();
    Some(Renewal {
        date: fmt(date),
        automatic,
        notice_days: found.map(|(n, months)| if months { n * 30 } else { n }),
        cancel_by: cancel_by.map(fmt),
        phrase: sentence_at(text, at),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dutch_contract() {
        let text = "Artikel 4 – Duur\nDe overeenkomst wordt stilzwijgend verlengd tot 31/03/2027, \
                    tenzij opgezegd met een opzegtermijn van drie maanden.";
        let r = parse_renewal(text).unwrap();
        assert_eq!(r.date, "2027-03-31");
        assert!(r.automatic);
        assert_eq!(r.notice_days, Some(90));
        assert_eq!(r.cancel_by.as_deref(), Some("2026-12-31"));
        assert!(r.phrase.contains("stilzwijgend verlengd"), "{}", r.phrase);
    }

    #[test]
    fn english_subscription() {
        let text = "Thanks for subscribing to CloudHost Pro.\nYour plan renews automatically on 15 February 2027. \
                    To cancel, give at least 30 days notice.";
        let r = parse_renewal(text).unwrap();
        assert_eq!(r.date, "2027-02-15");
        assert!(r.automatic);
        assert_eq!(r.cancel_by.as_deref(), Some("2027-01-16"));
    }

    #[test]
    fn end_without_notice_and_nothing() {
        let r = parse_renewal("Your warranty is valid until 01/06/2028.").unwrap();
        assert_eq!(
            (r.date.as_str(), r.automatic, r.cancel_by),
            ("2028-06-01", false, None)
        );
        let fr =
            "Le contrat est reconduit tacitement. Date de fin : 30/09/2027. Préavis de deux mois.";
        let r = parse_renewal(fr).unwrap();
        assert_eq!(r.cancel_by.as_deref(), Some("2027-07-30"));
        assert!(parse_renewal("See you on Friday!").is_none());
    }
}
