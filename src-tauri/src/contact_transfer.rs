//! Contact groups for the UI, and vCard import / export.
//!
//! Import: the user picks a .vcf (Rust dialog), the server parses it
//! (`ContactCard/parse`), the UI shows what's in it with duplicates (same
//! email address or uid in that account), and the chosen cards are created
//! (or merged into the existing card) as the server parsed them, so
//! everything in the file survives. Online only.
//! Export: cached cards → vCard 4.0 (`tern_core::cards_to_vcard`), saved
//! where the user says. Works offline (photos not cached yet are left out).

use std::collections::HashMap;
use std::sync::Mutex;

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tauri::{AppHandle, Manager};
use tauri_plugin_dialog::DialogExt;
use tern_core::{Contact, contact_from_card, merge_patch, normalize_imported};
use tern_jmap::CardSet;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::contacts::ContactRow;
use crate::error::{CommandError, ErrorKind};

/// Biggest .vcf Tern imports (Stalwart takes 10 MB per request anyway).
const MAX_IMPORT: u64 = 10 * 1024 * 1024;
/// Cards per `ContactCard/set`, and roughly the most JSON per request.
const CHUNK_CARDS: usize = 100;
const CHUNK_BYTES: usize = 4 * 1024 * 1024;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GroupMembers {
    pub members: Vec<Contact>,
    /// Member uids matching no cached contact (other address books or apps).
    pub unknown: usize,
}

pub async fn groups(
    svc: &AccountService,
    account: Option<String>,
) -> Result<Vec<ContactRow>, CommandError> {
    let rows = with_db(svc.db(), move |s| {
        s.contact_groups(account.as_deref(), "", 1000)
    })
    .await?;
    Ok(rows
        .into_iter()
        .map(|(account, contact)| ContactRow { account, contact })
        .collect())
}

pub async fn group_members(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<GroupMembers, CommandError> {
    let k = svc.require(account).await?.key.as_str().to_owned();
    let id = id.to_owned();
    let (members, unknown) = with_db(svc.db(), move |s| s.group_members(&k, &id)).await?;
    Ok(GroupMembers { members, unknown })
}

// --- import ------------------------------------------------------------------------

/// A card found in the file.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportCard {
    pub index: usize,
    pub name: String,
    pub emails: Vec<String>,
    pub is_group: bool,
    /// An existing contact with the same address (or uid).
    pub duplicate: Option<Duplicate>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Duplicate {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportPreview {
    pub account: String,
    pub file_name: String,
    pub cards: Vec<ImportCard>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ImportAction {
    Skip,
    /// Add what's new to the existing contact.
    Merge,
    /// Create it anyway (a second card).
    Import,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportChoice {
    pub index: usize,
    pub action: ImportAction,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportSummary {
    pub created: usize,
    pub merged: usize,
    pub skipped: usize,
    /// "name: reason" for cards the server refused.
    pub failed: Vec<String>,
}

struct PendingImport {
    account: String,
    cards: Vec<Value>,
    duplicates: Vec<Option<Duplicate>>,
}

/// The parsed file between preview and import (one import at a time).
static PENDING: Mutex<Option<PendingImport>> = Mutex::new(None);

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "importing contacts needs a connection to the server",
    )
}

/// Pick a .vcf and let the server read it. None: cancelled.
pub async fn import_open(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
) -> Result<Option<ImportPreview>, CommandError> {
    let k = svc.require(account).await?.key.as_str().to_owned();
    let engine = svc.engine(account).ok_or_else(offline)?;
    if !engine.server().supports_contacts_parse() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "this server can't read vCard files",
        ));
    }
    let picked = tokio::task::spawn_blocking(move || {
        let mut dialog = app.dialog().file().add_filter("vCard", &["vcf", "vcard"]);
        if let Some(window) = crate::windows::dialog_parent(&app) {
            dialog = dialog.set_parent(&window);
        }
        dialog.blocking_pick_file().and_then(|p| p.into_path().ok())
    })
    .await?;
    let Some(path) = picked else {
        return Ok(None);
    };
    let file_name = path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let p = path.clone();
    let data = tokio::task::spawn_blocking(move || -> std::io::Result<Vec<u8>> {
        if std::fs::metadata(&p)?.len() > MAX_IMPORT {
            return Err(std::io::Error::other("too big"));
        }
        std::fs::read(&p)
    })
    .await?
    .map_err(|e| {
        CommandError::new(
            ErrorKind::InvalidInput,
            format!("could not read the file: {e}"),
        )
    })?;
    let mut cards = engine.server().parse_vcards(data).await?;
    if cards.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            format!("no contacts found: {file_name}"),
        ));
    }
    for card in &mut cards {
        normalize_imported(card);
    }

    // Duplicates in this account: same uid, else a shared email address.
    let probe: Vec<(String, Vec<String>)> = cards
        .iter()
        .map(|c| {
            let view = contact_from_card(c);
            (view.uid.clone(), view.addresses())
        })
        .collect();
    let k2 = k.clone();
    let duplicates: Vec<Option<Duplicate>> = with_db(svc.db(), move |s| {
        let mut out = Vec::new();
        for (uid, addresses) in &probe {
            let by_uid = if uid.is_empty() {
                None
            } else {
                s.contact_by_uid(&k2, uid)?
            };
            let found = match by_uid {
                Some(c) => Some(c),
                None if addresses.is_empty() => None,
                None => s
                    .contacts_by_address(addresses)?
                    .into_iter()
                    .find(|(acc, _)| acc == &k2)
                    .map(|(_, c)| c),
            };
            out.push(found.map(|c| Duplicate {
                id: c.id,
                name: c.display_name,
            }));
        }
        Ok(out)
    })
    .await?;

    let preview = ImportPreview {
        account: account.to_owned(),
        file_name,
        cards: cards
            .iter()
            .zip(&duplicates)
            .enumerate()
            .map(|(index, (card, dup))| {
                let view = contact_from_card(card);
                ImportCard {
                    index,
                    name: view.display_name.clone(),
                    emails: view.emails.iter().map(|e| e.value.clone()).collect(),
                    is_group: view.is_group,
                    duplicate: dup.clone(),
                }
            })
            .collect(),
    };
    *PENDING.lock().unwrap() = Some(PendingImport {
        account: account.to_owned(),
        cards,
        duplicates,
    });
    Ok(Some(preview))
}

