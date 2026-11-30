//! Spaces (`tern_core::Space`): the conversations that involve a space's people,
//! and domain suggestions for new spaces. Cache only.

use std::collections::{HashMap, HashSet};

use rusqlite::params;
use serde::Serialize;
use tern_core::{Address, EmailSummary, SHARED_MAIL_DOMAINS, Space};

use super::{Result, Store};

/// Conversations with a space's people (newest message per conversation).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct SpaceMail {
    /// (account, newest email), newest first, at most the limit asked.
    pub threads: Vec<(String, EmailSummary)>,
    /// All matching conversations in the cache.
    pub total: u32,
    /// Matching conversations with mail this calendar year (since `year_start`).
    pub this_year: u32,
    /// Newest matching message (unix seconds).
    pub last: Option<i64>,
}

/// A domain you mail with a lot that has no space yet.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceSuggestion {
    pub domain: String,
    /// A display name from their mail ("Acme Corp", or a person's name).
    pub name: Option<String>,
    pub conversations: u32,
    pub people: u32,
}

/// Mail outside Drafts, Trash and Junk (a deleted conversation isn't the client's story).
const KEPT: &str = "EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailbox_id
                     WHERE m.account = e.account AND m.email_id = e.id
                       AND (b.role IS NULL OR b.role NOT IN ('drafts', 'trash', 'junk')))";

fn addresses(json: &str) -> Vec<Address> {
    serde_json::from_str(json).unwrap_or_default()
}

impl Store {
    pub fn space_mail(
        &self,
        accounts: &[String],
        space: &Space,
        limit: usize,
        year_start: i64,
    ) -> Result<SpaceMail> {
        // A loose text match narrows it down; the addresses are checked exactly below.
        let patterns: Vec<String> = space
            .domains
            .iter()
            .chain(&space.addresses)
            .cloned()
            .collect();
        let mut out = SpaceMail::default();
        if patterns.is_empty() {
            return Ok(out);
        }
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT e.account, e.id, e.thread_id, e.received_at, e.sender, e.recipients
             FROM email e
             WHERE EXISTS (SELECT 1 FROM json_each(?1) p WHERE instr(lower(e.sender || e.recipients), p.value) > 0)
               AND {KEPT}
             ORDER BY e.received_at DESC
             LIMIT 20000"
        ))?;
        let patterns = serde_json::to_string(&patterns).unwrap_or_default();
        let rows = stmt.query_map(params![patterns], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, i64>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, String>(5)?,
            ))
        })?;
        let mut seen: HashSet<(String, String)> = HashSet::new();
        let mut newest: Vec<(String, String)> = Vec::new();
        for row in rows {
            let (account, id, thread, at, sender, recipients) = row?;
            if !accounts.contains(&account) {
                continue;
            }
            let involved = addresses(&sender)
                .iter()
                .chain(addresses(&recipients).iter())
                .any(|a| space.matches(&a.email));
            if !involved {
                continue;
            }
            if !seen.insert((account.clone(), thread)) {
                continue;
            }
            out.total += 1;
            out.last = Some(out.last.map_or(at, |l| l.max(at)));
            if at >= year_start {
                out.this_year += 1;
            }
            if newest.len() < limit {
                newest.push((account, id));
            }
        }
        for (account, id) in newest {
            if let Some(mut email) = super::queue::load_emails(&self.conn, &account, &[id])?.pop() {
                super::split::fill_split(&self.conn, &account, std::slice::from_mut(&mut email))?;
                out.threads.push((account, email));
            }
        }
        Ok(out)
    }

    /// Domains in your mail since `since` with at least three conversations, most
    /// first, leaving out shared mail providers, `skip` (your own domains, existing
    /// spaces) and automated senders.
    pub fn space_suggestions(
        &self,
        accounts: &[String],
        since: i64,
        skip: &[String],
    ) -> Result<Vec<SpaceSuggestion>> {
        let mut stmt = self.conn.prepare_cached(&format!(
            "SELECT e.account, e.thread_id, e.sender, e.recipients, e.category
             FROM email e
             WHERE e.received_at >= ?1 AND {KEPT}
             ORDER BY e.received_at DESC
             LIMIT 20000"
        ))?;
        let rows = stmt.query_map(params![since], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
            ))
        })?;
        #[derive(Default)]
        struct Tally {
            threads: HashSet<(String, String)>,
            people: HashSet<String>,
            names: HashMap<String, u32>,
        }
        let mut by_domain: HashMap<String, Tally> = HashMap::new();
        for row in rows {
            let (account, thread, sender, recipients, category) = row?;
            // Newsletters and notifications don't make a client.
            if !accounts.contains(&account) || category != "people" {
                continue;
            }
            for a in addresses(&sender).into_iter().chain(addresses(&recipients)) {
                let email = a.email.to_lowercase();
                let Some((local, domain)) = email.rsplit_once('@') else {
                    continue;
                };
                if SHARED_MAIL_DOMAINS.contains(&domain)
                    || skip
                        .iter()
                        .any(|s| domain == s || domain.ends_with(&format!(".{s}")))
                    || local.contains("noreply")
                    || local.contains("no-reply")
                {
                    continue;
                }
                let t = by_domain.entry(domain.to_owned()).or_default();
                t.threads.insert((account.clone(), thread.clone()));
                t.people.insert(email.clone());
                if let Some(n) = a.name.filter(|n| !n.trim().is_empty() && !n.contains('@')) {
                    *t.names.entry(n.trim().to_owned()).or_default() += 1;
                }
            }
        }
        let mut out: Vec<SpaceSuggestion> = by_domain
            .into_iter()
            .filter(|(_, t)| t.threads.len() >= 3)
            .map(|(domain, t)| SpaceSuggestion {
                name: t
                    .names
                    .into_iter()
                    .max_by(|a, b| a.1.cmp(&b.1).then(b.0.cmp(&a.0)))
                    .map(|(n, _)| n),
                conversations: t.threads.len() as u32,
                people: t.people.len() as u32,
                domain,
            })
            .collect();
        out.sort_by(|a, b| {
            b.conversations
                .cmp(&a.conversations)
                .then(a.domain.cmp(&b.domain))
        });
        out.truncate(8);
        Ok(out)
    }
}
