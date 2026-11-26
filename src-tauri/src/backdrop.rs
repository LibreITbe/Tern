//! The Aurora look's background picture (per device, never synced): picked
//! with a file dialog in Rust, checked (raster image by its bytes, ≤ 10 MB)
//! and stored as a copy in the app data folder; the original path is not
//! kept. The UI only ever gets it as a checked `data:` URL.

use std::path::PathBuf;

use tauri::{AppHandle, Manager};

use crate::error::{CommandError, ErrorKind};

pub const MAX_BYTES: usize = 10 * 1024 * 1024;
const FILE_NAME: &str = "aurora-backdrop";

fn path(app: &AppHandle) -> Result<PathBuf, CommandError> {
    app.path()
        .app_data_dir()
        .map(|d| d.join(FILE_NAME))
        .map_err(|e| CommandError::new(ErrorKind::Storage, e.to_string()))
}

fn too_large() -> CommandError {
    CommandError::new(
        ErrorKind::InvalidInput,
        "the picture is too large (at most 10 MB)",
    )
}

/// Raster image bytes → `data:` URL, or why not.
pub fn checked_data_url(data: &[u8]) -> Result<String, CommandError> {
    if data.len() > MAX_BYTES {
        return Err(too_large());
    }
    let mime = crate::remote::sniff_image(data).ok_or_else(|| {
        CommandError::new(
            ErrorKind::InvalidInput,
            "that file isn't a picture Tern can show (PNG, JPEG, GIF, WebP or BMP)",
        )
    })?;
    Ok(tern_render::data_url(mime, data))
}

/// Let the user pick a picture; store a checked copy. Returns it as a
/// `data:` URL (None: cancelled).
pub async fn pick(app: AppHandle) -> Result<Option<String>, CommandError> {
    let dialog_app = app.clone();
    let Some(file) = tokio::task::spawn_blocking(move || {
        crate::compose::pick_files(&dialog_app, true)
            .into_iter()
            .next()
    })
    .await?
    else {
        return Ok(None);
    };
    let target = path(&app)?;
    let url = tokio::task::spawn_blocking(move || -> Result<String, CommandError> {
        if std::fs::metadata(&file).is_ok_and(|m| m.len() > MAX_BYTES as u64) {
            return Err(too_large());
        }
        let data = std::fs::read(&file)
            .map_err(|e| CommandError::new(ErrorKind::Storage, e.to_string()))?;
        let url = checked_data_url(&data)?;
        if let Some(dir) = target.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        std::fs::write(&target, &data)
            .map_err(|e| CommandError::new(ErrorKind::Storage, e.to_string()))?;
        Ok(url)
    })
    .await??;
    Ok(Some(url))
}

/// The stored picture (None: there is none, or it's no longer valid).
pub async fn get(app: AppHandle) -> Result<Option<String>, CommandError> {
    let p = path(&app)?;
    Ok(tokio::task::spawn_blocking(move || {
        std::fs::read(p)
            .ok()
            .and_then(|d| checked_data_url(&d).ok())
    })
    .await?)
}

pub async fn remove(app: AppHandle) -> Result<(), CommandError> {
    let p = path(&app)?;
    tokio::task::spawn_blocking(move || match std::fs::remove_file(p) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => {
            Err(CommandError::new(ErrorKind::Storage, e.to_string()))
        }
        _ => Ok(()),
    })
    .await?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_raster_pictures_within_the_limit() {
        let png = [0x89, b'P', b'N', b'G', 0, 0, 0, 0];
        assert!(
            checked_data_url(&png)
                .unwrap()
                .starts_with("data:image/png;base64,")
        );
        assert!(checked_data_url(b"<svg onload=alert(1)>").is_err());
        let mut huge = vec![0u8; MAX_BYTES + 1];
        huge[..4].copy_from_slice(&[0x89, b'P', b'N', b'G']);
        assert!(checked_data_url(&huge).is_err());
    }
}
