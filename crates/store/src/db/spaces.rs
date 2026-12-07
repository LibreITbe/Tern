//! Spaces (`tern_core::Space`): the conversations that involve a space's people,
//! and domain suggestions for new spaces. Cache only.

use std::collections::{HashMap, HashSet};

use rusqlite::params;
use serde::Serialize;
use tern_core::{Address, EmailSummary, SHARED_MAIL_DOMAINS, Space};

use super::{Result, Store};

/// Conversations with a space's people (newest message per conversation).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct SpaceMail {
    /// (account, newest email), newest first, at most the limit asked.
    pub threads: Vec<(String, EmailSummary)>,
    /// All matching conversations in the cache.
    pub total: u32,
    /// Matching conversations with mail this calendar year (since `year_start`).
    pub this_year: u32,
    /// Newest matching message (unix seconds).
    pub last: Option<i64>,
}

/// A domain you mail with a lot that has no space yet.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceSuggestion {
    pub domain: String,
    /// A display name from their mail ("Acme Corp", or a person's name).
    pub name: Option<String>,
    pub conversations: u32,
    pub people: u32,
}

/// Mail outside Drafts, Trash and Junk (a deleted conversation isn't the client's story).
const KEPT: &str = "EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
                     WHERE m.account = e.account AND m.email_id = e.id
                       AND (b.role IS NULL OR b.role NOT IN ('drafts', 'trash', 'junk')))";

fn addresses(json: &str) -> Vec<Address> {
    serde_json::from_str(json).unwrap_or_default()
}

impl Store {
    pub fn space_mail(
        &self,
        accounts: &[String],
        space: &Space,
        limit: usize,
        year_start: i64,
    ) -> Result<SpaceMail> {
        // A loose text match narrows it down; the addresses are checked exactly below.
        let patterns: Vec<String> = space
            .domains
            .iter()
            .chain(&space.addresses)
            .cloned()
            .collect();
        let mut out = SpaceMail::default();
        if patterns.is_empty() {
            return Ok(out);
        }
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT e.account, e.id, e.thread_id, e.received_at, e.sender, e.recipients
             FROM email e
             WHERE EXISTS (SELECT 1 FROM json_each(?1) p WHERE instr(lower(e.sender || e.recipients), p.value) > 0)
               AND {KEPT}
             ORDER BY e.received_at DESC
             LIMIT 20000"
        ))?;
        let patterns = serde_json::to_string(&patterns).unwrap_or_default();
        let rows = stmt.query_map(params![patterns], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, i64>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, String>(5)?,
            ))
        })?;
        let mut seen: HashSet<(String, String)> = HashSet::new();
        let mut newest: Vec<(String, String)> = Vec::new();
        for row in rows {
            let (account, id, thread, at, sender, recipients) = row?;
            if !accounts.contains(&account) {
                continue;
            }
            let involved = addresses(&sender)
                .iter()
                .chain(addresses(&recipients).iter())
                .any(|a| space.matches(&a.email));
            if !involved {
                continue;
            }
            if !seen.insert((account.clone(), thread)) {
                continue;
            }
            out.total += 1;
            out.last = Some(out.last.map_or(at, |l| l.max(at)));
            if at >= year_start {
                out.this_year += 1;
            }
            if newest.len() < limit {
                newest.push((account, id));
            }
        }
        for (account, id) in newest {
            if let Some(mut email) = super::queue::load_emails(&self.conn, &account, &[id])?.pop() {
                super::split::fill_split(&self.conn, &account, std::slice::from_mut(&mut email))?;
                out.threads.push((account, email));
            }
        }
        Ok(out)
    }

    /// Domains in your mail since `since` with at least three conversations, most
    /// first, leaving out shared mail providers, `skip` (your own domains, existing
    /// spaces) and automated senders.
    pub fn space_suggestions(
        &self,
        accounts: &[String],
        since: i64,
        skip: &[String],
    ) -> Result<Vec<SpaceSuggestion>> {
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT e.account, e.thread_id, e.sender, e.recipients, e.category
             FROM email e
             WHERE e.received_at >= ?1 AND {KEPT}
             ORDER BY e.received_at DESC
             LIMIT 20000"
        ))?;
        let rows = stmt.query_map(params![since], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
            ))
        })?;
        #[derive(Default)]
        struct Tally {
            threads: HashSet<(String, String)>,
            people: HashSet<String>,
            names: HashMap<String, u32>,
        }
        let mut by_domain: HashMap<String, Tally> = HashMap::new();
        for row in rows {
            let (account, thread, sender, recipients, category) = row?;
            // Newsletters and notifications don't make a client.
            if !accounts.contains(&account) || category != "people" {
                continue;
            }
            for a in addresses(&sender).into_iter().chain(addresses(&recipients)) {
                let email = a.email.to_lowercase();
                let Some((local, domain)) = email.rsplit_once('@') else {
                    continue;
                };
                if SHARED_MAIL_DOMAINS.contains(&domain)
                    || skip
                        .iter()
                        .any(|s| domain == s || domain.ends_with(&format!(".{s}")))
                    || local.contains("noreply")
                    || local.contains("no-reply")
                {
                    continue;
                }
                let t = by_domain.entry(domain.to_owned()).or_default();
                t.threads.insert((account.clone(), thread.clone()));
                t.people.insert(email.clone());
                if let Some(n) = a.name.filter(|n| !n.trim().is_empty() && !n.contains('@')) {
                    *t.names.entry(n.trim().to_owned()).or_default() += 1;
                }
            }
        }
        let mut out: Vec<SpaceSuggestion> = by_domain
            .into_iter()
            .filter(|(_, t)| t.threads.len() >= 3)
            .map(|(domain, t)| SpaceSuggestion {
                name: t
                    .names
                    .into_iter()
                    .max_by(|a, b| a.1.cmp(&b.1).then(b.0.cmp(&a.0)))
                    .map(|(n, _)| n),
                conversations: t.threads.len() as u32,
                people: t.people.len() as u32,
                domain,
            })
            .collect();
        out.sort_by(|a, b| {
            b.conversations
                .cmp(&a.conversations)
                .then(a.domain.cmp(&b.domain))
        });
        out.truncate(8);
        Ok(out)
    }
}

