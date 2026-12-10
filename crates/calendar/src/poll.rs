//! Scheduling polls: a message offering a few numbered times ("Reply with the
//! numbers that suit you"). The times travel in the sent message's
//! `X-Tern-Poll` header ([`encode_poll`]), so any Tern can count the replies
//! in the conversation ([`poll_votes`]).

use crate::promises::own_text;

/// Header carrying a poll's times on the sent message.
pub const POLL_HEADER: &str = "X-Tern-Poll";
/// At most this many options in a poll.
pub const MAX_POLL_OPTIONS: usize = 12;

/// One offered time (unix seconds).
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct PollOption {
    pub start: i64,
    pub end: i64,
}

/// `v1 <start>-<end>,<start>-<end>…` (unix seconds; ASCII, short).
pub fn encode_poll(options: &[PollOption]) -> String {
    let list: Vec<String> = options
        .iter()
        .take(MAX_POLL_OPTIONS)
        .map(|o| format!("{}-{}", o.start, o.end))
        .collect();
    format!("v1 {}", list.join(","))
}

/// The options of an `X-Tern-Poll` value; None when it isn't one (or is odd).
pub fn decode_poll(value: &str) -> Option<Vec<PollOption>> {
    let rest = value.trim().strip_prefix("v1 ")?;
    let mut out = Vec::new();
    for item in rest.split(',') {
        let (s, e) = item.trim().split_once('-')?;
        let (start, end) = (s.trim().parse::<i64>().ok()?, e.trim().parse::<i64>().ok()?);
        // 2001…2286, at most two weeks long.
        if !(1_000_000_000..10_000_000_000).contains(&start)
            || end <= start
            || end - start > 14 * 86_400
        {
            return None;
        }
        out.push(PollOption { start, end });
    }
    (!out.is_empty() && out.len() <= MAX_POLL_OPTIONS).then_some(out)
}

const ALL: &[&str] = &[
    "all",
    "any",
    "either",
    "both",
    "alle",
    "allemaal",
    "allebei",
    "beide",
    "elk",
    "elke",
    "everything",
];
const NONE: &[&str] = &["none", "neither", "geen", "geeneen", "niets"];
const ORDINALS: &[(&str, usize)] = &[
    ("first", 1),
    ("second", 2),
    ("third", 3),
    ("fourth", 4),
    ("eerste", 1),
    ("tweede", 2),
    ("derde", 3),
    ("vierde", 4),
];
/// Phrases saying no time works (checked before single words).
const NONE_PHRASES: &[&str] = &[
    "none of",
    "can't make any",
    "cannot make any",
    "geen van",
    "kan op geen",
    "past geen",
    "lukt geen",
    "lukt niet",
];

/// The options (1-based) a reply picks, read from the writer's own text (not
/// quotes): numbers in range ("1 and 3", "option 2"), ordinals ("the first
/// one"), "all"/"both", or "none". Times and dates ("10:00", "15/12") don't
/// count. None: no answer recognised.
pub fn poll_votes(text: &str, count: usize) -> Option<Vec<usize>> {
    let own: String = own_text(text).join("\n");
    let own: String = own.chars().take(600).collect::<String>().to_lowercase();
    let mut picks: Vec<usize> = Vec::new();
    let chars: Vec<char> = own.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if !chars[i].is_ascii_digit() {
            i += 1;
            continue;
        }
        let start = i;
        while i < chars.len() && chars[i].is_ascii_digit() {
            i += 1;
        }
        let prev = start.checked_sub(1).map(|p| chars[p]);
        let next = chars.get(i).copied();
        let after = chars.get(i + 1).copied();
        let part_of_more = matches!(prev, Some(':' | '/' | '.' | ',' | '-' | '€' | '$'))
            && start >= 2
            && chars[start - 2].is_ascii_digit()
            || matches!(next, Some(':' | '/'))
            || matches!(next, Some('.' | ',' | '-')) && after.is_some_and(|c| c.is_ascii_digit())
            || next.is_some_and(char::is_alphabetic)
            || prev.is_some_and(char::is_alphabetic);
        if part_of_more || i - start > 2 {
            continue;
        }
        if let Ok(n) = chars[start..i].iter().collect::<String>().parse::<usize>()
            && (1..=count).contains(&n)
            && !picks.contains(&n)
        {
            picks.push(n);
        }
    }
    let words: Vec<&str> = own
        .split(|c: char| !c.is_alphanumeric() && c != '\'')
        .filter(|w| !w.is_empty())
        .collect();
    for (word, n) in ORDINALS {
        if *n <= count && words.contains(word) && !picks.contains(n) {
            picks.push(*n);
        }
    }
    if !picks.is_empty() {
        picks.sort_unstable();
        return Some(picks);
    }
    if NONE_PHRASES.iter().any(|p| own.contains(p)) || words.iter().any(|w| NONE.contains(w)) {
        return Some(Vec::new());
    }
    if words.iter().any(|w| ALL.contains(w)) {
        return Some((1..=count).collect());
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn header_round_trip_and_odd_values() {
        let opts = [
            PollOption {
                start: 1_800_000_000,
                end: 1_800_003_600,
            },
            PollOption {
                start: 1_800_090_000,
                end: 1_800_091_800,
            },
        ];
        let v = encode_poll(&opts);
        assert_eq!(v, "v1 1800000000-1800003600,1800090000-1800091800");
        assert_eq!(decode_poll(&v).unwrap(), opts);
        assert!(decode_poll("v2 1-2").is_none());
        assert!(decode_poll("v1 1800000000-1700000000").is_none());
        assert!(decode_poll("v1 ").is_none());
        assert!(decode_poll("v1 abc-def").is_none());
    }

    #[test]
    fn numbers_ordinals_all_and_none() {
        assert_eq!(poll_votes("1 and 3 work for me", 3), Some(vec![1, 3]));
        assert_eq!(poll_votes("Option 2 please.", 3), Some(vec![2]));
        assert_eq!(poll_votes("2, 3", 3), Some(vec![2, 3]));
        assert_eq!(poll_votes("De eerste past mij het best", 3), Some(vec![1]));
        assert_eq!(poll_votes("Both are fine!", 2), Some(vec![1, 2]));
        assert_eq!(poll_votes("Alle drie gaan", 3), Some(vec![1, 2, 3]));
        assert_eq!(poll_votes("Sorry, none of these work.", 3), Some(vec![]));
        assert_eq!(
            poll_votes("Helaas lukt geen van deze momenten", 3),
            Some(vec![])
        );
        assert_eq!(poll_votes("Thanks, I'll get back to you.", 3), None);
    }

    #[test]
    fn times_dates_and_quotes_dont_count() {
        // "10:00", "15/12", "2026", "3pm" and amounts aren't picks; 2 is.
        assert_eq!(
            poll_votes(
                "Tuesday at 10:00 (15/12/2026) is 2 for me, 3pm is too late, €1.50",
                3
            ),
            Some(vec![2])
        );
        let reply =
            "3 works.\n\nOn Mon, Alice wrote:\n> 1. Tuesday\n> 2. Wednesday\n> 3. Thursday\n";
        assert_eq!(poll_votes(reply, 3), Some(vec![3]));
        // Out of range.
        assert_eq!(poll_votes("5 please", 3), None);
    }
}
