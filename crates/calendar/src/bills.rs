//! Bills to pay: what an invoice asks you to pay, read from its text (the mail
//! and its attachments, `tern-extract`). Dutch, English, French and German.
//!
//! - Amount: money next to "te betalen" / "amount due" / "à payer" beats a
//!   plain "totaal" / "total"; sub-totals and VAT lines count less; among equals
//!   the biggest (the total).
//! - Due date: after "vervaldatum" / "due date" / "échéance" / "fällig"…, else
//!   the invoice date plus a payment term ("binnen 30 dagen", "net 14").
//! - IBAN: checked with its mod-97 checksum (a wrong match is very unlikely);
//!   one named next to "IBAN" / "rekening" wins.
//! - Belgian structured reference (+++123/4567/89012+++): mod-97 checked.
//! - Invoice number after "factuurnummer" / "invoice number"…
//!
//! `sure` = amount and due date both found; the UI says "check the PDF" otherwise.

use chrono::{Duration, NaiveDate};
use serde::Serialize;

use crate::daytext::{day_after, first_day};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Bill {
    /// In cents.
    pub amount: Option<i64>,
    /// "EUR", "USD", "GBP", "CHF".
    pub currency: String,
    /// "YYYY-MM-DD".
    pub due: Option<String>,
    /// Grouped by four ("BE71 0961 2345 6769").
    pub iban: Option<String>,
    /// Belgian structured reference, "+++123/4567/89012+++".
    pub reference: Option<String>,
    pub invoice_number: Option<String>,
    pub sure: bool,
}

const PAY_NOW: &[&str] = &[
    "te betalen",
    "nog te betalen",
    "openstaand",
    "saldo",
    "amount due",
    "balance due",
    "total due",
    "to pay",
    "payable",
    "à payer",
    "a payer",
    "montant dû",
    "zu zahlen",
    "zahlbetrag",
    "offener betrag",
];
const TOTAL: &[&str] = &[
    "totaal", "total", "bedrag", "amount", "montant", "gesamt", "betrag", "som",
];
const PART: &[&str] = &[
    "subtotaal",
    "subtotal",
    "sous-total",
    "zwischensumme",
    "excl",
    "btw",
    "vat",
    "tva",
    "mwst",
    "korting",
    "discount",
];

const DUE: &[&str] = &[
    "vervaldatum",
    "vervaldag",
    "te betalen voor",
    "te betalen vóór",
    "te betalen tegen",
    "betalen voor",
    "betalen vóór",
    "uiterlijk op",
    "uiterlijk",
    "due date",
    "due by",
    "due on",
    "payable by",
    "pay by",
    "payment due",
    "date d'échéance",
    "échéance",
    "echeance",
    "à payer avant",
    "a payer avant",
    "fällig am",
    "fällig",
    "zahlbar bis",
    "zahlungsziel",
];
const INVOICE_DATE: &[&str] = &[
    "factuurdatum",
    "invoice date",
    "date de facture",
    "date de la facture",
    "rechnungsdatum",
    "datum",
];
const NUMBER: &[&str] = &[
    "factuurnummer",
    "factuurnr",
    "factuur nr",
    "invoice number",
    "invoice no",
    "invoice #",
    "invoice nr",
    "n° de facture",
    "numéro de facture",
    "rechnungsnummer",
    "rechnung nr",
];
const ACCOUNT: &[&str] = &[
    "iban",
    "rekening",
    "account",
    "compte",
    "konto",
    "bankrekening",
];

fn currency_of(s: &str) -> Option<&'static str> {
    match s {
        "€" | "eur" | "euro" => Some("EUR"),
        "$" | "usd" => Some("USD"),
        "£" | "gbp" => Some("GBP"),
        "chf" => Some("CHF"),
        _ => None,
    }
}

/// "1.234,56" / "1 234,56" / "1,234.56" / "1234.5" / "1234" → cents.
fn cents(number: &str) -> Option<i64> {
    let n: String = number
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '\u{a0}' && *c != '\'')
        .collect();
    if n.is_empty() || !n.chars().next()?.is_ascii_digit() {
        return None;
    }
    let last_sep = n.rfind([',', '.']);
    let (whole, frac) = match last_sep {
        Some(i) if (1..=2).contains(&(n.len() - i - 1)) => (&n[..i], &n[i + 1..]),
        _ => (n.as_str(), ""),
    };
    let whole: String = whole.chars().filter(char::is_ascii_digit).collect();
    if whole.is_empty() || whole.len() > 9 || !frac.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let frac = if frac.len() == 1 {
        frac.parse::<i64>().ok()? * 10
    } else {
        frac.parse::<i64>().unwrap_or(0)
    };
    Some(whole.parse::<i64>().ok()? * 100 + frac)
}