/// How the relationship with a space is going (the Pulse tab).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpacePulse {
    /// Messages with them per week, oldest first (`week_starts`).
    pub weeks: Vec<crate::WeekStat>,
    /// Conversations with mail in the last 91 days / the 91 days before.
    pub conversations_now: u32,
    pub conversations_before: u32,
    /// Median minutes from their message to your next one in the conversation
    /// (within 14 days), last 91 days / the 91 days before.
    pub you_reply: Option<u32>,
    pub you_reply_before: Option<u32>,
    /// The same from your message to their next one.
    pub they_reply: Option<u32>,
    pub they_reply_before: Option<u32>,
    /// Newest message with them (unix seconds).
    pub last: Option<i64>,
    /// When their messages came in, last 182 days (unix seconds, at most 2000):
    /// the UI counts them per local hour and weekday ("best time to reach them").
    pub theirs: Vec<i64>,
}

/// One message with a space: (account/thread, time, sent by me).
pub(crate) type PulseItem = (String, i64, bool);

fn median(mut v: Vec<i64>) -> Option<u32> {
    v.sort_unstable();
    (!v.is_empty()).then(|| (v[v.len() / 2] / 60) as u32)
}

/// Pure part of `space_pulse`.
pub(crate) fn pulse(items: &[PulseItem], week_starts: &[i64], now: i64) -> SpacePulse {
    const DAY: i64 = 86_400;
    const PERIOD: i64 = 91 * DAY;
    let mut out = SpacePulse {
        weeks: week_starts
            .iter()
            .map(|&start| crate::WeekStat {
                start,
                ..Default::default()
            })
            .collect(),
        last: items.iter().map(|i| i.1).max(),
        ..Default::default()
    };
    let mut threads_now: HashSet<&str> = HashSet::new();
    let mut threads_before: HashSet<&str> = HashSet::new();
    let mut by_thread: HashMap<&str, Vec<(i64, bool)>> = HashMap::new();
    for (thread, at, mine) in items {
        if let Some(w) = out.weeks.iter_mut().rev().find(|w| *at >= w.start)
            && *at < w.start + 7 * DAY
        {
            if *mine { w.sent += 1 } else { w.received += 1 }
        }
        if *at >= now - PERIOD {
            threads_now.insert(thread);
        } else if *at >= now - 2 * PERIOD {
            threads_before.insert(thread);
        }
        by_thread.entry(thread).or_default().push((*at, *mine));
    }
    out.conversations_now = threads_now.len() as u32;
    out.conversations_before = threads_before.len() as u32;
    // Each turn in a conversation: the first message of the other side after one
    // of yours (and the other way round) is an answer.
    let (mut you, mut you_before, mut they, mut they_before) = (vec![], vec![], vec![], vec![]);
    for list in by_thread.values_mut() {
        list.sort_unstable();
        let mut waiting: Option<(i64, bool)> = None;
        for &(at, mine) in list.iter() {
            match waiting {
                Some((since, side)) if side != mine => {
                    let delta = at - since;
                    if delta <= 14 * DAY {
                        let bucket = match (mine, at >= now - PERIOD) {
                            (true, true) => &mut you,
                            (true, false) => &mut you_before,
                            (false, true) => &mut they,
                            (false, false) => &mut they_before,
                        };
                        if at >= now - 2 * PERIOD {
                            bucket.push(delta);
                        }
                    }
                    waiting = Some((at, mine));
                }
                Some(_) => {}
                None => waiting = Some((at, mine)),
            }
        }
    }
    let mut theirs: Vec<i64> = items
        .iter()
        .filter(|(_, at, mine)| !mine && *at >= now - 182 * DAY)
        .map(|i| i.1)
        .collect();
    theirs.sort_unstable_by(|a, b| b.cmp(a));
    theirs.truncate(2000);
    out.theirs = theirs;
    out.you_reply = median(you);
    out.you_reply_before = median(you_before);
    out.they_reply = median(they);
    out.they_reply_before = median(they_before);
    out
}

