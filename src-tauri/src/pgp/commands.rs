//! Tauri commands for OpenPGP (Settings › Encryption, composer, reader).
//! Passphrases arrive as plain strings and are wrapped in `Secret` at once.

use tauri::{AppHandle, State};
use tauri_plugin_dialog::DialogExt;
use tern_core::Secret;
use tern_pgp::KeyKind;
use tern_store::PgpPrefs;

use super::{ContactKeyView, Overview, OwnKeyView, RecipientStatus};
use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

type CmdResult<T> = Result<T, CommandError>;

fn secret(p: Option<String>) -> Option<Secret> {
    p.filter(|p| !p.is_empty()).map(Secret::new)
}

#[tauri::command]
pub async fn pgp_overview(svc: State<'_, AccountService>, account: String) -> CmdResult<Overview> {
    super::overview(&svc, &account).await
}

#[tauri::command]
pub async fn pgp_generate(
    svc: State<'_, AccountService>,
    account: String,
    name: String,
    email: String,
    kind: KeyKind,
    passphrase: Option<String>,
) -> CmdResult<OwnKeyView> {
    super::generate(&svc, &account, &name, &email, kind, secret(passphrase)).await
}

#[tauri::command]
pub async fn pgp_import_secret(
    svc: State<'_, AccountService>,
    account: String,
    email: Option<String>,
    armored: String,
    passphrase: Option<String>,
) -> CmdResult<OwnKeyView> {
    super::import_secret(&svc, &account, email, &armored, secret(passphrase)).await
}

#[tauri::command]
pub async fn pgp_delete_own(
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
) -> CmdResult<()> {
    super::delete_own(&svc, &account, &fingerprint).await
}

#[tauri::command]
pub async fn pgp_unlock(
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
    passphrase: String,
    remember: bool,
) -> CmdResult<()> {
    super::unlock(
        &svc,
        &account,
        &fingerprint,
        Secret::new(passphrase),
        remember,
    )
    .await
}

#[tauri::command]
pub fn pgp_lock_all() {
    super::lock_all();
}

#[tauri::command]
pub async fn pgp_export_public(
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
) -> CmdResult<String> {
    super::export_public(&svc, &account, &fingerprint).await
}

/// Ask where to save `contents` (a key file); None if cancelled.
async fn save_text(app: &AppHandle, name: String, contents: Vec<u8>) -> CmdResult<Option<String>> {
    let dialog_app = app.clone();
    let Some(target) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file().set_file_name(name);
        let path = tauri::Manager::path(&dialog_app);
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
    tokio::task::spawn_blocking(move || std::fs::write(&written, contents))
        .await?
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Storage,
                format!("could not save {}: {e}", path.display()),
            )
        })?;
    Ok(Some(path.display().to_string()))
}

fn short(fingerprint: &str) -> &str {
    &fingerprint[fingerprint.len().saturating_sub(8)..]
}

#[tauri::command]
pub async fn pgp_save_public(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
) -> CmdResult<Option<String>> {
    let armored = super::export_public(&svc, &account, &fingerprint).await?;
    save_text(
        &app,
        format!("public-key-{}.asc", short(&fingerprint)),
        armored.into_bytes(),
    )
    .await
}

/// A backup of the private key (armored; still protected by its passphrase, if any).
#[tauri::command]
pub async fn pgp_save_secret(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
) -> CmdResult<Option<String>> {
    let armored = super::export_secret(&svc, &account, &fingerprint).await?;
    save_text(
        &app,
        format!("private-key-{}.asc", short(&fingerprint)),
        armored.expose().as_bytes().to_vec(),
    )
    .await
}

#[tauri::command]
pub async fn pgp_contact_keys(svc: State<'_, AccountService>) -> CmdResult<Vec<ContactKeyView>> {
    super::contact_keys(&svc).await
}

#[tauri::command]
pub async fn pgp_import_public(
    svc: State<'_, AccountService>,
    armored: String,
) -> CmdResult<Vec<String>> {
    super::import_public(&svc, &armored).await
}

#[tauri::command]
pub async fn pgp_set_verified(
    svc: State<'_, AccountService>,
    email: String,
    fingerprint: String,
    verified: bool,
) -> CmdResult<()> {
    super::set_verified(&svc, &email, &fingerprint, verified).await
}

#[tauri::command]
pub async fn pgp_delete_key(svc: State<'_, AccountService>, email: String) -> CmdResult<()> {
    super::delete_key(&svc, &email).await
}

#[tauri::command]
pub async fn pgp_key_change(
    svc: State<'_, AccountService>,
    email: String,
    accept: bool,
) -> CmdResult<()> {
    super::key_change(&svc, &email, accept).await
}

#[tauri::command]
pub async fn pgp_set_prefs(svc: State<'_, AccountService>, prefs: PgpPrefs) -> CmdResult<()> {
    super::set_prefs(&svc, prefs).await
}

#[tauri::command]
pub async fn pgp_lookup_wkd(
    svc: State<'_, AccountService>,
    email: String,
) -> CmdResult<ContactKeyView> {
    super::lookup_wkd(&svc, &email).await
}

#[tauri::command]
pub async fn pgp_recipient_status(
    svc: State<'_, AccountService>,
    account: String,
    from: String,
    recipients: Vec<String>,
) -> CmdResult<RecipientStatus> {
    super::recipient_status(&svc, &account, &from, &recipients).await
}

#[tauri::command]
pub async fn pgp_at_rest(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Option<tern_jmap::AtRest>> {
    super::at_rest(&svc, &account).await
}

#[tauri::command]
pub async fn pgp_enable_at_rest(
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
) -> CmdResult<()> {
    super::enable_at_rest(&svc, &account, &fingerprint).await
}

#[tauri::command]
pub async fn pgp_disable_at_rest(svc: State<'_, AccountService>, account: String) -> CmdResult<()> {
    super::disable_at_rest(&svc, &account).await
}
