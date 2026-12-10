//! Views across all accounts ("All inboxes", "Unread", "Flagged"), built from
//! the cache. Rows carry their account key so actions go to the right account.

use rusqlite::params;
use tern_core::{Address, EmailSummary};

use super::{Result, Store, from_json};

/// A list spanning every account.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum UnifiedView {
    /// Every account's inbox, one row per conversation.
    Inboxes,
    /// Conversations in an inbox with unread mail (the row is the newest unread email).
    Unread,
    /// Flagged emails anywhere except Trash and Junk, one row per conversation.
    Flagged,
}

/// The rows of a view, before paging: (account, email id, thread id, date).
/// One per (account, thread), the newest matching email.
const INBOXES: &str = "
    SELECT em.account, em.email_id, em.thread_id, em.received_at
    FROM email_mailbox em
    JOIN mailbox b ON b.account = em.account AND b.id = em.mailbox_id AND b.role = 'inbox'";

const UNREAD: &str = "
    SELECT em.account, em.email_id, em.thread_id, em.received_at
    FROM email_mailbox em
    JOIN mailbox b ON b.account = em.account AND b.id = em.mailbox_id AND b.role = 'inbox'
    JOIN email e ON e.account = em.account AND e.id = em.email_id AND e.seen = 0";

const FLAGGED: &str = "
    SELECT e.account, e.id AS email_id, e.thread_id, e.received_at
    FROM email e
    WHERE e.flagged = 1
      AND NOT EXISTS (SELECT 1 FROM email_mailbox m
                      JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
                      WHERE m.account = e.account AND m.email_id = e.id
                        AND b.role IN ('trash', 'junk'))";

impl UnifiedView {
    pub(super) fn source(self) -> &'static str {
        match self {
            Self::Inboxes => INBOXES,
            Self::Unread => UNREAD,
            Self::Flagged => FLAGGED,
        }
    }
}

impl Store {
    /// One page of a cross-account view, newest first, as (account key, row).
    pub fn unified_page(
        &self,
        view: UnifiedView,
        offset: u32,
        limit: u32,
        threaded: bool,
    ) -> Result<Vec<(String, EmailSummary)>> {
        self.unified_page_in(view, offset, limit, threaded, None)
    }

    /// [`Store::unified_page`] limited to one inbox tab (the tab of each
    /// conversation's newest email in the view).
    pub fn unified_page_in(
        &self,
        view: UnifiedView,
        offset: u32,
        limit: u32,
        threaded: bool,
        category: Option<tern_core::MailCategory>,
    ) -> Result<Vec<(String, EmailSummary)>> {
        let sql = format!(
            "WITH src AS ({src}),
             ranked AS (
                SELECT s.account, s.email_id, s.thread_id, s.received_at,
                       ROW_NUMBER() OVER (PARTITION BY s.account, s.thread_id
                                          ORDER BY s.received_at DESC, s.email_id DESC) AS rn,
                       MAX(instr(COALESCE(x.labels, ''), '\"$tern-pinned\"') > 0)
                           OVER (PARTITION BY s.account, s.thread_id) AS pinned
                FROM src s
                LEFT JOIN email x ON x.account = s.account AND x.id = s.email_id
             )
             SELECT r.account, e.id, e.thread_id, e.received_at, e.subject, e.preview, e.sender,
                    e.recipients, e.seen, e.flagged, e.answered, e.has_attachment,
                    COALESCE(t.size, 1),
                    (SELECT json_group_array(mailbox_id) FROM email_mailbox m
                      WHERE m.account = r.account AND m.email_id = e.id),
                    e.follow_up, e.follow_up_at
             FROM ranked r
             JOIN email e ON e.account = r.account AND e.id = r.email_id
             LEFT JOIN thread t ON t.account = r.account AND t.id = r.thread_id
             WHERE (r.rn = 1 OR ?3 = 0) AND (?4 IS NULL OR e.category = ?4)
             ORDER BY r.pinned DESC, r.received_at DESC, r.account, r.email_id DESC
             LIMIT ?1 OFFSET ?2",
            src = view.source()
        );
        let mut stmt = self.conn.prepare_cached(&sql)?;
        let category = category.map(tern_core::MailCategory::as_str);
        let rows = stmt.query_map(params![limit, offset, threaded, category], |r| {
            Ok((
                r.get::<_, String>(0)?,
                RawSummary {
                    id: r.get(1)?,
                    thread_id: r.get(2)?,
                    received_at: r.get(3)?,
                    subject: r.get(4)?,
                    preview: r.get(5)?,
                    from: r.get(6)?,
                    to: r.get(7)?,
                    seen: r.get(8)?,
                    flagged: r.get(9)?,
                    answered: r.get(10)?,
                    has_attachment: r.get(11)?,
                    size: r.get(12)?,
                    boxes: r.get(13)?,
                    follow_up: r.get(14)?,
                    follow_up_at: r.get(15)?,
                },
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (account, raw) = row?;
            let mut email = raw.into_summary()?;
            super::split::fill_split(&self.conn, &account, std::slice::from_mut(&mut email))?;
            out.push((account, email));
        }
        Ok(out)
    }

    /// Conversations (or emails) in the view that are cached.
    pub fn unified_count(&self, view: UnifiedView, threaded: bool) -> Result<u32> {
        let sql = if threaded {
            format!(
                "SELECT COUNT(*) FROM (SELECT DISTINCT account, thread_id FROM ({}))",
                view.source()
            )
        } else {
            format!("SELECT COUNT(*) FROM ({})", view.source())
        };
        Ok(self.conn.query_row(&sql, [], |r| r.get(0))?)
    }

    /// Each account's inbox id (accounts without a cached inbox are left out).
    pub fn inbox_ids(&self) -> Result<Vec<(String, String)>> {
        let mut stmt = self
            .conn
            .prepare_cached("SELECT account, id FROM mailbox WHERE role = 'inbox'")?;
        let rows = stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }
}

struct RawSummary {
    id: String,
    thread_id: String,
    received_at: i64,
    subject: String,
    preview: String,
    from: String,
    to: String,
    seen: bool,
    flagged: bool,
    answered: bool,
    has_attachment: bool,
    size: u32,
    boxes: String,
    follow_up: bool,
    follow_up_at: Option<i64>,
}

impl RawSummary {
    fn into_summary(self) -> Result<EmailSummary> {
        Ok(EmailSummary {
            id: self.id,
            thread_id: self.thread_id,
            mailbox_ids: from_json(&self.boxes)?,
            from: from_json::<Vec<Address>>(&self.from)?,
            to: from_json::<Vec<Address>>(&self.to)?,
            subject: self.subject,
            preview: self.preview,
            received_at: self.received_at,
            seen: self.seen,
            flagged: self.flagged,
            answered: self.answered,
            has_attachment: self.has_attachment,
            thread_size: self.size,
            follow_up: self.follow_up,
            follow_up_at: self.follow_up_at,
            ..Default::default()
        })
    }
}
