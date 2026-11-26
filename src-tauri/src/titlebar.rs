//! The integrated title bar (Settings › Appearance › Title bar).
//!
//! "integrated": the main and message windows are built without the desktop's
//! decorations and the UI draws a top strip with its own window buttons and drag
//! area (`TitleBar.svelte`). The window actions go through these commands, so the
//! webview needs no window permissions. Print windows always keep the desktop's
//! title bar. Resizing at the edges of an undecorated window is done by Tauri.

use std::sync::atomic::{AtomicBool, Ordering};

use serde::Serialize;
use tauri::{AppHandle, Manager, Runtime, WebviewWindow};

/// Whether windows are built without the desktop's title bar.
#[derive(Default)]
pub struct TitleBar(AtomicBool);

impl TitleBar {
    pub fn new(settings: &tern_core::Settings) -> Self {
        Self(AtomicBool::new(settings.title_bar == "integrated"))
    }
}

pub fn integrated<R: Runtime>(app: &AppHandle<R>) -> bool {
    app.state::<TitleBar>().0.load(Ordering::Relaxed)
}

/// Windows that show the app (not print windows).
fn app_window(label: &str) -> bool {
    label == "main" || label.starts_with(crate::windows::PREFIX)
}

/// The preference changed: switch every open app window at once.
pub fn apply<R: Runtime>(app: &AppHandle<R>, settings: &tern_core::Settings) {
    let on = settings.title_bar == "integrated";
    if app.state::<TitleBar>().0.swap(on, Ordering::Relaxed) == on {
        return;
    }
    for (label, window) in app.webview_windows() {
        if app_window(&label) {
            let _ = window.set_decorations(!on);
        }
    }
}

#[tauri::command]
pub fn window_minimize(window: WebviewWindow) {
    let _ = window.minimize();
}

#[tauri::command]
pub fn window_toggle_maximize(window: WebviewWindow) {
    if window.is_maximized().unwrap_or(false) {
        let _ = window.unmaximize();
    } else {
        let _ = window.maximize();
    }
}

/// Like the desktop's close button: the main window may hide to the tray
/// (`CloseRequested` is handled in lib.rs).
#[tauri::command]
pub fn window_close(window: WebviewWindow) {
    let _ = window.close();
}

/// Start moving the window (pointer pressed on the title strip).
#[tauri::command]
pub fn window_drag(window: WebviewWindow) {
    let _ = window.start_dragging();
}

#[tauri::command]
pub fn window_maximized(window: WebviewWindow) -> bool {
    window.is_maximized().unwrap_or(false)
}

/// Which window buttons go on which side, as the desktop arranges them.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ButtonLayout {
    pub left: Vec<&'static str>,
    pub right: Vec<&'static str>,
}

impl Default for ButtonLayout {
    fn default() -> Self {
        Self {
            left: vec![],
            right: vec!["minimize", "maximize", "close"],
        }
    }
}

#[tauri::command]
pub fn title_bar_layout() -> ButtonLayout {
    #[cfg(target_os = "linux")]
    {
        linux_layout().unwrap_or_default()
    }
    #[cfg(not(target_os = "linux"))]
    {
        ButtonLayout::default()
    }
}

#[cfg(target_os = "linux")]
fn linux_layout() -> Option<ButtonLayout> {
    let desktop = std::env::var("XDG_CURRENT_DESKTOP")
        .unwrap_or_default()
        .to_ascii_uppercase();
    if desktop.contains("KDE") {
        let home = std::env::var_os("XDG_CONFIG_HOME")
            .map(std::path::PathBuf::from)
            .or_else(|| {
                std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".config"))
            })?;
        let text = std::fs::read_to_string(home.join("kwinrc")).unwrap_or_default();
        return Some(kde_layout(&text));
    }
    // GNOME and the desktops that follow its setting (Budgie, Cinnamon, Pantheon, …).
    let out = std::process::Command::new("gsettings")
        .args(["get", "org.gnome.desktop.wm.preferences", "button-layout"])
        .output()
        .ok()?;
    out.status.success().then(|| {
        gnome_layout(
            String::from_utf8_lossy(&out.stdout)
                .trim()
                .trim_matches('\''),
        )
    })
}

fn button(name: &str) -> Option<&'static str> {
    match name.trim() {
        "minimize" => Some("minimize"),
        "maximize" => Some("maximize"),
        "close" => Some("close"),
        _ => None,
    }
}

/// GNOME's `button-layout`, e.g. "appmenu:minimize,maximize,close".
pub fn gnome_layout(value: &str) -> ButtonLayout {
    let (left, right) = value.split_once(':').unwrap_or(("", value));
    let side = |s: &str| s.split(',').filter_map(button).collect::<Vec<_>>();
    ButtonLayout {
        left: side(left),
        right: side(right),
    }
}

/// KWin's decoration buttons (`kwinrc` [org.kde.kdecoration2] ButtonsOnLeft/Right:
/// I = minimise, A = maximise, X = close; defaults "MS" and "HIAX").
pub fn kde_layout(kwinrc: &str) -> ButtonLayout {
    let mut section = "";
    let (mut left, mut right) = ("MS".to_owned(), "HIAX".to_owned());
    for line in kwinrc.lines().map(str::trim) {
        if let Some(name) = line.strip_prefix('[').and_then(|l| l.strip_suffix(']')) {
            section = name;
        } else if section == "org.kde.kdecoration2"
            && let Some((key, value)) = line.split_once('=')
        {
            match key.trim() {
                "ButtonsOnLeft" => left = value.trim().to_owned(),
                "ButtonsOnRight" => right = value.trim().to_owned(),
                _ => {}
            }
        }
    }
    let side = |s: &str| {
        s.chars()
            .filter_map(|c| match c {
                'I' => Some("minimize"),
                'A' => Some("maximize"),
                'X' => Some("close"),
                _ => None,
            })
            .collect::<Vec<_>>()
    };
    ButtonLayout {
        left: side(&left),
        right: side(&right),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gnome_button_layouts() {
        assert_eq!(
            gnome_layout("appmenu:close"),
            ButtonLayout {
                left: vec![],
                right: vec!["close"]
            }
        );
        assert_eq!(
            gnome_layout("close,minimize,maximize:appmenu"),
            ButtonLayout {
                left: vec!["close", "minimize", "maximize"],
                right: vec![]
            }
        );
        assert_eq!(
            gnome_layout("minimize,maximize,close"),
            ButtonLayout::default()
        );
    }

    #[test]
    fn kde_button_layouts() {
        assert_eq!(kde_layout(""), ButtonLayout::default());
        let rc = "[Compositing]\nButtonsOnLeft=X\n[org.kde.kdecoration2]\nButtonsOnLeft=XIA\nButtonsOnRight=\n";
        assert_eq!(
            kde_layout(rc),
            ButtonLayout {
                left: vec!["close", "minimize", "maximize"],
                right: vec![]
            }
        );
    }
}
