//! Calendars and events (server JSON). Instances are computed by the app.

use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::Value;

use super::{Result, StateKind, Store, from_json};

fn put(tx: &Transaction, account: &str, event: &Value) -> Result<()> {
    let Some(id) = event["id"].as_str() else {
        return Ok(());
    };
    tx.execute(
        "INSERT INTO event (account, id, uid, data) VALUES (?1, ?2, ?3, ?4)
         ON CONFLICT (account, id) DO UPDATE SET uid = excluded.uid, data = excluded.data",
        params![
            account,
            id,
            event["uid"].as_str().unwrap_or_default(),
            event.to_string()
        ],
    )?;
    Ok(())
}

fn save_state(tx: &Transaction, account: &str, state: &str) -> Result<()> {
    tx.execute(
        "INSERT INTO sync_state (account, kind, state) VALUES (?1, ?2, ?3)
         ON CONFLICT (account, kind) DO UPDATE SET state = excluded.state",
        params![account, StateKind::CalendarEvent.as_str(), state],
    )?;
    Ok(())
}

impl Store {
    pub fn replace_calendars(&mut self, account: &str, calendars: &[Value]) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM calendar WHERE account = ?1", [account])?;
        for c in calendars {
            if let Some(id) = c["id"].as_str() {
                tx.execute(
                    "INSERT INTO calendar (account, id, data) VALUES (?1, ?2, ?3)",
                    params![account, id, c.to_string()],
                )?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    /// Calendars (server JSON) of an account.
    pub fn calendars(&self, account: &str) -> Result<Vec<Value>> {
        let mut stmt = self
            .conn
            .prepare_cached("SELECT data FROM calendar WHERE account = ?1 ORDER BY id")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        rows.map(|r| from_json(&r?)).collect()
    }

    pub fn replace_events(&mut self, account: &str, events: &[Value], state: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM event WHERE account = ?1", [account])?;
        for e in events {
            put(&tx, account, e)?;
        }
        save_state(&tx, account, state)?;
        tx.commit()?;
        Ok(())
    }

    pub fn apply_event_changes(
        &mut self,
        account: &str,
        changed: &[Value],
        destroyed: &[String],
        state: &str,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        for e in changed {
            put(&tx, account, e)?;
        }
        for id in destroyed {
            tx.execute(
                "DELETE FROM event WHERE account = ?1 AND id = ?2",
                params![account, id],
            )?;
        }
        save_state(&tx, account, state)?;
        tx.commit()?;
        Ok(())
    }

    /// Update one cached event (or task) right after the server accepted a
    /// change, so the UI needn't wait for the next sync (which confirms it).
    /// Keeps the sync state: the change is fetched again like any other.
    pub fn put_event(&mut self, account: &str, event: &Value) -> Result<()> {
        let tx = self.conn.transaction()?;
        put(&tx, account, event)?;
        tx.commit()?;
        Ok(())
    }

    /// Forget one cached event (destroyed on the server).
    pub fn drop_event(&self, account: &str, id: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM event WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        Ok(())
    }

    /// All events (server JSON) of an account.
    pub fn events(&self, account: &str) -> Result<Vec<Value>> {
        let mut stmt = self
            .conn
            .prepare_cached("SELECT data FROM event WHERE account = ?1")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        rows.map(|r| from_json(&r?)).collect()
    }

    pub fn event(&self, account: &str, id: &str) -> Result<Option<Value>> {
        let data: Option<String> = self
            .conn
            .query_row(
                "SELECT data FROM event WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .optional()?;
        data.map(|d| from_json(&d)).transpose()
    }

    /// The event with this iCalendar UID (e.g. from an invitation mail).
    pub fn event_by_uid(&self, account: &str, uid: &str) -> Result<Option<Value>> {
        let data: Option<String> = self
            .conn
            .query_row(
                "SELECT data FROM event WHERE account = ?1 AND uid = ?2 LIMIT 1",
                params![account, uid],
                |r| r.get(0),
            )
            .optional()?;
        data.map(|d| from_json(&d)).transpose()
    }

    /// Remember that a reminder was shown; false if it already was.
    pub fn mark_alert_fired(&self, account: &str, key: &str, at: i64) -> Result<bool> {
        let n = self.conn.execute(
            "INSERT OR IGNORE INTO alert_fired (account, key, fired_at) VALUES (?1, ?2, ?3)",
            params![account, key, at],
        )?;
        Ok(n == 1)
    }

    /// Forget reminders shown before `before` (unix seconds).
    pub fn prune_fired_alerts(&self, before: i64) -> Result<()> {
        self.conn
            .execute("DELETE FROM alert_fired WHERE fired_at < ?1", [before])?;
        Ok(())
    }
}
