//! Tauri shell for Tern: bridges the Rust core and the Svelte UI through
//! commands and events. The UI never talks to the mail server directly.

mod accounts;
mod error;

use std::sync::Arc;

use serde::Serialize;
use tauri::{Manager, State};
use tern_auth::KeyringStore;
use tern_core::{Account, Secret};
use tern_store::AccountsFile;

use crate::accounts::AccountService;
use crate::error::CommandError;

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

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let config_dir = app.path().app_config_dir()?;
            let file = AccountsFile::new(config_dir.join("accounts.json"));
            app.manage(AccountService::new(file, Arc::new(KeyringStore)));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            app_info,
            get_account,
            login_basic,
            connect_account,
            logout
        ])
        .run(tauri::generate_context!())
        .expect("error while running Tern");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn app_info_reports_core_version() {
        let info = app_info();
        assert_eq!(info.name, "Tern");
        assert_eq!(info.version, tern_core::VERSION);
    }
}
