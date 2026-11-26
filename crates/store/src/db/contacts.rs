//! Contacts cache: address books, cards (server JSON plus local edits waiting
//! to be pushed) and recipients for address suggestions.

use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::Value;
use tern_core::{AddressBook, Contact, card_for_new, contact_from_card, new_uid};

use super::{Result, StateKind, Store, from_json, json};

/// A contact edit waiting for the server.
#[derive(Debug, Clone, PartialEq)]
pub struct PendingContact {
    pub id: String,
    /// The server card (None: not created on the server yet).
    pub card: Option<Value>,
    /// The edited contact (None when only deleted).
    pub edit: Option<Contact>,
    pub deleted: bool,
}

/// A recipient suggestion.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Suggestion {
    pub name: Option<String>,
    pub email: String,
    /// From a contact (rather than only mail history).
    pub contact: bool,
    /// A contact group: choosing it adds these members (`email` is empty).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub members: Option<Vec<tern_core::Address>>,
}

/// SQL: the row is a group card (the local edit wins).
const IS_GROUP: &str =
    "COALESCE(json_extract(pending, '$.isGroup'), json_extract(card, '$.kind') = 'group', 0)";

fn view(id: &str, card: Option<&str>, pending: Option<&str>) -> Result<Contact> {
    let mut c = match (pending, card) {
        (Some(p), _) => from_json::<Contact>(p)?,
        (None, Some(card)) => contact_from_card(&from_json::<Value>(card)?),
        (None, None) => Contact::default(),
    };
    c.id = id.to_owned();
    Ok(c)
}

fn index_fields(c: &Contact) -> (String, String) {
    let addresses = format!(" {} ", c.addresses().join(" "));
    (c.sort_name(), addresses)
}