/// Money in a line: (cents, currency, byte offset). "€ 1.234,56", "1.234,56 EUR", "EUR 50".
fn money_in(line: &str) -> Vec<(i64, &'static str, usize)> {
    let lower = line.to_lowercase();
    let mut out = Vec::new();
    let chars: Vec<(usize, char)> = lower.char_indices().collect();
    let number_at = |from: usize| -> Option<(String, usize)> {
        let rest = &lower[from..];
        let rest_trim = rest.trim_start();
        let skip = rest.len() - rest_trim.len();
        let len = rest_trim
            .char_indices()
            .take_while(|(_, c)| {
                c.is_ascii_digit() || matches!(c, '.' | ',' | ' ' | '\u{a0}' | '\'')
            })
            .last()
            .map_or(0, |(i, c)| i + c.len_utf8());
        let n = rest_trim[..len].trim_end_matches([' ', '.', ',', '\u{a0}']);
        (!n.is_empty()).then(|| (n.to_owned(), from + skip))
    };
    for (idx, (i, c)) in chars.iter().enumerate() {
        // A currency word or sign, not inside another word.
        let word_end = chars[idx..]
            .iter()
            .find(|(_, c)| !c.is_alphabetic())
            .map_or(lower.len(), |(j, _)| *j);
        let token = if c.is_alphabetic() {
            let starts = idx == 0 || !chars[idx - 1].1.is_alphabetic();
            if !starts {
                continue;
            }
            &lower[*i..word_end]
        } else {
            &lower[*i..*i + c.len_utf8()]
        };
        let Some(cur) = currency_of(token) else {
            continue;
        };
        let after = *i + token.len();
        // Number after: "€ 12,50" / "EUR 12,50".
        if let Some((n, at)) = number_at(after)
            && let Some(v) = cents(&n)
        {
            out.push((v, cur, at));
            continue;
        }
        // Number before: "12,50 €" / "12,50 EUR".
        let before = lower[..*i].trim_end();
        let start = before
            .char_indices()
            .rev()
            .take_while(|(_, c)| {
                c.is_ascii_digit() || matches!(c, '.' | ',' | ' ' | '\u{a0}' | '\'')
            })
            .last()
            .map(|(j, _)| j);
        if let Some(s) = start
            && let Some(v) = cents(before[s..].trim())
        {
            out.push((v, cur, s));
        }
    }
    out
}

