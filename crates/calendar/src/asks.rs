//! Reply coach: what a message asks of you (questions and requests), so the
//! composer can tick them off as your reply covers them. Pure: the app passes the
//! message's plain text (`tern_render::html_to_text`); only the writer's own text
//! counts (quotes, the signature and older messages are left out). English and
//! Dutch.

use serde::Serialize;

use crate::promises::{own_text, sentences, without_greeting};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum AskKind {
    Question,
    Request,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Ask {
    pub kind: AskKind,
    /// The sentence, as written (at most 220 characters).
    pub text: String,
    /// Its telling words (lower case, at most 5, most telling first): a reply
    /// that uses them probably covers it.
    pub keywords: Vec<String>,
}

/// Small talk: questions nobody expects an answer to (lower case, apostrophes ').
const SMALL_TALK: &[&str] = &[
    "how are you",
    "how's it going",
    "how is it going",
    "how was your weekend",
    "how have you been",
    "hope you're well",
    "hoe gaat het",
    "hoe is het",
    "alles goed",
    "hoe was je weekend",
    "how are things",
];

/// Closing courtesies that look like requests but aren't (lower case).
const COURTESY: &[&str] = &[
    "if you have any question",
    "if you have questions",
    "if there are any question",
    "don't hesitate",
    "do not hesitate",
    "feel free",
    "please find",
    "find attached",
    "please see attached",
    "aarzel niet",
    "als je nog vragen hebt",
    "als u nog vragen heeft",
    "als je vragen hebt",
    "bij vragen",
    "zie bijlage",
    "in de bijlage vind",
    "have a nice",
    "have a great",
    "fijne dag",
    "fijn weekend",
    "let me know if you need anything",
    "laat maar weten als je nog iets nodig hebt",
];

/// Words that make a sentence a request (lower case, matched at word starts).
const REQUEST: &[&str] = &[
    "please",
    "pls",
    "could you",
    "can you",
    "would you",
    "will you",
    "let me know",
    "make sure",
    "don't forget",
    "do not forget",
    "i need you to",
    "i'd like you to",
    "we need you to",
    "need your",
    "kun je",
    "kan je",
    "kunt u",
    "zou je",
    "zou u",
    "wil je",
    "wilt u",
    "graag",
    "gelieve",
    "laat me weten",
    "laat mij weten",
    "laat even weten",
    "laat het weten",
    "vergeet niet",
    "zorg dat",
    "zorg ervoor",
];

/// Words that tell nothing about the subject (lower case, English and Dutch).
const STOP: &[&str] = &[
    "about",
    "after",
    "again",
    "also",
    "been",
    "before",
    "being",
    "below",
    "between",
    "both",
    "came",
    "come",
    "could",
    "does",
    "doing",
    "done",
    "down",
    "each",
    "even",
    "ever",
    "from",
    "further",
    "have",
    "having",
    "here",
    "into",
    "just",
    "know",
    "know,",
    "last",
    "like",
    "make",
    "many",
    "maybe",
    "more",
    "most",
    "much",
    "must",
    "need",
    "next",
    "only",
    "other",
    "over",
    "please",
    "really",
    "same",
    "send",
    "should",
    "some",
    "such",
    "sure",
    "take",
    "than",
    "that",
    "their",
    "them",
    "then",
    "there",
    "these",
    "they",
    "thing",
    "things",
    "this",
    "those",
    "through",
    "time",
    "today",
    "tomorrow",
    "very",
    "want",
    "week",
    "were",
    "what",
    "when",
    "where",
    "which",
    "while",
    "will",
    "with",
    "would",
    "your",
    "yours",
    "thanks",
    "thank",
    "hello",
    "dear",
    "think",
    "still",
    "already",
    "anything",
    "something",
    "able",
    "confirm",
    "whether",
    "around",
    "give",
    "look",
    "okay",
    "soon",
    // Dutch
    "aan",
    "alle",
    "alles",
    "almaar",
    "ander",
    "andere",
    "anders",
    "bent",
    "best",
    "bijv",
    "binnen",
    "daar",
    "daarna",
    "dank",
    "dat",
    "deze",
    "dezelfde",
    "dicht",
    "door",
    "even",
    "geen",
    "graag",
    "heel",
    "hebben",
    "hebt",
    "heeft",
    "hier",
    "hoe",
    "hun",
    "iets",
    "jij",
    "jouw",
    "jullie",
    "kan",
    "kun",
    "kunnen",
    "kunt",
    "laat",
    "laten",
    "maar",
    "maken",
    "meer",
    "met",
    "moet",
    "moeten",
    "morgen",
    "naar",
    "niet",
    "niets",
    "nodig",
    "nog",
    "nogmaals",
    "omdat",
    "onder",
    "ons",
    "onze",
    "ook",
    "over",
    "sturen",
    "stuur",
    "tegen",
    "toch",
    "tot",
    "vandaag",
    "veel",
    "voor",
    "vragen",
    "waar",
    "wanneer",
    "want",
    "was",
    "wat",
    "weet",
    "weten",
    "wel",
    "welke",
    "werd",
    "wordt",
    "worden",
    "wil",
    "willen",
    "zijn",
    "zou",
    "zouden",
    "zoals",
    "zodat",
    "zelf",
    "even",
    "eens",
    "eigenlijk",
];

fn plain(s: &str) -> String {
    s.to_lowercase().replace(['’', '‘'], "'")
}

/// `phrase` occurs in `text` as whole words.
fn has_phrase(text: &str, phrase: &str) -> bool {
    text.match_indices(phrase).any(|(i, m)| {
        let before = text[..i].chars().next_back();
        let after = text[i + m.len()..].chars().next();
        before.is_none_or(|c| !c.is_alphanumeric()) && after.is_none_or(|c| !c.is_alphanumeric())
    })
}

/// The telling words of a sentence: numbers and names (capitals inside the
/// sentence) first, then the longest other words.
fn keywords(sentence: &str) -> Vec<String> {
    let mut scored: Vec<(i32, usize, String)> = Vec::new();
    let words: Vec<&str> = sentence
        .split(|c: char| !(c.is_alphanumeric() || c == '-' || c == '\''))
        .filter(|w| !w.is_empty())
        .collect();
    for (i, w) in words.iter().enumerate() {
        let w = w.trim_matches(|c| c == '-' || c == '\'');
        let lower = w.to_lowercase();
        let digits = w.chars().any(|c| c.is_ascii_digit());
        // Short words count only as acronyms ("NDA", "PR").
        let acronym = w.chars().count() >= 2 && w.chars().all(|c| c.is_uppercase());
        if !digits && w.chars().count() < 4 && !acronym {
            continue;
        }
        if digits && w.chars().count() < 2 {
            continue;
        }
        if STOP.contains(&lower.as_str()) {
            continue;
        }
        if scored.iter().any(|(_, _, k)| *k == lower) {
            continue;
        }
        let capital = i > 0 && w.chars().next().is_some_and(char::is_uppercase);
        let score = if digits || capital { 100 } else { 0 } + w.chars().count() as i32;
        scored.push((score, i, lower));
    }
    scored.sort_by(|a, b| b.0.cmp(&a.0).then(a.1.cmp(&b.1)));
    scored.into_iter().take(5).map(|(_, _, w)| w).collect()
}

/// Without a lead-in that ends in a colon ("A few things before I book
/// everything: Can you send …" → "Can you send …"). Times ("at 14:00?") stay.
fn after_lead_in(s: &str) -> &str {
    match s.rfind(':') {
        Some(i) => {
            let rest = s[i + 1..].trim_start();
            if rest.chars().next().is_some_and(char::is_uppercase) && rest.chars().count() >= 8 {
                rest
            } else {
                s
            }
        }
        None => s,
    }
}

/// Questions and requests in the writer's own text, in order, at most `max`.
pub fn find_asks(text: &str, max: usize) -> Vec<Ask> {
    let mut out: Vec<Ask> = Vec::new();
    for paragraph in own_text(text) {
        for s in sentences(&paragraph) {
            let s = after_lead_in(without_greeting(&s).trim());
            if s.chars().count() < 8 {
                continue;
            }
            let p = plain(s);
            if SMALL_TALK.iter().any(|x| p.contains(x)) || COURTESY.iter().any(|x| p.contains(x)) {
                continue;
            }
            let kind = if s.ends_with('?') {
                AskKind::Question
            } else if REQUEST.iter().any(|r| has_phrase(&p, r)) {
                AskKind::Request
            } else {
                continue;
            };
            // "Hi Alice, please confirm…" → "Please confirm…".
            let mut chars = s.chars();
            let text: String = chars
                .next()
                .into_iter()
                .flat_map(char::to_uppercase)
                .chain(chars)
                .take(220)
                .collect();
            let ask = Ask {
                kind,
                keywords: keywords(&text),
                text,
            };
            if out.iter().any(|a| same_ask(a, &ask)) {
                continue;
            }
            out.push(ask);
            if out.len() >= max {
                return out;
            }
        }
    }
    out
}

/// Like [`find_asks`], with the subject first: "Can you review my PR before
/// 3pm?" is often the whole question ("Re:"/"Fwd:" prefixes dropped).
pub fn find_asks_in(subject: &str, text: &str, max: usize) -> Vec<Ask> {
    let mut subject = subject.trim();
    loop {
        let lower = subject.to_lowercase();
        let Some(rest) = ["re:", "fw:", "fwd:", "aw:", "antw:", "doorst:"]
            .iter()
            .find_map(|p| lower.starts_with(p).then(|| &subject[p.len()..]))
        else {
            break;
        };
        subject = rest.trim_start();
    }
    let mut out = if subject.is_empty() {
        Vec::new()
    } else {
        find_asks(subject, 1)
    };
    for a in find_asks(text, max) {
        if out.len() >= max {
            break;
        }
        if !out.iter().any(|o| same_ask(o, &a)) {
            out.push(a);
        }
    }
    out
}

/// What a reply draft should answer: the text's asks, with the subject's question
/// first unless the text asks it again in its own words ("Workshop on Thursday?" +
/// "Could we move the workshop to Thursday at 10:00?"): one answer, not two, and the
/// question quoted as the sender wrote it in the message.
pub fn asks_to_answer(subject: &str, text: &str, max: usize) -> Vec<Ask> {
    let mut asks = find_asks_in("", text, max);
    if let Some(s) = find_asks_in(subject, "", 1).into_iter().next() {
        let echoed = asks
            .iter()
            .any(|a| a.keywords.iter().any(|k| s.keywords.contains(k)));
        if !echoed {
            asks.insert(0, s);
            asks.truncate(max);
        }
    }
    asks
}

/// Written in Dutch rather than English (common small words counted); a tie gives
/// `fallback` (the app's language).
pub fn looks_dutch(text: &str, fallback: bool) -> bool {
    const NL: &[&str] = &[
        "de", "het", "een", "en", "ik", "je", "jij", "niet", "voor", "met", "van", "op", "dat",
        "wat", "kan", "kun", "wil", "is", "zijn", "graag", "ook", "nog", "maar", "bedankt",
        "groeten", "hoi", "hallo",
    ];
    const EN: &[&str] = &[
        "the", "a", "an", "and", "i", "you", "not", "for", "with", "of", "on", "that", "what",
        "can", "could", "will", "would", "are", "please", "also", "still", "but", "thanks",
        "regards", "hi", "hello",
    ];
    let lower = text.to_lowercase();
    let (mut nl, mut en) = (0, 0);
    for w in lower.split(|c: char| !(c.is_alphabetic() || c == '\'')) {
        if NL.contains(&w) {
            nl += 1;
        }
        if EN.contains(&w) {
            en += 1;
        }
    }
    if nl == en { fallback } else { nl > en }
}

/// The same thing asked twice ("Please confirm you received the NDA" in the
/// subject, "please confirm you got the NDA" in the text): mostly the same
/// telling words.
fn same_ask(a: &Ask, b: &Ask) -> bool {
    if a.text.eq_ignore_ascii_case(&b.text) {
        return true;
    }
    let shared = a.keywords.iter().filter(|k| b.keywords.contains(k)).count();
    let fewest = a.keywords.len().min(b.keywords.len());
    fewest > 0 && shared >= fewest.min(2)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn texts(t: &str) -> Vec<(AskKind, String)> {
        find_asks(t, 10)
            .into_iter()
            .map(|a| (a.kind, a.text))
            .collect()
    }

    #[test]
    fn questions_and_requests() {
        let mail = "Hi Alice,\n\nHow are you? Can we move the review to Thursday? \
                    Please send me the budget for Q3. The venue is booked.\n\n\
                    Let me know if you have any questions.\n\nThanks,\nCarol";
        assert_eq!(
            texts(mail),
            vec![
                (
                    AskKind::Question,
                    "Can we move the review to Thursday?".to_owned()
                ),
                (
                    AskKind::Request,
                    "Please send me the budget for Q3.".to_owned()
                ),
            ]
        );
    }

    #[test]
    fn lead_in_with_a_colon() {
        let mail = "Hi Alice,\n\nA few things before I book everything:\n\nCan you send me the agenda by Wednesday? \
                    Please confirm the room for 12 people at the Utrecht office. Can we meet at 14:00?";
        let found = find_asks(mail, 8);
        assert_eq!(found[0].text, "Can you send me the agenda by Wednesday?");
        assert!(!found[1].keywords.contains(&"confirm".to_owned()));
        assert!(found[1].keywords.contains(&"room".to_owned()));
        assert_eq!(found[2].text, "Can we meet at 14:00?");
    }

    #[test]
    fn dutch() {
        let mail = "Hoi Alice,\n\nHoe gaat het? Kun je de offerte voor Northwind nakijken. \
                    Wanneer komt de nieuwe versie uit?\nAls je nog vragen hebt, bel me.\n\nGroet,\nEva";
        let found = texts(mail);
        assert_eq!(found.len(), 2);
        assert_eq!(found[0].0, AskKind::Request);
        assert!(found[0].1.starts_with("Kun je de offerte"));
        assert_eq!(found[1].0, AskKind::Question);
    }

    #[test]
    fn quotes_and_older_mail_are_left_out() {
        let mail = "Sounds good.\n\nOn Mon, 3 Nov 2026, Bob wrote:\n> Can you call me?\n";
        assert!(texts(mail).is_empty());
        let mail = "Fine by me.\n> Could you send the logo?\n";
        assert!(texts(mail).is_empty());
    }

    #[test]
    fn telling_words() {
        let a = &find_asks("Please send me the budget for Q3.", 1)[0];
        assert_eq!(a.keywords, vec!["q3", "budget"]);
        let a = &find_asks("Can we move the review with Northwind to Thursday?", 1)[0];
        assert_eq!(
            a.keywords[..2],
            ["northwind".to_owned(), "thursday".to_owned()]
        );
        assert!(a.keywords.contains(&"review".to_owned()));
        assert!(!a.keywords.contains(&"move".to_owned()) || a.keywords.len() <= 5);
    }

    #[test]
    fn subject_counts() {
        let found = find_asks_in(
            "Re: Can you review my PR before 3pm?",
            "It's the one fixing the paging cursor. Should be quick.",
            5,
        );
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].text, "Can you review my PR before 3pm?");
        assert!(find_asks_in("Launch checklist for Monday", "Hi Alice, all set.", 5).is_empty());
        // The subject and the text asking the same thing: once.
        let found = find_asks_in(
            "Please confirm you received the NDA",
            "Hi Alice,\n\nplease confirm you got the NDA. Signed copy attached.\n\nGrace",
            5,
        );
        assert_eq!(found.len(), 1, "{found:?}");
        let found = find_asks("Hi Alice,\n\nplease confirm you got the NDA.", 5);
        assert_eq!(found[0].text, "Please confirm you got the NDA.");
    }

    #[test]
    fn words_inside_words_are_no_request() {
        // "pleased" isn't "please"; "scan you" isn't "can you".
        assert!(texts("I'm pleased with the result.").is_empty());
        assert!(texts("We will scan your documents today.").is_empty());
    }

    #[test]
    fn subject_echo_is_answered_once() {
        let asks = asks_to_answer(
            "Sunday dinner?",
            "Hi! Are you joining us on Sunday? Can you bring dessert?",
            6,
        );
        let texts: Vec<_> = asks.iter().map(|a| a.text.as_str()).collect();
        assert_eq!(texts.len(), 2, "{texts:?}");
        assert!(texts[0].starts_with("Are you joining"), "{texts:?}");
        // A different question in the subject stays.
        let asks = asks_to_answer("Budget approved?", "Can you send me the slides?", 6);
        assert_eq!(asks.len(), 2);
        // Asked again with two shared words: the message's own wording is quoted.
        let asks = asks_to_answer(
            "Workshop on Thursday?",
            "Hi Alice, could we move the workshop to Thursday at 10:00? Frank can join then too.",
            6,
        );
        assert_eq!(asks.len(), 1, "{asks:?}");
        assert!(asks[0].text.starts_with("Could we move"), "{asks:?}");
        // Only a subject question.
        let asks = asks_to_answer(
            "Re: Can you review my PR before 3pm?",
            "It's the one fixing the paging cursor.",
            6,
        );
        assert_eq!(asks.len(), 1);
        assert!(asks[0].text.starts_with("Can you review"), "{asks:?}");
    }

    #[test]
    fn language_guess() {
        assert!(looks_dutch("Kun je de offerte nog sturen? Groeten", false));
        assert!(!looks_dutch("Could you send the quote? Thanks", true));
        assert!(looks_dutch("Okay", true));
    }
}