/// Escape `%`, `_` and `\\` for a LIKE pattern (ESCAPE '\\').
fn like_term(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.to_lowercase().chars() {
        if matches!(ch, '%' | '_' | '\\') {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

fn upsert_card(tx: &Transaction, account: &str, card: &Value) -> Result<()> {
    let id = card["id"].as_str().unwrap_or_default();
    if id.is_empty() {
        return Ok(());
    }
    let pending: Option<String> = tx
        .query_row(
            "SELECT pending FROM contact WHERE account = ?1 AND id = ?2",
            params![account, id],
            |r| r.get(0),
        )
        .optional()?
        .flatten();
    // A local edit wins in the index until it's pushed.
    let shown = view(id, Some(&card.to_string()), pending.as_deref())?;
    let (sort_name, addresses) = index_fields(&shown);
    tx.execute(
        "INSERT INTO contact (account, id, card, sort_name, addresses) VALUES (?1, ?2, ?3, ?4, ?5)
         ON CONFLICT (account, id) DO UPDATE SET card = excluded.card,
             sort_name = excluded.sort_name, addresses = excluded.addresses",
        params![account, id, card.to_string(), sort_name, addresses],
    )?;
    Ok(())
}

impl Store {
    // --- address books ------------------------------------------------------------

    pub fn replace_address_books(&mut self, account: &str, books: &[AddressBook]) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute("DELETE FROM address_book WHERE account = ?1", [account])?;
        for b in books {
            tx.execute(
                "INSERT INTO address_book (account, id, data) VALUES (?1, ?2, ?3)",
                params![account, b.id, json(b)],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn address_books(&self, account: &str) -> Result<Vec<AddressBook>> {
        let mut stmt = self
            .conn
            .prepare_cached("SELECT data FROM address_book WHERE account = ?1")?;
        let rows = stmt.query_map([account], |r| r.get::<_, String>(0))?;
        let mut books: Vec<AddressBook> = rows.map(|r| from_json(&r?)).collect::<Result<_>>()?;
        books.sort_by(|a, b| {
            b.is_default
                .cmp(&a.is_default)
                .then(a.sort_order.cmp(&b.sort_order))
                .then_with(|| a.name.cmp(&b.name))
        });
        Ok(books)
    }

    // --- cards from the server ------------------------------------------------------

    /// Apply `/changes` results.
    pub fn apply_card_changes(
        &mut self,
        account: &str,
        upserted: &[Value],
        destroyed: &[String],
        state: &str,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        for card in upserted {
            upsert_card(&tx, account, card)?;
        }
        for id in destroyed {
            // Deleted on the server: that wins over a local edit.
            tx.execute(
                "DELETE FROM contact WHERE account = ?1 AND id = ?2",
                params![account, id],
            )?;
        }
        set_state(&tx, account, StateKind::ContactCard, state)?;
        tx.commit()?;
        Ok(())
    }

    /// Full resync: the server's cards replace the cached ones. Contacts not
    /// yet created on the server are kept.
    pub fn replace_cards(&mut self, account: &str, cards: &[Value], state: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute(
            "CREATE TEMP TABLE IF NOT EXISTS keep_ids (id TEXT PRIMARY KEY)",
            [],
        )?;
        tx.execute("DELETE FROM keep_ids", [])?;
        for card in cards {
            if let Some(id) = card["id"].as_str() {
                tx.execute("INSERT OR IGNORE INTO keep_ids (id) VALUES (?1)", [id])?;
            }
        }
        tx.execute(
            "DELETE FROM contact WHERE account = ?1 AND card IS NOT NULL
               AND id NOT IN (SELECT id FROM keep_ids)",
            [account],
        )?;
        for card in cards {
            upsert_card(&tx, account, card)?;
        }
        set_state(&tx, account, StateKind::ContactCard, state)?;
        tx.commit()?;
        Ok(())
    }

    // --- reading -------------------------------------------------------------------

    pub fn contact(&self, account: &str, id: &str) -> Result<Option<Contact>> {
        let row: Option<(Option<String>, Option<String>)> = self
            .conn
            .query_row(
                "SELECT card, pending FROM contact WHERE account = ?1 AND id = ?2 AND deleted = 0",
                params![account, id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        row.map(|(card, pending)| view(id, card.as_deref(), pending.as_deref()))
            .transpose()
    }

    /// Contacts by name, of one account (or all), optionally one address book,
    /// matching `query` (name or address contains it).
    pub fn contacts(
        &self,
        account: Option<&str>,
        address_book: Option<&str>,
        query: &str,
        limit: u32,
    ) -> Result<Vec<(String, Contact)>> {
        self.cards_where(account, address_book, query, limit, false)
    }

    /// Contact groups by name (of one account, or all).
    pub fn contact_groups(
        &self,
        account: Option<&str>,
        query: &str,
        limit: u32,
    ) -> Result<Vec<(String, Contact)>> {
        self.cards_where(account, None, query, limit, true)
    }

    fn cards_where(
        &self,
        account: Option<&str>,
        address_book: Option<&str>,
        query: &str,
        limit: u32,
        groups: bool,
    ) -> Result<Vec<(String, Contact)>> {
        let term = format!("%{}%", like_term(query.trim()));
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT account, id, card, pending FROM contact
             WHERE deleted = 0 AND (?1 IS NULL OR account = ?1) AND {IS_GROUP} = ?4
               AND (sort_name LIKE ?2 ESCAPE '\\' OR addresses LIKE ?2 ESCAPE '\\')
             ORDER BY sort_name = '', sort_name, id
             LIMIT ?3"
        ))?;
        let rows = stmt.query_map(params![account, term, limit, groups], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, Option<String>>(2)?,
                r.get::<_, Option<String>>(3)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (acc, id, card, pending) = row?;
            let c = view(&id, card.as_deref(), pending.as_deref())?;
            if address_book.is_none_or(|b| c.address_book_ids.iter().any(|x| x == b)) {
                out.push((acc, c));
            }
        }
        Ok(out)
    }

    /// A group's members that are cached contacts of its account (by name),
    /// and how many member uids match no cached card.
    pub fn group_members(&self, account: &str, group_id: &str) -> Result<(Vec<Contact>, usize)> {
        let Some(group) = self.contact(account, group_id)? else {
            return Ok((vec![], 0));
        };
        let all = self.cards_where(Some(account), None, "", u32::MAX, false)?;
        let mut found: Vec<Contact> = all
            .into_iter()
            .map(|(_, c)| c)
            .filter(|c| !c.uid.is_empty() && group.members.contains(&c.uid))
            .collect();
        found.dedup_by(|a, b| a.uid == b.uid);
        let unknown = group
            .members
            .iter()
            .filter(|m| !found.iter().any(|c| &c.uid == *m))
            .count();
        Ok((found, unknown))
    }

    /// The cached card with this uid in this account (contacts and groups).
    pub fn contact_by_uid(&self, account: &str, uid: &str) -> Result<Option<Contact>> {
        let id: Option<String> = self
            .conn
            .query_row(
                "SELECT id FROM contact WHERE account = ?1 AND deleted = 0
                   AND COALESCE(json_extract(pending, '$.uid'), json_extract(card, '$.uid')) = ?2",
                params![account, uid],
                |r| r.get(0),
            )
            .optional()?;
        match id {
            Some(id) => self.contact(account, &id),
            None => Ok(None),
        }
    }

    /// Cards as JSContact JSON for export: the server's card, or (for
    /// contacts not on the server yet) the card Tern will create. Of one
    /// account or all, optionally only these ids.
    pub fn contact_cards(&self, account: Option<&str>) -> Result<Vec<(String, Value)>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT account, id, card, pending FROM contact
             WHERE deleted = 0 AND (?1 IS NULL OR account = ?1)
             ORDER BY sort_name, id",
        )?;
        let rows = stmt.query_map(params![account], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, Option<String>>(2)?,
                r.get::<_, Option<String>>(3)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (acc, id, card, pending) = row?;
            let value = match (card, pending) {
                (Some(card), _) => from_json::<Value>(&card)?,
                (None, Some(p)) => {
                    let c: Contact = from_json(&p)?;
                    let book = c.address_book_ids.first().cloned().unwrap_or_default();
                    let mut v = card_for_new(&c, &book);
                    v["id"] = Value::String(id);
                    v
                }
                (None, None) => continue,
            };
            out.push((acc, value));
        }
        Ok(out)
    }

    /// Contacts (any account) having one of these addresses.
    pub fn contacts_by_address(&self, addresses: &[String]) -> Result<Vec<(String, Contact)>> {
        let mut out = Vec::new();
        let mut stmt = self.conn.prepare_cached(
            "SELECT account, id, card, pending FROM contact
             WHERE deleted = 0 AND addresses LIKE ?1 ESCAPE '\\'",
        )?;
        for address in addresses {
            let term = format!("% {} %", like_term(address.trim()));
            let rows = stmt.query_map([term], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                ))
            })?;
            for row in rows {
                let (acc, id, card, pending) = row?;
                if !out
                    .iter()
                    .any(|(a, c): &(String, Contact)| a == &acc && c.id == id)
                {
                    out.push((acc, view(&id, card.as_deref(), pending.as_deref())?));
                }
            }
        }
        Ok(out)
    }

    // --- local edits -----------------------------------------------------------------

    /// Save an edit (or a new contact: empty id) locally; it's pushed on the
    /// next sync. Returns the stored contact (new ones get a `local-` id).
    pub fn save_contact(&self, account: &str, contact: &Contact) -> Result<Contact> {
        let mut c = contact.clone().cleaned();
        if c.uid.is_empty() && (c.id.is_empty() || c.id.starts_with("local-")) {
            // Our own uid, so it can join a group before it's on the server.
            c.uid = new_uid();
        }
        if c.id.is_empty() {
            let n: i64 = self.conn.query_row(
                "SELECT COUNT(*) FROM contact WHERE account = ?1",
                [account],
                |r| r.get(0),
            )?;
            c.id = format!("local-{}-{n}", super::now_millis());
        }
        let (sort_name, addresses) = index_fields(&c);
        self.conn.execute(
            "INSERT INTO contact (account, id, pending, sort_name, addresses) VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT (account, id) DO UPDATE SET pending = excluded.pending, deleted = 0,
                 sort_name = excluded.sort_name, addresses = excluded.addresses",
            params![account, c.id, json(&c), sort_name, addresses],
        )?;
        self.mark_people(&c.addresses())?;
        Ok(c)
    }

    pub fn delete_contact(&self, account: &str, id: &str) -> Result<()> {
        // Never on the server: just forget it.
        self.conn.execute(
            "DELETE FROM contact WHERE account = ?1 AND id = ?2 AND card IS NULL",
            params![account, id],
        )?;
        self.conn.execute(
            "UPDATE contact SET deleted = 1, pending = NULL WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        Ok(())
    }

    pub fn pending_contacts(&self, account: &str) -> Result<Vec<PendingContact>> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT id, card, pending, deleted FROM contact
             WHERE account = ?1 AND (pending IS NOT NULL OR deleted = 1)",
        )?;
        let rows = stmt.query_map([account], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, Option<String>>(1)?,
                r.get::<_, Option<String>>(2)?,
                r.get::<_, bool>(3)?,
            ))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (id, card, pending, deleted) = row?;
            out.push(PendingContact {
                id,
                card: card.map(|c| from_json(&c)).transpose()?,
                edit: pending.map(|p| from_json(&p)).transpose()?,
                deleted,
            });
        }
        Ok(out)
    }

    /// The server accepted `pushed`. `created` is the new card (with its
    /// server id) for a contact that was only local. The pending edit is
    /// cleared unless it changed again meanwhile.
    pub fn contact_pushed(
        &mut self,
        account: &str,
        pushed: &PendingContact,
        created: Option<&Value>,
    ) -> Result<()> {
        let tx = self.conn.transaction()?;
        if pushed.deleted {
            tx.execute(
                "DELETE FROM contact WHERE account = ?1 AND id = ?2 AND deleted = 1",
                params![account, pushed.id],
            )?;
        } else if let Some(card) = created {
            // Replace the local row by the server's card (unless edited again).
            let still: Option<Option<String>> = tx
                .query_row(
                    "SELECT pending FROM contact WHERE account = ?1 AND id = ?2",
                    params![account, pushed.id],
                    |r| r.get(0),
                )
                .optional()?;
            let pushed_json = pushed.edit.as_ref().map(json);
            tx.execute(
                "DELETE FROM contact WHERE account = ?1 AND id = ?2",
                params![account, pushed.id],
            )?;
            upsert_card(&tx, account, card)?;
            if let Some(Some(now)) = still
                && Some(&now) != pushed_json.as_ref()
            {
                // Edited while being created: keep that edit for the new id.
                let mut edit: Contact = from_json(&now)?;
                edit.id = card["id"].as_str().unwrap_or_default().to_owned();
                tx.execute(
                    "UPDATE contact SET pending = ?3 WHERE account = ?1 AND id = ?2",
                    params![account, edit.id, json(&edit)],
                )?;
            }
        } else if let Some(edit) = &pushed.edit {
            tx.execute(
                "UPDATE contact SET pending = NULL WHERE account = ?1 AND id = ?2 AND pending = ?3",
                params![account, pushed.id, json(edit)],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// The server refused the change: drop it (the server's copy is shown again).
    pub fn contact_rejected(&mut self, account: &str, id: &str) -> Result<()> {
        let tx = self.conn.transaction()?;
        tx.execute(
            "DELETE FROM contact WHERE account = ?1 AND id = ?2 AND card IS NULL",
            params![account, id],
        )?;
        tx.execute(
            "UPDATE contact SET pending = NULL, deleted = 0 WHERE account = ?1 AND id = ?2",
            params![account, id],
        )?;
        // Re-index from the server card.
        let card: Option<Option<String>> = tx
            .query_row(
                "SELECT card FROM contact WHERE account = ?1 AND id = ?2",
                params![account, id],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(Some(card)) = card {
            upsert_card(&tx, account, &from_json(&card)?)?;
        }
        tx.commit()?;
        Ok(())
    }

    // --- recipients ------------------------------------------------------------------

    /// Remember who was written to (for suggestions).
    pub fn record_recipients(
        &self,
        account: &str,
        people: &[tern_core::Address],
        at: i64,
    ) -> Result<()> {
        for p in people {
            self.conn.execute(
                "INSERT INTO recipient (account, address, name, uses, last_used) VALUES (?1, ?2, ?3, 1, ?4)
                 ON CONFLICT (account, address) DO UPDATE SET uses = uses + 1,
                     last_used = excluded.last_used, name = COALESCE(excluded.name, name)",
                params![account, p.email.trim().to_lowercase(), p.name, at],
            )?;
        }
        // People written to are never sorted out of the People tab.
        let written: Vec<String> = people.iter().map(|p| p.email.clone()).collect();
        self.mark_people(&written)?;
        Ok(())
    }

    /// Address suggestions for `query` (start of a word of the name, or of
    /// the address), across all accounts: contacts first, then people written
    /// to (from this device, in cached Sent mail, or replied to), most used first.
    pub fn suggest_addresses(&self, query: &str, limit: u32) -> Result<Vec<Suggestion>> {
        let q = query.trim().to_lowercase();
        if q.is_empty() {
            return Ok(vec![]);
        }
        let starts = |text: &str| {
            text.to_lowercase()
                .split(|c: char| {
                    c.is_whitespace() || matches!(c, '.' | '-' | '_' | '@' | '"' | '\'')
                })
                .any(|w| w.starts_with(&q))
                || text.to_lowercase().starts_with(&q)
        };
        let mut out: Vec<Suggestion> = Vec::new();
        let push = |s: Suggestion, out: &mut Vec<Suggestion>| {
            if !out
                .iter()
                .any(|o| o.members.is_none() && o.email.eq_ignore_ascii_case(&s.email))
            {
                out.push(s);
            }
        };

        // Groups whose name matches: choosing one adds every member.
        for (account, g) in self.contact_groups(None, &q, 50)? {
            if !starts(&g.display_name) {
                continue;
            }
            let (members, _) = self.group_members(&account, &g.id)?;
            let addresses: Vec<tern_core::Address> = members
                .iter()
                .filter_map(|m| {
                    let email = m.emails.first()?.value.clone();
                    let name = (!m.display_name.is_empty() && m.display_name != email)
                        .then(|| m.display_name.clone());
                    Some(tern_core::Address { name, email })
                })
                .collect();
            if !addresses.is_empty() {
                out.push(Suggestion {
                    name: Some(g.display_name.clone()),
                    email: String::new(),
                    contact: true,
                    members: Some(addresses),
                });
            }
        }

        for (_, c) in self.contacts(None, None, &q, 200)? {
            let name_hit = starts(&c.display_name);
            for e in &c.emails {
                if name_hit || starts(&e.value) {
                    let name = (!c.display_name.is_empty() && c.display_name != e.value)
                        .then(|| c.display_name.clone());
                    push(
                        Suggestion {
                            name,
                            email: e.value.clone(),
                            contact: true,
                            members: None,
                        },
                        &mut out,
                    );
                }
            }
        }

        let term = format!("%{}%", like_term(&q));
        let mut stmt = self.conn.prepare_cached(
            "SELECT address, MAX(name), SUM(uses) AS n, MAX(last_used) AS t FROM (
                SELECT address, name, uses, last_used FROM recipient
                UNION ALL
                SELECT lower(json_extract(r.value, '$.email')), json_extract(r.value, '$.name'), 1, e.received_at
                FROM email e
                JOIN email_mailbox m ON m.account = e.account AND m.email_id = e.id
                JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id AND b.role = 'sent',
                     json_each(e.recipients) r
                UNION ALL
                -- People you replied to (not every sender: that would suggest newsletters).
                SELECT lower(json_extract(f.value, '$.email')), json_extract(f.value, '$.name'), 1, e.received_at
                FROM email e, json_each(e.sender) f
                WHERE e.answered = 1
             )
             WHERE address LIKE ?1 ESCAPE '\\' OR lower(name) LIKE ?1 ESCAPE '\\'
             GROUP BY address ORDER BY n DESC, t DESC LIMIT 200",
        )?;
        let rows = stmt.query_map([term], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?))
        })?;
        for row in rows {
            let (email, name) = row?;
            if starts(&email) || name.as_deref().is_some_and(starts) {
                let name = name.filter(|n| !n.is_empty() && !n.eq_ignore_ascii_case(&email));
                push(
                    Suggestion {
                        name,
                        email,
                        contact: false,
                        members: None,
                    },
                    &mut out,
                );
            }
        }
        out.truncate(limit as usize);
        Ok(out)
    }
}

fn set_state(tx: &Transaction, account: &str, kind: StateKind, state: &str) -> Result<()> {
    tx.execute(
        "INSERT INTO sync_state (account, kind, state) VALUES (?1, ?2, ?3)
         ON CONFLICT (account, kind) DO UPDATE SET state = excluded.state",
        params![account, kind.as_str(), state],
    )?;
    Ok(())
}
