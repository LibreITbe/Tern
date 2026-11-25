//! Contacts sync: push local edits (create / patch / destroy), then pull
//! the server's changes. Only for servers with JMAP Contacts.

use std::collections::HashMap;

use tern_core::{card_for_new, patch_for};
use tern_jmap::{CardSet, JmapError, MailServer};
use tern_store::{PendingContact, StateKind};

use crate::{SyncEngine, SyncError, with_db};

impl<S: MailServer> SyncEngine<S> {
    /// Returns whether contacts changed locally, and refused edits.
    pub(crate) async fn sync_contacts(&self) -> Result<(bool, Vec<String>), SyncError> {
        if !self.server.supports_contacts() {
            return Ok((false, vec![]));
        }
        let rejected = self.push_contacts().await?;
        let pulled = self.pull_contacts().await?;
        Ok((pulled || !rejected.is_empty(), rejected))
    }

    async fn default_address_book(&self) -> Result<Option<String>, SyncError> {
        let account = self.account.clone();
        let mut books = with_db(&self.db, move |s| s.address_books(&account)).await?;
        if books.is_empty() {
            books = self.server.address_books().await?;
            let (account, b) = (self.account.clone(), books.clone());
            with_db(&self.db, move |s| s.replace_address_books(&account, &b)).await?;
        }
        Ok(books
            .iter()
            .find(|b| b.is_default && b.may_write)
            .or_else(|| books.iter().find(|b| b.may_write))
            .map(|b| b.id.clone()))
    }

    async fn push_contacts(&self) -> Result<Vec<String>, SyncError> {
        let account = self.account.clone();
        let pending = with_db(&self.db, move |s| s.pending_contacts(&account)).await?;
        if pending.is_empty() {
            return Ok(vec![]);
        }
        let mut set = CardSet::default();
        // Which pending item each request key belongs to.
        let mut keys: HashMap<String, usize> = HashMap::new();
        let mut unchanged = Vec::new();
        let mut book: Option<Option<String>> = None;
        for (i, p) in pending.iter().enumerate() {
            match (&p.card, &p.edit, p.deleted) {
                (Some(_), _, true) => {
                    set.destroy.push(p.id.clone());
                    keys.insert(p.id.clone(), i);
                }
                (None, Some(edit), false) => {
                    if book.is_none() {
                        book = Some(self.default_address_book().await?);
                    }
                    let target = edit
                        .address_book_ids
                        .first()
                        .cloned()
                        .or_else(|| book.clone().flatten());
                    let Some(target) = target else {
                        continue; // no writable address book (yet)
                    };
                    let key = format!("n{i}");
                    set.create.push((key.clone(), card_for_new(edit, &target)));
                    keys.insert(key, i);
                }
                (Some(card), Some(edit), false) => {
                    let patch = patch_for(card, edit);
                    if patch.is_empty() {
                        unchanged.push(i);
                    } else {
                        set.update.push((p.id.clone(), patch));
                        keys.insert(p.id.clone(), i);
                    }
                }
                _ => {}
            }
        }
        let mut rejected = Vec::new();
        let result = if set == CardSet::default() {
            Default::default()
        } else {
            // Network trouble keeps everything pending (the error aborts the sync).
            self.server.set_cards(&set).await?
        };
        let mut done: Vec<(PendingContact, Option<serde_json::Value>)> = unchanged
            .into_iter()
            .map(|i| (pending[i].clone(), None))
            .collect();
        let mut refused: Vec<String> = Vec::new();
        for (key, i) in keys {
            let p = &pending[i];
            if let Some(reason) = result.failed.get(&key) {
                let name = p
                    .edit
                    .as_ref()
                    .map(|e| e.clone().cleaned().display_name)
                    .filter(|n| !n.is_empty())
                    .unwrap_or_else(|| "a contact".into());
                rejected.push(format!(
                    "Couldn't {} {name}: {reason}",
                    if p.deleted { "delete" } else { "save" }
                ));
                refused.push(p.id.clone());
            } else {
                done.push((p.clone(), result.created.get(&key).cloned()));
            }
        }
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            for (p, created) in &done {
                s.contact_pushed(&account, p, created.as_ref())?;
            }
            for id in &refused {
                s.contact_rejected(&account, id)?;
            }
            Ok(())
        })
        .await?;
        Ok(rejected)
    }

    /// Bring the cached cards up to date. Returns whether anything changed.
    async fn pull_contacts(&self) -> Result<bool, SyncError> {
        let account = self.account.clone();
        let state = with_db(&self.db, move |s| s.state(&account, StateKind::ContactCard)).await?;
        if let Some(since) = &state {
            match self.server.card_changes(since).await {
                Ok(ch) => {
                    if ch.changed.is_empty() && ch.destroyed.is_empty() {
                        if ch.new_state != *since {
                            let (account, st) = (self.account.clone(), ch.new_state);
                            with_db(&self.db, move |s| {
                                s.apply_card_changes(&account, &[], &[], &st)
                            })
                            .await?;
                        }
                        return Ok(false);
                    }
                    self.refresh_address_books().await?;
                    let account = self.account.clone();
                    with_db(&self.db, move |s| {
                        s.apply_card_changes(&account, &ch.changed, &ch.destroyed, &ch.new_state)
                    })
                    .await?;
                    return Ok(true);
                }
                Err(JmapError::CannotCalculateChanges) => {}
                Err(e) => return Err(e.into()),
            }
        }
        self.refresh_address_books().await?;
        let all = self.server.all_cards().await?;
        let account = self.account.clone();
        with_db(&self.db, move |s| {
            s.replace_cards(&account, &all.list, &all.state)
        })
        .await?;
        Ok(true)
    }

    async fn refresh_address_books(&self) -> Result<(), SyncError> {
        let books = self.server.address_books().await?;
        let account = self.account.clone();
        with_db(&self.db, move |s| s.replace_address_books(&account, &books)).await
    }
}
