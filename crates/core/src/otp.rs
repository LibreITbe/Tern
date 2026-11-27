//! One-time codes ("Your verification code is 482 913"): found in a message's
//! subject and text so the reader and the list can offer "Copy code". Only a
//! number (or a capital-letter code with digits) near words like "code",
//! "verification" or "inlogcode" counts; years, amounts, times, phone numbers
//! and links don't.

/// Words that mean "a code to type in". `whole`: only as a word of its own
/// ("pin", not "shipping"); otherwise also inside a word ("inlogcode",
/// "verification").
const STRONG: &[(&str, bool)] = &[
    ("code", false),
    ("otp", true),
    ("verif", false),
    ("passcode", false),
    ("one-time", false),
    ("one time", false),
    ("eenmalig", false),
    ("pin", true),
    ("2fa", true),
    ("two-factor", false),
    ("two factor", false),
    ("tweestaps", false),
    ("token", true),
    ("authenticat", false),
];

/// Weaker hints ("sign in", "confirm"): enough for a number, not for a
/// letter code (a booking reference "is confirmed").
const WEAK: &[&str] = &[
    "sign in", "sign-in", "log in", "login", "inlog", "aanmeld", "bevestig", "confirm",
];

/// "…code" words that aren't one-time codes.
const NOT_CODES: &[&str] = &[
    "postcode",
    "barcode",
    "zipcode",
    "zip code",
    "promocode",
    "promo code",
    "kortingscode",
    "couponcode",
    "coupon code",
    "discount code",
    "actiecode",
    "cadeaucode",
    "vouchercode",
    "voucher code",
    "qr-code",
    "qr code",
    "dresscode",
    "dress code",
    "source code",
    "broncode",
];

/// Words just before a number that make it a reference, not a code.
const REFERENCES: &[&str] = &[
    "booking",
    "boeking",
    "order",
    "bestel",
    "invoice",
    "factuur",
    "reservation",
    "reserver",
    "ticket",
    "tracking",
    "track",
    "account",
    "klant",
    "customer",
    "reference",
    "referentie",
    "dossier",
    "case",
    "member",
    "lid",
    "flight",
    "vlucht",
    "seat",
    "gate",
    "room",
    "kamer",
    "discount",
    "korting",
    "promo",
    "coupon",
    "voucher",
    "gift",
    "cadeau",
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

/// Keyword occurrences: (start, end, strong). Lower-casing ASCII keeps the
/// byte offsets.
fn keyword_positions(text: &str) -> Vec<(usize, usize, bool)> {
    let lower = text.to_ascii_lowercase();
    let bytes = lower.as_bytes();
    let alpha = |i: Option<usize>| {
        i.and_then(|i| bytes.get(i))
            .is_some_and(u8::is_ascii_alphabetic)
    };
    let mut out = Vec::new();
    let mut find = |k: &str, whole: bool, strong: bool| {
        let mut from = 0;
        while let Some(p) = lower[from..].find(k) {
            let at = from + p;
            let end = at + k.len();
            from = end;
            if whole && (alpha(at.checked_sub(1)) || alpha(Some(end))) {
                continue;
            }
            let not_code = NOT_CODES.iter().any(|n| {
                let (ns, ne) = (end.saturating_sub(n.len()), (at + n.len()).min(lower.len()));
                lower.get(ns..end) == Some(n) || lower.get(at..ne) == Some(n)
            });
            if !not_code {
                out.push((at, end, strong));
            }
        }
    };
    for (k, whole) in STRONG {
        find(k, *whole, true);
    }
    for k in WEAK {
        find(k, false, false);
    }
    out
}

/// A reference number ("booking RXJ34P", "order 5551234")?
fn is_reference(text: &str, start: usize) -> bool {
    let before = text[..start].to_ascii_lowercase();
    let tail: String = before
        .chars()
        .rev()
        .take(30)
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .collect();
    // The last word or two before the candidate.
    let words: Vec<&str> = tail
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .collect();
    words
        .iter()
        .rev()
        .take(3)
        .any(|w| REFERENCES.iter().any(|r| w.starts_with(r)))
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
        // Codes have digits; "VERIFY" in capitals isn't one.
        .filter(|c| c.code.chars().any(|d| d.is_ascii_digit()))
        .filter(|c| !in_link(text, c.start) && !is_reference(text, c.start))
        .find(|c| {
            let letters = c.code.chars().any(|d| d.is_ascii_uppercase());
            keys.iter().any(|&(ks, ke, strong)| {
                (strong || !letters)
                    && ((c.start >= ke && text[ke..c.start].chars().count() <= NEAR)
                        || (c.end <= ks && text[c.end..ks].chars().count() <= 40))
            })
        })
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
        let keys = keyword_positions(subject);
        if keys.is_empty() {
            return None;
        }
        // Letter codes only under a real code word.
        let letters_ok = keys.iter().any(|k| k.2);
        let found: Vec<Candidate> = candidates(&head)
            .into_iter()
            .filter(|c| {
                !in_link(&head, c.start)
                    && !is_reference(&head, c.start)
                    && c.code.chars().any(|d| d.is_ascii_digit())
                    && (letters_ok || c.code.chars().all(|d| d.is_ascii_digit()))
            })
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
    fn references_and_other_codes_are_not_one_time_codes() {
        assert_eq!(
            one_time_code(
                "Your booking RXJ34P: Amsterdam - Barcelona",
                "Booking RXJ34P is confirmed."
            ),
            None
        );
        assert_eq!(
            one_time_code("Delivery", "Postcode 1234 AB, shipping 4 days"),
            None
        );
        assert_eq!(
            one_time_code("Discount code inside", "Use SAVE20 at checkout"),
            None
        );
        assert_eq!(
            one_time_code("Order confirmation", "Order 5551234 is confirmed."),
            None
        );
        assert_eq!(
            one_time_code("Je inlogcode", "Gebruik 774411 om in te loggen."),
            Some("774411".into())
        );
        assert_eq!(
            one_time_code("Confirm your sign-in", "Enter 3391 to continue."),
            Some("3391".into())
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
