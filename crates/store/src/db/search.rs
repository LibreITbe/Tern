//! Offline search over the cache: FTS5 for text, SQL for the structured
//! filters, one row per conversation (the newest matching email).

use rusqlite::{ToSql, params};
use tern_core::{EmailSummary, SearchQuery};

use super::{Result, Store, from_json, json};

/// FTS5 string literal: double quotes doubled.
fn quote(term: &str) -> String {
    format!("\"{}\"", term.replace('"', "\"\""))
}

/// The MATCH expression for the text parts of a query, or None if it has none.
/// Every term must match; the last word of each term matches as a prefix.
pub fn fts_match(q: &SearchQuery) -> Option<String> {
    fts_expr(q, true)
}

/// Matches only as part of a word: the prefix match minus the whole-word one
/// ("contact" finds "Contactformulier" but not "contact"). What a server search
/// by whole words misses, e.g. in compound words.
pub fn fts_word_parts(q: &SearchQuery) -> Option<String> {
    Some(format!(
        "({}) NOT ({})",
        fts_expr(q, true)?,
        fts_expr(q, false)?
    ))
}

/// Only the plain words of a query (no from:/to:/subject:), as prefixes: what
/// can match inside an attachment.
pub(crate) fn fts_text_terms(q: &SearchQuery) -> Option<String> {
    let only = SearchQuery {
        text: q.text.clone(),
        ..Default::default()
    };
    fts_expr(&only, true)
}

/// The column parts of a query (from:/to:/subject:), which must match the email
/// itself even when its words matched in an attachment.
fn fts_column_terms(q: &SearchQuery) -> Option<String> {
    let only = SearchQuery {
        from: q.from.clone(),
        to: q.to.clone(),
        subject: q.subject.clone(),
        ..Default::default()
    };
    fts_expr(&only, true)
}

fn fts_expr(q: &SearchQuery, prefix: bool) -> Option<String> {
    let mut parts = Vec::new();
    let mut add = |column: Option<&str>, term: &str| {
        let term = term.trim();
        if term.is_empty() {
            return;
        }
        let phrase = format!("{}{}", quote(term), if prefix { "*" } else { "" });
        parts.push(match column {
            Some(c) => format!("{c} : {phrase}"),
            None => phrase,
        });
    };
    q.text.iter().for_each(|t| add(None, t));
    q.from.iter().for_each(|t| add(Some("sender"), t));
    q.to.iter().for_each(|t| add(Some("recipients"), t));
    q.subject.iter().for_each(|t| add(Some("subject"), t));
    (!parts.is_empty()).then(|| parts.join(" AND "))
}

