//! Mail statistics (the Statistics module): computed from the cache only, so
//! nothing leaves the computer. The cache holds the newest pages of each folder,
//! so older history is incomplete; the UI says so.

use std::collections::HashMap;

use rusqlite::params;
use serde::Serialize;

use super::{Result, Store};

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WeekStat {
    /// Start of the week (unix seconds, Monday 00:00 local).
    pub start: i64,
    pub received: u32,
    pub sent: u32,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderCount {
    pub name: Option<String>,
    pub email: String,
    pub count: u32,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MailStats {
    /// Oldest first.
    pub weeks: Vec<WeekStat>,
    /// Received per hour of the day (local), last 90 days.
    pub hours: Vec<u32>,
    /// Received per weekday (Monday first), last 90 days.
    pub weekdays: Vec<u32>,
    pub top_senders: Vec<SenderCount>,
    pub received_30: u32,
    pub sent_30: u32,
    /// Median time (minutes) between a received message and your reply in the
    /// same conversation (within 14 days), last 90 days.
    pub reply_minutes: Option<u32>,
    pub replies: u32,
    /// Oldest message the cache holds (unix seconds).
    pub since: Option<i64>,
}

/// One cached message in Inbox or Sent: (thread, time, sent by me, sender).
type Item = (String, i64, bool, Option<(Option<String>, String)>);

/// Pure part: from items and week starts (each with `received_at`, newest
/// irrelevant), plus local hour/weekday of each received item.
pub fn compute(items: &[Item], local: &[(u32, u32)], week_starts: &[i64], now: i64) -> MailStats {
    let day = 86_400;
    let mut weeks: Vec<WeekStat> = week_starts
        .iter()
        .map(|&start| WeekStat {
            start,
            ..Default::default()
        })
        .collect();
    let mut hours = vec![0u32; 24];
    let mut weekdays = vec![0u32; 7];
    let mut senders: HashMap<String, (Option<String>, u32)> = HashMap::new();
    let (mut received_30, mut sent_30) = (0, 0);
    for (i, (_, at, sent, from)) in items.iter().enumerate() {
        if let Some(w) = weeks.iter_mut().rev().find(|w| *at >= w.start)
            && *at < w.start + 7 * day
        {
            if *sent { w.sent += 1 } else { w.received += 1 }
        }
        if *at >= now - 30 * day {
            if *sent {
                sent_30 += 1
            } else {
                received_30 += 1
            }
        }
        if !*sent && *at >= now - 90 * day {
            if let Some((h, wd)) = local.get(i) {
                hours[*h as usize % 24] += 1;
                weekdays[*wd as usize % 7] += 1;
            }
            if let Some((name, email)) = from {
                let e = senders.entry(email.clone()).or_insert((name.clone(), 0));
                e.1 += 1;
            }
        }
    }
    let mut top: Vec<SenderCount> = senders
        .into_iter()
        .map(|(email, (name, count))| SenderCount { name, email, count })
        .collect();
    top.sort_by(|a, b| b.count.cmp(&a.count).then(a.email.cmp(&b.email)));
    top.truncate(8);

    // Replies: for each message I sent, the latest received one before it in the
    // same conversation, within 14 days.
    let mut by_thread: HashMap<&str, Vec<(i64, bool)>> = HashMap::new();
    for (thread, at, sent, _) in items.iter().filter(|i| i.1 >= now - 90 * day) {
        by_thread
            .entry(thread.as_str())
            .or_default()
            .push((*at, *sent));
    }
    let mut deltas: Vec<i64> = Vec::new();
    for list in by_thread.values_mut() {
        list.sort_unstable();
        let mut last_received: Option<i64> = None;
        for &(at, sent) in list.iter() {
            if sent {
                if let Some(r) = last_received.take()
                    && at - r <= 14 * day
                {
                    deltas.push(at - r);
                }
            } else {
                last_received = Some(at);
            }
        }
    }
    deltas.sort_unstable();
    let reply_minutes = (!deltas.is_empty()).then(|| (deltas[deltas.len() / 2] / 60) as u32);
    MailStats {
        weeks,
        hours,
        weekdays,
        top_senders: top,
        received_30,
        sent_30,
        reply_minutes,
        replies: deltas.len() as u32,
        since: items.iter().map(|i| i.1).min(),
    }
}

impl Store {
    /// Statistics over every own account's Inbox and Sent (cached mail).
    /// `week_starts`: the last weeks' Monday 00:00 (local), oldest first.
    pub fn mail_stats(
        &self,
        accounts: &[String],
        week_starts: &[i64],
        now: i64,
    ) -> Result<MailStats> {
        let mut items: Vec<Item> = Vec::new();
        let mut local: Vec<(u32, u32)> = Vec::new();
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.thread_id, e.received_at, b.role = 'sent',
                    json_extract(e.sender, '$[0].name'), lower(json_extract(e.sender, '$[0].email')),
                    CAST(strftime('%H', e.received_at, 'unixepoch', 'localtime') AS INTEGER),
                    (CAST(strftime('%w', e.received_at, 'unixepoch', 'localtime') AS INTEGER) + 6) % 7
             FROM email_mailbox m
             JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
             JOIN email e ON e.account = m.account AND e.id = m.email_id
             WHERE m.account = ?1 AND b.role IN ('inbox', 'sent')
             GROUP BY e.id",
        )?;
        for account in accounts {
            let rows = stmt.query_map(params![account], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, bool>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, Option<String>>(4)?,
                    r.get::<_, u32>(5)?,
                    r.get::<_, u32>(6)?,
                ))
            })?;
            for row in rows {
                let (thread, at, sent, name, email, hour, weekday) = row?;
                items.push((
                    format!("{account}/{thread}"),
                    at,
                    sent,
                    email
                        .filter(|e| !e.is_empty())
                        .map(|e| (name.filter(|n| !n.trim().is_empty()), e)),
                ));
                local.push((hour, weekday));
            }
        }
        Ok(compute(&items, &local, week_starts, now))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn weeks_senders_and_reply_time() {
        let day = 86_400;
        let now = 100 * day;
        let weeks = vec![now - 14 * day, now - 7 * day];
        let from = |e: &str| Some((None, e.to_owned()));
        let items = vec![
            ("t1".to_owned(), now - 6 * day, false, from("carol@x")),
            ("t1".to_owned(), now - 6 * day + 3600, true, None),
            ("t2".to_owned(), now - 5 * day, false, from("carol@x")),
            ("t2".to_owned(), now - 5 * day + 7200, true, None),
            ("t3".to_owned(), now - 10 * day, false, from("bob@x")),
            ("t4".to_owned(), now - 40 * day, false, from("news@x")),
        ];
        let local = vec![(9, 0), (10, 0), (14, 1), (16, 1), (9, 3), (8, 4)];
        let s = compute(&items, &local, &weeks, now);
        assert_eq!(
            s.weeks,
            vec![
                WeekStat {
                    start: now - 14 * day,
                    received: 1,
                    sent: 0
                },
                WeekStat {
                    start: now - 7 * day,
                    received: 2,
                    sent: 2
                }
            ]
        );
        assert_eq!((s.received_30, s.sent_30), (3, 2));
        assert_eq!(
            s.top_senders[0],
            SenderCount {
                name: None,
                email: "carol@x".into(),
                count: 2
            }
        );
        assert_eq!((s.reply_minutes, s.replies), (Some(120), 2));
        assert_eq!(s.hours[9], 2);
        assert_eq!(s.weekdays[1], 1);
        assert_eq!(s.since, Some(now - 40 * day));
    }
}

