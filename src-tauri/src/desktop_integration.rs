//! Linux desktop integration for the AppImage.
//!
//! An AppImage installs nothing, so the desktop has no `Tern.desktop`: under
//! Wayland the window then gets a generic icon (the compositor looks the icon up
//! via the window's app id = program name "Tern" → `Tern.desktop`), Tern isn't in
//! the applications menu and can't be the mail app. On request (never silently)
//! Tern writes its desktop file and icons into the user's XDG data folder, and
//! keeps the `Exec=` path current when the AppImage file moves. Only files Tern
//! wrote (marked `X-Tern-AppImage=true`) are ever changed or removed.

use std::path::{Path, PathBuf};

use serde::Serialize;

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct IntegrationStatus {
    /// Running from an AppImage (only then is this offered).
    pub appimage: bool,
    /// Tern's desktop file is installed in the user's applications folder.
    pub integrated: bool,
}

/// The program the desktop should start for "Tern": the `.AppImage` file when
/// running from one (the running binary lives in a temporary mount), else the
/// executable itself.
#[cfg(target_os = "linux")] // used by the Linux mailto check only
pub fn running_program() -> Option<PathBuf> {
    if let Some(path) = appimage() {
        return Some(path);
    }
    std::env::current_exe().ok()?.canonicalize().ok()
}

/// The AppImage file Tern runs from, if any (the AppImage runtime sets `APPIMAGE`).
pub fn appimage() -> Option<PathBuf> {
    let path = PathBuf::from(std::env::var_os("APPIMAGE")?);
    path.is_file().then(|| path.canonicalize().unwrap_or(path))
}

const MARKER: &str = "X-Tern-AppImage=true";
/// The desktop file name must match the window's program name (see lib.rs).
const DESKTOP_NAME: &str = "Tern.desktop";
/// (size folder, PNG bytes); the icon name is `tern`.
const ICONS: [(&str, &[u8]); 4] = [
    ("32x32", include_bytes!("../icons/32x32.png")),
    ("128x128", include_bytes!("../icons/128x128.png")),
    ("256x256", include_bytes!("../icons/128x128@2x.png")),
    ("512x512", include_bytes!("../icons/icon.png")),
];

fn data_home() -> Option<PathBuf> {
    match std::env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
        Some(d) => Some(PathBuf::from(d)),
        None => std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".local/share")),
    }
}

/// The desktop entry for an AppImage at `appimage` (pure, for tests).
pub fn desktop_entry(appimage: &str) -> String {
    let quoted = format!(
        "\"{}\"",
        appimage.replace('\\', "\\\\").replace('"', "\\\"")
    );
    format!(
        "[Desktop Entry]\n\
         Type=Application\n\
         Name=Tern\n\
         GenericName=Mail Client\n\
         GenericName[nl]=E-mailprogramma\n\
         Comment=Mail, calendar and contacts for Stalwart\n\
         Keywords=mail;email;e-mail;jmap;stalwart;calendar;contacts;\n\
         Exec={quoted} %u\n\
         TryExec={quoted}\n\
         Icon=tern\n\
         StartupWMClass=Tern\n\
         Terminal=false\n\
         Categories=Network;Email;\n\
         MimeType=x-scheme-handler/mailto;\n\
         StartupNotify=true\n\
         {MARKER}\n"
    )
}

fn desktop_path(data: &Path) -> PathBuf {
    data.join("applications").join(DESKTOP_NAME)
}

fn ours(data: &Path) -> Option<String> {
    let text = std::fs::read_to_string(desktop_path(data)).ok()?;
    text.lines().any(|l| l.trim() == MARKER).then_some(text)
}

fn status_at(image: Option<&Path>, data: Option<&Path>) -> IntegrationStatus {
    IntegrationStatus {
        appimage: image.is_some(),
        integrated: image.is_some() && data.is_some_and(|d| ours(d).is_some()),
    }
}

pub fn status() -> IntegrationStatus {
    status_at(appimage().as_deref(), data_home().as_deref())
}

/// Write the desktop file and icons (only for an AppImage; never replaces a
/// desktop file Tern didn't write, e.g. one from a .deb install).
pub fn integrate() -> Result<IntegrationStatus, String> {
    let image = appimage().ok_or("Tern isn't running from an AppImage")?;
    let data = data_home().ok_or("no home folder")?;
    integrate_at(&image, &data)?;
    refresh_menus(&data);
    Ok(status_at(Some(&image), Some(&data)))
}

