//! Contacts for the UI: address books, the contact list, editing (saved
//! locally, pushed by the session), photos, address suggestions and "is this
//! sender a contact" lookups.

use serde::Serialize;
use tern_core::{AddressBook, Contact, ContactEntry, Label};
use tern_store::Suggestion;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::{CommandError, ErrorKind};

/// Photos bigger than this aren't shown.
const MAX_PHOTO: usize = tern_render::MAX_INLINE_IMAGE;

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ContactRow {
    pub account: String,
    #[serde(flatten)]
    pub contact: Contact,
}

/// A known person for an address: which contact (and whether it has a photo).
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Person {
    pub email: String,
    pub account: String,
    pub contact_id: String,
    pub name: String,
    pub has_photo: bool,
}

async fn require(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    Ok(svc.require(account).await?.key.as_str().to_owned())
}

fn changed(svc: &AccountService, account: &str) {
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: false,
        emails: false,
        threads: false,
        contacts: true,
        files: false,
        calendars: false,
        identities: false,
    });
}

pub async fn address_books(
    svc: &AccountService,
    account: &str,
) -> Result<Vec<AddressBook>, CommandError> {
    let k = require(svc, account).await?;
    Ok(with_db(svc.db(), move |s| s.address_books(&k)).await?)
}

pub async fn list(
    svc: &AccountService,
    account: Option<String>,
    address_book: Option<String>,
    query: String,
    limit: u32,
) -> Result<Vec<ContactRow>, CommandError> {
    let rows = with_db(svc.db(), move |s| {
        s.contacts(account.as_deref(), address_book.as_deref(), &query, limit)
    })
    .await?;
    Ok(rows
        .into_iter()
        .map(|(account, contact)| ContactRow { account, contact })
        .collect())
}

pub async fn get(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Option<Contact>, CommandError> {
    let (k, id) = (require(svc, account).await?, id.to_owned());
    Ok(with_db(svc.db(), move |s| s.contact(&k, &id)).await?)
}

/// Save locally (pushed to the server by the session). Returns the stored
/// contact; new ones get a temporary `local-` id until the server has them.
pub async fn save(
    svc: &AccountService,
    account: &str,
    mut contact: Contact,
) -> Result<Contact, CommandError> {
    let k = require(svc, account).await?;
    if let Some(photo) = contact.new_photo.as_deref().filter(|p| !p.is_empty()) {
        check_photo_url(photo)?;
    }
    for e in &contact.emails {
        let v = e.value.trim();
        if !v.is_empty() && tern_core::parse_addresses(v).map(|a| a.len()).ok() != Some(1) {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                format!("not a valid email address: {v}"),
            ));
        }
    }
    contact = contact.cleaned();
    if contact.is_group && contact.display_name.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "give the group a name",
        ));
    }
    if contact.display_name.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "give the contact a name or an email address",
        ));
    }
    let stored = with_db(svc.db(), move |s| s.save_contact(&k, &contact)).await?;
    changed(svc, account);
    svc.kick(account).await;
    Ok(stored)
}

pub async fn delete(svc: &AccountService, account: &str, id: &str) -> Result<(), CommandError> {
    let (k, id) = (require(svc, account).await?, id.to_owned());
    with_db(svc.db(), move |s| s.delete_contact(&k, &id)).await?;
    changed(svc, account);
    svc.kick(account).await;
    Ok(())
}

/// "Add to contacts" from a message: a new contact with this name and address.
pub async fn add_person(
    svc: &AccountService,
    account: &str,
    name: Option<String>,
    email: &str,
) -> Result<Contact, CommandError> {
    let name = name.unwrap_or_default();
    let name = name.trim();
    // "Carol Jones" → given "Carol", surname "Jones".
    let (given, surname) = match name.rsplit_once(' ') {
        Some((g, s)) if !name.contains('@') => (g.trim().to_owned(), s.trim().to_owned()),
        _ if !name.contains('@') => (name.to_owned(), String::new()),
        _ => (String::new(), String::new()),
    };
    let contact = Contact {
        given,
        surname,
        emails: vec![ContactEntry {
            key: None,
            value: email.trim().to_owned(),
            label: Label::Other,
        }],
        ..Default::default()
    };
    save(svc, account, contact).await
}

pub async fn suggest(
    svc: &AccountService,
    query: String,
    limit: u32,
) -> Result<Vec<Suggestion>, CommandError> {
    Ok(with_db(svc.db(), move |s| s.suggest_addresses(&query, limit)).await?)
}

/// Which of these addresses belong to contacts (any account).
pub async fn people(
    svc: &AccountService,
    addresses: Vec<String>,
) -> Result<Vec<Person>, CommandError> {
    let wanted: Vec<String> = addresses.iter().map(|a| a.trim().to_lowercase()).collect();
    let w = wanted.clone();
    let found = with_db(svc.db(), move |s| s.contacts_by_address(&w)).await?;
    let mut out = Vec::new();
    for email in wanted {
        if let Some((account, c)) = found.iter().find(|(_, c)| c.addresses().contains(&email)) {
            out.push(Person {
                email,
                account: account.clone(),
                contact_id: c.id.clone(),
                name: c.display_name.clone(),
                has_photo: c.photo.is_some(),
            });
        }
    }
    Ok(out)
}

