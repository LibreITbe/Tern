//! One-time codes ("Your verification code is 482 913"): found in a message's
//! subject and text so the reader and the list can offer "Copy code". Only a
//! number (or a capital-letter code with digits) near words like "code",
//! "verification" or "inlogcode" counts; years, amounts, times, phone numbers
//! and links don't.

const KEYWORDS: &[&str] = &[
    "code",
    "otp",
    "verif",
    "passcode",
    "one-time",
    "one time",
    "eenmalig",
    "pin",
    "2fa",
    "two-factor",
    "two factor",
    "tweestaps",
    "token",
    "sign in",
    "sign-in",
    "log in",
    "login",
    "inlog",
    "aanmeld",
    "bevestig",
    "confirm",
    "authenticat",
];

/// How far (characters) after a keyword the code may be, or before it
/// ("482913 is your code").
const NEAR: usize = 90;

#[derive(Debug, Clone, PartialEq, Eq)]
struct Candidate {
    /// Byte offsets in the text.
    start: usize,
    end: usize,
    code: String,
}

fn is_code_char(c: char) -> bool {
    c.is_ascii_digit() || c.is_ascii_uppercase()
}

/// Tokens that look like codes: 4–8 digits (also "123 456" / "123-456"), or 6–8
/// capitals and digits with at least one of each.
fn candidates(text: &str) -> Vec<Candidate> {
    let chars: Vec<(usize, char)> = text.char_indices().collect();
    let mut out = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        let (start, c) = chars[i];
        let prev = i.checked_sub(1).map(|p| chars[p].1);
        if !is_code_char(c)
            || prev.is_some_and(|p| p.is_alphanumeric() || "€$£¥+#/.:,@_-".contains(p))
        {
            i += 1;
            continue;
        }
        // Read the token, allowing one inner space or dash between digit groups.
        let mut j = i;
        let mut code = String::new();
        let mut separators = 0;
        while j < chars.len() {
            let ch = chars[j].1;
            if is_code_char(ch) {
                code.push(ch);
                j += 1;
            } else if (ch == ' ' || ch == '-')
                && separators == 0
                && code.len() >= 3
                && code.chars().all(|d| d.is_ascii_digit())
                && chars.get(j + 1).is_some_and(|n| n.1.is_ascii_digit())
            {
                separators += 1;
                j += 1;
            } else {
                break;
            }
        }
        let next = chars.get(j).map(|n| n.1);
        let end = chars.get(j).map_or(text.len(), |n| n.0);
        let digits = code.chars().filter(char::is_ascii_digit).count();
        let all_digits = digits == code.len();
        let shape = if all_digits {
            (4..=8).contains(&code.len())
        } else {
            (6..=8).contains(&code.len()) && digits > 0 && digits < code.len() && separators == 0
        };
        let glued = next.is_some_and(|n| n.is_alphanumeric() || "%€$:/@_".contains(n))
            // "1.000", "3,50", "12.5", but not a sentence's full stop.
            || (next.is_some_and(|n| n == '.' || n == ',')
                && chars.get(j + 1).is_some_and(|n| n.1.is_ascii_digit()));
        let year = all_digits && code.len() == 4 && matches!(code.parse::<u32>(), Ok(1900..=2099));
        if shape && !glued && !year {
            out.push(Candidate { start, end, code });
        }
        i = j.max(i + 1);
    }
    out
}

/// Byte offsets of keyword occurrences (lower-cased ASCII search; the lowering
/// keeps offsets because only ASCII letters change).
fn keyword_positions(text: &str) -> Vec<(usize, usize)> {
    let lower = text.to_ascii_lowercase();
    let mut out = Vec::new();
    for k in KEYWORDS {
        let mut from = 0;
        while let Some(p) = lower[from..].find(k) {
            let at = from + p;
            out.push((at, at + k.len()));
            from = at + k.len();
        }
    }
    out
}

fn in_link(text: &str, at: usize) -> bool {
    let before = &text[..at];
    let word_start = before.rfind(char::is_whitespace).map_or(0, |p| p + 1);
    let word = &before[word_start..];
    word.contains("://") || word.contains("www.") || word.contains('=')
}

fn find(text: &str) -> Option<String> {
    let keys = keyword_positions(text);
    if keys.is_empty() {
        return None;
    }
    candidates(text)
        .into_iter()
        .filter(|c| !in_link(text, c.start))
        .filter(|c| {
            keys.iter().any(|&(ks, ke)| {
                (c.start >= ke && text[ke..c.start].chars().count() <= NEAR)
                    || (c.end <= ks && text[c.end..ks].chars().count() <= 40)
            })
        })
        // Codes have digits; "VERIFY" in capitals isn't one.
        .find(|c| c.code.chars().any(|d| d.is_ascii_digit()))
        .map(|c| c.code)
}

/// The one-time code of a message, if it has one: the subject first, then the
/// start of the text.
pub fn one_time_code(subject: &str, text: &str) -> Option<String> {
    if let Some(c) = find(subject) {
        return Some(c);
    }
    let head: String = text.chars().take(1500).collect();
    // A subject about a code makes a lone code in the text count too.
    find(&head).or_else(|| {
        if keyword_positions(subject).is_empty() {
            return None;
        }
        let found: Vec<Candidate> = candidates(&head)
            .into_iter()
            .filter(|c| !in_link(&head, c.start) && c.code.chars().any(|d| d.is_ascii_digit()))
            .collect();
        (found.len() == 1).then(|| found[0].code.clone())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_codes() {
        assert_eq!(
            one_time_code("Your verification code", "Use 482913 to sign in."),
            Some("482913".into())
        );
        assert_eq!(
            one_time_code("482913 is your Login code", ""),
            Some("482913".into())
        );
        assert_eq!(
            one_time_code(
                "Inloggen",
                "Je eenmalige code: 123 456. Deel hem met niemand."
            ),
            Some("123456".into())
        );
        assert_eq!(
            one_time_code("Sign-in attempt", "Enter the code A7K9QX in the app."),
            Some("A7K9QX".into())
        );
        assert_eq!(
            one_time_code("Security alert", "Your security code is 0042."),
            Some("0042".into())
        );
    }

    #[test]
    fn ignores_what_isnt_a_code() {
        // Years, amounts, times, phone numbers, links, order numbers without a keyword.
        assert_eq!(
            one_time_code("Invoice 2024", "Total €1250 due on 12:30."),
            None
        );
        assert_eq!(
            one_time_code("Order shipped", "Order 55512345 is on its way."),
            None
        );
        assert_eq!(
            one_time_code(
                "Confirm your address",
                "Click https://x.example/confirm?code=123456 now"
            ),
            None
        );
        assert_eq!(
            one_time_code("Your code", "In 2025 we changed. Call +3212345678."),
            None
        );
        assert_eq!(one_time_code("Discount code", "Save 15% with SUMMER"), None);
        assert_eq!(one_time_code("Meeting", "See you at 1430 tomorrow"), None);
        assert_eq!(
            one_time_code("Code review", "The amount is 3.500,00 euro."),
            None
        );
    }
}
