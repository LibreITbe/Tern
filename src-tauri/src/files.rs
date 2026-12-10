//! File storage for the UI. The folder tree comes from the cache (kept fresh
//! by the session, also offline); changes, uploads and downloads go to the
//! server (online only), after which the session is woken to refresh the tree.
//!
//! Files are never opened with the system's default program (a file from the
//! server could be a program or script): images and text are previewed in the
//! app, everything can be downloaded through a save dialog.

use serde::Serialize;
use tauri::{AppHandle, Manager};
use tauri_plugin_dialog::DialogExt;
use tern_core::{DraftAttachment, FileNode, check_file_name};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// Text previews up to this size.
pub(crate) const MAX_TEXT_PREVIEW: u64 = 512 * 1024;
/// Total attachment size per message (as in the composer).
const MAX_ATTACHMENTS: u64 = 25 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FolderView {
    /// From the top level down to this folder (empty at the top level).
    pub path: Vec<FileNode>,
    pub items: Vec<FileNode>,
}

/// A folder for "move to" / "save to" pickers, with its full path.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FolderChoice {
    pub id: String,
    pub path: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(
    tag = "kind",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub enum Preview {
    Image {
        data_url: String,
    },
    Text {
        text: String,
    },
    /// The text read out of an office document (no layout).
    Document {
        text: String,
    },
    /// Nothing to show in the app (download it instead).
    None,
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "your files are stored on your mail server: connect to change or download them",
    )
}

/// Tern's own folder (synced preferences, `settings_sync`) at the top level:
/// not shown in Files or the folder pickers (other apps do show it).
fn is_hidden(node: &FileNode) -> bool {
    node.parent_id.is_none() && node.is_folder && node.name == tern_core::SETTINGS_FOLDER
}

async fn key(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    Ok(svc.require(account).await?.key.as_str().to_owned())
}

/// Refresh the tree soon (the session's sync) and tell the UI.
async fn changed(svc: &AccountService, account: &str) {
    svc.kick(account).await;
}

fn name(n: &str) -> Result<String, CommandError> {
    check_file_name(n).map_err(|m| CommandError::new(ErrorKind::InvalidInput, m))
}

pub async fn list(
    svc: &AccountService,
    account: &str,
    parent: Option<String>,
) -> Result<FolderView, CommandError> {
    let k = key(svc, account).await?;
    Ok(with_db(svc.db(), move |s| {
        let path = match &parent {
            Some(p) => s.file_path(&k, p)?,
            None => vec![],
        };
        let mut items = s.file_children(&k, parent.as_deref())?;
        if parent.is_none() {
            items.retain(|n| !is_hidden(n));
        }
        Ok(FolderView { path, items })
    })
    .await?)
}

pub async fn folders(
    svc: &AccountService,
    account: &str,
) -> Result<Vec<FolderChoice>, CommandError> {
    let k = key(svc, account).await?;
    let mut out = with_db(svc.db(), move |s| {
        let mut out = Vec::new();
        for f in s.file_folders(&k)? {
            let path = s.file_path(&k, &f.id)?;
            if path.first().is_some_and(is_hidden) {
                continue;
            }
            out.push(FolderChoice {
                id: f.id,
                path: path
                    .iter()
                    .map(|n| n.name.as_str())
                    .collect::<Vec<_>>()
                    .join(" / "),
            });
        }
        Ok(out)
    })
    .await?;
    out.sort_by_key(|f| f.path.to_lowercase());
    Ok(out)
}

pub async fn create_folder(
    svc: &AccountService,
    account: &str,
    parent: Option<String>,
    folder_name: &str,
) -> Result<String, CommandError> {
    let n = name(folder_name)?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let id = engine.server().create_folder(parent.as_deref(), &n).await?;
    changed(svc, account).await;
    Ok(id)
}

async fn upload_one(
    svc: &AccountService,
    account: &str,
    parent: Option<&str>,
    file_name: &str,
    data: Vec<u8>,
) -> Result<String, CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    let max = engine.server().max_upload_size();
    if data.len() as u64 > max {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            format!(
                "larger than the server allows: {file_name} (max {} MB)",
                max / 1_000_000
            ),
        ));
    }
    let n = name(file_name)?;
    let mime = crate::compose::mime_for(&n);
    let blob = engine.server().upload(data, mime).await?;
    let (_, used) = engine
        .server()
        .create_file_unique(parent, &n, &blob, mime)
        .await?;
    Ok(used)
}