fn check_photo_url(url: &str) -> Result<(), CommandError> {
    // Raster types only, at most 5 MB, and the bytes must really be an image.
    match tern_render::decode_data_image(url) {
        Some((_, bytes)) if crate::remote::sniff_image(&bytes).is_some() => Ok(()),
        _ => Err(CommandError::new(
            ErrorKind::InvalidInput,
            "photos must be PNG, JPEG, GIF or WebP images up to 5 MB",
        )),
    }
}

/// The stored photo of the first contact (any account) with this address: raster
/// bytes from the blob cache or a `data:` URI; never fetched from a link. For the
/// new-mail notification's picture.
#[cfg(target_os = "linux")]
pub async fn photo_for_address(svc: &AccountService, address: &str) -> Option<Vec<u8>> {
    let a = address.to_lowercase();
    let found = with_db(svc.db(), move |s| s.contacts_by_address(&[a]))
        .await
        .ok()?;
    for (account, contact) in found {
        let Some(photo) = contact.photo else { continue };
        let bytes = if let Some(blob) = &photo.blob_id {
            let k = require(svc, &account).await.ok()?;
            let mime = photo
                .media_type
                .as_deref()
                .unwrap_or("application/octet-stream");
            crate::mail::cached_blob(svc, &account, &k, blob, mime).await
        } else {
            photo
                .uri
                .as_deref()
                .and_then(tern_render::decode_data_image)
                .map(|(_, b)| b)
        };
        if let Some(b) =
            bytes.filter(|b| b.len() <= MAX_PHOTO && crate::remote::sniff_image(b).is_some())
        {
            return Some(b);
        }
    }
    None
}

/// The contact's photo as a `data:` URL (downloaded once and cached). Only
/// raster images; `http(s)` photo links are never fetched (privacy).
pub async fn photo(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Option<String>, CommandError> {
    let k = require(svc, account).await?;
    let Some(contact) = get(svc, account, id).await? else {
        return Ok(None);
    };
    // A photo chosen in the editor but not pushed yet.
    if let Some(url) = contact.new_photo.as_deref() {
        return Ok((!url.is_empty() && check_photo_url(url).is_ok()).then(|| url.to_owned()));
    }
    let Some(photo) = contact.photo else {
        return Ok(None);
    };
    let bytes = if let Some(blob) = &photo.blob_id {
        let mime = photo
            .media_type
            .as_deref()
            .unwrap_or("application/octet-stream");
        crate::mail::cached_blob(svc, account, &k, blob, mime).await
    } else if let Some(url) = photo.uri.as_deref().filter(|u| u.starts_with("data:")) {
        return Ok(check_photo_url(url).is_ok().then(|| url.to_owned()));
    } else {
        None
    };
    Ok(bytes.and_then(|b| {
        let mime = crate::remote::sniff_image(&b)?;
        (b.len() <= MAX_PHOTO).then(|| tern_render::data_url(mime, &b))
    }))
}

/// Contacts that are probably the same person, per account.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DuplicateGroup {
    pub account: String,
    pub reason: tern_core::DuplicateReason,
    pub contacts: Vec<Contact>,
}

/// Probable duplicates in one account (or all), from the cache.
pub async fn duplicates(
    svc: &AccountService,
    account: Option<String>,
) -> Result<Vec<DuplicateGroup>, CommandError> {
    let rows = with_db(svc.db(), move |s| {
        s.contacts(account.as_deref(), None, "", u32::MAX)
    })
    .await?;
    let mut by_account: std::collections::BTreeMap<String, Vec<Contact>> = Default::default();
    for (acc, c) in rows {
        by_account.entry(acc).or_default().push(c);
    }
    let mut out = Vec::new();
    for (acc, list) in by_account {
        for (idx, reason) in tern_core::duplicate_groups(&list) {
            out.push(DuplicateGroup {
                account: acc.clone(),
                reason,
                contacts: idx.into_iter().map(|i| list[i].clone()).collect(),
            });
        }
    }
    Ok(out)
}

/// Merge `others` into `keep` (one account): their details are added, group
/// memberships move to `keep`, and they are deleted. Saved locally, pushed
/// to the server by the session (offline too).
pub async fn merge(
    svc: &AccountService,
    account: &str,
    keep: String,
    others: Vec<String>,
) -> Result<Contact, CommandError> {
    let k = require(svc, account).await?;
    let merged = with_db(svc.db(), move |s| {
        let Some(main) = s.contact(&k, &keep)? else {
            return Ok(None);
        };
        let rest: Vec<Contact> = others
            .iter()
            .filter(|id| **id != keep)
            .filter_map(|id| s.contact(&k, id).transpose())
            .collect::<Result<_, _>>()?;
        let merged = tern_core::merge_contacts(&main, &rest).cleaned();
        let stored = s.save_contact(&k, &merged)?;
        // Groups that had one of the others now have the one kept.
        let gone: Vec<&str> = rest
            .iter()
            .map(|c| c.uid.as_str())
            .filter(|u| !u.is_empty())
            .collect();
        for (_, mut group) in s.contact_groups(Some(&k), "", u32::MAX)? {
            if !group.members.iter().any(|m| gone.contains(&m.as_str())) {
                continue;
            }
            group.members.retain(|m| !gone.contains(&m.as_str()));
            if !main.uid.is_empty() && !group.members.contains(&main.uid) {
                group.members.push(main.uid.clone());
            }
            s.save_contact(&k, &group)?;
        }
        for c in &rest {
            s.delete_contact(&k, &c.id)?;
        }
        Ok(Some(stored))
    })
    .await?
    .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "that contact no longer exists"))?;
    changed(svc, account);
    svc.kick(account).await;
    Ok(merged)
}