impl Store {
    /// Full text of a cached body, for searching message contents offline.
    pub fn set_body_text(&self, account: &str, email_id: &str, text: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE email_fts SET body = ?3
             WHERE rowid = (SELECT rowid FROM email WHERE account = ?1 AND id = ?2)",
            params![account, email_id, text],
        )?;
        Ok(())
    }

    /// Search the cache. Returns (page, total matching conversations).
    pub fn search(
        &self,
        account: &str,
        q: &SearchQuery,
        mailbox: Option<&str>,
        offset: u32,
        limit: u32,
    ) -> Result<(Vec<EmailSummary>, u32)> {
        let inside = fts_text_terms(q).map(|t| (t, fts_column_terms(q)));
        self.search_with(account, q, (fts_match(q), inside), mailbox, offset, limit)
    }

    /// Conversations in the cache whose text matches only as part of a word
    /// (`fts_word_parts`); none for a query without words.
    pub fn search_word_parts(
        &self,
        account: &str,
        q: &SearchQuery,
        mailbox: Option<&str>,
        offset: u32,
        limit: u32,
    ) -> Result<(Vec<EmailSummary>, u32)> {
        match fts_word_parts(q) {
            Some(m) => self.search_with(account, q, (Some(m), None), mailbox, offset, limit),
            None => Ok((Vec::new(), 0)),
        }
    }

    fn search_with(
        &self,
        account: &str,
        q: &SearchQuery,
        // The MATCH for the email itself, and for matching inside attachments
        // too: (plain words, column parts).
        (fts, inside): (Option<String>, Option<(String, Option<String>)>),
        mailbox: Option<&str>,
        offset: u32,
        limit: u32,
    ) -> Result<(Vec<EmailSummary>, u32)> {
        let mut conditions = vec!["e.account = ?1".to_owned()];
        let mut args: Vec<Box<dyn ToSql>> = vec![Box::new(account.to_owned())];
        let arg = |v: Box<dyn ToSql>, args: &mut Vec<Box<dyn ToSql>>| {
            args.push(v);
            format!("?{}", args.len())
        };
        let from = match (fts, inside) {
            (Some(m), Some((words, columns))) => {
                let pm = arg(Box::new(m), &mut args);
                let pw = arg(Box::new(words), &mut args);
                let also = match columns {
                    Some(c) => {
                        let pc = arg(Box::new(c), &mut args);
                        format!(
                            " AND e.rowid IN (SELECT rowid FROM email_fts WHERE email_fts MATCH {pc})"
                        )
                    }
                    None => String::new(),
                };
                conditions.push(format!(
                    "(e.rowid IN (SELECT rowid FROM email_fts WHERE email_fts MATCH {pm})
                      OR (e.id IN (SELECT email_id FROM attachment_fts
                                   WHERE attachment_fts MATCH {pw} AND account = ?1){also}))"
                ));
                "email e"
            }
            (Some(m), None) => {
                let p = arg(Box::new(m), &mut args);
                conditions.push(format!("email_fts MATCH {p}"));
                "email_fts JOIN email e ON e.rowid = email_fts.rowid"
            }
            (None, _) => "email e",
        };
        if let Some(seen) = q.seen {
            conditions.push(format!("e.seen = {}", seen as i32));
        }
        if q.flagged {
            conditions.push("e.flagged = 1".into());
        }
        if !q.any_from.is_empty() {
            let parts: Vec<String> = q
                .any_from
                .iter()
                .map(|a| {
                    let p = arg(Box::new(a.to_lowercase()), &mut args);
                    format!("instr(lower(e.sender), {p}) > 0")
                })
                .collect();
            conditions.push(format!("({})", parts.join(" OR ")));
        }
        if !q.any_party.is_empty() {
            let parts: Vec<String> = q
                .any_party
                .iter()
                .map(|a| {
                    let p = arg(Box::new(a.to_lowercase()), &mut args);
                    format!("instr(lower(e.sender || e.recipients), {p}) > 0")
                })
                .collect();
            conditions.push(format!("({})", parts.join(" OR ")));
        }
        for label in &q.labels {
            let p = arg(Box::new(json(label)), &mut args);
            conditions.push(format!("instr(e.labels, {p}) > 0"));
        }
        if q.has_attachment {
            conditions.push("e.has_attachment = 1".into());
        }
        if let Some(before) = q.before {
            let p = arg(Box::new(before), &mut args);
            conditions.push(format!("e.received_at < {p}"));
        }
        if let Some(after) = q.after {
            let p = arg(Box::new(after), &mut args);
            conditions.push(format!("e.received_at >= {p}"));
        }
        if let Some(mb) = mailbox {
            let p = arg(Box::new(mb.to_owned()), &mut args);
            conditions.push(format!(
                "EXISTS (SELECT 1 FROM email_mailbox m
                         WHERE m.account = e.account AND m.email_id = e.id AND m.mailbox_id = {p})"
            ));
        }
        let hits = format!(
            "WITH hits AS (
                SELECT e.id, e.thread_id, e.received_at,
                       ROW_NUMBER() OVER (PARTITION BY e.thread_id
                                          ORDER BY e.received_at DESC, e.id DESC) AS rn
                FROM {from} WHERE {}
             )",
            conditions.join(" AND ")
        );

        let total: u32 = self.conn.query_row(
            &format!("{hits} SELECT COUNT(*) FROM hits WHERE rn = 1"),
            rusqlite::params_from_iter(args.iter().map(|a| a.as_ref())),
            |r| r.get(0),
        )?;

        let lim = arg(Box::new(limit), &mut args);
        let off = arg(Box::new(offset), &mut args);
        let sql = format!(
            "{hits}
             SELECT e.id, e.thread_id, e.received_at, e.subject, e.preview, e.sender,
                    e.recipients, e.seen, e.flagged, e.answered, e.has_attachment,
                    COALESCE(t.size, 1),
                    (SELECT json_group_array(mailbox_id) FROM email_mailbox m
                      WHERE m.account = e.account AND m.email_id = e.id),
                    e.follow_up, e.follow_up_at
             FROM hits h
             JOIN email e ON e.account = ?1 AND e.id = h.id
             LEFT JOIN thread t ON t.account = ?1 AND t.id = h.thread_id
             WHERE h.rn = 1
             ORDER BY h.received_at DESC, h.id DESC
             LIMIT {lim} OFFSET {off}"
        );
        let mut stmt = self.conn.prepare(&sql)?;
        let rows = stmt.query_map(
            rusqlite::params_from_iter(args.iter().map(|a| a.as_ref())),
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, i64>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, String>(5)?,
                    r.get::<_, String>(6)?,
                    r.get::<_, bool>(7)?,
                    r.get::<_, bool>(8)?,
                    r.get::<_, bool>(9)?,
                    r.get::<_, bool>(10)?,
                    r.get::<_, u32>(11)?,
                    r.get::<_, String>(12)?,
                    r.get::<_, bool>(13)?,
                    r.get::<_, Option<i64>>(14)?,
                ))
            },
        )?;
        let mut out = Vec::new();
        for row in rows {
            let (
                id,
                thread_id,
                received_at,
                subject,
                preview,
                from,
                to,
                seen,
                flagged,
                answered,
                has_attachment,
                size,
                boxes,
                follow_up,
                follow_up_at,
            ) = row?;
            out.push(EmailSummary {
                id,
                thread_id,
                mailbox_ids: from_json(&boxes)?,
                from: from_json(&from)?,
                to: from_json(&to)?,
                subject,
                preview,
                received_at,
                seen,
                flagged,
                answered,
                has_attachment,
                thread_size: size,
                follow_up,
                follow_up_at,
                ..Default::default()
            });
        }
        Ok((out, total))
    }
}

