//! Promises in mail ("I'll send the quote by Friday", "ik stuur je morgen de
//! offerte"): sentences in the writer's own text (no quotes, nothing after an
//! attribution or forward header) where they commit to doing something, with a
//! date when one is mentioned. English and Dutch, deliberately strict: a
//! commitment phrase plus an action verb, never a question.

use serde::Serialize;

use crate::dates::{find_dates_with, older_starts};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Promise {
    /// The sentence as written (trimmed, at most 220 characters).
    pub text: String,
    /// When it's due, if the sentence says (unix seconds; all-day = local midnight).
    pub due: Option<i64>,
}

/// "I'll …" / "ik stuur …": a phrase that is a commitment on its own when an
/// action verb follows within a few words.
const EN_PHRASES: &[&str] = &[
    "i'll",
    "i will",
    "we'll",
    "we will",
    "i'm going to",
    "we're going to",
    "i shall",
    "let me",
    "i can",
];
const EN_VERBS: &[&str] = &[
    "send",
    "get back",
    "check",
    "call",
    "look into",
    "look at",
    "follow up",
    "prepare",
    "share",
    "forward",
    "update",
    "confirm",
    "deliver",
    "fix",
    "finish",
    "provide",
    "arrange",
    "book",
    "schedule",
    "review",
    "sign",
    "pay",
    "invoice",
    "mail",
    "email",
    "e-mail",
    "write",
    "draft",
    "transfer",
    "let you know",
    "come back",
    "ship",
    "set up",
    "contact",
    "reply",
    "answer",
    "ask",
    "organise",
    "organize",
    "make sure",
    "take care",
    "handle",
    "order",
    "draw up",
    "put together",
    "circle back",
    "send over",
    "upload",
    "complete",
    "bring",
    "join",
    "attend",
    "raise",
    "increase",
    "lower",
    "adjust",
    "change",
    "add",
    "remove",
    "test",
    "try",
    "install",
    "deploy",
    "release",
    "plan",
    "pick up",
    "drop off",
    "visit",
    "refund",
    "repair",
    "replace",
    "print",
    "post",
    "publish",
];
const NL_PHRASES: &[&str] = &[
    "ik zal",
    "wij zullen",
    "we zullen",
    "ik ga",
    "we gaan",
    "wij gaan",
    "ik stuur",
    "we sturen",
    "wij sturen",
    "ik bezorg",
    "we bezorgen",
    "ik laat je",
    "ik laat u",
    "ik kom erop terug",
    "ik kom er nog op terug",
    "ik bel",
    "ik bekijk",
    "ik zorg",
    "we zorgen",
    "ik regel",
    "ik bevestig",
    "ik mail",
    "ik maak",
    "ik kijk",
    "ik check",
    "ik vraag",
    "ik plan",
    "ik doe",
    "ik breng",
    "ik geef",
    "ik pas",
];
const NL_VERBS: &[&str] = &[
    "stuur",
    "sturen",
    "bezorg",
    "bezorgen",
    "bekijk",
    "bekijken",
    "nakijken",
    "kijk",
    "bel",
    "bellen",
    "regel",
    "regelen",
    "maak",
    "maken",
    "laat je weten",
    "laat u weten",
    "laten weten",
    "terug",
    "bevestig",
    "bevestigen",
    "opsturen",
    "doorsturen",
    "voorbereiden",
    "bereid",
    "plan",
    "plannen",
    "betaal",
    "betalen",
    "factureren",
    "controleer",
    "controleren",
    "check",
    "checken",
    "opvolgen",
    "volg",
    "afwerken",
    "lever",
    "leveren",
    "mail",
    "mailen",
    "vraag",
    "vragen",
    "aanpassen",
    "pas",
    "zorg",
    "zorgen",
    "geef",
    "geven",
    "breng",
    "brengen",
    "doe",
    "doen",
    "opmaken",
    "verhogen",
    "verlagen",
    "toevoegen",
    "testen",
    "installeren",
    "langskomen",
    "komen",
    "ophalen",
    "terugbetalen",
    "herstellen",
    "vervangen",
    "afdrukken",
    "publiceren",
];

/// The writer's own text: up to an older message, without quoted lines;
/// paragraphs split on empty lines, wrapped lines joined.
pub(crate) fn own_text(text: &str) -> Vec<String> {
    let mut paragraphs = Vec::new();
    let mut cur = String::new();
    for line in text.lines() {
        if older_starts(line) {
            break;
        }
        let t = line.trim();
        if t.starts_with('>') {
            continue;
        }
        if t == "--" || t == "-- " {
            break;
        }
        if t.is_empty() {
            if !cur.is_empty() {
                paragraphs.push(std::mem::take(&mut cur));
            }
        } else {
            if !cur.is_empty() {
                cur.push(' ');
            }
            cur.push_str(t);
        }
    }
    if !cur.is_empty() {
        paragraphs.push(cur);
    }
    paragraphs
}

pub(crate) fn sentences(paragraph: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let chars: Vec<char> = paragraph.chars().collect();
    for (i, &c) in chars.iter().enumerate() {
        cur.push(c);
        let end = matches!(c, '.' | '!' | '?')
            && chars.get(i + 1).is_none_or(|n| n.is_whitespace())
            // "e.g." / "bv." / a number "3." don't end a sentence ("Q3." does).
            && !cur
                .split_whitespace()
                .last()
                .map(|w| w.trim_end_matches(['.', '!', '?']))
                .is_some_and(|w| !w.is_empty() && w.chars().all(|x| x.is_ascii_digit() || x == '.'))
            && !matches!(
                cur.split_whitespace().last().map(|w| w.to_lowercase()).as_deref(),
                Some("e.g." | "i.e." | "bv." | "bijv." | "o.a." | "ca." | "nr.")
            );
        if end {
            out.push(std::mem::take(&mut cur).trim().to_owned());
        }
    }
    if !cur.trim().is_empty() {
        out.push(cur.trim().to_owned());
    }
    out
}

