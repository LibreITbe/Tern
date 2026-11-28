//! Quick compose from anywhere (Settings › System): a system-wide shortcut that
//! opens a new message window, also while Tern is hidden in the tray. Off by
//! default (`Settings::compose_shortcut` empty); per device. Registered from Rust
//! only (the webview gets no global-shortcut permission). Wayland desktops often
//! don't let apps grab keys: the registration error is shown in Settings.
//! Desktop only: Android has no system-wide shortcuts (`apply` does nothing there).

use std::sync::Mutex;

use tauri::AppHandle;
#[cfg(desktop)]
use tauri::{Manager, Wry, plugin::TauriPlugin};
#[cfg(desktop)]
use tauri_plugin_global_shortcut::{Builder, GlobalShortcutExt, Shortcut, ShortcutState};

#[cfg(desktop)]
use crate::accounts::AccountService;

/// Why the shortcut isn't active (None: active or off).
#[derive(Default)]
pub struct ShortcutStatus(Mutex<Option<String>>);

#[cfg(desktop)]
pub fn plugin() -> TauriPlugin<Wry> {
    Builder::new()
        .with_handler(|app, _shortcut, event| {
            if event.state == ShortcutState::Pressed {
                let app = app.clone();
                tauri::async_runtime::spawn(async move { compose(app).await });
            }
        })
        .build()
}

#[cfg(desktop)]
/// The account a quick message is written from: the default identity's, else
/// the first own account.
async fn account_for(app: &AppHandle) -> Option<String> {
    let svc = app.state::<AccountService>();
    let own: Vec<String> = svc
        .account_infos()
        .await
        .ok()?
        .into_iter()
        .filter(|i| i.account.shared_from.is_none())
        .map(|i| i.account.key.as_str().to_owned())
        .collect();
    let preferred = crate::settings::get(&svc)
        .await
        .ok()
        .and_then(|s| s.default_identity)
        .and_then(|d| d.split_once('|').map(|(a, _)| a.to_owned()))
        .filter(|a| own.contains(a));
    preferred.or_else(|| own.into_iter().next())
}

#[cfg(desktop)]
async fn compose(app: AppHandle) {
    let Some(account) = account_for(&app).await else {
        // Not signed in yet: show Tern instead.
        crate::notify::show_main(&app);
        return;
    };
    let windows = app.state::<crate::windows::OpenWindows>();
    if let Err(e) = crate::windows::open_window(
        app.clone(),
        windows,
        crate::windows::WindowRequest::new_message(account),
    )
    .await
    {
        eprintln!("quick compose: {}", e.message);
    }
}

#[cfg(desktop)]
/// "Ctrl+Alt+M" → a shortcut, if it is one (and has a modifier: a bare key
/// would swallow ordinary typing everywhere).
pub fn parse(text: &str) -> Result<Shortcut, String> {
    let shortcut: Shortcut = text
        .trim()
        .parse()
        .map_err(|e| format!("not a key combination: {e}"))?;
    if shortcut.mods.is_empty() {
        return Err("a shortcut needs Ctrl, Alt, Shift or Super".into());
    }
    Ok(shortcut)
}

#[cfg(desktop)]
/// Register the preference's shortcut (or none), replacing the previous one.
pub fn apply(app: &AppHandle, text: &str) {
    let gs = app.global_shortcut();
    let _ = gs.unregister_all();
    let problem = if text.trim().is_empty() {
        None
    } else {
        match parse(text) {
            Ok(s) => gs
                .register(s)
                .err()
                .map(|e| format!("couldn't claim the shortcut: {e}")),
            Err(e) => Some(e),
        }
    };
    if let Some(p) = &problem {
        eprintln!("quick compose shortcut: {p}");
    }
    if let Some(status) = app.try_state::<ShortcutStatus>()
        && let Ok(mut s) = status.0.lock()
    {
        *s = problem;
    }
}

#[cfg(mobile)]
pub fn apply(_app: &AppHandle, _text: &str) {}

/// Why the quick compose shortcut isn't working, if it isn't.
#[tauri::command]
pub fn shortcut_status(status: tauri::State<'_, ShortcutStatus>) -> Option<String> {
    status.0.lock().ok().and_then(|s| s.clone())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shortcuts_need_a_modifier() {
        assert!(parse("Ctrl+Alt+M").is_ok());
        assert!(parse("CommandOrControl+Shift+N").is_ok());
        assert!(parse("M").is_err());
        assert!(parse("Ctrl+Nonsense").is_err());
    }
}