/// File dialog (in Rust), then upload each file. Returns the names used
/// (clashes become "name (2).ext").
pub async fn upload_picked(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    parent: Option<String>,
) -> Result<Vec<String>, CommandError> {
    svc.engine(account).ok_or_else(offline)?;
    let files =
        tokio::task::spawn_blocking(move || crate::compose::pick_files(&app, false)).await?;
    let mut done = Vec::new();
    for file in files {
        let file_name = file.name();
        let data = tokio::task::spawn_blocking(move || file.read())
            .await?
            .map_err(|e| {
                CommandError::new(
                    ErrorKind::Storage,
                    format!("could not read {file_name}: {e}"),
                )
            })?;
        done.push(upload_one(svc, account, parent.as_deref(), &file_name, data).await?);
    }
    if !done.is_empty() {
        changed(svc, account).await;
    }
    Ok(done)
}

/// Upload bytes the UI already has (dropped files).
pub async fn upload_bytes(
    svc: &AccountService,
    account: &str,
    parent: Option<String>,
    file_name: &str,
    data: Vec<u8>,
) -> Result<String, CommandError> {
    let used = upload_one(svc, account, parent.as_deref(), file_name, data).await?;
    changed(svc, account).await;
    Ok(used)
}

pub async fn rename(
    svc: &AccountService,
    account: &str,
    id: &str,
    new_name: &str,
) -> Result<(), CommandError> {
    let n = name(new_name)?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().update_file_node(id, Some(&n), None).await?;
    changed(svc, account).await;
    Ok(())
}

pub async fn move_to(
    svc: &AccountService,
    account: &str,
    ids: &[String],
    parent: Option<String>,
) -> Result<(), CommandError> {
    let k = key(svc, account).await?;
    // A folder can't go into itself or anything inside it.
    if let Some(target) = &parent {
        let (k2, t) = (k.clone(), target.clone());
        let path = with_db(svc.db(), move |s| s.file_path(&k2, &t)).await?;
        if path.iter().any(|n| ids.contains(&n.id)) {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                "a folder can't be moved into itself",
            ));
        }
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    for id in ids {
        engine
            .server()
            .update_file_node(id, None, Some(parent.as_deref()))
            .await?;
    }
    changed(svc, account).await;
    Ok(())
}

/// Delete for good (folders with everything in them; there's no trash).
pub async fn delete(
    svc: &AccountService,
    account: &str,
    ids: &[String],
) -> Result<(), CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().destroy_file_nodes(ids, true).await?;
    changed(svc, account).await;
    Ok(())
}

async fn file(svc: &AccountService, account: &str, id: &str) -> Result<FileNode, CommandError> {
    let (k, i) = (key(svc, account).await?, id.to_owned());
    with_db(svc.db(), move |s| s.file_node(&k, &i))
        .await?
        .filter(|n| !n.is_folder && n.blob_id.is_some())
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "that file is gone"))
}

/// Ask where to save, then download. Returns the path (None: cancelled).
pub async fn download(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Option<String>, CommandError> {
    let node = file(svc, account, id).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let file_name = crate::mail::safe_file_name(Some(&node.name));
    let dialog_app = app.clone();
    let Some(target) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file().set_file_name(file_name);
        let path = dialog_app.path();
        if let Ok(dir) = path.download_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        dialog = crate::windows::parented(dialog, dialog_app.get_webview_window("main"));
        dialog.blocking_save_file()
    })
    .await?
    else {
        return Ok(None);
    };
    let path = crate::picked::Picked::from_dialog(target)
        .ok_or_else(|| CommandError::new(ErrorKind::Storage, "can't write to that location"))?;
    let bytes = match engine
        .server()
        .download(node.blob_id.as_deref().unwrap_or_default())
        .await
    {
        Ok(bytes) => bytes,
        Err(e) => {
            path.discard();
            return Err(e.into());
        }
    };
    let written = path.clone();
    tokio::task::spawn_blocking(move || written.write(bytes))
        .await?
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Storage,
                format!("could not save {}: {e}", path.display()),
            )
        })?;
    Ok(Some(path.display().to_string()))
}

