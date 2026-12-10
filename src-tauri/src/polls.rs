//! Scheduling polls: the times offered in a message Tern sent (its
//! `X-Tern-Poll` header) and the answers in the replies of that conversation,
//! counted from the cache (`tern_calendar::poll_votes` over each reply's own
//! text). The reader shows the tally and books the chosen time.

use serde::Serialize;
use tern_core::{Address, BodyPart, FullEmail};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PollTally {
    /// The message that asked.
    pub email_id: String,
    pub subject: String,
    pub options: Vec<PollRow>,
    /// Asked (To/Cc of the poll), no answer recognised yet.
    pub waiting: Vec<Address>,
    /// Replied, but Tern couldn't tell which times they meant.
    pub unclear: Vec<Address>,
    /// How many people replied.
    pub answers: usize,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PollRow {
    pub start: i64,
    pub end: i64,
    pub yes: Vec<Address>,
}

fn text_of(e: &FullEmail) -> String {
    e.body
        .iter()
        .map(|p| match p {
            BodyPart::Html(h) => tern_render::html_to_text(h),
            BodyPart::Text(t) => t.clone(),
            BodyPart::Image { .. } => String::new(),
        })
        .collect::<Vec<_>>()
        .join("\n")
}

/// Count the answers: each person's latest reply after the poll counts.
pub(crate) fn tally(poll: &FullEmail, replies: &[FullEmail], own: &[String]) -> Option<PollTally> {
    let options = tern_calendar::decode_poll(poll.poll.as_deref()?)?;
    let mut rows: Vec<PollRow> = options
        .iter()
        .map(|o| PollRow {
            start: o.start,
            end: o.end,
            yes: Vec::new(),
        })
        .collect();
    let mut later: Vec<&FullEmail> = replies
        .iter()
        .filter(|e| e.id != poll.id && e.received_at >= poll.received_at)
        .collect();
    later.sort_by_key(|e| std::cmp::Reverse(e.received_at));
    let mut answered: Vec<String> = Vec::new();
    let mut unclear: Vec<Address> = Vec::new();
    for e in later {
        let Some(from) = e.from.first() else { continue };
        let who = from.email.to_lowercase();
        if own.contains(&who) || answered.contains(&who) {
            continue;
        }
        answered.push(who);
        match tern_calendar::poll_votes(&text_of(e), rows.len()) {
            Some(picks) => {
                for n in picks {
                    rows[n - 1].yes.push(from.clone());
                }
            }
            None => unclear.push(from.clone()),
        }
    }
    let mut waiting: Vec<Address> = Vec::new();
    for a in poll.to.iter().chain(&poll.cc) {
        let e = a.email.to_lowercase();
        if !own.contains(&e)
            && !answered.contains(&e)
            && !waiting.iter().any(|w| w.email.eq_ignore_ascii_case(&e))
        {
            waiting.push(a.clone());
        }
    }
    Some(PollTally {
        email_id: poll.id.clone(),
        subject: poll.subject.clone(),
        options: rows,
        waiting,
        unclear,
        answers: answered.len(),
    })
}

/// The poll in a conversation (the newest one Tern sent there), from the cache.
pub async fn poll_results(
    svc: &AccountService,
    account: &str,
    thread_id: &str,
) -> Result<Option<PollTally>, CommandError> {
    let own = crate::calendar::own_addresses(svc, account).await?;
    let (k, t) = (account.to_owned(), thread_id.to_owned());
    let bodies: Vec<FullEmail> = with_db(svc.db(), move |s| {
        let mut out = Vec::new();
        for e in s.emails_for_threads(&k, std::slice::from_ref(&t), None)? {
            if let Some(b) = s.body(&k, &e.id)? {
                out.push(b);
            }
        }
        Ok(out)
    })
    .await?;
    let poll = bodies
        .iter()
        .filter(|e| e.poll.is_some())
        .max_by_key(|e| e.received_at);
    Ok(poll.and_then(|p| tally(p, &bodies, &own)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn addr(email: &str) -> Address {
        Address {
            name: None,
            email: email.into(),
        }
    }

    fn mail(id: &str, from: &str, at: i64, text: &str) -> FullEmail {
        let mut e: FullEmail = serde_json::from_value(serde_json::json!({
            "id": id, "threadId": "t", "from": [], "to": [], "cc": [], "replyTo": [],
            "subject": "Meeting", "preview": "", "receivedAt": at, "sentAt": null,
            "seen": true, "flagged": false, "body": [], "inlineParts": [], "attachments": [],
            "truncated": false
        }))
        .expect("minimal FullEmail");
        e.from = vec![addr(from)];
        e.body = vec![BodyPart::Text(text.into())];
        e
    }

    #[test]
    fn latest_answer_per_person_counts() {
        let mut poll = mail("p", "me@x.test", 100, "Which suits you?");
        poll.poll = Some("v1 1800000000-1800003600,1800090000-1800093600".into());
        poll.to = vec![addr("bob@x.test"), addr("carol@x.test"), addr("dan@x.test")];
        let replies = vec![
            poll.clone(),
            mail("b1", "bob@x.test", 110, "1 works"),
            mail("b2", "Bob@x.test", 120, "Sorry, only 2 now"),
            mail("c", "carol@x.test", 130, "Both are fine"),
            mail("d0", "dan@x.test", 90, "2"), // before the poll: not an answer
            mail("m", "me@x.test", 140, "1"),  // my own message
        ];
        let t = tally(&poll, &replies, &["me@x.test".into()]).unwrap();
        let yes = |i: usize| {
            t.options[i]
                .yes
                .iter()
                .map(|a| a.email.as_str())
                .collect::<Vec<_>>()
        };
        assert_eq!(yes(0), ["carol@x.test"]);
        assert_eq!(yes(1), ["carol@x.test", "Bob@x.test"]); // newest answer first
        assert_eq!(
            t.waiting
                .iter()
                .map(|a| a.email.as_str())
                .collect::<Vec<_>>(),
            ["dan@x.test"]
        );
        assert!(t.unclear.is_empty());
    }
}
