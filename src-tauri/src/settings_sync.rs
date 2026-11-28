//! Preferences that follow the user: `.tern/settings.json` in the Files of
//! one of the user's own accounts (see `tern_core::settings_sync` for what
//! travels and how conflicts are settled).
//!
//! - A local change of a synced preference stamps the time and uploads after
//!   a short pause (several quick changes = one upload; Stalwart also limits
//!   uploads per account).
//! - When the account connects or its file tree changes (push), the cached
//!   tree says whether the file's blob changed; only then it is downloaded
//!   and, if newer and from another device, applied (`settingsChanged`).
//!
//! Other apps that show the user's files (a webmail, WebDAV) see the
//! `.tern` folder; Tern's own Files view hides it.

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use tauri::{AppHandle, Manager};
use tern_core::{
    Account, SETTINGS_FILE, SETTINGS_FOLDER, Settings, SettingsFile, SyncMeta, SyncStep, look_part,
    sync_step,
};
use tern_store::StateKind;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent, ConnStatus};

const FILES_CAPABILITY: &str = "urn:ietf:params:jmap:filenode";
/// Wait this long after the last change before uploading.
const DEBOUNCE: Duration = Duration::from_secs(3);
/// Wait this long before trying a failed upload again.
const RETRY: Duration = Duration::from_secs(300);

#[derive(Default)]
pub struct SettingsSync {
    generation: AtomicU64,
    /// One check or upload at a time.
    busy: tokio::sync::Mutex<()>,
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as i64)
}

/// Own accounts whose server has Files: where preferences can be kept.
pub fn candidates(accounts: &[Account]) -> Vec<&Account> {
    accounts
        .iter()
        .filter(|a| a.shared_from.is_none() && a.capabilities.iter().any(|c| c == FILES_CAPABILITY))
        .collect()
}

/// The account that holds the synced preferences (None: sync is off or no
/// account has Files).
async fn sync_account(svc: &AccountService, prefs: &Settings) -> Option<Account> {
    if !prefs.sync_settings {
        return None;
    }
    let accounts = with_db(svc.db(), |s| s.accounts()).await.ok()?;
    let own = candidates(&accounts);
    prefs
        .sync_account
        .as_deref()
        .and_then(|k| own.iter().find(|a| a.key.as_str() == k))
        .or(own.first())
        .map(|a| (*a).clone())
}

async fn load_meta(svc: &AccountService) -> Option<SyncMeta> {
    let mut meta = with_db(svc.db(), |s| s.settings_sync_meta()).await.ok()?;
    if meta.device.is_empty() {
        meta.device = crate::compose::new_id("d");
        let m = meta.clone();
        with_db(svc.db(), move |s| s.save_settings_sync_meta(&m))
            .await
            .ok()?;
    }
    Some(meta)
}

async fn save_meta(svc: &AccountService, meta: SyncMeta) {
    let _ = with_db(svc.db(), move |s| s.save_settings_sync_meta(&meta)).await;
}

/// Should this event make us look at the server's file?
pub fn wants_check(event: &AppEvent) -> Option<String> {
    match event {
        AppEvent::Synced {
            account,
            files: true,
            ..
        }
        | AppEvent::Status {
            account,
            status: ConnStatus::Online,
        } => Some(account.clone()),
        _ => None,
    }
}