impl Store {
    /// Messages with a space's people in the last `week_starts` weeks (at least
    /// 182 days), for the Pulse tab. Cache only, own accounts.
    pub fn space_pulse(
        &self,
        accounts: &[String],
        space: &Space,
        week_starts: &[i64],
        now: i64,
    ) -> Result<SpacePulse> {
        let since = week_starts
            .first()
            .copied()
            .unwrap_or(now)
            .min(now - 182 * 86_400);
        let patterns: Vec<String> = space
            .domains
            .iter()
            .chain(&space.addresses)
            .cloned()
            .collect();
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT e.account, e.thread_id, e.received_at, e.sender, e.recipients,
                    EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb ON sb.account = s.account AND sb.id = s.mailbox_id
                            WHERE s.account = e.account AND s.email_id = e.id AND sb.role = 'sent')
             FROM email e
             WHERE e.received_at >= ?2
               AND EXISTS (SELECT 1 FROM json_each(?1) p WHERE instr(lower(e.sender || e.recipients), p.value) > 0)
               AND {KEPT}
             LIMIT 20000"
        ))?;
        let patterns = serde_json::to_string(&patterns).unwrap_or_default();
        let rows = stmt.query_map(params![patterns, since], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, bool>(5)?,
            ))
        })?;
        let mut items: Vec<PulseItem> = Vec::new();
        for row in rows {
            let (account, thread, at, sender, recipients, mine) = row?;
            if !accounts.contains(&account) {
                continue;
            }
            // Theirs: sent by one of them; mine: sent to one of them.
            let involved = if mine {
                addresses(&recipients)
                    .iter()
                    .any(|a| space.matches(&a.email))
            } else {
                addresses(&sender).iter().any(|a| space.matches(&a.email))
            };
            if involved {
                items.push((format!("{account}/{thread}"), at, mine));
            }
        }
        Ok(pulse(&items, week_starts, now))
    }
}

/// A message with a space whose text is in the cache (opened or kept offline).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SpaceText {
    pub account: String,
    pub email_id: String,
    pub thread_id: String,
    pub subject: String,
    pub at: i64,
    pub mine: bool,
    pub from: Vec<Address>,
    pub text: String,
    /// The next message in the conversation from the same side (unix seconds).
    pub followed: Option<i64>,
}