/// One week's mail for Week in review (`Store::week_mail`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WeekMail {
    pub received: u32,
    /// Received in the People tab (not newsletters or notifications).
    pub received_people: u32,
    pub sent: u32,
    /// Median minutes to your reply this week, and over the twelve weeks before.
    pub reply_minutes: Option<u32>,
    pub usual_reply_minutes: Option<u32>,
    /// Your usual week: messages sent per week over the twelve weeks before.
    pub usual_sent: u32,
}

/// Pure part of `week_mail`: items are (thread, time, sent by me, category).
pub fn week_summary(items: &[(String, i64, bool, String)], from: i64, until: i64) -> WeekMail {
    let base_from = from - 84 * 86_400;
    let mut w = WeekMail::default();
    let mut base_sent = 0u32;
    let mut by_thread: HashMap<&str, Vec<(i64, bool)>> = HashMap::new();
    for (thread, at, sent, category) in items {
        if *at >= from && *at < until {
            if *sent {
                w.sent += 1;
            } else {
                w.received += 1;
                if category == "people" {
                    w.received_people += 1;
                }
            }
        } else if *at >= base_from && *at < from && *sent {
            base_sent += 1;
        }
        if *at >= base_from && *at < until {
            by_thread.entry(thread).or_default().push((*at, *sent));
        }
    }
    w.usual_sent = base_sent / 12;
    let (mut now, mut before) = (Vec::new(), Vec::new());
    for list in by_thread.values_mut() {
        list.sort_unstable();
        let mut last_received: Option<i64> = None;
        for &(at, sent) in list.iter() {
            if sent {
                if let Some(r) = last_received.take()
                    && at - r <= 14 * 86_400
                {
                    if at >= from {
                        now.push(at - r)
                    } else {
                        before.push(at - r)
                    }
                }
            } else {
                last_received = Some(at);
            }
        }
    }
    let median = |mut v: Vec<i64>| {
        v.sort_unstable();
        (!v.is_empty()).then(|| (v[v.len() / 2] / 60) as u32)
    };
    w.reply_minutes = median(now);
    w.usual_reply_minutes = median(before);
    w
}