/// Create / merge the previewed cards into `address_book`.
pub async fn import_run(
    svc: &AccountService,
    account: &str,
    address_book: &str,
    choices: Vec<ImportChoice>,
) -> Result<ImportSummary, CommandError> {
    let k = svc.require(account).await?.key.as_str().to_owned();
    let engine = svc.engine(account).ok_or_else(offline)?;
    let Some(pending) = PENDING
        .lock()
        .unwrap()
        .take()
        .filter(|p| p.account == account)
    else {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "choose the file to import again",
        ));
    };
    let chosen: HashMap<usize, ImportAction> =
        choices.into_iter().map(|c| (c.index, c.action)).collect();
    let existing: HashMap<String, Value> = {
        let k = k.clone();
        with_db(svc.db(), move |s| s.contact_cards(Some(&k)))
            .await?
            .into_iter()
            .filter_map(|(_, c)| Some((c["id"].as_str()?.to_owned(), c)))
            .collect()
    };

    let mut summary = ImportSummary::default();
    let mut names: HashMap<String, String> = HashMap::new();
    let mut sets: Vec<CardSet> = vec![CardSet::default()];
    let mut size = 0;
    for (i, mut card) in pending.cards.into_iter().enumerate() {
        let dup = &pending.duplicates[i];
        let action = chosen.get(&i).copied().unwrap_or(if dup.is_some() {
            ImportAction::Skip
        } else {
            ImportAction::Import
        });
        let name = contact_from_card(&card).display_name;
        let set = sets.last_mut().expect("a set");
        match (action, dup) {
            (ImportAction::Skip, _) => {
                summary.skipped += 1;
                continue;
            }
            (ImportAction::Merge, Some(d)) => {
                match existing.get(&d.id) {
                    // Only cards on the server can be patched.
                    Some(old) if !d.id.starts_with("local-") => {
                        let patch = merge_patch(old, &card);
                        if patch.is_empty() {
                            summary.merged += 1;
                            continue;
                        }
                        size += Value::Object(patch.clone()).to_string().len();
                        names.insert(d.id.clone(), name);
                        set.update.push((d.id.clone(), patch));
                    }
                    _ => {
                        summary.skipped += 1;
                        continue;
                    }
                }
            }
            (_, dup) => {
                if dup.is_some() {
                    // A second card: the server refuses a uid twice in a book.
                    if let Some(o) = card.as_object_mut() {
                        o.remove("uid");
                    }
                }
                card["addressBookIds"] = json!({ address_book: true });
                size += card.to_string().len();
                let key = format!("i{i}");
                names.insert(key.clone(), name);
                set.create.push((key, card));
            }
        }
        if set.create.len() + set.update.len() >= CHUNK_CARDS || size >= CHUNK_BYTES {
            sets.push(CardSet::default());
            size = 0;
        }
    }

    for set in sets.iter().filter(|s| **s != CardSet::default()) {
        let result = engine.server().set_cards(set).await?;
        for (key, _) in &set.create {
            if let Some(reason) = result.failed.get(key) {
                summary.failed.push(format!("{}: {reason}", names[key]));
            } else {
                summary.created += 1;
            }
        }
        for (id, _) in &set.update {
            if let Some(reason) = result.failed.get(id) {
                summary.failed.push(format!("{}: {reason}", names[id]));
            } else {
                summary.merged += 1;
            }
        }
    }
    // The session pulls the new cards (and the photos' blob ids).
    svc.kick(account).await;
    Ok(summary)
}

