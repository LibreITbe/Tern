//! Smart inbox split in the cache: each email's tab (`email.category`) and
//! its list's unsubscribe info (`email.unsubscribe`), per-tab counts, and the
//! rule that mail from contacts and people written to is always `people`.

use std::collections::HashSet;

use rusqlite::{Connection, OptionalExtension, Transaction, params};
use serde::Serialize;
use tern_core::{EmailSummary, MailCategory, Unsubscribe};

use super::{Result, Store, UnifiedView, from_json, json};

/// Conversations (or emails) per inbox tab: (all, unread) each.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CategoryCounts {
    pub all: TabCount,
    pub people: TabCount,
    pub newsletters: TabCount,
    pub notifications: TabCount,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TabCount {
    pub total: u32,
    pub unread: u32,
}

impl CategoryCounts {
    pub fn get(&self, category: Option<MailCategory>) -> TabCount {
        match category {
            None => self.all,
            Some(MailCategory::People) => self.people,
            Some(MailCategory::Newsletters) => self.newsletters,
            Some(MailCategory::Notifications) => self.notifications,
        }
    }
}

/// Lower-cased addresses whose mail is always `people`: contacts and people
/// written to (any account), own identities, recipients of this account's
/// cached Sent mail.
pub(super) fn known_addresses(tx: &Connection, account: &str) -> Result<HashSet<String>> {
    let mut out = HashSet::new();
    let mut stmt = tx.prepare_cached("SELECT addresses FROM contact WHERE deleted = 0")?;
    for row in stmt.query_map([], |r| r.get::<_, String>(0))? {
        out.extend(row?.split_whitespace().map(str::to_lowercase));
    }
    let mut stmt = tx.prepare_cached(
        "SELECT address FROM recipient
         UNION SELECT lower(json_extract(data, '$.email')) FROM identity
         UNION SELECT lower(json_extract(r.value, '$.email'))
               FROM email e
               JOIN email_mailbox m ON m.account = e.account AND m.email_id = e.id
               JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id AND b.role = 'sent',
                    json_each(e.recipients) r
               WHERE e.account = ?1",
    )?;
    for row in stmt.query_map([account], |r| r.get::<_, Option<String>>(0))? {
        if let Some(a) = row? {
            out.insert(a);
        }
    }
    Ok(out)
}

/// Write the email's tab and unsubscribe info (after its row was upserted).
/// `known` caches [`known_addresses`] for the transaction.
pub(super) fn store_category(
    tx: &Transaction<'_>,
    account: &str,
    e: &EmailSummary,
    known: &mut Option<HashSet<String>>,
) -> Result<()> {
    let mut category = e.category;
    if category != MailCategory::People
        && let Some(sender) = e.from.first()
    {
        if known.is_none() {
            *known = Some(known_addresses(tx, account)?);
        }
        if known
            .as_ref()
            .is_some_and(|k| k.contains(&sender.email.trim().to_lowercase()))
        {
            category = MailCategory::People;
        }
    }
    tx.execute(
        "UPDATE email SET category = ?3, unsubscribe = ?4, labels = ?5 WHERE account = ?1 AND id = ?2",
        params![
            account,
            e.id,
            category.as_str(),
            e.unsubscribe.as_ref().map(json),
            json(&e.labels)
        ],
    )?;
    Ok(())
}

/// Fill `category` / `unsubscribe` of rows read from the cache.
pub(super) fn fill_split(
    conn: &Connection,
    account: &str,
    rows: &mut [EmailSummary],
) -> Result<()> {
    let mut stmt = conn.prepare_cached(
        "SELECT category, unsubscribe, labels, brand FROM email WHERE account = ?1 AND id = ?2",
    )?;
    for e in rows {
        let found = stmt
            .query_row(params![account, e.id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, Option<String>>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, Option<String>>(3)?,
                ))
            })
            .optional()?;
        if let Some((category, unsubscribe, labels, brand)) = found {
            e.brand = brand;
            e.category = MailCategory::parse(&category);
            e.unsubscribe = unsubscribe.as_deref().map(from_json).transpose()?;
            e.labels = from_json(&labels).unwrap_or_default();
        }
        e.code = tern_core::one_time_code(&e.subject, &e.preview);
    }
    Ok(())
}