/// Without a leading greeting ("Hi Frank, we will …" → "we will …").
pub(crate) fn without_greeting(sentence: &str) -> &str {
    const GREETINGS: &[&str] = &[
        "hi",
        "hello",
        "hey",
        "dear",
        "dag",
        "hallo",
        "beste",
        "hoi",
        "goedemorgen",
        "goedemiddag",
        "good morning",
        "good afternoon",
    ];
    let lower = sentence.to_lowercase();
    if let Some(comma) = sentence.find(',')
        && comma <= 40
        && GREETINGS.iter().any(|g| lower.starts_with(g))
    {
        let rest = sentence[comma + 1..].trim_start();
        if !rest.is_empty() {
            return rest;
        }
    }
    sentence
}

/// The position right after a whole-word `phrase` in `lower`, if it occurs.
fn after_phrase(lower: &str, phrase: &str) -> Option<usize> {
    let mut start = 0;
    while let Some(i) = lower[start..].find(phrase) {
        let at = start + i;
        let end = at + phrase.len();
        let before_ok = lower[..at]
            .chars()
            .next_back()
            .is_none_or(|c| !c.is_alphanumeric() && c != '\'');
        let after_ok = lower[end..]
            .chars()
            .next()
            .is_none_or(|c| !c.is_alphanumeric());
        if before_ok && after_ok {
            return Some(end);
        }
        start = end;
    }
    None
}

fn has_word(hay: &str, word: &str) -> bool {
    after_phrase(hay, word).is_some()
}

fn is_promise(sentence: &str) -> bool {
    let lower = sentence.to_lowercase().replace('’', "'");
    if lower.ends_with('?') || lower.len() < 12 {
        return false;
    }
    // Conditions and out-of-office replies aren't promises.
    if [
        "if ",
        "als ",
        "indien ",
        "out of office",
        "afwezig",
        "unless ",
    ]
    .iter()
    .any(|w| lower.starts_with(w) || lower.contains(&format!(", {w}")))
        || lower.contains("out of the office")
    {
        return false;
    }
    for phrase in EN_PHRASES {
        if let Some(end) = after_phrase(&lower, phrase) {
            // The verb within the next four words.
            let next: String = lower[end..]
                .split_whitespace()
                .take(4)
                .collect::<Vec<_>>()
                .join(" ");
            if EN_VERBS.iter().any(|v| has_word(&next, v)) {
                return true;
            }
        }
    }
    for phrase in NL_PHRASES {
        if let Some(end) = after_phrase(&lower, phrase) {
            // Dutch puts the verb late: anywhere in the rest of the sentence, and the
            // phrase may itself hold it ("ik stuur").
            if NL_VERBS
                .iter()
                .any(|v| has_word(&lower[end..], v) || has_word(phrase, v))
            {
                return true;
            }
        }
    }
    false
}

/// Promises in `text` (an email's plain text), sent at `sent`; at most `max`.
pub fn find_promises(text: &str, sent: i64, max: usize) -> Vec<Promise> {
    let mut out = Vec::new();
    for p in own_text(text) {
        for s in sentences(&p) {
            if out.len() >= max {
                return out;
            }
            let s = without_greeting(&s);
            if !is_promise(s) {
                continue;
            }
            let due = find_dates_with(s, sent, sent, 1, true)
                .first()
                .map(|d| d.start_utc);
            // Capitalised again when a greeting was cut off.
            let mut chars = s.chars();
            let text: String = chars
                .next()
                .map(|c| c.to_uppercase().chain(chars.take(219)).collect())
                .unwrap_or_default();
            out.push(Promise { text, due });
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const SENT: i64 = 1_795_000_000; // a Wednesday in 2026

    fn texts(t: &str) -> Vec<String> {
        find_promises(t, SENT, 5)
            .into_iter()
            .map(|p| p.text)
            .collect()
    }

    #[test]
    fn finds_commitments_in_english_and_dutch() {
        assert_eq!(
            texts("Hi Eva,\n\nThanks for the call. I'll send the quote by Friday. Talk soon!"),
            ["I'll send the quote by Friday."]
        );
        assert_eq!(
            texts("Dag Jan,\n\nIk stuur je morgen de offerte door.\n\nGroeten"),
            ["Ik stuur je morgen de offerte door."]
        );
        assert_eq!(
            texts("We zullen de planning volgende week aanpassen."),
            ["We zullen de planning volgende week aanpassen."]
        );
        assert_eq!(
            texts("Let me check with the team and get back to you."),
            ["Let me check with the team and get back to you."]
        );
    }

    #[test]
    fn leaves_out_questions_quotes_and_plain_statements() {
        assert!(texts("Will you send the quote?").is_empty());
        assert!(texts("I'll be out of office until Monday.").is_empty());
        assert!(texts("If you agree, I'll send it.").is_empty());
        assert!(texts("Ik ga op vakantie.").is_empty());
        assert!(
            texts("Thanks!\n\nOn Monday, Eva wrote:\n> I'll send the quote by Friday.").is_empty()
        );
        assert!(texts("> I will send it tomorrow.").is_empty());
    }

    #[test]
    fn today_is_a_due_date() {
        let p = find_promises("I will send the slides today.", SENT, 1);
        assert!(p[0].due.is_some());
    }

    #[test]
    fn reads_the_date() {
        let p = find_promises("I'll send the quote by Friday.", SENT, 1);
        let due = p[0].due.expect("a date");
        assert!(due > SENT && due < SENT + 8 * 86_400);
    }
}