// --- export ------------------------------------------------------------------------

/// vCard 4.0 for cached cards (account key, card JSON); photos stored as
/// blobs go in as data: URLs (cached, else downloaded).
pub(crate) async fn vcard_text(
    svc: &AccountService,
    cards: Vec<(String, serde_json::Value)>,
) -> String {
    let mut with_photos = Vec::with_capacity(cards.len());
    for (acc, card) in cards {
        let photo = match card["media"].as_object().and_then(|m| {
            m.values()
                .find(|v| v["kind"] == "photo" && v["blobId"].is_string())
                .cloned()
        }) {
            Some(m) => {
                let blob = m["blobId"].as_str().unwrap_or_default();
                let mime = m["mediaType"]
                    .as_str()
                    .unwrap_or("application/octet-stream");
                crate::mail::cached_blob(svc, &acc, &acc, blob, mime)
                    .await
                    .and_then(|b| {
                        let mime = crate::remote::sniff_image(&b)?;
                        (b.len() <= tern_render::MAX_INLINE_IMAGE)
                            .then(|| tern_render::data_url(mime, &b))
                    })
            }
            None => None,
        };
        with_photos.push((card, photo));
    }
    tern_core::cards_to_vcard(&with_photos)
}

/// The cards of one account (or all), or of one group (its card and its
/// members), as one vCard 4.0 file the user saves. Returns the path.
pub async fn export(
    app: AppHandle,
    svc: &AccountService,
    account: Option<String>,
    group: Option<String>,
) -> Result<Option<String>, CommandError> {
    let key = match &account {
        Some(a) => Some(svc.require(a).await?.key.as_str().to_owned()),
        None => None,
    };
    if group.is_some() && key.is_none() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "a group belongs to an account",
        ));
    }
    let (k, g) = (key.clone(), group.clone());
    let (cards, file_stem) = with_db(svc.db(), move |s| {
        let all = s.contact_cards(k.as_deref())?;
        let Some(group_id) = g else {
            return Ok((all, "contacts".to_owned()));
        };
        let k = k.unwrap_or_default();
        let Some(grp) = s.contact(&k, &group_id)? else {
            return Ok((vec![], String::new()));
        };
        let picked = all
            .into_iter()
            .filter(|(_, c)| {
                c["id"] == group_id.as_str()
                    || c["uid"]
                        .as_str()
                        .is_some_and(|u| grp.members.iter().any(|m| m == u))
            })
            .collect();
        Ok((picked, grp.display_name))
    })
    .await?;
    if cards.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "there are no contacts to export",
        ));
    }

    let text = vcard_text(svc, cards).await;

    let file_name = crate::mail::safe_file_name(Some(&format!("{file_stem}.vcf")));
    let dialog_app = app.clone();
    let Some(target) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app
            .dialog()
            .file()
            .set_file_name(file_name)
            .add_filter("vCard", &["vcf"]);
        let path = dialog_app.path();
        if let Ok(dir) = path.document_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        if let Some(window) = crate::windows::dialog_parent(&dialog_app) {
            dialog = dialog.set_parent(&window);
        }
        dialog.blocking_save_file()
    })
    .await?
    else {
        return Ok(None);
    };
    let path = target
        .into_path()
        .map_err(|e| CommandError::new(ErrorKind::Storage, e.to_string()))?;
    let written = path.clone();
    tokio::task::spawn_blocking(move || std::fs::write(&written, text))
        .await?
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Storage,
                format!("could not save {}: {e}", path.display()),
            )
        })?;
    Ok(Some(path.display().to_string()))
}