/// Per-tab counts over a source of (account, email_id, thread_id, received_at).
fn counts(
    conn: &Connection,
    source: &str,
    args: &[&dyn rusqlite::ToSql],
    threaded: bool,
) -> Result<CategoryCounts> {
    let n = args.len() + 1;
    let sql = format!(
        "WITH src AS ({source}),
         ranked AS (
            SELECT e.category, e.seen,
                   ROW_NUMBER() OVER (PARTITION BY s.account, s.thread_id
                                      ORDER BY s.received_at DESC, s.email_id DESC) AS rn,
                   MIN(e.seen) OVER (PARTITION BY s.account, s.thread_id) AS all_seen
            FROM src s JOIN email e ON e.account = s.account AND e.id = s.email_id
         )
         SELECT category, COUNT(*),
                SUM(CASE WHEN ?{n} THEN all_seen = 0 ELSE seen = 0 END)
         FROM ranked WHERE rn = 1 OR ?{n} = 0 GROUP BY category"
    );
    let mut params: Vec<&dyn rusqlite::ToSql> = args.to_vec();
    params.push(&threaded);
    let mut stmt = conn.prepare_cached(&sql)?;
    let rows = stmt.query_map(params.as_slice(), |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, u32>(1)?,
            r.get::<_, Option<u32>>(2)?.unwrap_or(0),
        ))
    })?;
    let mut out = CategoryCounts::default();
    for row in rows {
        let (category, total, unread) = row?;
        let tab = match MailCategory::parse(&category) {
            MailCategory::People => &mut out.people,
            MailCategory::Newsletters => &mut out.newsletters,
            MailCategory::Notifications => &mut out.notifications,
        };
        tab.total += total;
        tab.unread += unread;
        out.all.total += total;
        out.all.unread += unread;
    }
    Ok(out)
}

impl Store {
    /// Cached conversations (or emails) of the mailbox per tab, with unread
    /// counts (a conversation is unread when any of its emails here is).
    pub fn category_counts(
        &self,
        account: &str,
        mailbox_id: &str,
        threaded: bool,
    ) -> Result<CategoryCounts> {
        counts(
            &self.conn,
            "SELECT account, email_id, thread_id, received_at FROM email_mailbox
             WHERE account = ?1 AND mailbox_id = ?2",
            &[&account, &mailbox_id],
            threaded,
        )
    }

    /// [`Store::category_counts`] over every account's inbox.
    pub fn unified_category_counts(&self, threaded: bool) -> Result<CategoryCounts> {
        counts(&self.conn, UnifiedView::Inboxes.source(), &[], threaded)
    }