fn amount(text: &str) -> (Option<(i64, &'static str)>, bool) {
    let lines: Vec<&str> = text.lines().collect();
    let mut best: Option<(i32, i64, &'static str)> = None;
    for (n, line) in lines.iter().enumerate() {
        let found = money_in(line);
        if found.is_empty() {
            continue;
        }
        // The label may be on this line or the one above (tables).
        let label = format!("{} {}", if n > 0 { lines[n - 1] } else { "" }, line).to_lowercase();
        let own = line.to_lowercase();
        let mut score = 0;
        if PAY_NOW.iter().any(|k| own.contains(k)) {
            score = 3;
        } else if PAY_NOW.iter().any(|k| label.contains(k)) || TOTAL.iter().any(|k| own.contains(k))
        {
            score = 2;
        }
        if PART.iter().any(|k| own.contains(k)) && !PAY_NOW.iter().any(|k| own.contains(k)) {
            score -= 2;
        }
        for (v, cur, _) in found {
            if v == 0 {
                continue;
            }
            let better = match best {
                None => true,
                Some((s, b, _)) => score > s || (score == s && v > b),
            };
            if better {
                best = Some((score, v, cur));
            }
        }
    }
    match best {
        Some((s, v, cur)) => (Some((v, cur)), s >= 2),
        None => (None, false),
    }
}

fn mod97(digits: &str) -> u32 {
    digits
        .chars()
        .fold(0u32, |r, c| (r * 10 + c.to_digit(10).unwrap_or(0)) % 97)
}

/// Is this (no spaces, upper case) a valid IBAN?
pub fn valid_iban(iban: &str) -> bool {
    if !(15..=34).contains(&iban.len())
        || !iban[..2].chars().all(|c| c.is_ascii_uppercase())
        || !iban[2..4].chars().all(|c| c.is_ascii_digit())
        || !iban.chars().all(|c| c.is_ascii_alphanumeric())
    {
        return false;
    }
    let moved = format!("{}{}", &iban[4..], &iban[..4]);
    let digits: String = moved
        .chars()
        .map(|c| {
            if c.is_ascii_digit() {
                c.to_string()
            } else {
                (c as u32 - 'A' as u32 + 10).to_string()
            }
        })
        .collect();
    mod97(&digits) == 1
}

/// Valid IBANs in the text with their offset (groups of up to 4 characters
/// separated by single spaces, or written in one piece).
fn ibans(text: &str) -> Vec<(String, usize)> {
    let upper = text.to_uppercase();
    let b = upper.as_bytes();
    let mut out: Vec<(String, usize)> = Vec::new();
    let mut i = 0;
    while i + 4 <= b.len() {
        let starts = (i == 0 || !b[i - 1].is_ascii_alphanumeric())
            && b[i].is_ascii_uppercase()
            && b[i + 1].is_ascii_uppercase()
            && b[i + 2].is_ascii_digit()
            && b[i + 3].is_ascii_digit();
        if !starts {
            i += 1;
            continue;
        }
        // Gather alphanumerics, allowing single spaces; test each length.
        let mut acc = String::new();
        let mut j = i;
        let mut found = None;
        while j < b.len() && acc.len() < 34 {
            let c = b[j];
            if c.is_ascii_alphanumeric() {
                acc.push(c as char);
                if acc.len() >= 15
                    && valid_iban(&acc)
                    && (j + 1 >= b.len() || !b[j + 1].is_ascii_alphanumeric())
                {
                    found = Some(acc.clone());
                }
            } else if c != b' ' || j + 1 >= b.len() || !b[j + 1].is_ascii_alphanumeric() {
                break;
            }
            j += 1;
        }
        if let Some(f) = found {
            if !out.iter().any(|(x, _)| *x == f) {
                out.push((f, i));
            }
            i = j;
        } else {
            i += 1;
        }
    }
    out
}

fn grouped(iban: &str) -> String {
    iban.as_bytes()
        .chunks(4)
        .map(|c| String::from_utf8_lossy(c).into_owned())
        .collect::<Vec<_>>()
        .join(" ")
}

/// Belgian structured reference: 12 digits, the last two = first ten mod 97 (0 → 97).
fn structured(text: &str) -> Option<String> {
    for marker in ["+++", "***"] {
        let mut from = 0;
        while let Some(i) = text[from..].find(marker) {
            let start = from + i + 3;
            let Some(end) = text[start..].find(marker) else {
                break;
            };
            let inner = &text[start..start + end];
            let digits: String = inner.chars().filter(char::is_ascii_digit).collect();
            if digits.len() == 12
                && inner
                    .chars()
                    .all(|c| c.is_ascii_digit() || matches!(c, '/' | ' '))
            {
                let check: u32 = digits[10..].parse().unwrap_or(99);
                let rest = mod97(&digits[..10]);
                if (if rest == 0 { 97 } else { rest }) == check {
                    return Some(format!(
                        "+++{}/{}/{}+++",
                        &digits[..3],
                        &digits[3..7],
                        &digits[7..]
                    ));
                }
            }
            from = start + end + 3;
        }
    }
    None
}

fn invoice_number(text: &str) -> Option<String> {
    let lower = text.to_lowercase();
    for k in NUMBER {
        if let Some(i) = lower.find(k) {
            let rest = &text[i + k.len()..];
            let token: String = rest
                .trim_start_matches(|c: char| {
                    c.is_whitespace() || matches!(c, ':' | '.' | '#' | '°')
                })
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '/' | '_'))
                .collect();
            if token.len() >= 3 && token.chars().any(|c| c.is_ascii_digit()) {
                return Some(token);
            }
        }
    }
    None
}

/// "binnen 30 dagen" / "within 14 days" / "net 30" / "dans les 30 jours" / "innerhalb von 14 Tagen".
fn term_days(text: &str) -> Option<i64> {
    let lower = text.to_lowercase();
    let words: Vec<&str> = lower
        .split(|c: char| c.is_whitespace() || c == ',' || c == '.')
        .filter(|w| !w.is_empty())
        .collect();
    for (i, w) in words.iter().enumerate() {
        let next_num = |k: usize| words.get(k).and_then(|x| x.parse::<i64>().ok());
        if *w == "net"
            && let Some(n) = next_num(i + 1)
        {
            return Some(n);
        }
        if matches!(*w, "binnen" | "within" | "dans" | "innerhalb") {
            for k in i + 1..(i + 4).min(words.len()) {
                if let Some(n) = next_num(k)
                    && words.get(k + 1).is_some_and(|u| {
                        u.starts_with("dag")
                            || u.starts_with("day")
                            || u.starts_with("jour")
                            || u.starts_with("tag")
                    })
                {
                    return Some(n);
                }
            }
        }
    }
    None
}

