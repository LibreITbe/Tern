//! The attachments view's cache: pages of `Email/query hasAttachment`
//! (newest first), searchable offline. The cached emails are always a prefix
//! of the server's list, so their count is where the next page starts.

use rusqlite::types::Value;
use rusqlite::{OptionalExtension, params, params_from_iter};
use tern_core::{AttachmentFilter, AttachmentItem};

use super::{Result, Store, from_json, json};

fn lower_sender(item: &AttachmentItem) -> String {
    item.from
        .as_ref()
        .map(|a| format!("{} {}", a.name.as_deref().unwrap_or_default(), a.email))
        .unwrap_or_default()
        .to_lowercase()
}

/// WHERE clause and parameters for a filter (over table alias `a`).
fn where_clause(filter: &AttachmentFilter) -> (String, Vec<Value>) {
    let mut sql = String::from(
        "WHERE NOT EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b
                             ON b.account = m.account AND b.id = m.mailbox_id
                           WHERE m.account = a.account AND m.email_id = a.email_id
                             AND b.role IN ('trash', 'junk'))",
    );
    let mut args: Vec<Value> = Vec::new();
    if !filter.accounts.is_empty() {
        let marks = vec!["?"; filter.accounts.len()].join(", ");
        sql.push_str(&format!(" AND a.account IN ({marks})"));
        args.extend(filter.accounts.iter().cloned().map(Value::Text));
    }
    // Words also match the attachment's own text (searching inside attachments).
    for term in &filter.text {
        sql.push_str(
            " AND (instr(a.search, ?) > 0
                   OR (a.account || '|' || a.email_id || '|' || json_extract(a.data, '$.blobId')) IN
                      (SELECT account || '|' || email_id || '|' || blob_id FROM attachment_fts
                       WHERE attachment_fts MATCH ?))",
        );
        args.push(Value::Text(term.to_lowercase()));
        args.push(Value::Text(format!("\"{}\"*", term.replace('"', "\"\""))));
    }
    for (column, terms) in [
        ("sender_search", &filter.from),
        ("subject_search", &filter.subject),
    ] {
        for term in terms {
            sql.push_str(&format!(" AND instr(a.{column}, ?) > 0"));
            args.push(Value::Text(term.to_lowercase()));
        }
    }
    if let Some(kind) = filter.kind {
        sql.push_str(" AND a.kind = ?");
        args.push(Value::Text(kind.as_str().to_owned()));
    }
    if let Some(before) = filter.before {
        sql.push_str(" AND a.received_at < ?");
        args.push(Value::Integer(before));
    }
    if let Some(after) = filter.after {
        sql.push_str(" AND a.received_at >= ?");
        args.push(Value::Integer(after));
    }
    (sql, args)
}

