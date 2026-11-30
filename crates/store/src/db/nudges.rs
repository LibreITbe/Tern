//! Nudges for Today: conversations from people that are still waiting for your
//! answer, and people who wrote several times this week without one. From the
//! cache only (nothing is asked from the server).
//!
//! "Waiting" = the conversation's newest message (outside Drafts, Trash and Junk)
//! is in an own account's Inbox, from a person (inbox tab People), not marked
//! answered, not muted or set aside as "reply later". A reply you sent lands in
//! Sent in the same conversation and is newer, so it ends the wait.

use std::collections::HashMap;

use rusqlite::params;
use serde::Serialize;
use tern_core::EmailSummary;

use super::{Result, Store};

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NudgeRow {
    pub account: String,
    #[serde(flatten)]
    pub email: EmailSummary,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FrequentSender {
    pub name: Option<String>,
    pub email: String,
    /// Waiting conversations' newest messages from them this week.
    pub count: u32,
    /// Their newest waiting conversation (to open).
    pub latest: NudgeRow,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Nudges {
    /// Waiting at least `min_days`, oldest first.
    pub waiting: Vec<NudgeRow>,
    /// Three or more waiting messages in the last 7 days, most first.
    pub frequent: Vec<FrequentSender>,
}

const DAY: i64 = 86_400;

impl Store {
    /// Conversations waiting for your answer (received within `max_days`, newest
    /// message from someone else) as (account, newest email).
    fn waiting_conversations(&self, now: i64, max_days: i64) -> Result<Vec<(String, String)>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT em.account, em.email_id
             FROM email_mailbox em
             JOIN mailbox b ON b.account = em.account AND b.id = em.mailbox_id AND b.role = 'inbox'
             JOIN email e ON e.account = em.account AND e.id = em.email_id
             WHERE em.received_at >= ?1 AND em.received_at <= ?2
               AND e.category = 'people' AND e.answered = 0
               AND instr(e.labels, '\"$replylater\"') = 0 AND instr(e.labels, '\"$muted\"') = 0
               -- Not something I sent myself (also in Sent).
               AND NOT EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb
                                 ON sb.account = s.account AND sb.id = s.mailbox_id AND sb.role = 'sent'
                               WHERE s.account = em.account AND s.email_id = em.email_id)
               -- Nothing newer in the conversation (a reply, or their next message).
               AND NOT EXISTS (SELECT 1 FROM email_mailbox o JOIN mailbox ob
                                 ON ob.account = o.account AND ob.id = o.mailbox_id
                               WHERE o.account = em.account AND o.thread_id = em.thread_id
                                 AND (ob.role IS NULL OR ob.role NOT IN ('drafts', 'trash', 'junk'))
                                 AND (o.received_at > em.received_at
                                      OR (o.received_at = em.received_at AND o.email_id > em.email_id)))
             GROUP BY em.account, em.thread_id
             ORDER BY em.received_at",
        )?;
        let rows = stmt.query_map(params![now - max_days * DAY, now], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?;
        Ok(rows.collect::<std::result::Result<_, _>>()?)
    }

    /// Today's nudges in `accounts` (own accounts: a shared team inbox isn't
    /// "yours" to answer alone): waiting at least `min_days` (and at most 30), and
    /// senders with three or more waiting messages in the last week.
    pub fn nudges(&self, accounts: &[String], now: i64, min_days: i64) -> Result<Nudges> {
        let found = self.waiting_conversations(now, 30)?;
        // Mail from any of your own addresses (another account of yours) isn't waiting on you.
        let own: Vec<String> = self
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
        let mut rows = Vec::with_capacity(found.len());
        for (account, id) in found.into_iter().filter(|(a, _)| accounts.contains(a)) {
            let Some(mut email) = super::queue::load_emails(&self.conn, &account, &[id])?.pop()
            else {
                continue;
            };
            if email
                .from
                .iter()
                .any(|a| own.contains(&a.email.to_lowercase()))
            {
                continue;
            }
            super::split::fill_split(&self.conn, &account, std::slice::from_mut(&mut email))?;
            rows.push(NudgeRow { account, email });
        }
        Ok(nudges_from(rows, now, min_days))
    }
}

/// Pure part (rows oldest first).
fn nudges_from(rows: Vec<NudgeRow>, now: i64, min_days: i64) -> Nudges {
    let waiting = rows
        .iter()
        .filter(|r| r.email.received_at <= now - min_days * DAY)
        .cloned()
        .collect();
    let mut by_sender: HashMap<String, FrequentSender> = HashMap::new();
    for r in rows.iter().filter(|r| r.email.received_at > now - 7 * DAY) {
        let Some(from) = r.email.from.first() else {
            continue;
        };
        let key = from.email.to_lowercase();
        let entry = by_sender
            .entry(key.clone())
            .or_insert_with(|| FrequentSender {
                name: from.name.clone(),
                email: key,
                count: 0,
                latest: r.clone(),
            });
        entry.count += 1;
        if r.email.received_at >= entry.latest.email.received_at {
            entry.latest = r.clone();
        }
    }
    let mut frequent: Vec<_> = by_sender.into_values().filter(|f| f.count >= 3).collect();
    frequent.sort_by(|a, b| {
        b.count
            .cmp(&a.count)
            .then(b.latest.email.received_at.cmp(&a.latest.email.received_at))
    });
    Nudges { waiting, frequent }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tern_core::Address;

    fn row(id: &str, from: &str, at: i64) -> NudgeRow {
        NudgeRow {
            account: "a".into(),
            email: EmailSummary {
                id: id.into(),
                thread_id: format!("t{id}"),
                from: vec![Address {
                    name: None,
                    email: from.into(),
                }],
                received_at: at,
                ..Default::default()
            },
        }
    }

    #[test]
    fn waiting_needs_min_days_and_frequent_needs_three_this_week() {
        let now = 100 * DAY;
        let rows = vec![
            row("1", "carol@x", now - 10 * DAY),
            row("2", "lars@x", now - 3 * DAY),
            row("3", "Lars@x", now - 2 * DAY),
            row("4", "lars@x", now - DAY),
            row("5", "eva@x", now - 3600),
        ];
        let n = nudges_from(rows, now, 2);
        assert_eq!(
            n.waiting
                .iter()
                .map(|r| r.email.id.as_str())
                .collect::<Vec<_>>(),
            ["1", "2", "3"]
        );
        assert_eq!(n.frequent.len(), 1);
        assert_eq!(
            (n.frequent[0].email.as_str(), n.frequent[0].count),
            ("lars@x", 3)
        );
        assert_eq!(n.frequent[0].latest.email.id, "4");
    }
}