/// Preferences were saved on this device.
pub async fn local_changed(app: &AppHandle, before: &Settings, after: &Settings) {
    let svc = app.state::<AccountService>();
    // A device's own look or notifications switched on: keep sharing the values it
    // had (nothing to upload). Switched off: take the shared ones from the server.
    let switched_on = (!before.own_look && after.own_look)
        || (!before.own_notifications && after.own_notifications);
    let switched_off = (before.own_look && !after.own_look)
        || (before.own_notifications && !after.own_notifications);
    if switched_on || switched_off {
        if let Some(mut meta) = load_meta(&svc).await {
            if switched_on {
                for (k, v) in look_part(&before.synced_part()) {
                    meta.shared_look.entry(k).or_insert(v);
                }
            }
            if switched_off {
                meta.updated = 0;
                meta.dirty = false;
                meta.seen_blob = None;
            }
            save_meta(&svc, meta).await;
        }
        if switched_off
            && after.sync_settings
            && let Some(account) = sync_account(&svc, after).await
        {
            let app = app.clone();
            tauri::async_runtime::spawn(async move {
                check(&app, account.key.as_str()).await;
            });
        }
        return;
    }
    let changed = before.synced_differs(after);
    if changed && let Some(mut meta) = load_meta(&svc).await {
        meta.updated = now_ms();
        meta.dirty = true;
        save_meta(&svc, meta).await;
    }
    if !after.sync_settings {
        return;
    }
    if !before.sync_settings || before.sync_account != after.sync_account {
        // Switched on, or to another account: read that account's file first.
        if let Some(mut meta) = load_meta(&svc).await {
            meta.seen_blob = None;
            meta.account = None;
            save_meta(&svc, meta).await;
        }
        if let Some(account) = sync_account(&svc, after).await {
            let app = app.clone();
            tauri::async_runtime::spawn(async move {
                check(&app, account.key.as_str()).await;
            });
        }
    } else if changed {
        schedule_upload(app);
    }
}

fn schedule_upload(app: &AppHandle) {
    let generation = app
        .state::<SettingsSync>()
        .generation
        .fetch_add(1, Ordering::SeqCst)
        + 1;
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(DEBOUNCE).await;
        let sync = app.state::<SettingsSync>();
        if sync.generation.load(Ordering::SeqCst) != generation {
            return; // changed again meanwhile: that one uploads
        }
        let _busy = sync.busy.lock().await;
        let svc = app.state::<AccountService>();
        let Ok(prefs) = with_db(svc.db(), |s| s.settings()).await else {
            return;
        };
        if let Some(account) = sync_account(&svc, &prefs).await {
            upload(&app, &svc, &account, &prefs).await;
        }
    });
}

/// The cached `.tern` folder and settings file (ids, blob).
async fn cached_file(
    svc: &AccountService,
    key: &str,
) -> Option<(Option<String>, Option<tern_core::FileNode>)> {
    let key = key.to_owned();
    with_db(svc.db(), move |s| {
        // Nothing cached yet: we can't tell whether the file exists.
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
                .find(|n| !n.is_folder && n.name == SETTINGS_FILE),
            None => None,
        };
        Ok(Some((folder.map(|f| f.id), file)))
    })
    .await
    .ok()
    .flatten()
}

/// Upload this device's synced preferences (when changed and not yet sent).
/// After a failed upload (e.g. Stalwart's upload limit): try again later.
fn retry_later(app: &AppHandle, key: &str) {
    let (app, key) = (app.clone(), key.to_owned());
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(RETRY).await;
        check(&app, &key).await;
    });
}

async fn upload(app: &AppHandle, svc: &AccountService, account: &Account, prefs: &Settings) {
    let key = account.key.as_str();
    let Some(engine) = svc.engine(key) else {
        return; // offline: stays dirty, sent when the account connects
    };
    let Some(mut meta) = load_meta(svc).await else {
        return;
    };
    if !meta.dirty {
        return;
    }
    let (folder, file) = cached_file(svc, key).await.unwrap_or((None, None));
    let content = SettingsFile::new(prefs, &meta);
    let server = engine.server();
    let folder = match folder {
        Some(f) => f,
        None => match server.ensure_folder(None, SETTINGS_FOLDER).await {
            Ok(f) => f,
            Err(e) => {
                eprintln!("settings sync: could not create the folder: {e}");
                retry_later(app, key);
                return;
            }
        },
    };
    let existing = file.map(|f| f.id);
    if let Err(e) = server
        .put_file(
            Some(&folder),
            SETTINGS_FILE,
            existing.as_deref(),
            content.to_bytes(),
            "application/json",
        )
        .await
    {
        eprintln!("settings sync: upload failed: {e}");
        retry_later(app, key);
        return;
    }
    if let Some(latest) = load_meta(svc).await {
        meta = latest;
    }
    if meta.updated == content.updated {
        meta.dirty = false;
    }
    meta.account = Some(key.to_owned());
    save_meta(svc, meta).await;
    // Refresh the cached tree (the file's new blob comes back as our own write).
    svc.kick(key).await;
}