/// What the invoice asks to pay; None when nothing payable was found.
pub fn parse_bill(text: &str) -> Option<Bill> {
    let (money, money_sure) = amount(text);
    let due = day_after(text, DUE, 60).or_else(|| {
        let issued = day_after(text, INVOICE_DATE, 40)?;
        Some(issued + Duration::days(term_days(text)?))
    });
    let found = ibans(text);
    let lower = text.to_lowercase();
    let iban = found
        .iter()
        .find(|(_, at)| {
            let line_start = lower[..*at].rfind('\n').map_or(0, |i| i + 1);
            let before = &lower[line_start.max(at.saturating_sub(60))..*at];
            ACCOUNT.iter().any(|k| before.contains(k))
        })
        .or(found.first())
        .map(|(i, _)| grouped(i));
    let reference = structured(text);
    if money.is_none() && iban.is_none() && reference.is_none() {
        return None;
    }
    Some(Bill {
        amount: money.map(|(v, _)| v),
        currency: money.map_or("EUR", |(_, c)| c).to_owned(),
        sure: money_sure && due.is_some(),
        due: due.map(|d: NaiveDate| d.format("%Y-%m-%d").to_string()),
        iban,
        reference,
        invoice_number: invoice_number(text),
    })
}

/// The first date in a text, as "YYYY-MM-DD" (for callers without their own).
pub fn first_date(text: &str) -> Option<String> {
    first_day(text).map(|(d, _)| d.format("%Y-%m-%d").to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dutch_invoice() {
        let text = "Studio Vorm\nFactuur\nFactuurnummer: INV-20431\nFactuurdatum: 01/12/2026\n\
                    Design: 24 h € 2.400,00\nDevelopment: 36 h € 3.600,00\nSubtotaal € 6.000,00\nBTW 21% € 1.260,00\n\
                    Totaal € 7.260,00\nTe betalen vóór 31/12/2026 op rekening BE71 0961 2345 6769\n\
                    met mededeling +++090/9337/55493+++";
        let b = parse_bill(text).unwrap();
        assert_eq!(b.amount, Some(726_000));
        assert_eq!(b.currency, "EUR");
        assert_eq!(b.due.as_deref(), Some("2026-12-31"));
        assert_eq!(b.iban.as_deref(), Some("BE71 0961 2345 6769"));
        assert_eq!(b.reference.as_deref(), Some("+++090/9337/55493+++"));
        assert_eq!(b.invoice_number.as_deref(), Some("INV-20431"));
        assert!(b.sure);
    }

    #[test]
    fn english_with_payment_term() {
        let text = "INVOICE\nInvoice number: 2026-118\nInvoice date: December 1, 2026\nSubtotal: 1,000.00 EUR\n\
                    VAT (21%): 210.00 EUR\nAmount due: 1,210.00 EUR\nPayment within 30 days.\n\
                    IBAN: NL91 ABNA 0417 1643 00";
        let b = parse_bill(text).unwrap();
        assert_eq!(b.amount, Some(121_000));
        assert_eq!(b.due.as_deref(), Some("2026-12-31"));
        assert_eq!(b.iban.as_deref(), Some("NL91 ABNA 0417 1643 00"));
        assert_eq!(b.reference, None);
        assert!(b.sure);
    }

    #[test]
    fn french_and_german() {
        let fr = "Facture n° de facture F-778\nMontant à payer : 89,90 €\nDate d'échéance : 15/01/2027\nIBAN FR14 2004 1010 0505 0001 3M02 606";
        let b = parse_bill(fr).unwrap();
        assert_eq!(
            (b.amount, b.due.as_deref()),
            (Some(8_990), Some("2027-01-15"))
        );
        assert_eq!(b.iban.as_deref(), Some("FR14 2004 1010 0505 0001 3M02 606"));
        let de = "Rechnung\nRechnungsnummer: R-2026-55\nZu zahlen: 1.499,00 EUR\nZahlbar bis 20. Januar 2027\nIBAN DE89 3704 0044 0532 0130 00";
        let b = parse_bill(de).unwrap();
        assert_eq!(
            (b.amount, b.due.as_deref()),
            (Some(149_900), Some("2027-01-20"))
        );
        assert_eq!(b.iban.as_deref(), Some("DE89 3704 0044 0532 0130 00"));
    }

    #[test]
    fn wrong_numbers_are_ignored() {
        // A mistyped IBAN (checksum) and reference are not offered.
        let text = "Te betalen: € 50,00\nIBAN BE71 0961 2345 6768\n+++090/9337/55494+++";
        let b = parse_bill(text).unwrap();
        assert_eq!(b.iban, None);
        assert_eq!(b.reference, None);
        assert!(!b.sure, "no due date");
        assert!(parse_bill("Thanks for your order! We'll ship it soon.").is_none());
    }

    #[test]
    fn money_forms() {
        assert_eq!(cents("1.234,56"), Some(123_456));
        assert_eq!(cents("1 234,56"), Some(123_456));
        assert_eq!(cents("1,234.56"), Some(123_456));
        assert_eq!(cents("12,5"), Some(1_250));
        assert_eq!(cents("1234"), Some(123_400));
        assert_eq!(money_in("Totaal: 49,99 EUR")[0].0, 4_999);
        assert_eq!(money_in("Totaal: € 49,99")[0].0, 4_999);
        assert!(money_in("Europe 2026").is_empty());
    }
}
