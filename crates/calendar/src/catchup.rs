//! Welcome back: what a conversation that got new mail while you were away needs
//! from you. Pure: the app passes the conversation (oldest first, `people` = To),
//! your addresses, the start of the away period and the conversation's category.
//!
//! - **Needs you:** a question to you that nobody answered, or mail to you alone.
//! - **Solved without you:** you already replied (from another device), the asker
//!   says it's sorted ("never mind", "laat maar"), or someone else answered the
//!   question after it was asked.
//! - **For your information:** newsletters and notifications, mail where you're not
//!   in To (Cc, Bcc, lists), and group mail without a question.

use std::collections::HashSet;

use serde::Serialize;

use crate::digest::{DigestMessage, questions};
use crate::promises::own_text;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Bucket {
    Needs,
    Solved,
    Fyi,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Verdict {
    pub bucket: Bucket,
    /// Why: question | onlyYou | youReplied | sorted | answeredBy | notYou | group |
    /// newsletters | notifications.
    pub reason: &'static str,
    /// The question, or who answered / said it's sorted.
    pub detail: Option<String>,
    /// Messages from others since the away period began.
    pub new_messages: u32,
}

/// Words that close a question without you (lower case, English and Dutch).
const SORTED: &[&str] = &[
    "never mind",
    "nevermind",
    "found it",
    "figured it out",
    "sorted it",
    "all sorted",
    "it's sorted",
    "problem solved",
    "solved it",
    "no longer needed",
    "not needed anymore",
    "please ignore",
    "ignore my previous",
    "ignore my last",
    "all good now",
    "works now",
    "laat maar",
    "al opgelost",
    "is opgelost",
    "is gelukt",
    "werkt nu",
    "niet meer nodig",
    "zelf gevonden",
    "al gevonden",
    "negeer mijn vorige",
    "vergeet mijn vorige",
    "hoeft niet meer",
];

fn sorted(text: &str) -> bool {
    let own: String = own_text(text).join(" ").to_lowercase().replace('’', "'");
    SORTED.iter().any(|p| own.contains(p))
}

fn name(m: &DigestMessage) -> String {
    m.from_name.clone().unwrap_or_else(|| m.from_email.clone())
}

/// The verdict for one conversation; None when nobody else wrote since `since`.
pub fn classify(
    messages: &[DigestMessage],
    own: &HashSet<String>,
    since: i64,
    category: &str,
) -> Option<Verdict> {
    let new: Vec<&DigestMessage> = messages
        .iter()
        .filter(|m| m.at >= since && !m.mine)
        .collect();
    if new.is_empty() {
        return None;
    }
    let verdict = |bucket, reason, detail: Option<String>| {
        Some(Verdict {
            bucket,
            reason,
            detail,
            new_messages: new.len() as u32,
        })
    };
    match category {
        "newsletters" => return verdict(Bucket::Fyi, "newsletters", None),
        "notifications" => return verdict(Bucket::Fyi, "notifications", None),
        _ => {}
    }
    let last = messages.last()?;
    if last.mine {
        return verdict(Bucket::Solved, "youReplied", None);
    }
    // The asker (newest incoming message) says it's sorted.
    if last.text.as_deref().is_some_and(sorted) {
        return verdict(Bucket::Solved, "sorted", Some(name(last)));
    }
    // A question after your last message, answered by someone else later on.
    let my_last = messages.iter().filter(|m| m.mine).map(|m| m.at).max();
    let open: Vec<(usize, &DigestMessage, String)> = messages
        .iter()
        .enumerate()
        .filter(|(_, m)| !m.mine && my_last.is_none_or(|l| m.at > l))
        .filter_map(|(i, m)| {
            let q = questions(m.text.as_deref()?).into_iter().next()?;
            Some((i, m, q))
        })
        .collect();
    if let Some((i, asker, _)) = open.last()
        && let Some(answer) = messages[i + 1..]
            .iter()
            .find(|n| !n.mine && n.from_email != asker.from_email)
    {
        return verdict(Bucket::Solved, "answeredBy", Some(name(answer)));
    }
    // Was it for you? (The cache knows To; Cc and lists aren't in it.)
    let to_me = |m: &DigestMessage| m.people.iter().any(|(_, e)| own.contains(e));
    if !new.iter().any(|m| to_me(m)) {
        return verdict(Bucket::Fyi, "notYou", None);
    }
    if let Some((_, _, q)) = open.last() {
        return verdict(Bucket::Needs, "question", Some(q.clone()));
    }
    let only_you = new
        .iter()
        .any(|m| to_me(m) && m.people.iter().all(|(_, e)| own.contains(e)));
    if only_you {
        return verdict(Bucket::Needs, "onlyYou", None);
    }
    verdict(Bucket::Fyi, "group", None)
}

#[cfg(test)]
mod tests {
    use super::*;

    const ME: &str = "me@x.be";

    fn m(at: i64, from: &str, to: &[&str], text: &str) -> DigestMessage {
        DigestMessage {
            id: format!("{at}"),
            at,
            from_name: None,
            from_email: from.into(),
            people: to.iter().map(|t| (None, (*t).to_owned())).collect(),
            mine: from == ME,
            text: Some(text.into()),
        }
    }

    fn own() -> HashSet<String> {
        [ME.to_owned()].into()
    }

    #[test]
    fn sorts_conversations() {
        let since = 100;
        let c = |msgs: Vec<DigestMessage>, cat: &str| {
            classify(&msgs, &own(), since, cat).map(|v| (v.bucket, v.reason))
        };
        // Old mail only: nothing to catch up on.
        assert_eq!(c(vec![m(50, "eva@n", &[ME], "Hi?")], "people"), None);
        assert_eq!(
            c(vec![m(150, "news@n", &[ME], "Sale!")], "newsletters"),
            Some((Bucket::Fyi, "newsletters"))
        );
        // A question to you alone.
        assert_eq!(
            c(
                vec![m(150, "eva@n", &[ME], "Can you send the quote?")],
                "people"
            ),
            Some((Bucket::Needs, "question"))
        );
        // Answered by a colleague.
        assert_eq!(
            c(
                vec![
                    m(150, "eva@n", &[ME, "bob@x.be"], "Where is the quote?"),
                    m(160, "bob@x.be", &["eva@n", ME], "Attached, Eva."),
                ],
                "people"
            ),
            Some((Bucket::Solved, "answeredBy"))
        );
        // The asker sorted it out.
        assert_eq!(
            c(
                vec![
                    m(150, "eva@n", &[ME], "Do you have the login?"),
                    m(170, "eva@n", &[ME], "Laat maar, al gevonden!"),
                ],
                "people"
            ),
            Some((Bucket::Solved, "sorted"))
        );
        // You replied from your phone.
        assert_eq!(
            c(
                vec![
                    m(150, "eva@n", &[ME], "Can you call?"),
                    m(160, ME, &["eva@n"], "Sure.")
                ],
                "people"
            ),
            Some((Bucket::Solved, "youReplied"))
        );
        // Cc only.
        assert_eq!(
            c(
                vec![m(150, "eva@n", &["bob@x.be"], "Can you check this?")],
                "people"
            ),
            Some((Bucket::Fyi, "notYou"))
        );
        // To you alone without a question.
        assert_eq!(
            c(
                vec![m(150, "eva@n", &[ME], "Here is the report.")],
                "people"
            ),
            Some((Bucket::Needs, "onlyYou"))
        );
        // Group mail without a question.
        assert_eq!(
            c(
                vec![m(150, "eva@n", &[ME, "bob@x.be"], "Office closed Friday.")],
                "people"
            ),
            Some((Bucket::Fyi, "group"))
        );
    }
}
