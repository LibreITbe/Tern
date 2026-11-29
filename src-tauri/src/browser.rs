//! Opening a link in the system browser (or mail app), on every platform.
//!
//! `tauri_plugin_opener::open_url` (the free function) uses the `open` crate, which
//! on Android tries `xdg-open` and the like and fails: links in mail, browser
//! sign-in and unsubscribe pages didn't open on phones. The plugin's own method
//! goes through Android's intents, so on mobile that one is used (it needs the
//! app handle, kept here at start).

use std::sync::OnceLock;

use tauri::AppHandle;

static APP: OnceLock<AppHandle> = OnceLock::new();

/// At start (setup).
pub fn init(app: &AppHandle) {
    let _ = APP.set(app.clone());
}

/// Open `url` outside Tern.
pub fn open(url: &str) -> Result<(), String> {
    #[cfg(mobile)]
    {
        use tauri_plugin_opener::OpenerExt;
        let app = APP.get().ok_or("the app isn't ready yet")?;
        app.opener()
            .open_url(url, None::<&str>)
            .map_err(|e| e.to_string())
    }
    #[cfg(desktop)]
    {
        tauri_plugin_opener::open_url(url, None::<&str>).map_err(|e| e.to_string())
    }
}