impl Store {
    /// Messages since `since` whose body text is cached, newest first (at most 400):
    /// with a space, mine to its people and theirs; without, mine and People mail
    /// from others (not from `own` addresses). `followed` is filled in: the next
    /// message in the conversation from the same side (I wrote again / they did).
    pub fn promise_texts(
        &self,
        accounts: &[String],
        space: Option<&Space>,
        own: &HashSet<String>,
        since: i64,
    ) -> Result<Vec<SpaceText>> {
        let patterns: Vec<String> = space
            .map(|s| s.domains.iter().chain(&s.addresses).cloned().collect())
            .unwrap_or_default();
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT e.account, e.id, e.thread_id, e.subject, e.received_at, e.sender, e.recipients, f.body,
                    EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb ON sb.account = s.account AND sb.id = s.mailbox_id
                            WHERE s.account = e.account AND s.email_id = e.id AND sb.role = 'sent'),
                    e.category
             FROM email e JOIN email_fts f ON f.rowid = e.rowid
             WHERE e.received_at >= ?2 AND f.body IS NOT NULL AND f.body != ''
               AND (?1 = '[]' OR EXISTS (SELECT 1 FROM json_each(?1) p WHERE instr(lower(e.sender || e.recipients), p.value) > 0))
               AND {KEPT}
             ORDER BY e.received_at DESC
             LIMIT 3000"
        ))?;
        let patterns = serde_json::to_string(&patterns).unwrap_or_default();
        let rows = stmt.query_map(params![patterns, since], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, Option<String>>(3)?,
                r.get::<_, i64>(4)?,
                r.get::<_, String>(5)?,
                r.get::<_, String>(6)?,
                r.get::<_, String>(7)?,
                r.get::<_, bool>(8)?,
                r.get::<_, String>(9)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (
                account,
                email_id,
                thread_id,
                subject,
                at,
                sender,
                recipients,
                text,
                mine,
                category,
            ) = row?;
            if !accounts.contains(&account) {
                continue;
            }
            let from = addresses(&sender);
            let from_own = from.iter().any(|a| own.contains(&a.email.to_lowercase()));
            let involved = match space {
                Some(space) if mine => addresses(&recipients)
                    .iter()
                    .any(|a| space.matches(&a.email)),
                Some(space) => from.iter().any(|a| space.matches(&a.email)),
                None => mine || (category == "people" && !from_own && !from.is_empty()),
            };
            if involved {
                out.push(SpaceText {
                    account,
                    email_id,
                    thread_id,
                    subject: subject.unwrap_or_default(),
                    at,
                    mine,
                    from,
                    text,
                    followed: None,
                });
                if out.len() >= 400 {
                    break;
                }
            }
        }
        // The next message from the same side in each conversation.
        let mut later = self.conn.prepare_cached(&format!(
            "SELECT e.received_at, e.sender,
                    EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb ON sb.account = s.account AND sb.id = s.mailbox_id
                            WHERE s.account = e.account AND s.email_id = e.id AND sb.role = 'sent')
             FROM email e
             WHERE e.account = ?1 AND e.thread_id = ?2 AND e.received_at > ?3 AND {KEPT}
             ORDER BY e.received_at"
        ))?;
        for t in &mut out {
            let who = t.from.first().map(|a| a.email.to_lowercase());
            let rows = later.query_map(params![t.account, t.thread_id, t.at], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, bool>(2)?,
                ))
            })?;
            for row in rows {
                let (at, sender, mine) = row?;
                let same = if t.mine {
                    mine
                } else {
                    !mine
                        && addresses(&sender)
                            .iter()
                            .any(|a| Some(a.email.to_lowercase()) == who)
                };
                if same {
                    t.followed = Some(at);
                    break;
                }
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pulse_counts_weeks_and_turns() {
        let day = 86_400;
        let now = 400 * day;
        let weeks = vec![now - 14 * day, now - 7 * day];
        let items: Vec<PulseItem> = vec![
            // Now: they ask, I answer after 2 h, they answer me after 1 day.
            ("t1".into(), now - 6 * day, false),
            ("t1".into(), now - 6 * day + 7200, true),
            ("t1".into(), now - 5 * day + 7200, false),
            // Before: they ask, I answer after 3 days.
            ("t2".into(), now - 120 * day, false),
            ("t2".into(), now - 117 * day, true),
        ];
        let p = pulse(&items, &weeks, now);
        assert_eq!((p.weeks[1].received, p.weeks[1].sent), (2, 1));
        assert_eq!((p.conversations_now, p.conversations_before), (1, 1));
        assert_eq!(p.you_reply, Some(120));
        assert_eq!(p.they_reply, Some(1440));
        assert_eq!(p.you_reply_before, Some(3 * 1440));
        assert_eq!(p.last, Some(now - 5 * day + 7200));
    }
}
