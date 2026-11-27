//! Private notes on conversations, kept in `.tern/notes.json` in each own
//! account's Files (see `tern_core::notes`). Local edits are saved at once
//! and uploaded after a short pause; when the account connects or its file
//! tree changes, a changed file is downloaded and merged (newest edit wins).
//! Without Files the notes stay on this device.

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Duration;

use serde::Serialize;
use tauri::{AppHandle, Manager};
use tern_core::{NOTES_FILE, NotesFile, NotesLocal, SETTINGS_FOLDER};
use tern_store::StateKind;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::{CommandError, ErrorKind};

const FILES_CAPABILITY: &str = "urn:ietf:params:jmap:filenode";
const DEBOUNCE: Duration = Duration::from_secs(3);
const RETRY: Duration = Duration::from_secs(300);
const MAX_FILE: usize = 4 * 1024 * 1024;

/// Per account: an upload generation (debounce) and one sync at a time.
#[derive(Default)]
pub struct NotesSync {
    generation: Mutex<HashMap<String, u64>>,
    busy: tokio::sync::Mutex<()>,
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as i64)
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NoteRow {
    pub account: String,
    pub thread_id: String,
    pub text: String,
    pub updated: i64,
    pub subject: String,
    pub email_id: String,
    /// The conversation's newest cached email (to open it); None when not cached.
    pub newest: Option<tern_core::EmailSummary>,
}

async fn own_key(svc: &AccountService, account: &str) -> Result<(String, bool), CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "notes: only for your own accounts",
        ));
    }
    let files = acc.capabilities.iter().any(|c| c == FILES_CAPABILITY);
    Ok((acc.key.as_str().to_owned(), files))
}

/// The notes of one account, or of every own account (None).
pub async fn list(
    svc: &AccountService,
    account: Option<String>,
) -> Result<Vec<NoteRow>, CommandError> {
    let keys: Vec<String> = match account {
        Some(a) => vec![own_key(svc, &a).await?.0],
        None => svc
            .account_infos()
            .await?
            .into_iter()
            .filter(|i| i.account.shared_from.is_none())
            .map(|i| i.account.key.as_str().to_owned())
            .collect(),
    };
    let mut out = Vec::new();
    for key in keys {
        let k = key.clone();
        let rows = with_db(svc.db(), move |s| {
            let local = s.notes(&k)?;
            let mut rows = Vec::new();
            for (thread_id, n) in local.file.notes {
                if n.text.is_empty() {
                    continue;
                }
                let newest = s
                    .emails_for_threads(&k, std::slice::from_ref(&thread_id), None)?
                    .into_iter()
                    .next();
                rows.push(NoteRow {
                    account: k.clone(),
                    thread_id,
                    text: n.text,
                    updated: n.updated,
                    subject: n.subject,
                    email_id: n.email_id,
                    newest,
                });
            }
            Ok(rows)
        })
        .await?;
        out.extend(rows);
    }
    out.sort_by_key(|r| std::cmp::Reverse(r.updated));
    Ok(out)
}

/// Save (or with "" delete) a conversation's note; uploads after a pause.
pub async fn save(
    app: &AppHandle,
    account: &str,
    thread_id: String,
    text: String,
    subject: String,
    email_id: String,
) -> Result<(), CommandError> {
    let svc = app.state::<AccountService>();
    let (key, files) = own_key(&svc, account).await?;
    let k = key.clone();
    with_db(svc.db(), move |s| {
        let mut local = s.notes(&k)?;
        local
            .file
            .set(&thread_id, &text, &subject, &email_id, now_ms());
        local.file.prune(now_ms());
        local.dirty = true;
        s.save_notes(&k, &local)
    })
    .await?;
    svc.emit(AppEvent::NotesChanged {
        account: key.clone(),
    });
    if files {
        schedule_upload(app, &key);
    }
    Ok(())
}

fn schedule_upload(app: &AppHandle, key: &str) {
    let generation = {
        let sync = app.state::<NotesSync>();
        let mut map = sync.generation.lock().expect("notes generation");
        let g = map.entry(key.to_owned()).or_default();
        *g += 1;
        *g
    };
    let (app, key) = (app.clone(), key.to_owned());
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(DEBOUNCE).await;
        let current = app
            .state::<NotesSync>()
            .generation
            .lock()
            .ok()
            .and_then(|m| m.get(&key).copied());
        if current == Some(generation) {
            check(&app, &key).await;
        }
    });
}

