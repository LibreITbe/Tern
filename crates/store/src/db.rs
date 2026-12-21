//! The SQLite cache: accounts, mailboxes, list data for emails, threads,
//! sync states, opened bodies, inline blobs and remote-content permissions.
//!
//! Every table is keyed by the local account key, so several accounts can
//! share one database later. Schema changes go through [`MIGRATIONS`]; the
//! applied version is SQLite's `user_version`.

use std::path::Path;

use rusqlite::{Connection, OptionalExtension, params};
use tern_core::{Account, Address, EmailSummary, FullEmail, MailCategory, Mailbox, Thread};

use crate::StoreError;

/// Each entry upgrades the schema by one version. Never edit a shipped entry;
/// append a new one.
const MIGRATIONS: &[&str] = &[
    // v1
    r#"
    CREATE TABLE account (
        key TEXT PRIMARY KEY,
        data TEXT NOT NULL
    );
    CREATE TABLE sync_state (
        account TEXT NOT NULL,
        kind TEXT NOT NULL,
        state TEXT NOT NULL,
        PRIMARY KEY (account, kind)
    );
    CREATE TABLE mailbox (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        name TEXT NOT NULL,
        parent_id TEXT,
        role TEXT,
        sort_order INTEGER NOT NULL,
        total_emails INTEGER NOT NULL,
        unread_emails INTEGER NOT NULL,
        total_threads INTEGER NOT NULL,
        unread_threads INTEGER NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE TABLE email (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        thread_id TEXT NOT NULL,
        received_at INTEGER NOT NULL,
        subject TEXT NOT NULL,
        preview TEXT NOT NULL,
        sender TEXT NOT NULL,      -- JSON [Address]
        recipients TEXT NOT NULL,  -- JSON [Address]
        seen INTEGER NOT NULL,
        flagged INTEGER NOT NULL,
        answered INTEGER NOT NULL,
        has_attachment INTEGER NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE INDEX email_by_thread ON email (account, thread_id);
    -- Denormalised so the collapsed list is one indexed query.
    CREATE TABLE email_mailbox (
        account TEXT NOT NULL,
        mailbox_id TEXT NOT NULL,
        email_id TEXT NOT NULL,
        thread_id TEXT NOT NULL,
        received_at INTEGER NOT NULL,
        PRIMARY KEY (account, mailbox_id, email_id)
    ) WITHOUT ROWID;
    CREATE INDEX email_mailbox_by_email ON email_mailbox (account, email_id);
    CREATE INDEX email_mailbox_by_date ON email_mailbox (account, mailbox_id, received_at DESC);
    CREATE TABLE thread (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        email_ids TEXT NOT NULL,   -- JSON [String]
        size INTEGER NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE TABLE body (
        account TEXT NOT NULL,
        email_id TEXT NOT NULL,
        data TEXT NOT NULL,        -- JSON FullEmail
        PRIMARY KEY (account, email_id)
    );
    CREATE TABLE blob (
        account TEXT NOT NULL,
        blob_id TEXT NOT NULL,
        mime_type TEXT NOT NULL,
        data BLOB NOT NULL,
        PRIMARY KEY (account, blob_id)
    );
    CREATE TABLE remote_allow (
        account TEXT NOT NULL,
        kind TEXT NOT NULL,        -- 'sender' (lower-cased address) | 'message' (email id)
        value TEXT NOT NULL,
        PRIMARY KEY (account, kind, value)
    );
    "#,
    // v2: offline operation queue (milestone 5)
    r#"
    CREATE TABLE op_queue (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        account TEXT NOT NULL,
        op TEXT NOT NULL,          -- JSON EmailOp
        snapshot TEXT NOT NULL,    -- JSON [EmailSummary] before the op was applied locally
        attempts INTEGER NOT NULL DEFAULT 0,
        last_error TEXT
    );
    CREATE INDEX op_queue_by_account ON op_queue (account, id);
    "#,
    // v3: where paging through a mailbox's server list continues
    r#"
    CREATE TABLE mailbox_page (
        account TEXT NOT NULL,
        mailbox_id TEXT NOT NULL,
        anchor TEXT NOT NULL,      -- last email id of the last fetched page
        fetched INTEGER NOT NULL,  -- list rows fetched so far
        PRIMARY KEY (account, mailbox_id)
    );
    "#,
    // v4: writing mail (milestone 6)
    r#"
    CREATE TABLE identity (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        data TEXT NOT NULL,        -- JSON Identity
        PRIMARY KEY (account, id)
    );
    CREATE TABLE draft (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        data TEXT NOT NULL,        -- JSON Draft
        dirty INTEGER NOT NULL,    -- changed since the last sync to the server
        PRIMARY KEY (account, id)
    );
    CREATE TABLE draft_attachment (
        account TEXT NOT NULL,
        draft_id TEXT NOT NULL,
        id TEXT NOT NULL,
        data BLOB NOT NULL,
        PRIMARY KEY (account, draft_id, id)
    );
    "#,
    // v5: offline full-text search (milestone 7). rowid = email.rowid; kept in
    // sync by triggers; `body` is filled when a message body is cached.
    r#"
    CREATE VIRTUAL TABLE email_fts USING fts5(
        subject, sender, recipients, preview, body,
        tokenize = 'unicode61 remove_diacritics 2'
    );
    CREATE TRIGGER email_fts_insert AFTER INSERT ON email BEGIN
        INSERT INTO email_fts (rowid, subject, sender, recipients, preview, body)
        VALUES (
            new.rowid, new.subject,
            (SELECT group_concat(coalesce(json_extract(value, '$.name'), '') || ' ' || json_extract(value, '$.email'), ' ')
               FROM json_each(new.sender)),
            (SELECT group_concat(coalesce(json_extract(value, '$.name'), '') || ' ' || json_extract(value, '$.email'), ' ')
               FROM json_each(new.recipients)),
            new.preview, ''
        );
    END;
    CREATE TRIGGER email_fts_update AFTER UPDATE OF subject, sender, recipients, preview ON email BEGIN
        UPDATE email_fts SET
            subject = new.subject,
            sender = (SELECT group_concat(coalesce(json_extract(value, '$.name'), '') || ' ' || json_extract(value, '$.email'), ' ')
                        FROM json_each(new.sender)),
            recipients = (SELECT group_concat(coalesce(json_extract(value, '$.name'), '') || ' ' || json_extract(value, '$.email'), ' ')
                            FROM json_each(new.recipients)),
            preview = new.preview
        WHERE rowid = new.rowid;
    END;
    CREATE TRIGGER email_fts_delete AFTER DELETE ON email BEGIN
        DELETE FROM email_fts WHERE rowid = old.rowid;
    END;
    INSERT INTO email_fts (rowid, subject, sender, recipients, preview, body)
    SELECT rowid, subject,
        (SELECT group_concat(coalesce(json_extract(value, '$.name'), '') || ' ' || json_extract(value, '$.email'), ' ')
           FROM json_each(sender)),
        (SELECT group_concat(coalesce(json_extract(value, '$.name'), '') || ' ' || json_extract(value, '$.email'), ' ')
           FROM json_each(recipients)),
        preview, ''
    FROM email;
    "#,
    // v6: preferences and locally edited signatures
    r#"
    CREATE TABLE setting (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL
    );
    ALTER TABLE identity ADD COLUMN dirty INTEGER NOT NULL DEFAULT 0;
    "#,
    // v7: several accounts: sidebar order and colour
    r#"
    ALTER TABLE account ADD COLUMN position INTEGER NOT NULL DEFAULT 0;
    ALTER TABLE account ADD COLUMN color TEXT NOT NULL DEFAULT '';
    UPDATE account SET position = rowid;
    "#,
    // v8: contacts (milestone 11). `card` is the server's JSContact JSON
    // (NULL until a new contact is created there), `pending` an edit not yet
    // on the server (tern_core::Contact JSON).
    r#"
    CREATE TABLE address_book (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        data TEXT NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE TABLE contact (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        card TEXT,
        pending TEXT,
        deleted INTEGER NOT NULL DEFAULT 0,
        sort_name TEXT NOT NULL,
        addresses TEXT NOT NULL,   -- ' a@b c@d ' (lower case) for lookups
        PRIMARY KEY (account, id)
    );
    CREATE INDEX contact_by_name ON contact (account, sort_name);
    -- People written to from this device (recipient suggestions).
    CREATE TABLE recipient (
        account TEXT NOT NULL,
        address TEXT NOT NULL,
        name TEXT,
        uses INTEGER NOT NULL,
        last_used INTEGER NOT NULL,
        PRIMARY KEY (account, address)
    );
    "#,
    // v9: file storage listing (milestone 15); contents are downloaded on demand.
    r#"
    CREATE TABLE file_node (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        parent_id TEXT,
        data TEXT NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE INDEX file_node_by_parent ON file_node (account, parent_id);
    "#,
    // v10: calendars. Events are the server's JSCalendar JSON; instances are
    // computed on demand (tern-calendar). `alert_fired`: reminders already shown.
    r#"
    CREATE TABLE calendar (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        data TEXT NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE TABLE event (
        account TEXT NOT NULL,
        id TEXT NOT NULL,
        uid TEXT NOT NULL,
        data TEXT NOT NULL,
        PRIMARY KEY (account, id)
    );
    CREATE INDEX event_by_uid ON event (account, uid);
    CREATE TABLE alert_fired (
        account TEXT NOT NULL,
        key TEXT NOT NULL,
        fired_at INTEGER NOT NULL,
        PRIMARY KEY (account, key)
    );
    "#,
    // v11: folder rights (`myRights`, JSON MailboxRights). Forgetting the
    // mailbox state refetches every folder once, so the rights get filled in.
    r#"
    ALTER TABLE mailbox ADD COLUMN rights TEXT;
    DELETE FROM sync_state WHERE kind = 'Mailbox';
    "#,
    // v12: the mail server's logo as the account's icon (`data_url` NULL: none).
    r#"
    CREATE TABLE account_logo (
        account TEXT PRIMARY KEY,
        data_url TEXT,
        checked_at INTEGER NOT NULL
    );
    "#,
    // v13: Gravatar answers (opt-in), keyed by the address hash; `data` NULL:
    // Gravatar has no picture (404).
    r#"
    CREATE TABLE gravatar (
        hash TEXT PRIMARY KEY,
        fetched_at INTEGER NOT NULL,
        mime TEXT,
        data BLOB
    );
    "#,
    // follow-up reminders: `$followup` (came back unanswered) and the time of a
    // pending `$followup-<time>`. Emails cached earlier are refreshed by the
    // next Email/changes that touches them (keywords are new, so none are lost).
    r#"
    ALTER TABLE email ADD COLUMN follow_up INTEGER NOT NULL DEFAULT 0;
    ALTER TABLE email ADD COLUMN follow_up_at INTEGER;
    CREATE INDEX email_follow_up_due ON email (account, follow_up_at)
        WHERE follow_up_at IS NOT NULL;
    "#,
    // smart inbox split: the email's tab ('people' | 'newsletters' |
    // 'notifications', see tern_core::classify) and how to leave its list
    // (JSON tern_core::Unsubscribe). Emails cached earlier stay 'people' until
    // they are fetched again.
    r#"
    ALTER TABLE email ADD COLUMN category TEXT NOT NULL DEFAULT 'people';
    ALTER TABLE email ADD COLUMN unsubscribe TEXT;
    "#,
    // attachments view: `Email/query hasAttachment` results, newest first.
    // `attachment_email` holds every email fetched (also those whose parts
    // were all inline logos): its count is the position on the server's list.
    // `search` / `sender_search` are lower-cased for case-insensitive search.
    r#"
    CREATE TABLE attachment_email (
        account TEXT NOT NULL,
        email_id TEXT NOT NULL,
        received_at INTEGER NOT NULL,
        PRIMARY KEY (account, email_id)
    );
    CREATE TABLE attachment (
        account TEXT NOT NULL,
        email_id TEXT NOT NULL,
        part_id TEXT NOT NULL,
        data TEXT NOT NULL,        -- JSON tern_core::AttachmentItem
        kind TEXT NOT NULL,
        received_at INTEGER NOT NULL,
        search TEXT NOT NULL,
        sender_search TEXT NOT NULL,
        subject_search TEXT NOT NULL,
        PRIMARY KEY (account, email_id, part_id)
    );
    CREATE INDEX attachment_by_date ON attachment (received_at DESC);
    CREATE TABLE attachment_scan (
        account TEXT PRIMARY KEY,
        complete INTEGER NOT NULL  -- the whole server list is cached
    );
    "#,
    // OpenPGP (see db/pgp.rs): correspondents' public keys, one per address
    // and shared by all accounts, and the public halves of the accounts' own
    // key pairs (their secret halves are in the OS keyring). Nothing
    // decrypted is ever stored.
    r#"
    CREATE TABLE pgp_key (
        email TEXT PRIMARY KEY,       -- lower case
        fingerprint TEXT NOT NULL,
        key BLOB NOT NULL,            -- binary OpenPGP public key
        verified INTEGER NOT NULL,
        source TEXT NOT NULL,         -- 'import' | 'autocrypt' | 'wkd'
        updated_at INTEGER NOT NULL,
        previous_fingerprint TEXT,
        pending_key BLOB,
        pending_fingerprint TEXT
    );
    CREATE TABLE pgp_own_key (
        account TEXT NOT NULL,
        fingerprint TEXT NOT NULL,
        email TEXT NOT NULL,
        public_key BLOB NOT NULL,
        protected INTEGER NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (account, fingerprint)
    );
    "#,
    // labels: the email's label keywords (JSON array, sorted; tern_core::is_label_keyword).
    // Emails cached earlier show none until they are fetched again.
    r#"
    ALTER TABLE email ADD COLUMN labels TEXT NOT NULL DEFAULT '[]';
    "#,
    // S/MIME (see db/smime.rs): correspondents' certificates (one per address,
    // shared by all accounts, collected from their signed mail or imported) and
    // the accounts' own certificates (private keys are in the OS keyring).
    r#"
    CREATE TABLE smime_cert (
        email TEXT PRIMARY KEY,       -- lower case
        fingerprint TEXT NOT NULL,    -- SHA-256 of the DER
        cert BLOB NOT NULL,           -- DER
        not_after INTEGER NOT NULL,
        source TEXT NOT NULL,         -- 'mail' | 'import'
        updated_at INTEGER NOT NULL
    );
    CREATE TABLE smime_own (
        account TEXT NOT NULL,
        fingerprint TEXT NOT NULL,
        emails TEXT NOT NULL,         -- JSON array, lower case
        cert BLOB NOT NULL,           -- DER
        chain TEXT NOT NULL,          -- JSON array of hex DER
        not_after INTEGER NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (account, fingerprint)
    );
    "#,
    // Searching inside attachments (db/attachtext.rs): which attachments of
    // cached bodies were read (also unreadable or too big ones, so they aren't
    // tried again), and the text of those that had some.
    r#"
    CREATE TABLE attachment_text (
        account TEXT NOT NULL,
        email_id TEXT NOT NULL,
        blob_id TEXT NOT NULL,
        name TEXT,
        status TEXT NOT NULL,         -- 'ok' | 'none' (no text / not readable) | 'failed'
        indexed_at INTEGER NOT NULL,
        PRIMARY KEY (account, email_id, blob_id)
    );
    CREATE VIRTUAL TABLE attachment_fts USING fts5(
        name, text, account UNINDEXED, email_id UNINDEXED, blob_id UNINDEXED,
        tokenize = 'unicode61 remove_diacritics 2'
    );
    "#,
    // BIMI brand logos (db/brand.rs): the From domain of mail whose DMARC
    // check passed (`EmailSummary::brand`), and the logos found per domain.
    r#"
    ALTER TABLE email ADD COLUMN brand TEXT;
    CREATE TABLE brand_logo (
        domain TEXT PRIMARY KEY,
        svg BLOB,                     -- NULL = no (usable) logo
        checked_at INTEGER NOT NULL
    );
    "#,
];

/// Object types whose JMAP state we track.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StateKind {
    Mailbox,
    Email,
    Thread,
    ContactCard,
    FileNode,
    CalendarEvent,
}

impl StateKind {
    fn as_str(self) -> &'static str {
        match self {
            StateKind::Mailbox => "Mailbox",
            StateKind::Email => "Email",
            StateKind::Thread => "Thread",
            StateKind::ContactCard => "ContactCard",
            StateKind::FileNode => "FileNode",
            StateKind::CalendarEvent => "CalendarEvent",
        }
    }
}

/// What kind of remote-content permission.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RemoteAllow {
    /// Value: lower-cased sender address.
    Sender,
    /// Value: email id.
    Message,
}

impl RemoteAllow {
    fn as_str(self) -> &'static str {
        match self {
            RemoteAllow::Sender => "sender",
            RemoteAllow::Message => "message",
        }
    }
}

pub struct Store {
    conn: Connection,
}

type Result<T> = std::result::Result<T, StoreError>;

impl From<rusqlite::Error> for StoreError {
    fn from(e: rusqlite::Error) -> Self {
        StoreError::Db(e.to_string())
    }
}

fn json<T: serde::Serialize>(v: &T) -> String {
    serde_json::to_string(v).expect("cache types serialize")
}

fn now_millis() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or_default()
}

fn from_json<T: serde::de::DeserializeOwned>(s: &str) -> Result<T> {
    serde_json::from_str(s).map_err(|e| StoreError::Db(format!("corrupt cached JSON: {e}")))
}

impl Store {
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir).map_err(|source| StoreError::Io {
                path: dir.display().to_string(),
                source,
            })?;
        }
        let conn = Connection::open(path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        Self::init(conn)
    }

    pub fn open_in_memory() -> Result<Self> {
        Self::init(Connection::open_in_memory()?)
    }

    fn init(mut conn: Connection) -> Result<Self> {
        conn.busy_timeout(std::time::Duration::from_secs(5))?;
        let version: i64 = conn.pragma_query_value(None, "user_version", |r| r.get(0))?;
        let version = usize::try_from(version).unwrap_or(usize::MAX);
        if version > MIGRATIONS.len() {
            return Err(StoreError::Db(format!(
                "database schema v{version} is newer than this version of Tern supports"
            )));
        }
        for (i, sql) in MIGRATIONS.iter().enumerate().skip(version) {
            let tx = conn.transaction()?;
            tx.execute_batch(sql)?;
            tx.pragma_update(None, "user_version", (i + 1) as i64)?;
            tx.commit()?;
        }
        Ok(Self { conn })
    }

    pub fn schema_version(&self) -> Result<usize> {
        let v: i64 = self
            .conn
            .pragma_query_value(None, "user_version", |r| r.get(0))?;
        Ok(v as usize)
    }

    // --- accounts -------------------------------------------------------------

    pub fn accounts(&self) -> Result<Vec<Account>> {
        let mut stmt = self
            .conn
            .prepare("SELECT data FROM account ORDER BY position, rowid")?;
        let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
        rows.map(|r| from_json(&r?)).collect()
    }

    /// Accounts in sidebar order with their colour ('' = not chosen yet).
    pub fn accounts_with_color(&self) -> Result<Vec<(Account, String)>> {
        let mut stmt = self
            .conn
            .prepare("SELECT data, color FROM account ORDER BY position, rowid")?;
        let rows = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
        rows.map(|r| {
            let (data, color) = r?;
            Ok((from_json(&data)?, color))
        })
        .collect()
    }

    pub fn account(&self, key: &str) -> Result<Option<Account>> {
        let data: Option<String> = self
            .conn
            .query_row("SELECT data FROM account WHERE key = ?1", [key], |r| {
                r.get(0)
            })
            .optional()?;
        data.map(|d| from_json(&d)).transpose()
    }

    /// Insert (at the end of the list) or update the account's data; order
    /// and colour of an existing account are kept.
    pub fn upsert_account(&self, account: &Account) -> Result<()> {
        self.conn.execute(
            "INSERT INTO account (key, data, position)
             VALUES (?1, ?2, (SELECT COALESCE(MAX(position), 0) + 1 FROM account))
             ON CONFLICT (key) DO UPDATE SET data = excluded.data",
            params![account.key.as_str(), json(account)],
        )?;
        Ok(())
    }

    pub fn set_account_color(&self, key: &str, color: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE account SET color = ?2 WHERE key = ?1",
            params![key, color],
        )?;
        Ok(())
    }

    /// Put the accounts in this order (keys not listed keep their place after them).
    pub fn set_account_order(&mut self, keys: &[String]) -> Result<()> {
        let tx = self.conn.transaction()?;
        let offset = keys.len() as i64 + 1;
        tx.execute(
            "UPDATE account SET position = position + ?1",
            [offset * 1000],
        )?;
        for (i, key) in keys.iter().enumerate() {
            tx.execute(
                "UPDATE account SET position = ?2 WHERE key = ?1",
                params![key, i as i64],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Remove the account and everything cached for it.
    pub fn remove_account(&mut self, key: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        for table in [
            "sync_state",
            "mailbox",
            "email",
            "email_mailbox",
            "thread",
            "body",
            "blob",
            "remote_allow",
            "op_queue",
            "address_book",
            "contact",
            "recipient",
            "file_node",
            "calendar",
            "event",
            "alert_fired",
            "mailbox_page",
            "identity",
            "draft",
            "draft_attachment",
            "account_logo",
            "attachment",
            "attachment_email",
            "attachment_scan",
            "attachment_text",
            "attachment_fts",
        ] {
            tx.execute(&format!("DELETE FROM {table} WHERE account = ?1"), [key])?;
        }
        tx.execute(
            "DELETE FROM setting WHERE key = ?1",
            [drafts::template_key(key)],
        )?;
        // The notes stay on the server (Files); only this device's copy goes.
        tx.execute(
            "DELETE FROM setting WHERE key = ?1",
            [format!("notes:{key}")],
        )?;
        // Which share / calendar notifications this device has seen.
        tx.execute(
            "DELETE FROM setting WHERE key = ?1",
            [format!("notices_seen:{key}")],
        )?;
        tx.execute("DELETE FROM account WHERE key = ?1", [key])?;
        tx.commit()?;
        Ok(())
    }

    // --- sync state -------------------------------------------------------------

    pub fn state(&self, account: &str, kind: StateKind) -> Result<Option<String>> {
        Ok(self
            .conn
            .query_row(
                "SELECT state FROM sync_state WHERE account = ?1 AND kind = ?2",
                params![account, kind.as_str()],
                |r| r.get(0),
            )
            .optional()?)
    }

    pub fn set_state(&self, account: &str, kind: StateKind, state: &str) -> Result<()> {
        self.conn.execute(
            "INSERT INTO sync_state (account, kind, state) VALUES (?1, ?2, ?3)
             ON CONFLICT (account, kind) DO UPDATE SET state = excluded.state",
            params![account, kind.as_str(), state],
        )?;
        Ok(())
    }

    // --- mailboxes ----------------------------------------------------------------

    /// Replace all mailboxes (full resync), dropping memberships of vanished ones.
    pub fn replace_mailboxes(
        &mut self,
        account: &str,
        mailboxes: &[Mailbox],
        state: &str,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM mailbox WHERE account = ?1", [account])?;
        upsert_mailboxes(&tx, account, mailboxes)?;
        tx.execute(
            "DELETE FROM email_mailbox WHERE account = ?1
             AND mailbox_id NOT IN (SELECT id FROM mailbox WHERE account = ?1)",
            [account],
        )?;
        tx.execute(
            "DELETE FROM mailbox_page WHERE account = ?1
             AND mailbox_id NOT IN (SELECT id FROM mailbox WHERE account = ?1)",
            [account],
        )?;
        set_state_tx(&tx, account, StateKind::Mailbox, state)?;
        tx.commit()?;
        Ok(())
    }

    /// Apply `Mailbox/changes` and store the new state atomically.
    pub fn apply_mailbox_changes(
        &mut self,
        account: &str,
        changed: &[Mailbox],
        destroyed: &[String],
        new_state: &str,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        upsert_mailboxes(&tx, account, changed)?;
        for id in destroyed {
            tx.execute(
                "DELETE FROM mailbox WHERE account = ?1 AND id = ?2",
                params![account, id],
            )?;
            tx.execute(
                "DELETE FROM email_mailbox WHERE account = ?1 AND mailbox_id = ?2",
                params![account, id],
            )?;
            tx.execute(
                "DELETE FROM mailbox_page WHERE account = ?1 AND mailbox_id = ?2",
                params![account, id],
            )?;
        }
        set_state_tx(&tx, account, StateKind::Mailbox, new_state)?;
        tx.commit()?;
        Ok(())
    }

    pub fn mailboxes(&self, account: &str) -> Result<Vec<Mailbox>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, name, parent_id, role, sort_order, total_emails, unread_emails,
                    total_threads, unread_threads, rights
             FROM mailbox WHERE account = ?1",
        )?;
        let rows = stmt.query_map([account], |r| {
            Ok(Mailbox {
                id: r.get(0)?,
                name: r.get(1)?,
                parent_id: r.get(2)?,
                role: r.get(3)?,
                sort_order: r.get(4)?,
                total_emails: r.get(5)?,
                unread_emails: r.get(6)?,
                total_threads: r.get(7)?,
                unread_threads: r.get(8)?,
                rights: r
                    .get::<_, Option<String>>(9)?
                    .and_then(|j| serde_json::from_str(&j).ok()),
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn mailbox(&self, account: &str, id: &str) -> Result<Option<Mailbox>> {
        Ok(self.mailboxes(account)?.into_iter().find(|m| m.id == id))
    }

    // --- emails -------------------------------------------------------------------

    /// Insert or update list data for emails (from a query page or `Email/changes`),
    /// optionally together with threads and new states, in one transaction.
    /// Every cached email id of an account.
    pub fn email_ids(&self, account: &str) -> Result<Vec<String>> {
        let mut stmt = self
            .conn
            .prepare("SELECT id FROM email WHERE account = ?1")?;
        let rows = stmt.query_map([account], |r| r.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn apply_email_changes(
        &mut self,
        account: &str,
        changed: &[EmailSummary],
        destroyed: &[String],
        new_state: Option<&str>,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        let mut known = None;
        for e in changed {
            tx.execute(
                "INSERT INTO email (account, id, thread_id, received_at, subject, preview, sender,
                                    recipients, seen, flagged, answered, has_attachment,
                                    follow_up, follow_up_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)
                 ON CONFLICT (account, id) DO UPDATE SET
                    thread_id = excluded.thread_id, received_at = excluded.received_at,
                    subject = excluded.subject, preview = excluded.preview,
                    sender = excluded.sender, recipients = excluded.recipients,
                    seen = excluded.seen, flagged = excluded.flagged,
                    answered = excluded.answered, has_attachment = excluded.has_attachment,
                    follow_up = excluded.follow_up, follow_up_at = excluded.follow_up_at",
                params![
                    account,
                    e.id,
                    e.thread_id,
                    e.received_at,
                    e.subject,
                    e.preview,
                    json(&e.from),
                    json(&e.to),
                    e.seen,
                    e.flagged,
                    e.answered,
                    e.has_attachment,
                    e.follow_up,
                    e.follow_up_at
                ],
            )?;
            split::store_category(&tx, account, e, &mut known)?;
            tx.execute(
                "DELETE FROM email_mailbox WHERE account = ?1 AND email_id = ?2",
                params![account, e.id],
            )?;
            for mailbox_id in &e.mailbox_ids {
                tx.execute(
                    "INSERT OR IGNORE INTO email_mailbox (account, mailbox_id, email_id, thread_id, received_at)
                     VALUES (?1, ?2, ?3, ?4, ?5)",
                    params![account, mailbox_id, e.id, e.thread_id, e.received_at],
                )?;
            }
        }
        for id in destroyed {
            for table_col in [
                ("email", "id"),
                ("email_mailbox", "email_id"),
                ("body", "email_id"),
                ("attachment", "email_id"),
                ("attachment_email", "email_id"),
            ] {
                tx.execute(
                    &format!(
                        "DELETE FROM {} WHERE account = ?1 AND {} = ?2",
                        table_col.0, table_col.1
                    ),
                    params![account, id],
                )?;
            }
            tx.execute(
                "DELETE FROM remote_allow WHERE account = ?1 AND kind = 'message' AND value = ?2",
                params![account, id],
            )?;
        }
        if let Some(state) = new_state {
            set_state_tx(&tx, account, StateKind::Email, state)?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Forget all email list data and the Email state (before a full resync).
    /// Bodies are kept: an email's content never changes.
    pub fn clear_emails(&mut self, account: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM email WHERE account = ?1", [account])?;
        tx.execute("DELETE FROM email_mailbox WHERE account = ?1", [account])?;
        tx.execute("DELETE FROM mailbox_page WHERE account = ?1", [account])?;
        tx.execute(
            "DELETE FROM sync_state WHERE account = ?1 AND kind = 'Email'",
            [account],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// One page of the mailbox's list: the newest cached email of each thread
    /// in the mailbox, newest first.
    pub fn thread_page(
        &self,
        account: &str,
        mailbox_id: &str,
        offset: u32,
        limit: u32,
    ) -> Result<Vec<EmailSummary>> {
        self.list_page(account, mailbox_id, offset, limit, true)
    }

    /// A page of the mailbox newest first: one row per conversation
    /// (`threaded`, its newest email here) or one per email.
    pub fn list_page(
        &self,
        account: &str,
        mailbox_id: &str,
        offset: u32,
        limit: u32,
        threaded: bool,
    ) -> Result<Vec<EmailSummary>> {
        self.list_page_in(account, mailbox_id, offset, limit, threaded, None)
    }

    /// [`Store::list_page`] limited to one inbox tab: a conversation belongs
    /// to the tab of its newest email in the mailbox.
    pub fn list_page_in(
        &self,
        account: &str,
        mailbox_id: &str,
        offset: u32,
        limit: u32,
        threaded: bool,
        category: Option<MailCategory>,
    ) -> Result<Vec<EmailSummary>> {
        let mut stmt = self.conn.prepare_cached(
            "WITH ranked AS (
                SELECT m.email_id, m.thread_id, m.received_at,
                       ROW_NUMBER() OVER (PARTITION BY m.thread_id
                                          ORDER BY m.received_at DESC, m.email_id DESC) AS rn,
                       MAX(instr(COALESCE(x.labels, ''), '\"$tern-pinned\"') > 0)
                           OVER (PARTITION BY m.thread_id) AS pinned
                FROM email_mailbox m
                LEFT JOIN email x ON x.account = m.account AND x.id = m.email_id
                WHERE m.account = ?1 AND m.mailbox_id = ?2
             )
             SELECT e.id, e.thread_id, e.received_at, e.subject, e.preview, e.sender,
                    e.recipients, e.seen, e.flagged, e.answered, e.has_attachment,
                    COALESCE(t.size, 1),
                    (SELECT json_group_array(mailbox_id) FROM email_mailbox m
                      WHERE m.account = ?1 AND m.email_id = e.id),
                    e.follow_up, e.follow_up_at
             FROM ranked r
             JOIN email e ON e.account = ?1 AND e.id = r.email_id
             LEFT JOIN thread t ON t.account = ?1 AND t.id = r.thread_id
             WHERE (r.rn = 1 OR ?5 = 0) AND (?6 IS NULL OR e.category = ?6)
             ORDER BY r.pinned DESC, r.received_at DESC, r.email_id DESC
             LIMIT ?3 OFFSET ?4",
        )?;
        let category = category.map(MailCategory::as_str);
        let rows = stmt.query_map(
            params![account, mailbox_id, limit, offset, threaded, category],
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
                from: from_json::<Vec<Address>>(&from)?,
                to: from_json::<Vec<Address>>(&to)?,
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
        split::fill_split(&self.conn, account, &mut out)?;
        Ok(out)
    }

    /// Where paging through the mailbox's server list continues:
    /// (last fetched email id, rows fetched so far).
    pub fn page_cursor(&self, account: &str, mailbox_id: &str) -> Result<Option<(String, u32)>> {
        Ok(self
            .conn
            .query_row(
                "SELECT anchor, fetched FROM mailbox_page WHERE account = ?1 AND mailbox_id = ?2",
                params![account, mailbox_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?)
    }

    pub fn set_page_cursor(
        &self,
        account: &str,
        mailbox_id: &str,
        anchor: &str,
        fetched: u32,
    ) -> Result<()> {
        self.conn.execute(
            "INSERT INTO mailbox_page (account, mailbox_id, anchor, fetched) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT (account, mailbox_id) DO UPDATE SET
                anchor = excluded.anchor, fetched = excluded.fetched",
            params![account, mailbox_id, anchor, fetched],
        )?;
        Ok(())
    }

    /// Number of distinct threads cached for the mailbox.
    /// Emails of the mailbox that are cached.
    pub fn cached_email_count(&self, account: &str, mailbox_id: &str) -> Result<u32> {
        Ok(self.conn.query_row(
            "SELECT COUNT(*) FROM email_mailbox WHERE account = ?1 AND mailbox_id = ?2",
            params![account, mailbox_id],
            |r| r.get(0),
        )?)
    }

    pub fn cached_thread_count(&self, account: &str, mailbox_id: &str) -> Result<u32> {
        Ok(self.conn.query_row(
            "SELECT COUNT(DISTINCT thread_id) FROM email_mailbox WHERE account = ?1 AND mailbox_id = ?2",
            params![account, mailbox_id],
            |r| r.get(0),
        )?)
    }

    // --- threads ------------------------------------------------------------------

    pub fn apply_thread_changes(
        &mut self,
        account: &str,
        changed: &[Thread],
        destroyed: &[String],
        new_state: Option<&str>,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        for t in changed {
            tx.execute(
                "INSERT INTO thread (account, id, email_ids, size) VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT (account, id) DO UPDATE SET
                    email_ids = excluded.email_ids, size = excluded.size",
                params![account, t.id, json(&t.email_ids), t.email_ids.len() as u32],
            )?;
        }
        for id in destroyed {
            tx.execute(
                "DELETE FROM thread WHERE account = ?1 AND id = ?2",
                params![account, id],
            )?;
        }
        if let Some(state) = new_state {
            set_state_tx(&tx, account, StateKind::Thread, state)?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn clear_threads(&mut self, account: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM thread WHERE account = ?1", [account])?;
        tx.execute(
            "DELETE FROM sync_state WHERE account = ?1 AND kind = 'Thread'",
            [account],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn thread(&self, account: &str, id: &str) -> Result<Option<Thread>> {
        let ids: Option<String> = self
            .conn
            .query_row(
                "SELECT email_ids FROM thread WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .optional()?;
        ids.map(|ids| {
            Ok(Thread {
                id: id.to_owned(),
                email_ids: from_json(&ids)?,
            })
        })
        .transpose()
    }

    /// Thread ids referenced by cached emails (to refetch threads after a reset).
    pub fn referenced_thread_ids(&self, account: &str) -> Result<Vec<String>> {
        let mut stmt = self
            .conn
            .prepare("SELECT DISTINCT thread_id FROM email WHERE account = ?1")?;
        let rows = stmt.query_map([account], |r| r.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    // --- bodies and blobs -----------------------------------------------------------

    pub fn body(&self, account: &str, email_id: &str) -> Result<Option<FullEmail>> {
        let data: Option<String> = self
            .conn
            .query_row(
                "SELECT data FROM body WHERE account = ?1 AND email_id = ?2",
                params![account, email_id],
                |r| r.get(0),
            )
            .optional()?;
        data.map(|d| from_json(&d)).transpose()
    }

    pub fn put_body(&self, account: &str, email: &FullEmail) -> Result<()> {
        self.conn.execute(
            "INSERT INTO body (account, email_id, data) VALUES (?1, ?2, ?3)
             ON CONFLICT (account, email_id) DO UPDATE SET data = excluded.data",
            params![account, email.id, json(email)],
        )?;
        // The list learns from the body whether a brand logo may show (the
        // trusted Authentication-Results need the full header order).
        let brand = email.sender_check.as_ref().and_then(|c| c.brand_domain());
        self.conn.execute(
            "UPDATE email SET brand = ?3 WHERE account = ?1 AND id = ?2",
            params![account, email.id, brand],
        )?;
        Ok(())
    }

    pub fn blob(&self, account: &str, blob_id: &str) -> Result<Option<(String, Vec<u8>)>> {
        Ok(self
            .conn
            .query_row(
                "SELECT mime_type, data FROM blob WHERE account = ?1 AND blob_id = ?2",
                params![account, blob_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?)
    }

    pub fn put_blob(
        &self,
        account: &str,
        blob_id: &str,
        mime_type: &str,
        data: &[u8],
    ) -> Result<()> {
        self.conn.execute(
            "INSERT OR REPLACE INTO blob (account, blob_id, mime_type, data) VALUES (?1, ?2, ?3, ?4)",
            params![account, blob_id, mime_type, data],
        )?;
        Ok(())
    }

    // --- remote content permissions ---------------------------------------------------

    pub fn allow_remote(&self, account: &str, kind: RemoteAllow, value: &str) -> Result<()> {
        let value = normalize_allow(kind, value);
        self.conn.execute(
            "INSERT OR IGNORE INTO remote_allow (account, kind, value) VALUES (?1, ?2, ?3)",
            params![account, kind.as_str(), value],
        )?;
        Ok(())
    }

    /// Senders whose remote content is always loaded (for the settings screen).
    pub fn allowed_senders(&self, account: &str) -> Result<Vec<String>> {
        let mut stmt = self.conn.prepare(
            "SELECT value FROM remote_allow WHERE account = ?1 AND kind = 'sender' ORDER BY value",
        )?;
        let rows = stmt.query_map([account], |r| r.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn disallow_remote(&self, account: &str, kind: RemoteAllow, value: &str) -> Result<()> {
        let value = normalize_allow(kind, value);
        self.conn.execute(
            "DELETE FROM remote_allow WHERE account = ?1 AND kind = ?2 AND value = ?3",
            params![account, kind.as_str(), value],
        )?;
        Ok(())
    }

    /// Drop everything synced from the server (it's fetched again), keeping
    /// the account, drafts, queued actions, identities and permissions.
    pub fn clear_cache(&mut self, account: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        for table in [
            "sync_state",
            "mailbox",
            "email",
            "email_mailbox",
            "thread",
            "body",
            "blob",
            "mailbox_page",
            "attachment",
            "attachment_email",
            "attachment_scan",
        ] {
            tx.execute(
                &format!("DELETE FROM {table} WHERE account = ?1"),
                [account],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn is_remote_allowed(&self, account: &str, kind: RemoteAllow, value: &str) -> Result<bool> {
        let value = normalize_allow(kind, value);
        Ok(self
            .conn
            .query_row(
                "SELECT 1 FROM remote_allow WHERE account = ?1 AND kind = ?2 AND value = ?3",
                params![account, kind.as_str(), value],
                |_| Ok(()),
            )
            .optional()?
            .is_some())
    }
}

fn normalize_allow(kind: RemoteAllow, value: &str) -> String {
    match kind {
        RemoteAllow::Sender => value.trim().to_lowercase(),
        RemoteAllow::Message => value.to_owned(),
    }
}

fn set_state_tx(
    tx: &rusqlite::Transaction<'_>,
    account: &str,
    kind: StateKind,
    state: &str,
) -> Result<()> {
    tx.execute(
        "INSERT INTO sync_state (account, kind, state) VALUES (?1, ?2, ?3)
         ON CONFLICT (account, kind) DO UPDATE SET state = excluded.state",
        params![account, kind.as_str(), state],
    )?;
    Ok(())
}

fn upsert_mailboxes(
    tx: &rusqlite::Transaction<'_>,
    account: &str,
    mailboxes: &[Mailbox],
) -> Result<()> {
    for m in mailboxes {
        tx.execute(
            "INSERT INTO mailbox (account, id, name, parent_id, role, sort_order, total_emails,
                                  unread_emails, total_threads, unread_threads, rights)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
             ON CONFLICT (account, id) DO UPDATE SET
                name = excluded.name, parent_id = excluded.parent_id, role = excluded.role,
                sort_order = excluded.sort_order, total_emails = excluded.total_emails,
                unread_emails = excluded.unread_emails, total_threads = excluded.total_threads,
                unread_threads = excluded.unread_threads, rights = excluded.rights",
            params![
                account,
                m.id,
                m.name,
                m.parent_id,
                m.role,
                m.sort_order,
                m.total_emails,
                m.unread_emails,
                m.total_threads,
                m.unread_threads,
                m.rights.as_ref().map(json)
            ],
        )?;
    }
    Ok(())
}

mod attachments;
mod attachtext;
mod avatars;
mod brand;
mod calendar;
mod contacts;
mod drafts;
mod files;
mod flock;
mod followup;
mod logo;
mod money;
mod mute;
mod nudges;
mod offline;
mod pgp;
mod screener;
mod search;
mod smime;
mod spaces;
mod split;
mod stats;
mod unified;
pub use attachtext::{AttachmentHit, AttachmentToRead};
pub use avatars::{CachedAvatar, GRAVATAR_MAX_AGE_SECS};
pub use brand::CachedBrand;
pub use contacts::{PendingContact, Suggestion};
pub use flock::{Flock, FlockLink, FlockPerson};
pub use logo::CachedLogo;
pub use money::MoneyMail;
pub use nudges::{FrequentSender, NudgeRow, Nudges};
pub use pgp::{KeyOffer, PgpKeyRow, PgpOwnKey, PgpPrefs};
pub use screener::ScreenedSender;
pub use search::{ThreadText, fts_match};
pub use smime::{CertOffer, SmimeCertRow, SmimeOwnRow};
pub use spaces::{SpaceMail, SpacePulse, SpaceSuggestion, SpaceText};
pub use split::{CategoryCounts, TabCount};
pub use stats::{MailStats, SenderCount, WeekMail, WeekStat};
pub use unified::UnifiedView;
mod queue;

#[cfg(test)]
mod tests;