impl Store {
    /// How many of these email ids are already cached for the view.
    pub fn known_attachment_emails(&self, account: &str, ids: &[String]) -> Result<usize> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT 1 FROM attachment_email WHERE account = ?1 AND email_id = ?2",
        )?;
        let mut n = 0;
        for id in ids {
            if stmt
                .query_row(params![account, id], |_| Ok(()))
                .optional()?
                .is_some()
            {
                n += 1;
            }
        }
        Ok(n)
    }

    /// Emails cached for the view (= the server position of the next page).
    pub fn attachment_email_count(&self, account: &str) -> Result<u32> {
        Ok(self.conn.query_row(
            "SELECT COUNT(*) FROM attachment_email WHERE account = ?1",
            [account],
            |r| r.get(0),
        )?)
    }

    /// Has the whole server list been fetched?
    pub fn attachments_complete(&self, account: &str) -> Result<bool> {
        Ok(self
            .conn
            .query_row(
                "SELECT complete FROM attachment_scan WHERE account = ?1",
                [account],
                |r| r.get::<_, bool>(0),
            )
            .optional()?
            .unwrap_or(false))
    }

    /// Store one fetched page: `emails` are all its emails (id, received_at),
    /// `items` their attachments worth showing. Cached emails dated inside
    /// the page's range (and, for the first page, newer; for the last page,
    /// older) that the page doesn't hold have left the list (deleted, moved
    /// to Trash) and are dropped. `last`: the end of the server's list.
    pub fn put_attachment_page(
        &mut self,
        account: &str,
        emails: &[(String, i64)],
        items: &[AttachmentItem],
        first: bool,
        last: bool,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        let newest = emails.iter().map(|e| e.1).max();
        let oldest = emails.iter().map(|e| e.1).min();
        let hi = if first { None } else { newest };
        let lo = if last { None } else { oldest };
        // An empty page past the first says nothing about any range.
        if !emails.is_empty() || first {
            let ids: Vec<&str> = emails.iter().map(|e| e.0.as_str()).collect();
            let gone: Vec<String> = {
                let mut stmt = tx.prepare(
                    "SELECT email_id FROM attachment_email WHERE account = ?1
                       AND (?2 IS NULL OR received_at > ?2)
                       AND (?3 IS NULL OR received_at < ?3)",
                )?;
                stmt.query_map(params![account, lo, hi], |r| r.get::<_, String>(0))?
                    .filter(|r| r.as_ref().map_or(true, |id| !ids.contains(&id.as_str())))
                    .collect::<rusqlite::Result<_>>()?
            };
            for id in gone {
                for table in ["attachment", "attachment_email"] {
                    tx.execute(
                        &format!("DELETE FROM {table} WHERE account = ?1 AND email_id = ?2"),
                        params![account, id],
                    )?;
                }
            }
        }
        for (id, received_at) in emails {
            tx.execute(
                "INSERT INTO attachment_email (account, email_id, received_at) VALUES (?1, ?2, ?3)
                 ON CONFLICT (account, email_id) DO UPDATE SET received_at = excluded.received_at",
                params![account, id, received_at],
            )?;
            tx.execute(
                "DELETE FROM attachment WHERE account = ?1 AND email_id = ?2",
                params![account, id],
            )?;
        }
        for item in items {
            let sender = lower_sender(item);
            let subject = item.subject.to_lowercase();
            let search = format!(
                "{} {} {}",
                item.name.as_deref().unwrap_or_default().to_lowercase(),
                sender,
                subject
            );
            tx.execute(
                "INSERT OR REPLACE INTO attachment
                   (account, email_id, part_id, data, kind, received_at, search, sender_search, subject_search)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                params![
                    account,
                    item.email_id,
                    item.part_id,
                    json(item),
                    item.kind.as_str(),
                    item.received_at,
                    search,
                    sender,
                    subject
                ],
            )?;
        }
        if last {
            tx.execute(
                "INSERT INTO attachment_scan (account, complete) VALUES (?1, 1)
                 ON CONFLICT (account) DO UPDATE SET complete = 1",
                [account],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Forget the view's cache of an account (refetched from the top).
    pub fn clear_attachments(&mut self, account: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        for table in ["attachment", "attachment_email", "attachment_scan"] {
            tx.execute(
                &format!("DELETE FROM {table} WHERE account = ?1"),
                [account],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// A page of cached attachments matching `filter`, newest first, with
    /// their account. Mail the cache knows to be in Trash or Junk is left out.
    pub fn list_attachments(
        &self,
        filter: &AttachmentFilter,
        position: u32,
        limit: u32,
    ) -> Result<Vec<(String, AttachmentItem)>> {
        let (clause, mut args) = where_clause(filter);
        args.push(Value::Integer(limit as i64));
        args.push(Value::Integer(position as i64));
        let mut stmt = self.conn.prepare(&format!(
            "SELECT a.account, a.data FROM attachment a {clause}
             ORDER BY a.received_at DESC, a.account, a.email_id, a.part_id
             LIMIT ? OFFSET ?"
        ))?;
        let rows = stmt.query_map(params_from_iter(args), |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?;
        rows.map(|r| {
            let (account, data) = r?;
            Ok((account, from_json(&data)?))
        })
        .collect()
    }

    pub fn count_attachments(&self, filter: &AttachmentFilter) -> Result<u32> {
        let (clause, args) = where_clause(filter);
        Ok(self.conn.query_row(
            &format!("SELECT COUNT(*) FROM attachment a {clause}"),
            params_from_iter(args),
            |r| r.get(0),
        )?)
    }
}

#[cfg(test)]
mod tests {
    use tern_core::{Address, AttachmentFilter, AttachmentItem, AttachmentKind, Mailbox};

    use super::super::Store;

    fn item(email: &str, part: &str, name: &str, kind: AttachmentKind, at: i64) -> AttachmentItem {
        AttachmentItem {
            email_id: email.into(),
            thread_id: format!("t-{email}"),
            part_id: part.into(),
            blob_id: format!("b-{email}-{part}"),
            name: Some(name.into()),
            media_type: "application/octet-stream".into(),
            size: 1000,
            kind,
            from: Some(Address {
                name: Some(
                    if email.starts_with('c') {
                        "Carol Ünal"
                    } else {
                        "Bob"
                    }
                    .into(),
                ),
                email: format!("{}@example.org", &email[..1]),
            }),
            subject: format!("Subject of {email}"),
            received_at: at,
            mailbox_ids: vec!["inbox".into()],
        }
    }

    fn seeded() -> Store {
        let mut s = Store::open_in_memory().unwrap();
        let items = vec![
            item("c1", "1", "Invoice.PDF", AttachmentKind::Pdf, 300),
            item("c1", "2", "photo.png", AttachmentKind::Image, 300),
            item("b2", "1", "budget.xlsx", AttachmentKind::Spreadsheet, 200),
            item("b3", "1", "notes.docx", AttachmentKind::Document, 100),
        ];
        let emails = vec![
            ("c1".to_owned(), 300),
            ("b2".to_owned(), 200),
            ("logo-only".to_owned(), 150),
            ("b3".to_owned(), 100),
        ];
        s.put_attachment_page("acc", &emails, &items, true, false)
            .unwrap();
        s
    }

    fn names(s: &Store, f: &AttachmentFilter) -> Vec<String> {
        s.list_attachments(f, 0, 50)
            .unwrap()
            .into_iter()
            .map(|(_, i)| i.name.unwrap())
            .collect()
    }

    #[test]
    fn lists_newest_first_and_pages() {
        let s = seeded();
        let all = AttachmentFilter::default();
        assert_eq!(
            names(&s, &all),
            ["Invoice.PDF", "photo.png", "budget.xlsx", "notes.docx"]
        );
        assert_eq!(s.count_attachments(&all).unwrap(), 4);
        let page: Vec<_> = s
            .list_attachments(&all, 1, 2)
            .unwrap()
            .into_iter()
            .map(|(a, i)| (a, i.name.unwrap()))
            .collect();
        assert_eq!(
            page,
            [
                ("acc".to_owned(), "photo.png".to_owned()),
                ("acc".to_owned(), "budget.xlsx".to_owned())
            ]
        );
        // Every fetched email counts for the server position, also logo-only ones.
        assert_eq!(s.attachment_email_count("acc").unwrap(), 4);
        assert_eq!(
            s.known_attachment_emails("acc", &["b2".into(), "new".into()])
                .unwrap(),
            1
        );
        assert!(!s.attachments_complete("acc").unwrap());
    }

    #[test]
    fn searches_name_sender_subject_case_insensitively() {
        let s = seeded();
        let f = |q: &str| AttachmentFilter::from_search(q);
        assert_eq!(names(&s, &f("INVOICE")), ["Invoice.PDF"]);
        assert_eq!(names(&s, &f("ünal")), ["Invoice.PDF", "photo.png"]);
        assert_eq!(names(&s, &f("from:carol")), ["Invoice.PDF", "photo.png"]);
        assert_eq!(names(&s, &f("from:bob budget")), ["budget.xlsx"]);
        assert_eq!(names(&s, &f("subject:b3")), ["notes.docx"]);
        assert_eq!(names(&s, &f("from:nobody")), Vec::<String>::new());
        let mut by_kind = AttachmentFilter {
            kind: Some(AttachmentKind::Image),
            ..Default::default()
        };
        assert_eq!(names(&s, &by_kind), ["photo.png"]);
        by_kind.kind = Some(AttachmentKind::Spreadsheet);
        assert_eq!(s.count_attachments(&by_kind).unwrap(), 1);
        let other_account = AttachmentFilter {
            accounts: vec!["other".into()],
            ..Default::default()
        };
        assert_eq!(s.count_attachments(&other_account).unwrap(), 0);
    }

    #[test]
    fn refresh_drops_mail_that_left_the_list() {
        let mut s = seeded();
        // First page again: b2 is gone (deleted), a new email arrived.
        let emails = vec![
            ("new".to_owned(), 400),
            ("c1".to_owned(), 300),
            ("logo-only".to_owned(), 150),
        ];
        let items = vec![
            item("new", "1", "new.zip", AttachmentKind::Archive, 400),
            item("c1", "1", "Invoice.PDF", AttachmentKind::Pdf, 300),
        ];
        s.put_attachment_page("acc", &emails, &items, true, false)
            .unwrap();
        // b3 (older than the page) stays; c1's photo was re-listed without it.
        assert_eq!(
            names(&s, &AttachmentFilter::default()),
            ["new.zip", "Invoice.PDF", "notes.docx"]
        );
        // An empty last page only marks the end.
        s.put_attachment_page("acc", &[], &[], false, true).unwrap();
        assert!(s.attachments_complete("acc").unwrap());
        assert_eq!(
            s.count_attachments(&AttachmentFilter::default()).unwrap(),
            3
        );
        // A last page that holds c1 only: everything older is gone.
        let c1 = item("c1", "1", "Invoice.PDF", AttachmentKind::Pdf, 300);
        s.put_attachment_page("acc", &[("c1".to_owned(), 300)], &[c1], false, true)
            .unwrap();
        assert_eq!(
            names(&s, &AttachmentFilter::default()),
            ["new.zip", "Invoice.PDF"]
        );
        s.clear_attachments("acc").unwrap();
        assert_eq!(s.attachment_email_count("acc").unwrap(), 0);
        assert!(!s.attachments_complete("acc").unwrap());
    }

    #[test]
    fn hides_mail_known_to_be_in_trash() {
        let mut s = seeded();
        let trash = Mailbox {
            id: "trash".into(),
            name: "Trash".into(),
            parent_id: None,
            role: Some("trash".into()),
            sort_order: 0,
            total_emails: 0,
            unread_emails: 0,
            total_threads: 0,
            unread_threads: 0,
            rights: None,
        };
        s.replace_mailboxes("acc", &[trash], "s1").unwrap();
        s.conn
            .execute(
                "INSERT INTO email_mailbox (account, mailbox_id, email_id, thread_id, received_at)
                 VALUES ('acc', 'trash', 'b2', 't-b2', 200)",
                [],
            )
            .unwrap();
        assert_eq!(
            names(&s, &AttachmentFilter::default()),
            ["Invoice.PDF", "photo.png", "notes.docx"]
        );
    }

    #[test]
    fn words_inside_the_file_match_too() {
        let mut s = seeded();
        s.put_attachment_text(
            "acc",
            "b2",
            "b-b2-1",
            Some("budget.xlsx"),
            Some("IBAN BE71 0961 2345 6769"),
            "ok",
        )
        .unwrap();
        assert_eq!(
            names(&s, &AttachmentFilter::from_search("iban")),
            ["budget.xlsx"]
        );
        // Still also by name, sender and subject.
        assert_eq!(
            names(&s, &AttachmentFilter::from_search("notes")),
            ["notes.docx"]
        );
        assert!(names(&s, &AttachmentFilter::from_search("swift")).is_empty());
    }
}