fn is_text(node: &FileNode) -> bool {
    is_text_file(&node.name, node.media_type.as_deref())
}

/// Text to show as is: `text/*` or a known plain-text extension.
pub(crate) fn is_text_file(name: &str, media_type: Option<&str>) -> bool {
    let ext = name
        .rsplit_once('.')
        .map(|(_, e)| e.to_lowercase())
        .unwrap_or_default();
    media_type.is_some_and(|m| m.to_ascii_lowercase().starts_with("text/"))
        || matches!(
            ext.as_str(),
            "txt"
                | "md"
                | "csv"
                | "log"
                | "json"
                | "xml"
                | "yaml"
                | "yml"
                | "toml"
                | "ini"
                | "conf"
                | "rs"
                | "py"
                | "js"
                | "ts"
                | "sh"
        )
}

/// Images (raster, checked) and text are shown in the app; nothing runs.
pub async fn preview(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Preview, CommandError> {
    let node = file(svc, account, id).await?;
    let looks_like_image = node
        .media_type
        .as_deref()
        .is_some_and(|m| m.starts_with("image/"));
    let text = is_text(&node);
    if !(looks_like_image && node.size <= tern_render::MAX_INLINE_IMAGE as u64
        || text && node.size <= MAX_TEXT_PREVIEW)
    {
        return Ok(Preview::None);
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    let bytes = engine
        .server()
        .download(node.blob_id.as_deref().unwrap_or_default())
        .await?;
    if let Some(mime) = crate::remote::sniff_image(&bytes) {
        return Ok(Preview::Image {
            data_url: tern_render::data_url(mime, &bytes),
        });
    }
    if text && let Ok(s) = String::from_utf8(bytes) {
        return Ok(Preview::Text { text: s });
    }
    Ok(Preview::None)
}

/// "Save to Files" for a mail attachment: the attachment's blob becomes the
/// file (nothing is downloaded or uploaded). Returns the name used.
pub async fn save_attachment(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
    file_name: Option<&str>,
    media_type: &str,
    parent: Option<String>,
) -> Result<String, CommandError> {
    let n = name(&crate::mail::safe_file_name(file_name))?;
    if crate::pgp::is_pseudo(blob_id) {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "parts of an encrypted message can only be saved to this computer",
        ));
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    let (_, used) = engine
        .server()
        .create_file_unique(parent.as_deref(), &n, blob_id, media_type)
        .await?;
    changed(svc, account).await;
    Ok(used)
}

/// "Attach from Files": files of `files_account` as attachments of a draft
/// in `account`. Same account: the file's blob is attached as is; another
/// account: the bytes are downloaded and stored with the draft.
pub async fn attach(
    svc: &AccountService,
    account: &str,
    draft_id: &str,
    files_account: &str,
    ids: &[String],
) -> Result<Vec<DraftAttachment>, CommandError> {
    let draft_key = key(svc, account).await?;
    let mut nodes = Vec::new();
    for id in ids {
        nodes.push(file(svc, files_account, id).await?);
    }
    let total: u64 = nodes.iter().map(|n| n.size).sum();
    if total > MAX_ATTACHMENTS {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "attachments can be at most 25 MB in total",
        ));
    }
    let same = account == files_account;
    let mut out = Vec::new();
    for node in nodes {
        let mime = node
            .media_type
            .clone()
            .unwrap_or_else(|| crate::compose::mime_for(&node.name).to_owned());
        let mut attachment = DraftAttachment {
            id: crate::compose::new_id("a"),
            name: node.name.clone(),
            mime_type: mime,
            size: node.size,
            blob_id: None,
        };
        if same {
            attachment.blob_id = node.blob_id.clone();
        } else {
            let engine = svc.engine(files_account).ok_or_else(offline)?;
            let bytes = engine
                .server()
                .download(node.blob_id.as_deref().unwrap_or_default())
                .await?;
            let (k, d, a) = (
                draft_key.clone(),
                draft_id.to_owned(),
                attachment.id.clone(),
            );
            with_db(svc.db(), move |s| {
                s.put_draft_attachment(&k, &d, &a, &bytes)
            })
            .await?;
        }
        out.push(attachment);
    }
    Ok(out)
}