impl Store {
    /// Inbox and Sent of `accounts` from `from` to `until`, compared with the twelve
    /// weeks before (cache only).
    pub fn week_mail(&self, accounts: &[String], from: i64, until: i64) -> Result<WeekMail> {
        let mut items = Vec::new();
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.thread_id, e.received_at, MAX(b.role = 'sent'), e.category
             FROM email_mailbox m
             JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
             JOIN email e ON e.account = m.account AND e.id = m.email_id
             WHERE m.account = ?1 AND b.role IN ('inbox', 'sent') AND e.received_at >= ?2 AND e.received_at < ?3
             GROUP BY e.id",
        )?;
        for account in accounts {
            let rows = stmt.query_map(params![account, from - 84 * 86_400, until], |r| {
                Ok((
                    format!("{account}/{}", r.get::<_, String>(0)?),
                    r.get::<_, i64>(1)?,
                    r.get::<_, bool>(2)?,
                    r.get::<_, String>(3)?,
                ))
            })?;
            for row in rows {
                items.push(row?);
            }
        }
        Ok(week_summary(&items, from, until))
    }
}

#[cfg(test)]
mod week_tests {
    use super::*;

    #[test]
    fn a_week_against_the_usual() {
        let day = 86_400;
        let from = 1000 * day;
        let until = from + 7 * day;
        let it = |t: &str, at: i64, sent: bool, c: &str| (t.to_owned(), at, sent, c.to_owned());
        let items = vec![
            // This week: two received (one newsletter), a reply after 1 h.
            it("a", from + day, false, "people"),
            it("a", from + day + 3600, true, "people"),
            it("n", from + 2 * day, false, "newsletters"),
            // Before: a reply after 4 h.
            it("b", from - 10 * day, false, "people"),
            it("b", from - 10 * day + 4 * 3600, true, "people"),
        ];
        let w = week_summary(&items, from, until);
        assert_eq!((w.received, w.received_people, w.sent), (2, 1, 1));
        assert_eq!(
            (w.reply_minutes, w.usual_reply_minutes),
            (Some(60), Some(240))
        );
        assert_eq!(w.usual_sent, 0);
    }
}
