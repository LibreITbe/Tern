//! Android: "Open with…" for an attachment. The bytes are written to the app's own
//! cache (`cache/open/<random>/<name>`), and the page hands that path to
//! `TernAndroid.openFile` (MainActivity), which gives the chosen app read access to
//! that one file through the FileProvider. On the desktop Tern never opens files with
//! other programs (they could run code); on Android the receiving app is sandboxed.
//! Programs, scripts and macro documents are refused all the same.

use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use tauri::{AppHandle, Manager};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// The largest attachment handed over (it is held in memory once).
const MAX_SIZE: usize = 100 * 1024 * 1024;
/// Copies older than this are removed when the next one is made.
const KEEP: Duration = Duration::from_secs(6 * 60 * 60);

pub async fn prepare(
    app: &AppHandle,
    svc: &AccountService,
    account: &str,
    blob_id: &str,
    name: Option<&str>,
    media_type: &str,
) -> Result<String, CommandError> {
    if tern_render::risky_attachment(name, media_type).is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "this attachment can run code: save it instead",
        ));
    }
    let bytes = bytes(svc, account, blob_id).await?;
    if bytes.len() > MAX_SIZE {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "the attachment is too large to open",
        ));
    }
    let base = app
        .path()
        .app_cache_dir()
        .map_err(|e| CommandError::new(ErrorKind::Storage, format!("no cache folder: {e}")))?
        .join("open");
    let file_name = crate::mail::safe_file_name(name);
    let path = tokio::task::spawn_blocking(move || write(&base, &file_name, &bytes)).await??;
    Ok(path.to_string_lossy().into_owned())
}

/// A decrypted part (memory), the blob cache, or the server.
async fn bytes(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
) -> Result<Vec<u8>, CommandError> {
    if crate::pgp::is_pseudo(blob_id) {
        return crate::pgp::memory_blob(account, blob_id)
            .map(|(_, data)| data)
            .ok_or_else(|| {
                CommandError::new(ErrorKind::InvalidInput, "open the message again first")
            });
    }
    let (k, b) = (account.to_owned(), blob_id.to_owned());
    if let Ok(Some((_, data))) = with_db(svc.db(), move |s| s.blob(&k, &b)).await {
        return Ok(data);
    }
    Ok(svc
        .engine_or_offline(account)?
        .server()
        .download(blob_id)
        .await?)
}

fn write(base: &Path, file_name: &str, bytes: &[u8]) -> Result<PathBuf, CommandError> {
    let storage = |e: std::io::Error| {
        CommandError::new(ErrorKind::Storage, format!("could not write the file: {e}"))
    };
    std::fs::create_dir_all(base).map_err(storage)?;
    clean_old(base);
    // A folder of its own per copy, so the file keeps its own name.
    let nanos = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or_default();
    let dir = base.join(format!("{nanos:x}"));
    std::fs::create_dir_all(&dir).map_err(storage)?;
    let path = dir.join(file_name);
    std::fs::write(&path, bytes).map_err(storage)?;
    Ok(path)
}

/// Removes copies older than [`KEEP`] (the app they went to has read them by then).
fn clean_old(base: &Path) {
    let Ok(entries) = std::fs::read_dir(base) else {
        return;
    };
    let now = SystemTime::now();
    for entry in entries.flatten() {
        let old = entry
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| now.duration_since(t).ok())
            .is_some_and(|age| age > KEEP);
        if old {
            let _ = std::fs::remove_dir_all(entry.path());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn writes_each_copy_in_its_own_folder() {
        let base = std::env::temp_dir().join(format!("tern-open-test-{}", std::process::id()));
        let a = write(&base, "report.pdf", b"%PDF-1").unwrap();
        let b = write(&base, "report.pdf", b"%PDF-2").unwrap();
        assert_ne!(a, b);
        assert!(a.starts_with(&base) && a.ends_with("report.pdf"));
        assert_eq!(std::fs::read(&b).unwrap(), b"%PDF-2");
        std::fs::remove_dir_all(&base).unwrap();
    }
}
