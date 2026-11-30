//! Flock: everyone you mail with in a period, from the cache of the own accounts.
//! Per person: conversations in the period and in the period before it (to spot who
//! is drifting away), messages each way, first and last contact; plus who appears
//! together in conversations (the lines between people). Only people mail counts:
//! newsletters and notifications are left out, and so are your own addresses.

use std::collections::{HashMap, HashSet};

use rusqlite::params;
use serde::Serialize;
use tern_core::{Address, Space};

use super::{Result, Store};

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FlockPerson {
    pub email: String,
    pub name: Option<String>,
    /// Conversations with them in the period.
    pub conversations: u32,
    /// Conversations with them in the period of the same length before it.
    pub previous: u32,
    /// Messages from them / from you to them, in the period.
    pub received: u32,
    pub sent: u32,
    /// Newest contact up to the end of the period (unix seconds), also before it.
    pub last: i64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FlockLink {
    pub a: String,
    pub b: String,
    /// Conversations they're both in (in the period).
    pub weight: u32,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Flock {
    /// Most conversations first (at most `limit`), plus drifting people.
    pub people: Vec<FlockPerson>,
    /// Between listed people, strongest first (at most 300).
    pub links: Vec<FlockLink>,
}

/// One cached message: (account, thread, time, sender, recipients, category, sent by me).
pub(crate) type FlockMail = (
    String,
    String,
    i64,
    Vec<Address>,
    Vec<Address>,
    String,
    bool,
);

fn automated(email: &str) -> bool {
    let local = email.split('@').next().unwrap_or("");
    [
        "noreply",
        "no-reply",
        "donotreply",
        "do-not-reply",
        "mailer-daemon",
        "postmaster",
        "notifications",
        "bounce",
    ]
    .iter()
    .any(|w| local.contains(w))
}

/// Pure part: `mails` from `from - (until - from)` to `until`.
pub(crate) fn compute(
    mails: &[FlockMail],
    own: &HashSet<String>,
    from: i64,
    until: i64,
    limit: usize,
) -> Flock {
    #[derive(Default)]
    struct Tally {
        name: HashMap<String, u32>,
        now: HashSet<(String, String)>,
        before: HashSet<(String, String)>,
        received: u32,
        sent: u32,
        last: i64,
    }
    let mut people: HashMap<String, Tally> = HashMap::new();
    let mut threads: HashMap<(String, String), HashSet<String>> = HashMap::new();
    for (account, thread, at, from_addrs, to_addrs, category, mine) in mails {
        // Incoming mail counts only when it's from people (not newsletters, notifications).
        if !mine && category != "people" {
            continue;
        }
        let others: Vec<&Address> = from_addrs
            .iter()
            .chain(to_addrs)
            .filter(|a| {
                a.email.contains('@')
                    && !own.contains(&a.email.to_lowercase())
                    && !automated(&a.email.to_lowercase())
            })
            .collect();
        let key = (account.clone(), thread.clone());
        for a in &others {
            let email = a.email.to_lowercase();
            let t = people.entry(email.clone()).or_default();
            if let Some(n) = a
                .name
                .as_deref()
                .map(str::trim)
                .filter(|n| !n.is_empty() && !n.contains('@'))
            {
                *t.name.entry(n.to_owned()).or_default() += 1;
            }
            t.last = t.last.max(*at);
            if *at >= from {
                t.now.insert(key.clone());
                let from_them = from_addrs
                    .iter()
                    .any(|f| f.email.eq_ignore_ascii_case(&email));
                if *mine {
                    t.sent += 1;
                } else if from_them {
                    t.received += 1;
                }
                threads.entry(key.clone()).or_default().insert(email);
            } else {
                t.before.insert(key.clone());
            }
        }
    }
    let _ = until;
    let mut list: Vec<FlockPerson> = people
        .into_iter()
        .map(|(email, t)| FlockPerson {
            name: t
                .name
                .into_iter()
                .max_by(|a, b| a.1.cmp(&b.1).then(b.0.cmp(&a.0)))
                .map(|(n, _)| n),
            conversations: t.now.len() as u32,
            previous: t.before.len() as u32,
            received: t.received,
            sent: t.sent,
            last: t.last,
            email,
        })
        .filter(|p| p.conversations > 0 || p.previous >= 3)
        .collect();
    list.sort_by(|a, b| {
        b.conversations
            .cmp(&a.conversations)
            .then(b.last.cmp(&a.last))
            .then(a.email.cmp(&b.email))
    });
    // The top `limit` by conversations, plus up to 12 who drifted away (only before).
    let (mut active, drifting): (Vec<_>, Vec<_>) =
        list.into_iter().partition(|p| p.conversations > 0);
    active.truncate(limit);
    let mut drifting = drifting;
    drifting.sort_by(|a, b| b.previous.cmp(&a.previous).then(a.email.cmp(&b.email)));
    drifting.truncate(12);
    active.extend(drifting);

    let listed: HashSet<&str> = active.iter().map(|p| p.email.as_str()).collect();
    let mut pairs: HashMap<(String, String), u32> = HashMap::new();
    for members in threads.values() {
        // Big announcements say little about who works with whom.
        if members.len() < 2 || members.len() > 8 {
            continue;
        }
        let mut m: Vec<&String> = members
            .iter()
            .filter(|e| listed.contains(e.as_str()))
            .collect();
        m.sort();
        for i in 0..m.len() {
            for j in i + 1..m.len() {
                *pairs.entry((m[i].clone(), m[j].clone())).or_default() += 1;
            }
        }
    }
    let mut links: Vec<FlockLink> = pairs
        .into_iter()
        .map(|((a, b), weight)| FlockLink { a, b, weight })
        .collect();
    links.sort_by(|x, y| {
        y.weight
            .cmp(&x.weight)
            .then(x.a.cmp(&y.a))
            .then(x.b.cmp(&y.b))
    });
    links.truncate(300);
    Flock {
        people: active,
        links,
    }
}

fn addresses(json: &str) -> Vec<Address> {
    serde_json::from_str(json).unwrap_or_default()
}

impl Store {
    /// The flock of `accounts` for `from..=until` (unix seconds). With a space: only
    /// the conversations that involve its people (everyone in them is listed, so
    /// colleagues and others they bring along show up too).
    pub fn flock(
        &self,
        accounts: &[String],
        from: i64,
        until: i64,
        limit: usize,
        space: Option<&Space>,
    ) -> Result<Flock> {
        let before = from - (until - from).max(0);
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.account, e.thread_id, e.received_at, e.sender, e.recipients, e.category,
                    EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb ON sb.account = s.account AND sb.id = s.mailbox_id
                            WHERE s.account = e.account AND s.email_id = e.id AND sb.role = 'sent')
             FROM email e
             WHERE e.received_at >= ?1 AND e.received_at <= ?2
               AND EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
                           WHERE m.account = e.account AND m.email_id = e.id
                             AND (b.role IS NULL OR b.role NOT IN ('drafts', 'trash', 'junk')))
             ORDER BY e.received_at DESC
             LIMIT 40000",
        )?;
        let rows = stmt.query_map(params![before, until], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, String>(5)?,
                r.get::<_, bool>(6)?,
            ))
        })?;
        let mut mails = Vec::new();
        for row in rows {
            let (account, thread, at, sender, recipients, category, mine) = row?;
            if accounts.contains(&account) {
                mails.push((
                    account,
                    thread,
                    at,
                    addresses(&sender),
                    addresses(&recipients),
                    category,
                    mine,
                ));
            }
        }
        if let Some(space) = space {
            let involved: HashSet<(String, String)> = mails
                .iter()
                .filter(|m| m.3.iter().chain(&m.4).any(|a| space.matches(&a.email)))
                .map(|m| (m.0.clone(), m.1.clone()))
                .collect();
            mails.retain(|m| involved.contains(&(m.0.clone(), m.1.clone())));
        }
        let own: HashSet<String> = self
            .conn
            .prepare_cached("SELECT DISTINCT lower(json_extract(data, '$.email')) FROM identity")?
            .query_map([], |r| r.get::<_, Option<String>>(0))?
            .filter_map(|r| r.ok().flatten())
            .chain(
                self.accounts()?
                    .into_iter()
                    .map(|a| a.username.to_lowercase()),
            )
            .collect();
        Ok(compute(&mails, &own, from, until, limit))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn a(email: &str) -> Address {
        Address {
            name: None,
            email: email.into(),
        }
    }
    fn mail(
        thread: &str,
        at: i64,
        from: &str,
        to: &[&str],
        category: &str,
        mine: bool,
    ) -> FlockMail {
        (
            "acc".into(),
            thread.into(),
            at,
            vec![a(from)],
            to.iter().map(|t| a(t)).collect(),
            category.into(),
            mine,
        )
    }

    #[test]
    fn counts_links_and_drifting() {
        let own: HashSet<String> = ["me@x.be".to_owned()].into();
        let mails = vec![
            // Period 100..=200: eva twice (one thread with sara too), a newsletter, a no-reply.
            mail(
                "t1",
                150,
                "eva@n.example",
                &["me@x.be", "sara@n.example"],
                "people",
                false,
            ),
            mail(
                "t1",
                160,
                "me@x.be",
                &["eva@n.example", "sara@n.example"],
                "people",
                true,
            ),
            mail("t2", 170, "eva@n.example", &["me@x.be"], "people", false),
            mail(
                "t3",
                180,
                "news@shop.example",
                &["me@x.be"],
                "newsletters",
                false,
            ),
            mail(
                "t4",
                190,
                "noreply@bank.example",
                &["me@x.be"],
                "people",
                false,
            ),
            // Before (0..100): bob three times, not since.
            mail("t5", 10, "bob@old.example", &["me@x.be"], "people", false),
            mail("t6", 20, "bob@old.example", &["me@x.be"], "people", false),
            mail("t7", 30, "me@x.be", &["bob@old.example"], "people", true),
        ];
        let f = compute(&mails, &own, 100, 200, 10);
        let emails: Vec<&str> = f.people.iter().map(|p| p.email.as_str()).collect();
        assert_eq!(
            emails,
            ["eva@n.example", "sara@n.example", "bob@old.example"]
        );
        let eva = &f.people[0];
        assert_eq!(
            (eva.conversations, eva.received, eva.sent, eva.last),
            (2, 2, 1, 170)
        );
        let bob = &f.people[2];
        assert_eq!((bob.conversations, bob.previous), (0, 3));
        assert_eq!(
            f.links,
            [FlockLink {
                a: "eva@n.example".into(),
                b: "sara@n.example".into(),
                weight: 1
            }]
        );
    }
}