fn integrate_at(image: &Path, data: &Path) -> Result<(), String> {
    let path = desktop_path(data);
    if path.exists() && ours(data).is_none() {
        return Err("another Tern.desktop is already installed".into());
    }
    for (size, png) in ICONS {
        let dir = data.join("icons/hicolor").join(size).join("apps");
        std::fs::create_dir_all(&dir)
            .map_err(|e| format!("could not create {}: {e}", dir.display()))?;
        std::fs::write(dir.join("tern.png"), png)
            .map_err(|e| format!("could not write the icon: {e}"))?;
    }
    std::fs::create_dir_all(path.parent().ok_or("bad path")?)
        .map_err(|e| format!("could not create the applications folder: {e}"))?;
    std::fs::write(&path, desktop_entry(&image.to_string_lossy()))
        .map_err(|e| format!("could not write the desktop file: {e}"))
}

/// Remove what `integrate` wrote.
pub fn remove() -> Result<IntegrationStatus, String> {
    let data = data_home().ok_or("no home folder")?;
    if remove_at(&data)? {
        refresh_menus(&data);
    }
    Ok(status_at(appimage().as_deref(), Some(&data)))
}

/// Whether anything was removed.
fn remove_at(data: &Path) -> Result<bool, String> {
    if ours(data).is_none() {
        return Ok(false);
    }
    std::fs::remove_file(desktop_path(data))
        .map_err(|e| format!("could not remove the desktop file: {e}"))?;
    for (size, _) in ICONS {
        let _ = std::fs::remove_file(data.join("icons/hicolor").join(size).join("apps/tern.png"));
    }
    Ok(true)
}

/// At start: if Tern's desktop file exists but points at another AppImage path
/// (the file was moved or renamed), point it at this one.
pub fn keep_current() {
    if let (Some(image), Some(data)) = (appimage(), data_home())
        && keep_current_at(&image, &data)
    {
        refresh_menus(&data);
    }
}

/// Whether the entry was rewritten.
fn keep_current_at(image: &Path, data: &Path) -> bool {
    let Some(text) = ours(data) else { return false };
    let wanted = desktop_entry(&image.to_string_lossy());
    text != wanted && std::fs::write(desktop_path(data), wanted).is_ok()
}

fn refresh_menus(data: &Path) {
    let _ = std::process::Command::new("update-desktop-database")
        .arg(data.join("applications"))
        .output();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_entry_starts_the_appimage_and_is_marked_as_ours() {
        let e = desktop_entry("/home/me/Apps/Tern \"new\".AppImage");
        assert!(
            e.contains("Exec=\"/home/me/Apps/Tern \\\"new\\\".AppImage\" %u\n"),
            "{e}"
        );
        assert!(e.contains("Icon=tern\n"));
        assert!(e.contains("StartupWMClass=Tern\n"));
        assert!(e.contains("MimeType=x-scheme-handler/mailto;\n"));
        assert!(e.lines().any(|l| l == MARKER));
    }

    #[test]
    fn integrating_writes_follows_a_move_and_removes_only_its_own_files() {
        let tmp = std::env::temp_dir().join(format!("tern-di-{}", std::process::id()));
        let data = tmp.join("data");
        let image = tmp.join("Tern.AppImage");
        std::fs::create_dir_all(&tmp).unwrap();
        assert!(!status_at(Some(&image), Some(&data)).integrated);

        integrate_at(&image, &data).unwrap();
        assert!(status_at(Some(&image), Some(&data)).integrated);
        let desktop = desktop_path(&data);
        assert!(
            std::fs::read_to_string(&desktop)
                .unwrap()
                .contains("Tern.AppImage")
        );
        assert!(data.join("icons/hicolor/256x256/apps/tern.png").is_file());

        // The AppImage moved: the entry follows it (and only once).
        let moved = tmp.join("Tern-moved.AppImage");
        assert!(keep_current_at(&moved, &data));
        assert!(!keep_current_at(&moved, &data));
        assert!(
            std::fs::read_to_string(&desktop)
                .unwrap()
                .contains("Tern-moved.AppImage")
        );

        assert!(remove_at(&data).unwrap());
        assert!(!desktop.exists() && !data.join("icons/hicolor/256x256/apps/tern.png").exists());

        // Someone else's Tern.desktop (e.g. from a .deb) is never replaced or removed.
        std::fs::write(&desktop, "[Desktop Entry]\nName=Tern\n").unwrap();
        assert!(integrate_at(&image, &data).is_err());
        assert!(!remove_at(&data).unwrap() && desktop.exists());
        assert!(!status_at(Some(&image), Some(&data)).integrated);

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
