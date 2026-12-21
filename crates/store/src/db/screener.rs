//! The screener in the cache: who is waiting in the Screener folder (one row
//! per sender), and the "known people" the screener lets in without asking.

use std::collections::HashMap;

use rusqlite::params;
use serde::Serialize;
use tern_core::EmailSummary;

use super::queue::load_emails;
use super::{Result, Store, split};

/// A sender with mail waiting in the Screener folder.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ScreenedSender {
    /// Lower-cased address.
    pub address: String,
    pub name: Option<String>,
    /// Emails of theirs in the folder.
    pub count: u32,
    /// Their newest email there.
    pub latest: EmailSummary,
    /// Every email of theirs in the folder.
    pub email_ids: Vec<String>,
}

impl Store {
    /// Senders waiting in the Screener folder `mailbox_id`, newest first.
    pub fn screened_senders(&self, account: &str, mailbox_id: &str) -> Result<Vec<ScreenedSender>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.id, lower(coalesce(json_extract(e.sender, '$[0].email'), '')),
                    json_extract(e.sender, '$[0].name')
             FROM email_mailbox m JOIN email e ON e.account = m.account AND e.id = m.email_id
             WHERE m.account = ?1 AND m.mailbox_id = ?2
             ORDER BY m.received_at DESC, e.id",
        )?;
        let rows = stmt
            .query_map(params![account, mailbox_id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?,
                ))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut order: Vec<(String, Option<String>, Vec<String>)> = Vec::new();
        let mut at: HashMap<String, usize> = HashMap::new();
        for (id, address, name) in rows {
            match at.get(&address) {
                Some(&i) => order[i].2.push(id),
                None => {
                    at.insert(address.clone(), order.len());
                    order.push((address, name.filter(|n| !n.trim().is_empty()), vec![id]));
                }
            }
        }
        let mut out = Vec::with_capacity(order.len());
        for (address, name, email_ids) in order {
            let Some(latest) = load_emails(&self.conn, account, &email_ids[..1])?.pop() else {
                continue;
            };
            out.push(ScreenedSender {
                address,
                name,
                count: email_ids.len() as u32,
                latest,
                email_ids,
            });
        }
        Ok(out)
    }

    /// People the screener lets in without asking, most relevant first, at
    /// most `limit`: people written to (most used first), then contacts, own
    /// identities and recipients of cached Sent mail (the smart inbox's
    /// "known people").
    pub fn screener_known(&self, account: &str, limit: usize) -> Result<Vec<String>> {
        let mut known = split::known_addresses(&self.conn, account)?;
        let mut out = Vec::new();
        let mut stmt = self.conn.prepare_cached(
            "SELECT lower(address) FROM recipient GROUP BY lower(address)
             ORDER BY max(uses) DESC, max(last_used) DESC",
        )?;
        for a in stmt.query_map([], |r| r.get::<_, String>(0))? {
            let a = a?;
            if known.remove(&a) {
                out.push(a);
            }
        }
        let mut rest: Vec<String> = known.into_iter().filter(|a| !a.is_empty()).collect();
        rest.sort();
        out.extend(rest);
        out.truncate(limit);
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use tern_core::{Address, Mailbox};

    use super::*;

    fn mailbox(id: &str, role: Option<&str>) -> Mailbox {
        Mailbox {
            id: id.into(),
            name: id.into(),
            parent_id: None,
            role: role.map(Into::into),
            sort_order: 0,
            total_emails: 0,
            unread_emails: 0,
            total_threads: 0,
            unread_threads: 0,
            rights: None,
        }
    }

    fn email(id: &str, from: &str, at: i64, mailbox: &str) -> EmailSummary {
        EmailSummary {
            category: Default::default(),
            unsubscribe: None,
            labels: vec![],
            code: None,
            id: id.into(),
            thread_id: format!("t-{id}"),
            mailbox_ids: vec![mailbox.into()],
            from: vec![Address {
                name: Some(format!("Name {from}")),
                email: from.into(),
            }],
            to: vec![],
            subject: format!("subject {id}"),
            preview: String::new(),
            received_at: at,
            seen: false,
            flagged: false,
            answered: false,
            has_attachment: false,
            thread_size: 1,
            follow_up: false,
            follow_up_at: None,
            brand: None,
        }
    }

    #[test]
    fn senders_are_grouped_newest_first() {
        let mut s = Store::open_in_memory().unwrap();
        s.replace_mailboxes(
            "a",
            &[mailbox("scr", None), mailbox("inbox", Some("inbox"))],
            "m1",
        )
        .unwrap();
        s.apply_email_changes(
            "a",
            &[
                email("1", "Ann@x.example", 10, "scr"),
                email("2", "bob@y.example", 20, "scr"),
                email("3", "ann@x.example", 30, "scr"),
                email("4", "carl@z.example", 40, "inbox"),
            ],
            &[],
            Some("e1"),
        )
        .unwrap();
        let got = s.screened_senders("a", "scr").unwrap();
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].address, "ann@x.example");
        assert_eq!(got[0].count, 2);
        assert_eq!(got[0].latest.id, "3");
        assert_eq!(got[0].email_ids, vec!["3".to_owned(), "1".to_owned()]);
        assert_eq!(got[1].address, "bob@y.example");
        assert_eq!(got[1].latest.subject, "subject 2");
    }

    #[test]
    fn known_people_most_written_to_first() {
        let s = Store::open_in_memory().unwrap();
        let addr = |e: &str| Address {
            name: None,
            email: e.into(),
        };
        s.record_recipients("a", &[addr("once@x.example"), addr("Often@x.example")], 1)
            .unwrap();
        s.record_recipients("a", &[addr("often@x.example")], 2)
            .unwrap();
        let known = s.screener_known("a", 10).unwrap();
        assert_eq!(
            known,
            vec!["often@x.example".to_owned(), "once@x.example".to_owned()]
        );
        assert_eq!(s.screener_known("a", 1).unwrap().len(), 1);
    }
}