    /// How to leave the list an email came from, if its headers said.
    pub fn unsubscribe_info(&self, account: &str, email_id: &str) -> Result<Option<Unsubscribe>> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT unsubscribe FROM email WHERE account = ?1 AND id = ?2",
                params![account, email_id],
                |r| r.get(0),
            )
            .optional()?
            .flatten();
        raw.as_deref().map(from_json).transpose()
    }

    /// Mail from these addresses counts as `people` from now on (a contact
    /// was added, or they were written to).
    pub fn mark_people(&self, addresses: &[String]) -> Result<()> {
        let mut stmt = self.conn.prepare_cached(
            "UPDATE email SET category = 'people'
             WHERE category != 'people' AND lower(json_extract(sender, '$[0].email')) = ?1",
        )?;
        for a in addresses {
            let a = a.trim().to_lowercase();
            if !a.is_empty() {
                stmt.execute([a])?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use tern_core::{Address, Mailbox};

    use super::*;

    const A: &str = "alice@mail.example";

    fn inbox() -> Mailbox {
        Mailbox {
            id: "inbox".into(),
            name: "Inbox".into(),
            parent_id: None,
            role: Some("inbox".into()),
            sort_order: 0,
            total_emails: 0,
            unread_emails: 0,
            total_threads: 0,
            unread_threads: 0,
            rights: None,
        }
    }

    fn mail(id: &str, thread: &str, at: i64, from: &str, category: MailCategory) -> EmailSummary {
        EmailSummary {
            id: id.into(),
            thread_id: thread.into(),
            mailbox_ids: vec!["inbox".into()],
            from: vec![Address {
                name: None,
                email: from.into(),
            }],
            received_at: at,
            seen: true,
            category,
            ..Default::default()
        }
    }

    fn ids(rows: &[EmailSummary]) -> Vec<&str> {
        rows.iter().map(|e| e.id.as_str()).collect()
    }

    #[test]
    fn lists_filter_by_the_newest_email_of_each_conversation() {
        let mut s = Store::open_in_memory().unwrap();
        s.replace_mailboxes(A, &[inbox()], "m1").unwrap();
        let unsub = Unsubscribe {
            urls: vec!["https://news.example/u".into()],
            one_click: true,
        };
        let mut news = mail(
            "n1",
            "tn",
            30,
            "news@shop.example",
            MailCategory::Newsletters,
        );
        news.unsubscribe = Some(unsub.clone());
        news.seen = false;
        let emails = [
            mail("p1", "tp", 10, "anna@x.example", MailCategory::People),
            news,
            mail(
                "b1",
                "tb",
                20,
                "noreply@bank.example",
                MailCategory::Notifications,
            ),
            // A conversation that started as a newsletter but whose newest mail is a person's.
            mail("m1", "tm", 5, "list@x.example", MailCategory::Newsletters),
            mail("m2", "tm", 40, "bob@x.example", MailCategory::People),
        ];
        s.apply_email_changes(A, &emails, &[], Some("e1")).unwrap();

        let page = |c| s.list_page_in(A, "inbox", 0, 50, true, c).unwrap();
        assert_eq!(ids(&page(None)), ["m2", "n1", "b1", "p1"]);
        assert_eq!(ids(&page(Some(MailCategory::People))), ["m2", "p1"]);
        assert_eq!(ids(&page(Some(MailCategory::Newsletters))), ["n1"]);
        assert_eq!(ids(&page(Some(MailCategory::Notifications))), ["b1"]);
        // Every email on its own: the old list mail counts as a newsletter.
        let flat = s
            .list_page_in(A, "inbox", 0, 50, false, Some(MailCategory::Newsletters))
            .unwrap();
        assert_eq!(ids(&flat), ["n1", "m1"]);

        let row = &page(Some(MailCategory::Newsletters))[0];
        assert_eq!(row.category, MailCategory::Newsletters);
        assert_eq!(row.unsubscribe.as_ref(), Some(&unsub));
        assert_eq!(s.unsubscribe_info(A, "n1").unwrap(), Some(unsub));
        assert_eq!(s.unsubscribe_info(A, "p1").unwrap(), None);

        let counts = s.category_counts(A, "inbox", true).unwrap();
        assert_eq!(
            counts.all,
            TabCount {
                total: 4,
                unread: 1
            }
        );
        assert_eq!(
            counts.people,
            TabCount {
                total: 2,
                unread: 0
            }
        );
        assert_eq!(
            counts.newsletters,
            TabCount {
                total: 1,
                unread: 1
            }
        );
        assert_eq!(counts.notifications.total, 1);
        assert_eq!(s.unified_category_counts(true).unwrap(), counts);

        let unified = s
            .unified_page_in(
                UnifiedView::Inboxes,
                0,
                50,
                true,
                Some(MailCategory::Notifications),
            )
            .unwrap();
        assert_eq!(unified.len(), 1);
        assert_eq!((unified[0].0.as_str(), unified[0].1.id.as_str()), (A, "b1"));
    }

    #[test]
    fn known_people_stay_in_people() {
        let mut s = Store::open_in_memory().unwrap();
        s.replace_mailboxes(A, &[inbox()], "m1").unwrap();
        s.record_recipients(
            A,
            &[Address {
                name: None,
                email: "Friend@Lists.example".into(),
            }],
            1,
        )
        .unwrap();
        let emails = [
            mail(
                "f1",
                "tf",
                10,
                "friend@lists.example",
                MailCategory::Newsletters,
            ),
            mail(
                "x1",
                "tx",
                20,
                "noreply@x.example",
                MailCategory::Notifications,
            ),
        ];
        s.apply_email_changes(A, &emails, &[], None).unwrap();
        let people = s
            .list_page_in(A, "inbox", 0, 50, true, Some(MailCategory::People))
            .unwrap();
        assert_eq!(ids(&people), ["f1"]);

        // Writing to someone later moves their earlier mail too.
        s.record_recipients(
            A,
            &[Address {
                name: None,
                email: "noreply@x.example".into(),
            }],
            2,
        )
        .unwrap();
        let people = s
            .list_page_in(A, "inbox", 0, 50, true, Some(MailCategory::People))
            .unwrap();
        assert_eq!(ids(&people), ["x1", "f1"]);
    }
}
