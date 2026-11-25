//! Tauri shell for Tern: bridges the Rust core and the Svelte UI through
//! commands and events. The UI never talks to the mail server directly.

use serde::Serialize;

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

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![app_info])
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