fn retry_later(app: &AppHandle, key: &str) {
    let (app, key) = (app.clone(), key.to_owned());
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(RETRY).await;
        check(&app, &key).await;
    });
}

/// The cached `.tern` folder id and notes file (None: tree not cached yet).
async fn cached_file(
    svc: &AccountService,
    key: &str,
) -> Option<(Option<String>, Option<tern_core::FileNode>)> {
    let key = key.to_owned();
    with_db(svc.db(), move |s| {
        if s.state(&key, StateKind::FileNode)?.is_none() {
            return Ok(None);
        }
        let folder = s
            .file_children(&key, None)?
            .into_iter()
            .find(|n| n.is_folder && n.name == SETTINGS_FOLDER);
        let file = match &folder {
            Some(f) => s
                .file_children(&key, Some(&f.id))?
                .into_iter()
                .find(|n| !n.is_folder && n.name == NOTES_FILE),
            None => None,
        };
        Ok(Some((folder.map(|f| f.id), file)))
    })
    .await
    .ok()
    .flatten()
}

/// The account connected or its files changed (or a local edit waited):
/// merge in the server's notes when they changed, and send ours when dirty.
pub async fn check(app: &AppHandle, key: &str) {
    let sync = app.state::<NotesSync>();
    let _busy = sync.busy.lock().await;
    let svc = app.state::<AccountService>();
    let Ok(acc) = svc.require(key).await else {
        return;
    };
    if acc.shared_from.is_some() || !acc.capabilities.iter().any(|c| c == FILES_CAPABILITY) {
        return;
    }
    let Some(engine) = svc.engine(key) else {
        return; // offline: a dirty copy waits for the connection
    };
    let Some((folder, file)) = cached_file(&svc, key).await else {
        return;
    };
    let k = key.to_owned();
    let Ok(mut local) = with_db(svc.db(), move |s| s.notes(&k)).await else {
        return;
    };
    let server = engine.server();
    let mut changed_here = false;
    if let Some(f) = &file
        && f.blob_id.is_some()
        && f.blob_id != local.seen_blob
    {
        match server
            .download(f.blob_id.as_deref().unwrap_or_default())
            .await
        {
            Ok(bytes) if bytes.len() <= MAX_FILE => {
                if let Some(remote) = NotesFile::parse(&bytes) {
                    changed_here = local.file.merge(&remote);
                    // Ours has more than the server's when we changed something it lacks.
                    let mut merged = remote.clone();
                    if merged.merge(&local.file) {
                        local.dirty = true;
                    }
                }
                local.seen_blob = f.blob_id.clone();
            }
            Ok(_) => return,
            Err(e) => {
                eprintln!("notes sync: download failed: {e}");
                return;
            }
        }
    } else if file.is_none() && !local.file.notes.is_empty() {
        local.dirty = true;
    }
    if local.dirty {
        local.file.prune(now_ms());
        let folder = match folder {
            Some(f) => f,
            None => match server.ensure_folder(None, SETTINGS_FOLDER).await {
                Ok(f) => f,
                Err(e) => {
                    eprintln!("notes sync: could not create the folder: {e}");
                    retry_later(app, key);
                    return;
                }
            },
        };
        let existing = file.as_ref().map(|f| f.id.clone());
        if let Err(e) = server
            .put_file(
                Some(&folder),
                NOTES_FILE,
                existing.as_deref(),
                local.file.to_bytes(),
                "application/json",
            )
            .await
        {
            eprintln!("notes sync: upload failed: {e}");
            retry_later(app, key);
        } else {
            local.dirty = false;
            // The new blob comes back with the next tree sync; until then
            // the old one counts as seen, so it isn't merged again.
            svc.kick(key).await;
        }
    }
    let (k, store) = (key.to_owned(), local.clone());
    // Don't overwrite an edit made while we were talking to the server.
    let _ = with_db(svc.db(), move |s| {
        let now = s.notes(&k)?;
        let mut next: NotesLocal = store;
        if next.file.merge(&now.file) {
            next.dirty = true;
        }
        s.save_notes(&k, &next)
    })
    .await;
    if changed_here {
        svc.emit(AppEvent::NotesChanged {
            account: key.to_owned(),
        });
    }
}
