//! Mail kept offline: the contents of recent conversations are fetched in the
//! background, so they open without a connection (on a train, a plane, in a
//! basement), and their text is searchable offline.
//!
//! `Settings::offline_days` (0 = off) picks the conversations: every email of a
//! conversation with mail outside Trash/Junk in that many days
//! (`Store::offline_candidates`), because `load_thread` needs all of them. Inline
//! images come along within the reader's limits; remote images never (privacy).
//! Phones fetch only on an unmetered network when `offline_wifi_only` is on.
//! Runs after a sync with changes, when an account comes online, when the setting
//! changes, and every 10 minutes (a phone back on Wi-Fi, nothing new on the
//! server; cheap when there is nothing to fetch: one indexed query per account); one run per account at a time, batches of `BATCH`.

use std::collections::HashSet;
use std::sync::Mutex;

use tauri::{AppHandle, Manager};
use tern_core::FullEmail;
use tern_jmap::BodyPart;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent, ConnStatus};

/// Emails per request: bodies can be large (≤ 2 MB per text part).
const BATCH: u32 = 10;
/// At most this many emails per run; the next sync or start continues.
const MAX_PER_RUN: usize = 2000;

/// Accounts with a run going.
#[derive(Default)]
pub struct OfflineRun {
    busy: Mutex<HashSet<String>>,
}

/// After a sync that changed something, and when the account connects.
pub fn wants(event: &AppEvent) -> Option<String> {
    match event {
        AppEvent::Synced { account, .. }
        | AppEvent::Status {
            account,
            status: ConnStatus::Online,
        } => Some(account.clone()),
        _ => None,
    }
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// May we download now? (The setting, and on phones the network.)
pub(crate) async fn allowed(svc: &AccountService) -> Option<u32> {
    let s = crate::settings::get(svc).await.ok()?;
    if s.offline_days == 0 {
        return None;
    }
    #[cfg(target_os = "android")]
    if s.offline_wifi_only
        && tauri::async_runtime::spawn_blocking(crate::android::network_metered)
            .await
            .unwrap_or(true)
    {
        return None;
    }
    Some(s.offline_days)
}

/// Fetch what's missing for `key` (in the background; returns at once).
pub fn start(app: &AppHandle, key: &str) {
    let app = app.clone();
    let key = key.to_owned();
    tauri::async_runtime::spawn(async move {
        {
            let run = app.state::<OfflineRun>();
            let mut busy = run.busy.lock().unwrap_or_else(|e| e.into_inner());
            if !busy.insert(key.clone()) {
                return;
            }
        }
        let fetched = fill(&app, &key).await;
        app.state::<OfflineRun>()
            .busy
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&key);
        // Then read the attachments of what is cached, for searching inside them
        // (downloading only when mail kept offline may download now).
        let download = allowed(&app.state::<AccountService>()).await.is_some();
        crate::attach_index::start(&app, &key, download);
        if fetched > 0 {
            eprintln!("offline: {fetched} emails of {key} kept for offline reading");
        }
    });
}

/// Every 10 minutes, every account.
pub fn run(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        loop {
            tokio::time::sleep(std::time::Duration::from_secs(600)).await;
            start_all(&app).await;
        }
    });
}

/// Every account (the setting changed, or the 10-minute check).
pub async fn start_all(app: &AppHandle) {
    let svc = app.state::<AccountService>();
    let keys = with_db(svc.db(), |s| s.accounts())
        .await
        .unwrap_or_default();
    for account in keys {
        start(app, account.key.as_str());
    }
}

async fn fill(app: &AppHandle, key: &str) -> usize {
    let svc = app.state::<AccountService>();
    let mut done = 0;
    // Ids the server didn't return (gone since): not asked again in this run.
    let mut skip: HashSet<String> = HashSet::new();
    while done < MAX_PER_RUN {
        let Some(days) = allowed(&svc).await else {
            break;
        };
        let Some(engine) = svc.engine(key) else {
            break;
        };
        let since = now() - i64::from(days) * 86_400;
        let (k, extra) = (key.to_owned(), skip.len() as u32);
        let Ok(ids) = with_db(svc.db(), move |s| {
            s.offline_candidates(&k, since, BATCH + extra)
        })
        .await
        else {
            break;
        };
        let ids: Vec<String> = ids
            .into_iter()
            .filter(|id| !skip.contains(id))
            .take(BATCH as usize)
            .collect();
        if ids.is_empty() {
            break;
        }
        let Ok(emails) = engine.server().emails_full(&ids).await else {
            break; // offline or the server refused: the next sync tries again
        };
        for id in &ids {
            if !emails.iter().any(|e| &e.id == id) {
                skip.insert(id.clone());
            }
        }
        done += emails.len();
        if !keep(&svc, key, emails).await {
            break;
        }
    }
    done
}

/// Store the bodies, their search text and their inline images.
async fn keep(svc: &AccountService, key: &str, emails: Vec<FullEmail>) -> bool {
    let (k, list) = (key.to_owned(), emails.clone());
    let stored = with_db(svc.db(), move |s| {
        for e in &list {
            s.put_body(&k, e)?;
            s.set_body_text(&k, &e.id, &crate::search::body_text(e))?;
        }
        Ok(())
    })
    .await;
    if stored.is_err() {
        return false;
    }
    crate::accounts::announce_brands(&svc.event_sink(), key, &emails);
    for email in &emails {
        let mut budget = crate::mail::MAX_INLINE_TOTAL;
        let images = email
            .body
            .iter()
            .filter_map(|p| match p {
                BodyPart::Image {
                    blob_id,
                    mime_type,
                    size,
                } => Some((blob_id, mime_type, *size)),
                _ => None,
            })
            .chain(
                email
                    .inline_parts
                    .iter()
                    .map(|p| (&p.blob_id, &p.mime_type, p.size)),
            );
        for (blob_id, mime_type, size) in images {
            if !tern_render::is_safe_image_type(mime_type)
                || size > crate::mail::MAX_INLINE_IMAGE
                || size > budget
            {
                continue;
            }
            budget -= size;
            // Cached already, or downloaded and cached now (a failure only
            // means the image is missing offline).
            let _ = crate::mail::cached_blob(svc, key, key, blob_id, mime_type).await;
        }
    }
    true
}

/// What is kept: emails with contents, and bytes (contents + images and
/// attachments opened before).
pub async fn stats(svc: &AccountService) -> (u64, u64) {
    with_db(svc.db(), |s| s.offline_stats())
        .await
        .unwrap_or((0, 0))
}