/// One message of a conversation with its cached plain text (the digest).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ThreadText {
    pub id: String,
    pub at: i64,
    pub from: Vec<tern_core::Address>,
    pub recipients: Vec<tern_core::Address>,
    /// In a Sent-role folder.
    pub sent: bool,
    pub text: Option<String>,
}

impl Store {
    /// The cached messages of a conversation, oldest first (Drafts, Trash and Junk
    /// left out), with their body text when it's cached.
    pub fn thread_texts(&self, account: &str, thread_id: &str) -> Result<Vec<ThreadText>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.id, e.received_at, e.sender, e.recipients, f.body,
                    EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb ON sb.account = s.account AND sb.id = s.mailbox_id
                            WHERE s.account = e.account AND s.email_id = e.id AND sb.role = 'sent')
             FROM email e LEFT JOIN email_fts f ON f.rowid = e.rowid
             WHERE e.account = ?1 AND e.thread_id = ?2
               AND EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
                           WHERE m.account = e.account AND m.email_id = e.id
                             AND (b.role IS NULL OR b.role NOT IN ('drafts', 'trash', 'junk')))
             ORDER BY e.received_at",
        )?;
        let addresses =
            |s: String| -> Vec<tern_core::Address> { serde_json::from_str(&s).unwrap_or_default() };
        let rows = stmt.query_map(params![account, thread_id], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, Option<String>>(4)?,
                r.get::<_, bool>(5)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, at, sender, recipients, text, sent) = row?;
            out.push(ThreadText {
                id,
                at,
                from: addresses(sender),
                recipients: addresses(recipients),
                sent,
                text: text.filter(|t| !t.trim().is_empty()),
            });
        }
        Ok(out)
    }
}

impl Store {
    /// Inbox conversations of `accounts` with mail since `since` (Welcome back):
    /// (account, thread, the newest Inbox email, its category), newest first, ≤ `limit`.
    pub fn inbox_threads_since(
        &self,
        accounts: &[String],
        since: i64,
        limit: usize,
    ) -> Result<Vec<(String, String, EmailSummary)>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT e.account, e.thread_id, e.id, MAX(e.received_at) AS at
             FROM email e
             JOIN email_mailbox m ON m.account = e.account AND m.email_id = e.id
             JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id AND b.role = 'inbox'
             WHERE e.received_at >= ?1
             GROUP BY e.account, e.thread_id
             ORDER BY at DESC
             LIMIT ?2",
        )?;
        let rows: Vec<(String, String, String)> = stmt
            .query_map(params![since, limit as i64], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })?
            .collect::<std::result::Result<_, _>>()?;
        let mut out = Vec::new();
        for (account, thread, id) in rows {
            if !accounts.contains(&account) {
                continue;
            }
            if let Some(mut email) = super::queue::load_emails(&self.conn, &account, &[id])?.pop() {
                super::split::fill_split(&self.conn, &account, std::slice::from_mut(&mut email))?;
                out.push((account, thread, email));
            }
        }
        Ok(out)
    }
}
