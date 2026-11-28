//! The integrated title bar (Settings › Appearance › Title bar).
//!
//! "integrated": the main and message windows are built without the desktop's
//! decorations and the UI draws a top strip with its own window buttons and drag
//! area (`TitleBar.svelte`). The window actions go through these commands, so the
//! webview needs no window permissions. Print windows always keep the desktop's
//! title bar. Resizing at the edges of an undecorated window is done by Tauri.
//!
//! Rounded corners: Windows 11 rounds an undecorated window with a shadow itself.
//! On Linux the window is built transparent (only possible when it is created) and
//! the page rounds its own corners; windows built while the title bar was "system"
//! stay square until they are opened again.

use std::collections::HashSet;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};

use serde::Serialize;
use tauri::{AppHandle, Manager, Runtime, WebviewWindow};

/// Whether windows are built without the desktop's title bar, which windows were
/// built transparent (Linux: they round their corners; Windows: they can show
/// Mica), the Mica preference and the current look.
#[derive(Default)]
pub struct TitleBar(
    AtomicBool,
    Mutex<HashSet<String>>,
    AtomicBool,
    Mutex<String>,
    /// What Windows answered when Mica was applied (None = accepted), per window.
    Mutex<std::collections::HashMap<String, Option<String>>>,
);

impl TitleBar {
    pub fn new(settings: &tern_core::Settings) -> Self {
        Self(
            AtomicBool::new(settings.title_bar == "integrated"),
            Mutex::default(),
            AtomicBool::new(settings.mica),
            Mutex::new(settings.style.clone()),
            Mutex::default(),
        )
    }
}

/// Windows 11 Mica shows in Glass and Aurora (looks made of translucent panes).
fn mica_wanted<R: Runtime>(app: &AppHandle<R>) -> bool {
    let state = app.state::<TitleBar>();
    cfg!(windows)
        && state.2.load(Ordering::Relaxed)
        && state
            .3
            .lock()
            .is_ok_and(|s| matches!(s.as_str(), "glass" | "aurora"))
}

fn is_transparent<R: Runtime>(app: &AppHandle<R>, label: &str) -> bool {
    app.state::<TitleBar>()
        .1
        .lock()
        .is_ok_and(|set| set.contains(label))
}

/// Mica on or off for a window (Windows; only windows built transparent).
pub fn apply_effects<R: Runtime>(window: &tauri::WebviewWindow<R>) {
    #[cfg(windows)]
    {
        let app = window.app_handle();
        if !is_transparent(app, window.label()) {
            return;
        }
        let effects = mica_wanted(app).then(|| {
            tauri::window::EffectsBuilder::new()
                .effect(tauri::window::Effect::Mica)
                .build()
        });
        let on = effects.is_some();
        let result = window.set_effects(effects);
        if let Ok(mut answers) = app.state::<TitleBar>().4.lock() {
            if on {
                answers.insert(
                    window.label().to_owned(),
                    result.err().map(|e| e.to_string()),
                );
            } else {
                answers.remove(window.label());
            }
        }
    }
    #[cfg(not(windows))]
    let _ = window;
}

/// Whether a window being built now should be transparent (integrated title bar:
/// Linux always, for rounded corners; Windows with Mica on); remembers it for
/// `window_frame`.
pub fn transparent_for<R: Runtime>(app: &AppHandle<R>, label: &str) -> bool {
    let mica_ok = cfg!(windows) && app.state::<TitleBar>().2.load(Ordering::Relaxed);
    let on = (cfg!(target_os = "linux") || mica_ok) && integrated(app);
    if on && let Ok(mut set) = app.state::<TitleBar>().1.lock() {
        set.insert(label.to_owned());
    }
    on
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
    let state = app.state::<TitleBar>();
    state.2.store(settings.mica, Ordering::Relaxed);
    if let Ok(mut style) = state.3.lock() {
        style.clone_from(&settings.style);
    }
    let on = settings.title_bar == "integrated";
    #[cfg_attr(mobile, allow(unused_variables))]
    let changed = state.0.swap(on, Ordering::Relaxed) != on;
    for (label, window) in app.webview_windows() {
        if app_window(&label) {
            #[cfg(desktop)]
            if changed {
                let _ = window.set_decorations(!on);
            }
            apply_effects(&window);
        }
    }
}

#[tauri::command]
#[cfg_attr(mobile, allow(unused_variables))]
pub fn window_minimize(window: WebviewWindow) {
    #[cfg(desktop)]
    let _ = window.minimize();
}

#[tauri::command]
#[cfg_attr(mobile, allow(unused_variables))]
pub fn window_toggle_maximize(window: WebviewWindow) {
    #[cfg(desktop)]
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
#[cfg_attr(mobile, allow(unused_variables))]
pub fn window_drag(window: WebviewWindow) {
    #[cfg(desktop)]
    let _ = window.start_dragging();
}

/// Why Mica shows or not in this window (Settings › Appearance explains it):
/// `unsupported` (not Windows), `off`, `system` (needs the integrated title bar),
/// `look` (only Glass and Aurora), `restart` (the window was built without
/// transparency), `active`, or `error: <what Windows said>`.
#[tauri::command]
pub fn mica_status(window: WebviewWindow) -> String {
    let app = window.app_handle();
    let state = app.state::<TitleBar>();
    if !cfg!(windows) {
        return "unsupported".into();
    }
    if !state.2.load(Ordering::Relaxed) {
        return "off".into();
    }
    if !integrated(app) {
        return "system".into();
    }
    if !mica_wanted(app) {
        return "look".into();
    }
    if !is_transparent(app, window.label()) {
        return "restart".into();
    }
    match state
        .4
        .lock()
        .ok()
        .and_then(|a| a.get(window.label()).cloned())
    {
        Some(None) => "active".into(),
        Some(Some(e)) => format!("error: {e}"),
        None => "restart".into(),
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WindowFrame {
    pub maximized: bool,
    /// The page should round its corners (a transparent Linux window).
    pub rounded: bool,
    /// Windows Mica shows through: the page leaves its background transparent.
    pub mica: bool,
}

#[tauri::command]
pub fn window_frame(window: WebviewWindow) -> WindowFrame {
    let app = window.app_handle();
    let transparent = is_transparent(app, window.label());
    WindowFrame {
        maximized: window.is_maximized().unwrap_or(false),
        rounded: cfg!(target_os = "linux") && transparent,
        mica: transparent && mica_wanted(app),
    }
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

#[cfg_attr(not(target_os = "linux"), allow(dead_code))] // Linux desktops only
fn button(name: &str) -> Option<&'static str> {
    match name.trim() {
        "minimize" => Some("minimize"),
        "maximize" => Some("maximize"),
        "close" => Some("close"),
        _ => None,
    }
}

/// GNOME's `button-layout`, e.g. "appmenu:minimize,maximize,close".
#[cfg_attr(not(target_os = "linux"), allow(dead_code))] // Linux desktops only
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
#[cfg_attr(not(target_os = "linux"), allow(dead_code))] // Linux desktops only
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
