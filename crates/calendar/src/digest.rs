//! A digest of a long conversation: questions to you that are still open, promises
//! on both sides (with whether the promiser wrote again), dates mentioned, and who
//! joined along the way. Pure: the app passes the conversation's messages with
//! their plain text (cached), oldest first.

use std::collections::HashSet;

use serde::Serialize;

use crate::dates::find_dates;
use crate::promises::{find_promises, own_text, sentences, without_greeting};

/// One message of the conversation.
#[derive(Debug, Clone, Default)]
pub struct DigestMessage {
    pub id: String,
    /// Unix seconds.
    pub at: i64,
    pub from_name: Option<String>,
    /// Lower case.
    pub from_email: String,
    /// Everyone on it (from, to, cc): (name, lower-case address).
    pub people: Vec<(Option<String>, String)>,
    /// Sent by you.
    pub mine: bool,
    /// Plain text (None: not cached).
    pub text: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DigestLine {
    pub email_id: String,
    pub at: i64,
    /// Name or address of the writer ("" for you).
    pub who: String,
    pub mine: bool,
    pub text: String,
    /// Promises: when it's due.
    pub due: Option<i64>,
    /// Promises: the promiser wrote again in the conversation after it.
    pub followed: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DigestPerson {
    pub name: Option<String>,
    pub email: String,
    /// When they first appear (unix seconds).
    pub at: i64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Digest {
    /// Questions in their messages after your last one (not answered yet), newest first.
    pub questions: Vec<DigestLine>,
    pub promises: Vec<DigestLine>,
    /// Dates still ahead, mentioned in the conversation (at most four).
    pub dates: Vec<DigestLine>,
    /// People who weren't on the first message, in the order they joined.
    pub joined: Vec<DigestPerson>,
    /// Messages whose text wasn't cached (the digest leaves them out).
    pub unread_texts: u32,
}

fn who(m: &DigestMessage) -> String {
    if m.mine {
        String::new()
    } else {
        m.from_name.clone().unwrap_or_else(|| m.from_email.clone())
    }
}

/// Questions in `text`: sentences of the writer's own text that end in "?".
pub(crate) fn questions(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    for p in own_text(text) {
        for s in sentences(&p) {
            let s = without_greeting(&s);
            if s.ends_with('?') && s.chars().count() >= 8 {
                out.push(s.chars().take(220).collect());
            }
        }
    }
    out
}

/// The digest of `messages` (oldest first); `own`: your addresses (lower case).
pub fn digest(messages: &[DigestMessage], own: &HashSet<String>, now: i64) -> Digest {
    let mut d = Digest::default();
    let my_last = messages.iter().filter(|m| m.mine).map(|m| m.at).max();
    for (i, m) in messages.iter().enumerate() {
        let Some(text) = &m.text else {
            d.unread_texts += 1;
            continue;
        };
        if !m.mine && my_last.is_none_or(|l| m.at > l) {
            for q in questions(text).into_iter().take(4) {
                d.questions.push(DigestLine {
                    email_id: m.id.clone(),
                    at: m.at,
                    who: who(m),
                    mine: false,
                    text: q,
                    due: None,
                    followed: None,
                });
            }
        }
        for p in find_promises(text, m.at, 3) {
            let followed = messages[i + 1..]
                .iter()
                .find(|n| {
                    if m.mine {
                        n.mine
                    } else {
                        !n.mine && n.from_email == m.from_email
                    }
                })
                .map(|n| n.at);
            d.promises.push(DigestLine {
                email_id: m.id.clone(),
                at: m.at,
                who: who(m),
                mine: m.mine,
                text: p.text,
                due: p.due,
                followed,
            });
        }
    }
    // Dates: the newest messages first, each phrase once.
    let mut seen: HashSet<i64> = HashSet::new();
    for m in messages.iter().rev() {
        let Some(text) = &m.text else { continue };
        for found in find_dates(text, m.at, now, 3) {
            if d.dates.len() < 4 && seen.insert(found.start_utc) {
                d.dates.push(DigestLine {
                    email_id: m.id.clone(),
                    at: found.start_utc,
                    who: who(m),
                    mine: m.mine,
                    text: found.phrase,
                    due: None,
                    followed: None,
                });
            }
        }
    }
    d.dates.sort_by_key(|x| x.at);
    // People who joined after the first message.
    if let Some(first) = messages.first() {
        let mut known: HashSet<&str> = first.people.iter().map(|(_, e)| e.as_str()).collect();
        known.insert(first.from_email.as_str());
        for m in &messages[1..] {
            for (name, email) in m.people.iter().chain(std::iter::once(&(
                m.from_name.clone(),
                m.from_email.clone(),
            ))) {
                if own.contains(email) || !email.contains('@') {
                    continue;
                }
                if !known.contains(email.as_str()) && !d.joined.iter().any(|p| &p.email == email) {
                    d.joined.push(DigestPerson {
                        name: name.clone(),
                        email: email.clone(),
                        at: m.at,
                    });
                }
            }
            for (_, e) in &m.people {
                known.insert(e.as_str());
            }
        }
    }
    // Newest message first; a message's questions in reading order.
    d.questions.sort_by_key(|q| std::cmp::Reverse(q.at));
    d
}

#[cfg(test)]
mod tests {
    use super::*;

    fn msg(
        id: &str,
        at: i64,
        from: &str,
        mine: bool,
        people: &[&str],
        text: &str,
    ) -> DigestMessage {
        DigestMessage {
            id: id.into(),
            at,
            from_name: None,
            from_email: from.into(),
            people: people.iter().map(|p| (None, (*p).to_owned())).collect(),
            mine,
            text: Some(text.into()),
        }
    }

    #[test]
    fn open_questions_promises_and_newcomers() {
        let own: HashSet<String> = ["me@x.be".to_owned()].into();
        let t0 = 1_795_000_000;
        let messages = vec![
            msg(
                "1",
                t0,
                "eva@n.example",
                false,
                &["me@x.be"],
                "Can you send the quote? I'll check with Frank.",
            ),
            msg(
                "2",
                t0 + 3600,
                "me@x.be",
                true,
                &["eva@n.example"],
                "I will send it tomorrow.",
            ),
            msg(
                "3",
                t0 + 7200,
                "eva@n.example",
                false,
                &["me@x.be", "frank@n.example"],
                "Thanks! Could you also add the support hours?\n\n> Can you send the quote?",
            ),
        ];
        let d = digest(&messages, &own, t0);
        // Only the question after your last message is open.
        assert_eq!(d.questions.len(), 1);
        assert_eq!(d.questions[0].text, "Could you also add the support hours?");
        assert_eq!(d.promises.len(), 2);
        let eva = d.promises.iter().find(|p| !p.mine).unwrap();
        assert_eq!(eva.followed, Some(t0 + 7200));
        let mine = d.promises.iter().find(|p| p.mine).unwrap();
        assert_eq!(mine.followed, None);
        assert_eq!(d.joined.len(), 1);
        assert_eq!(d.joined[0].email, "frank@n.example");
    }
}