/// The account connected or its files changed: take newer preferences from
/// the server, or send ours.
pub async fn check(app: &AppHandle, key: &str) {
    let sync = app.state::<SettingsSync>();
    let _busy = sync.busy.lock().await;
    let svc = app.state::<AccountService>();
    let Ok(prefs) = with_db(svc.db(), |s| s.settings()).await else {
        return;
    };
    let Some(account) = sync_account(&svc, &prefs).await else {
        return;
    };
    if account.key.as_str() != key {
        return;
    }
    let Some(mut meta) = load_meta(&svc).await else {
        return;
    };
    if meta.account.as_deref() != Some(key) {
        meta.seen_blob = None;
    }
    let Some((_, file)) = cached_file(&svc, key).await else {
        return; // the file tree isn't cached yet: the first sync will tell
    };
    let Some(file) = file else {
        if sync_step(&prefs, &meta, None) == SyncStep::Upload {
            meta.dirty = true;
            save_meta(&svc, meta).await;
            upload(app, &svc, &account, &prefs).await;
        }
        return;
    };
    if file.blob_id.is_some() && file.blob_id == meta.seen_blob {
        if meta.dirty {
            upload(app, &svc, &account, &prefs).await;
        }
        return;
    }
    let Some(engine) = svc.engine(key) else {
        return;
    };
    let bytes = match engine
        .server()
        .download(file.blob_id.as_deref().unwrap_or_default())
        .await
    {
        Ok(b) if b.len() <= 256 * 1024 => b,
        Ok(_) => return,
        Err(e) => {
            eprintln!("settings sync: download failed: {e}");
            return;
        }
    };
    meta.seen_blob = file.blob_id.clone();
    meta.account = Some(key.to_owned());
    let Some(remote) = SettingsFile::parse(&bytes) else {
        // Not a file this version understands: leave it alone.
        save_meta(&svc, meta).await;
        return;
    };
    let look = look_part(&remote.settings);
    if !look.is_empty() {
        meta.shared_look = look;
    }
    match sync_step(&prefs, &meta, Some(&remote)) {
        SyncStep::Apply(next) => {
            let next = *next;
            meta.updated = remote.updated;
            meta.dirty = false;
            let stored = next.clone();
            if with_db(svc.db(), move |s| s.save_settings(&stored))
                .await
                .is_err()
            {
                return;
            }
            save_meta(&svc, meta).await;
            crate::notify::apply_settings(app, &next);
            svc.emit(AppEvent::SettingsChanged);
        }
        SyncStep::Upload => {
            meta.dirty = true;
            save_meta(&svc, meta).await;
            upload(app, &svc, &account, &prefs).await;
        }
        SyncStep::Nothing => {
            if remote.updated > meta.updated {
                meta.updated = remote.updated;
                meta.dirty = false;
            }
            save_meta(&svc, meta).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn account(key: &str, files: bool, shared: bool) -> Account {
        let server = tern_core::ServerUrl::parse("https://mail.example.com").unwrap();
        Account {
            key: tern_core::AccountKey::new(&server, key),
            server,
            username: key.into(),
            display_name: key.into(),
            jmap_account_id: "a".into(),
            session_url: String::new(),
            api_url: String::new(),
            event_source_url: String::new(),
            upload_url: String::new(),
            download_url: String::new(),
            capabilities: if files {
                vec![FILES_CAPABILITY.into()]
            } else {
                vec![]
            },
            auth: Default::default(),
            shared_from: shared.then(|| {
                tern_core::AccountKey::new(
                    &tern_core::ServerUrl::parse("https://mail.example.com").unwrap(),
                    "owner",
                )
            }),
        }
    }

    #[test]
    fn only_own_accounts_with_files_can_hold_preferences() {
        let all = [
            account("nofiles", false, false),
            account("shared", true, true),
            account("own", true, false),
        ];
        let keys: Vec<&str> = candidates(&all)
            .iter()
            .map(|a| a.username.as_str())
            .collect();
        assert_eq!(keys, ["own"]);
    }
}
