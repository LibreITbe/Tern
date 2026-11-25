//! Tauri shell for Tern: bridges the Rust core and the Svelte UI through
//! commands and events. The UI never talks to the mail server directly.

mod accounts;
mod error;
mod mail;

use std::sync::Arc;

use serde::Serialize;
use tauri::webview::NewWindowResponse;
use tauri::{AppHandle, Manager, State, Url, WebviewUrl, WebviewWindowBuilder};
use tauri_plugin_dialog::DialogExt;
use tern_auth::KeyringStore;
use tern_core::{Account, EmailView, Mailbox, Secret, ThreadPage};
use tern_store::AccountsFile;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

type CmdResult<T> = Result<T, CommandError>;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AppInfo {
    name: &'static str,
    version: &'static str,
}

/// Basic info about the app; also serves as a smoke test of the command bridge.
#[tauri::command]
fn app_info() -> AppInfo {
    AppInfo {
        name: tern_core::APP_NAME,
        version: tern_core::VERSION,
    }
}

/// The configured account, without connecting.
#[tauri::command]
async fn get_account(svc: State<'_, AccountService>) -> CmdResult<Option<Account>> {
    svc.current().await
}

/// Sign in with username + (app) password. The password goes straight into a
/// `Secret` and from there only to the server and the keyring.
#[tauri::command]
async fn login_basic(
    svc: State<'_, AccountService>,
    server: String,
    username: String,
    password: String,
) -> CmdResult<Account> {
    svc.login_basic(&server, &username, Secret::new(password))
        .await
}

/// Connect the stored account using the keyring secret.
#[tauri::command]
async fn connect_account(svc: State<'_, AccountService>) -> CmdResult<Account> {
    svc.connect().await
}

#[tauri::command]
async fn logout(svc: State<'_, AccountService>) -> CmdResult<()> {
    svc.logout().await
}

#[tauri::command]
async fn list_mailboxes(svc: State<'_, AccountService>) -> CmdResult<Vec<Mailbox>> {
    Ok(svc.client().await?.mailboxes().await?)
}

/// One page of the mailbox's thread list, newest first.
#[tauri::command]
async fn list_threads(
    svc: State<'_, AccountService>,
    mailbox_id: String,
    position: u32,
    limit: u32,
) -> CmdResult<ThreadPage> {
    let limit = limit.clamp(1, 200);
    Ok(svc
        .client()
        .await?
        .thread_page(&mailbox_id, position, limit)
        .await?)
}

/// All emails of a thread, oldest first, sanitized and ready to display.
#[tauri::command]
async fn get_thread(
    svc: State<'_, AccountService>,
    thread_id: String,
) -> CmdResult<Vec<EmailView>> {
    let client = svc.client().await?;
    let mut views = Vec::new();
    for email in client.thread_emails(&thread_id).await? {
        views.push(mail::render_email(&client, email).await?);
    }
    Ok(views)
}

/// Ask where to save, then download the blob there. Returns the saved path,
/// or `None` if the user cancelled. The UI gets no file-system access itself.
#[tauri::command]
async fn save_attachment(
    app: AppHandle,
    svc: State<'_, AccountService>,
    blob_id: String,
    name: Option<String>,
) -> CmdResult<Option<String>> {
    let client = svc.client().await?;
    let file_name = mail::safe_file_name(name.as_deref());
    let dialog_app = app.clone();
    let Some(target) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file().set_file_name(file_name);
        // Start in Downloads (or home), never the process's working directory.
        let path = dialog_app.path();
        if let Ok(dir) = path.download_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        if let Some(window) = dialog_app.get_webview_window("main") {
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

    let bytes = client.download(&blob_id).await?;
    let written = path.clone();
    tokio::task::spawn_blocking(move || std::fs::write(&written, bytes))
        .await?
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Storage,
                format!("could not save {}: {e}", path.display()),
            )
        })?;
    Ok(Some(path.display().to_string()))
}

/// Is this the app's own page (dev server or bundled assets)?
fn is_app_url(url: &Url) -> bool {
    match url.scheme() {
        "tauri" => true,
        "about" => matches!(url.path(), "blank" | "srcdoc"),
        "http" | "https" => matches!(url.host_str(), Some("localhost" | "tauri.localhost")),
        _ => false,
    }
}

/// Links clicked in mail (they all target a new window) go to the system
/// browser or mail client; nothing ever opens inside the app.
fn open_external(url: &Url) {
    if matches!(url.scheme(), "http" | "https" | "mailto") {
        let _ = tauri_plugin_opener::open_url(url.as_str(), None::<&str>);
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            let config_dir = app.path().app_config_dir()?;
            let file = AccountsFile::new(config_dir.join("accounts.json"));
            app.manage(AccountService::new(file, Arc::new(KeyringStore)));

            // Built here rather than in tauri.conf.json so we can police navigation.
            WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
                .title("Tern")
                .inner_size(1200.0, 800.0)
                .min_inner_size(720.0, 480.0)
                .on_navigation(is_app_url)
                .on_new_window(|url, _features| {
                    open_external(&url);
                    NewWindowResponse::Deny
                })
                .build()?;
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            app_info,
            get_account,
            login_basic,
            connect_account,
            logout,
            list_mailboxes,
            list_threads,
            get_thread,
            save_attachment
        ])
        .run(tauri::generate_context!())
        .expect("error while running Tern");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_app_urls_may_load_in_the_window() {
        for ok in [
            "tauri://localhost/index.html",
            "http://localhost:5173/",
            "http://tauri.localhost/index.html",
            "about:srcdoc",
            "about:blank",
        ] {
            assert!(is_app_url(&Url::parse(ok).unwrap()), "{ok}");
        }
        for bad in [
            "https://evil.example/",
            "http://localhost.evil.example/",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,hi",
            "about:config",
        ] {
            assert!(!is_app_url(&Url::parse(bad).unwrap()), "{bad}");
        }
    }

    #[test]
    fn app_info_reports_core_version() {
        let info = app_info();
        assert_eq!(info.name, "Tern");
        assert_eq!(info.version, tern_core::VERSION);
    }
}
