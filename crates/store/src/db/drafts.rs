//! Identities and local drafts (with attachment bytes until they're uploaded).

use rusqlite::{OptionalExtension, params};
use tern_core::{Draft, Identity, Settings, Template};

use super::{Result, Store, from_json, json};

impl Store {
    /// Replace the cached identities with the server's, keeping signatures
    /// that were edited here and haven't been pushed yet.
    pub fn replace_identities(&mut self, account: &str, identities: &[Identity]) -> Result<()> {
        let pending: Vec<Identity> = self.dirty_identities(account)?;
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM identity WHERE account = ?1", [account])?;
        for i in identities {
            let (row, dirty) = match pending.iter().find(|p| p.id == i.id) {
                Some(local) => (
                    Identity {
                        text_signature: local.text_signature.clone(),
                        html_signature: local.html_signature.clone(),
                        ..i.clone()
                    },
                    true,
                ),
                None => (i.clone(), false),
            };
            tx.execute(
                "INSERT INTO identity (account, id, data, dirty) VALUES (?1, ?2, ?3, ?4)",
                params![account, row.id, json(&row), dirty],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Change an identity's signature locally; it's pushed on the next sync.
    pub fn set_identity_signature(
        &self,
        account: &str,
        id: &str,
        html: &str,
        text: &str,
    ) -> Result<bool> {
        let Some(mut identity) = self.identities(account)?.into_iter().find(|i| i.id == id) else {
            return Ok(false);
        };
        identity.html_signature = html.to_owned();
        identity.text_signature = text.to_owned();
        self.conn.execute(
            "UPDATE identity SET data = ?3, dirty = 1 WHERE account = ?1 AND id = ?2",
            params![account, id, json(&identity)],
        )?;
        Ok(true)
    }

    pub fn dirty_identities(&self, account: &str) -> Result<Vec<Identity>> {
        let mut stmt = self
            .conn
            .prepare("SELECT data FROM identity WHERE account = ?1 AND dirty = 1")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        rows.map(|r| from_json(&r?)).collect()
    }

    /// The server has `pushed`; clear the flag unless it was edited again since.
    pub fn mark_identity_synced(&self, account: &str, pushed: &Identity) -> Result<()> {
        self.conn.execute(
            "UPDATE identity SET dirty = 0 WHERE account = ?1 AND id = ?2 AND data = ?3",
            params![account, pushed.id, json(pushed)],
        )?;
        Ok(())
    }

    // --- preferences (per device) -------------------------------------------------

    pub fn settings(&self) -> Result<Settings> {
        let value: Option<String> = self
            .conn
            .query_row("SELECT value FROM setting WHERE key = 'app'", [], |r| {
                r.get(0)
            })
            .optional()?;
        Ok(match value {
            Some(v) => from_json::<Settings>(&v).unwrap_or_default().normalized(),
            None => Settings::default(),
        })
    }

    pub fn save_settings(&self, settings: &Settings) -> Result<()> {
        self.conn.execute(
            "INSERT INTO setting (key, value) VALUES ('app', ?1)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            [json(settings)],
        )?;
        Ok(())
    }

    /// This device's side of the preference sync (`tern_core::SyncMeta`).
    pub fn settings_sync_meta(&self) -> Result<tern_core::SyncMeta> {
        let value: Option<String> = self
            .conn
            .query_row(
                "SELECT value FROM setting WHERE key = 'settings_sync'",
                [],
                |r| r.get(0),
            )
            .optional()?;
        Ok(value.and_then(|v| from_json(&v).ok()).unwrap_or_default())
    }

    pub fn save_settings_sync_meta(&self, meta: &tern_core::SyncMeta) -> Result<()> {
        self.conn.execute(
            "INSERT INTO setting (key, value) VALUES ('settings_sync', ?1)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            [json(meta)],
        )?;
        Ok(())
    }

    /// A small device-level value in the `setting` table (not the preferences).
    pub fn raw_setting(&self, key: &str) -> Result<Option<String>> {
        Ok(self
            .conn
            .query_row("SELECT value FROM setting WHERE key = ?1", [key], |r| {
                r.get(0)
            })
            .optional()?)
    }

    pub fn put_raw_setting(&self, key: &str, value: &str) -> Result<()> {
        self.conn.execute(
            "INSERT INTO setting (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            [key, value],
        )?;
        Ok(())
    }

    /// An account's conversation notes and their sync state (`notes:<account>`).
    pub fn notes(&self, account: &str) -> Result<tern_core::NotesLocal> {
        let value: Option<String> = self
            .conn
            .query_row(
                "SELECT value FROM setting WHERE key = ?1",
                [format!("notes:{account}")],
                |r| r.get(0),
            )
            .optional()?;
        Ok(value.and_then(|v| from_json(&v).ok()).unwrap_or_default())
    }

    pub fn save_notes(&self, account: &str, notes: &tern_core::NotesLocal) -> Result<()> {
        self.conn.execute(
            "INSERT INTO setting (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            [format!("notes:{account}"), json(notes)],
        )?;
        Ok(())
    }

    pub fn identities(&self, account: &str) -> Result<Vec<Identity>> {
        let mut stmt = self
            .conn
            .prepare("SELECT data FROM identity WHERE account = ?1 ORDER BY rowid")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        rows.map(|r| from_json(&r?)).collect()
    }

    /// Save a draft locally and mark it for syncing to the server.
    pub fn save_draft(&self, account: &str, draft: &Draft) -> Result<()> {
        self.conn.execute(
            "INSERT INTO draft (account, id, data, dirty) VALUES (?1, ?2, ?3, 1)
             ON CONFLICT (account, id) DO UPDATE SET data = excluded.data, dirty = 1",
            params![account, draft.id, json(draft)],
        )?;
        Ok(())
    }

    /// Rewrite a draft's stored data without marking it dirty (e.g. recording
    /// uploaded attachment blob ids).
    pub fn update_draft_metadata(&self, account: &str, draft: &Draft) -> Result<()> {
        self.conn.execute(
            "UPDATE draft SET data = ?3 WHERE account = ?1 AND id = ?2",
            params![account, draft.id, json(draft)],
        )?;
        Ok(())
    }

    pub fn draft(&self, account: &str, id: &str) -> Result<Option<Draft>> {
        let data: Option<String> = self
            .conn
            .query_row(
                "SELECT data FROM draft WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .optional()?;
        data.map(|d| from_json(&d)).transpose()
    }

    /// All local drafts, most recently edited first.
    pub fn drafts(&self, account: &str) -> Result<Vec<Draft>> {
        let mut stmt = self
            .conn
            .prepare("SELECT data FROM draft WHERE account = ?1")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        let mut out: Vec<Draft> = rows.map(|r| from_json(&r?)).collect::<Result<_>>()?;
        out.sort_by_key(|d| std::cmp::Reverse(d.updated_at));
        Ok(out)
    }

    /// Drafts whose latest version hasn't reached the server yet.
    pub fn dirty_drafts(&self, account: &str) -> Result<Vec<Draft>> {
        let mut stmt = self
            .conn
            .prepare("SELECT data FROM draft WHERE account = ?1 AND dirty = 1")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        rows.map(|r| from_json(&r?)).collect()
    }

    pub fn draft_by_server_email(&self, account: &str, email_id: &str) -> Result<Option<Draft>> {
        Ok(self
            .drafts(account)?
            .into_iter()
            .find(|d| d.server_email_id.as_deref() == Some(email_id)))
    }

    /// The server now holds `synced_version` (identified by its `updated_at`)
    /// as `server_email_id`. The draft stays dirty if it was edited meanwhile.
    pub fn mark_draft_synced(
        &self,
        account: &str,
        id: &str,
        synced_version: i64,
        server_email_id: &str,
    ) -> Result<()> {
        let Some(mut draft) = self.draft(account, id)? else {
            return Ok(()); // discarded or sent meanwhile
        };
        let unchanged = draft.updated_at == synced_version;
        draft.server_email_id = Some(server_email_id.to_owned());
        self.conn.execute(
            "UPDATE draft SET data = ?3, dirty = CASE WHEN ?4 THEN 0 ELSE dirty END
             WHERE account = ?1 AND id = ?2",
            params![account, id, json(&draft), unchanged],
        )?;
        Ok(())
    }

    pub fn delete_draft(&mut self, account: &str, id: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute(
            "DELETE FROM draft WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        tx.execute(
            "DELETE FROM draft_attachment WHERE account = ?1 AND draft_id = ?2",
            params![account, id],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn put_draft_attachment(
        &self,
        account: &str,
        draft_id: &str,
        id: &str,
        data: &[u8],
    ) -> Result<()> {
        self.conn.execute(
            "INSERT OR REPLACE INTO draft_attachment (account, draft_id, id, data) VALUES (?1, ?2, ?3, ?4)",
            params![account, draft_id, id, data],
        )?;
        Ok(())
    }

    pub fn draft_attachment_data(
        &self,
        account: &str,
        draft_id: &str,
        id: &str,
    ) -> Result<Option<Vec<u8>>> {
        Ok(self
            .conn
            .query_row(
                "SELECT data FROM draft_attachment WHERE account = ?1 AND draft_id = ?2 AND id = ?3",
                params![account, draft_id, id],
                |r| r.get(0),
            )
            .optional()?)
    }

    pub fn delete_draft_attachment(&self, account: &str, draft_id: &str, id: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM draft_attachment WHERE account = ?1 AND draft_id = ?2 AND id = ?3",
            params![account, draft_id, id],
        )?;
        Ok(())
    }

    // --- templates (the server's, cached for offline use) -------------------------

    /// None: never fetched on this device.
    pub fn templates(&self, account: &str) -> Result<Option<Vec<Template>>> {
        let value: Option<String> = self
            .conn
            .query_row(
                "SELECT value FROM setting WHERE key = ?1",
                [template_key(account)],
                |r| r.get(0),
            )
            .optional()?;
        Ok(value.and_then(|v| from_json(&v).ok()))
    }

    pub fn put_templates(&self, account: &str, templates: &[Template]) -> Result<()> {
        self.conn.execute(
            "INSERT INTO setting (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            params![template_key(account), json(&templates)],
        )?;
        Ok(())
    }
}

/// Templates are cached per account in the `setting` table.
pub(super) fn template_key(account: &str) -> String {
    format!("templates:{account}")
}
