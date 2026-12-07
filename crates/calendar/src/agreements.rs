//! Agreements in mail ("as agreed, the price is €4,200", "we spreken af dat …"):
//! sentences in the writer's own text that record a decision or something both
//! sides settled on. English and Dutch, strict like the promise finder: an
//! agreement phrase as whole words, never a question or a condition.

use serde::Serialize;

use crate::promises::{own_text, sentences, without_greeting};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Agreement {
    /// The sentence as written (trimmed, at most 240 characters).
    pub text: String,
}

/// Phrases that mark an agreement (lower case, matched as whole words).
const PHRASES: &[&str] = &[
    // English
    "we agreed",
    "we have agreed",
    "we've agreed",
    "as agreed",
    "as discussed",
    "as we discussed",
    "agreed on",
    "agreed upon",
    "agreed that",
    "it's agreed",
    "it is agreed",
    "we decided",
    "we have decided",
    "we've decided",
    "the decision is",
    "decision:",
    "agreed:",
    "is approved",
    "has been approved",
    "have approved",
    "we approve",
    "i approve",
    "we confirm",
    "i confirm",
    "confirmed:",
    "it's a deal",
    "that's a deal",
    "deal!",
    "go ahead with",
    "you can go ahead",
    "green light",
    "we accept",
    "i accept",
    "we'll go with",
    "we will go with",
    "let's go with",
    // Dutch
    "zoals afgesproken",
    "zoals besproken",
    "zoals overeengekomen",
    "afgesproken",
    "we spreken af",
    "we spraken af",
    "spreken we af",
    "hebben we afgesproken",
    "overeengekomen",
    "we hebben besloten",
    "hebben we besloten",
    "we besloten",
    "besluit:",
    "akkoord met",
    "akkoord voor",
    "gaan akkoord",
    "ga akkoord",
    "gaat akkoord",
    "zijn akkoord",
    "is akkoord",
    "akkoord!",
    "goedgekeurd",
    "keuren goed",
    "keur ik goed",
    "bevestig ik",
    "bevestigen we",
    "ik bevestig",
    "we bevestigen",
    "bij deze bevestigd",
    "we gaan voor",
    "we kiezen voor",
    "groen licht",
    "deal!",
];

/// Phrases that look like an agreement but aren't (asking, or not yet).
const NOT: &[&str] = &[
    "not agreed",
    "haven't agreed",
    "have not agreed",
    "didn't agree",
    "did not agree",
    "not approved",
    "not been approved",
    "niet akkoord",
    "geen akkoord",
    "niet goedgekeurd",
    "niet afgesproken",
    "nog niet",
    "not yet",
    "nog niet besloten",
    "can you confirm",
    "could you confirm",
    "please confirm",
    "kan je bevestigen",
    "kun je bevestigen",
    "kunt u bevestigen",
    "graag bevestiging",
    "if you agree",
    "als je akkoord",
    "als u akkoord",
    "indien akkoord",
    "unless",
    "tenzij",
];

fn has_phrase(lower: &str, phrase: &str) -> bool {
    let mut start = 0;
    while let Some(i) = lower[start..].find(phrase) {
        let at = start + i;
        let end = at + phrase.len();
        let before_ok = lower[..at]
            .chars()
            .next_back()
            .is_none_or(|c| !c.is_alphanumeric() && c != '\'');
        // A phrase ending in punctuation already carries its own boundary.
        let after_ok = phrase.ends_with(|c: char| !c.is_alphanumeric())
            || lower[end..]
                .chars()
                .next()
                .is_none_or(|c| !c.is_alphanumeric());
        if before_ok && after_ok {
            return true;
        }
        start = end;
    }
    false
}

fn is_agreement(sentence: &str) -> bool {
    let lower = sentence.to_lowercase().replace('’', "'");
    if lower.ends_with('?') || lower.len() < 14 {
        return false;
    }
    if ["if ", "als ", "indien ", "unless ", "tenzij "]
        .iter()
        .any(|w| lower.starts_with(w))
        || NOT.iter().any(|n| has_phrase(&lower, n))
    {
        return false;
    }
    PHRASES.iter().any(|p| has_phrase(&lower, p))
}

/// Agreements in `text` (an email's plain text); at most `max`.
pub fn find_agreements(text: &str, max: usize) -> Vec<Agreement> {
    let mut out: Vec<Agreement> = Vec::new();
    for p in own_text(text) {
        for s in sentences(&p) {
            if out.len() >= max {
                return out;
            }
            let s = without_greeting(&s);
            if !is_agreement(s) {
                continue;
            }
            let mut chars = s.chars();
            let text: String = chars
                .next()
                .map(|c| c.to_uppercase().chain(chars.take(239)).collect())
                .unwrap_or_default();
            if !out.iter().any(|a| a.text == text) {
                out.push(Agreement { text });
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn texts(t: &str) -> Vec<String> {
        find_agreements(t, 5).into_iter().map(|a| a.text).collect()
    }

    #[test]
    fn finds_agreements_in_english_and_dutch() {
        assert_eq!(
            texts("Hi Eva,\n\nAs agreed, the price is €4,200 for the whole project. Thanks!"),
            ["As agreed, the price is €4,200 for the whole project."]
        );
        assert_eq!(
            texts("We decided to move the launch to March 3."),
            ["We decided to move the launch to March 3."]
        );
        assert_eq!(
            texts(
                "Dag Jan,\n\nZoals afgesproken leveren we de eerste versie op 12 januari.\n\nGroeten"
            ),
            ["Zoals afgesproken leveren we de eerste versie op 12 januari."]
        );
        assert_eq!(
            texts("Wij gaan akkoord met de offerte van 3 december."),
            ["Wij gaan akkoord met de offerte van 3 december."]
        );
        assert_eq!(
            texts("Hello Frank, the budget has been approved by the board."),
            ["The budget has been approved by the board."]
        );
    }

    #[test]
    fn leaves_out_questions_conditions_negations_and_quotes() {
        assert!(texts("Have we agreed on the price?").is_empty());
        assert!(texts("If you agree, we start Monday.").is_empty());
        assert!(texts("We have not agreed on the date yet.").is_empty());
        assert!(texts("Kun je bevestigen dat het akkoord is voor vrijdag?").is_empty());
        assert!(texts("Can you confirm the order is approved").is_empty());
        assert!(texts("Thanks!\n\n> As agreed, the price is €4,200.").is_empty());
        assert!(texts("The weather is nice and the train was late.").is_empty());
        // Not part of a longer word ("disagreed").
        assert!(texts("They disagreed on almost every detail.").is_empty());
    }

    #[test]
    fn stops_at_the_older_message() {
        let t = "Fine by me.\n\nOn Mon, 1 Dec 2026, Eva wrote:\nAs agreed, the price is €4,200.";
        assert!(texts(t).is_empty());
    }
}
