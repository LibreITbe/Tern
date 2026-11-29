//! Tern as the system's mail app: `mailto:` links open a new message.
//!
//! The desktop starts `tern mailto:…` (Linux `.desktop` `Exec=tern %u`, the
//! Windows ProgID `"tern.exe" "%1"`). At cold start the link comes from the
//! process arguments; a second launch is caught by the single-instance plugin,
//! which hands its arguments to the running app ([`second_instance`]). Either
//! way the link is parsed (`tern_core::parse_mailto`: only addresses, subject
//! and body), kept here, and the main window is told (`tern-mailto`) to pick it
//! up with [`take_mailto`] once it can show a composer.
//!
//! "Make Tern the default mail app" ([`make_default_mail_app`]): Linux runs
//! `xdg-mime default <desktop file> x-scheme-handler/mailto` when Tern is
//! installed (its desktop file is found and starts this program); Windows
//! opens Settings › Default apps, where Windows wants the user to choose.

use std::sync::Mutex;

use serde::Serialize;
use tauri::{AppHandle, Emitter, State};
use tern_core::{Address, Mailto};

use crate::error::CommandError;
#[cfg(any(target_os = "linux", windows))]
use crate::error::ErrorKind;

/// The link waiting for the main window (the newest wins).
#[derive(Default)]
pub struct PendingMailto(Mutex<Option<Mailto>>);

impl PendingMailto {
    fn put(&self, m: Mailto) {
        if let Ok(mut p) = self.0.lock() {
            *p = Some(m);
        }
    }
}

/// At start: remember a link from the command line.
pub fn from_start_args(pending: &PendingMailto) {
    if let Some(m) = tern_core::mailto_from_args(std::env::args().skip(1)) {
        pending.put(m);
    }
}

/// Another `tern` was started: show this one, and open its link if any.
// Single-instance is release-only and desktop-only.
#[cfg_attr(any(debug_assertions, mobile), allow(dead_code))]
pub fn second_instance(app: &AppHandle, argv: Vec<String>) {
    crate::notify::show_main(app);
    if let Some(m) = tern_core::mailto_from_args(argv.iter().skip(1)) {
        use tauri::Manager;
        app.state::<PendingMailto>().put(m);
        let _ = app.emit_to("main", "tern-mailto", ());
    }
}

/// A new message from a link, ready for the composer.
#[derive(Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MailtoDraft {
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub bcc: Vec<Address>,
    pub subject: String,
    /// The link's body as HTML paragraphs (escaped text), or "" for none.
    pub body_html: String,
    /// Files shared along (Android), attached with `attach_shared`.
    pub files: usize,
}

impl From<Mailto> for MailtoDraft {
    fn from(m: Mailto) -> Self {
        Self {
            body_html: text_to_html(&m.body),
            to: m.to,
            cc: m.cc,
            bcc: m.bcc,
            subject: m.subject,
            files: 0,
        }
    }
}

/// Plain text as paragraphs; everything escaped (the text is untrusted).
fn text_to_html(text: &str) -> String {
    if text.trim().is_empty() {
        return String::new();
    }
    text.split('\n')
        .map(|line| {
            if line.trim().is_empty() {
                "<p><br></p>".to_owned()
            } else {
                format!("<p>{}</p>", escape(line))
            }
        })
        .collect()
}

fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            '\t' => out.push_str("&nbsp;&nbsp;&nbsp;&nbsp;"),
            _ => out.push(c),
        }
    }
    out
}

/// The link waiting to be opened, once (the main window asks at start and on
/// `tern-mailto`).
#[tauri::command]
pub fn take_mailto(pending: State<'_, PendingMailto>) -> Option<MailtoDraft> {
    pending.0.lock().ok()?.take().map(MailtoDraft::from)
}

/// Android: "Share" from another app, or a mail link (MainActivity.kt keeps it
/// until the page asks: `TernAndroid.takeShare`).
#[derive(Debug, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AndroidShare {
    #[serde(flatten)]
    shared: tern_core::Shared,
    /// content:// URIs Android lets Tern read.
    files: Vec<String>,
}

/// At most this many shared files are attached.
const MAX_SHARED_FILES: usize = 20;

/// The files of the last share, until the composer attaches them (only these can
/// be attached: the page never names files itself).
#[derive(Default)]
pub struct SharedFiles(Mutex<Vec<String>>);

impl SharedFiles {
    pub fn take(&self) -> Vec<String> {
        self.0
            .lock()
            .map(|mut f| std::mem::take(&mut *f))
            .unwrap_or_default()
    }
}

#[tauri::command]
pub fn take_android_share(share: AndroidShare, files: State<'_, SharedFiles>) -> MailtoDraft {
    let uris: Vec<String> = share
        .files
        .into_iter()
        .filter(|u| u.starts_with("content://"))
        .take(MAX_SHARED_FILES)
        .collect();
    let count = uris.len();
    if let Ok(mut f) = files.0.lock() {
        *f = uris;
    }
    MailtoDraft {
        files: count,
        ..tern_core::from_shared(&share.shared).into()
    }
}

/// Is Tern the mail app, and can it become one from here?
#[derive(Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DefaultAppStatus {
    /// "linux", "windows" or "other".
    pub platform: &'static str,
    /// None: couldn't tell.
    pub is_default: Option<bool>,
    /// Why the button can't do it here: "notInstalled" (no desktop file /
    /// registration: a development build or an AppImage), "flatpak" (the
    /// system settings decide), "unsupported".
    pub blocked: Option<&'static str>,
}

#[tauri::command]
pub async fn default_mail_app() -> Result<DefaultAppStatus, CommandError> {
    Ok(tokio::task::spawn_blocking(platform::status).await?)
}

/// Linux: make the installed desktop file the mailto handler. Windows: open
/// Default apps (Windows lets only the user choose). Returns the new status.
#[tauri::command]
pub async fn make_default_mail_app() -> Result<DefaultAppStatus, CommandError> {
    tokio::task::spawn_blocking(platform::make_default).await?
}

#[cfg(target_os = "linux")]
mod platform {
    use std::path::{Path, PathBuf};
    use std::process::Command;

    use super::*;

    const MIME: &str = "x-scheme-handler/mailto";
    /// Names the packages give Tern's desktop file (.deb/.rpm, Flatpak).
    const NAMES: [&str; 3] = ["Tern.desktop", "dev.tern.app.desktop", "tern.desktop"];

    fn in_flatpak() -> bool {
        Path::new("/.flatpak-info").exists()
    }

    /// `applications` folders, most specific first (XDG base directories).
    fn application_dirs() -> Vec<PathBuf> {
        let mut dirs = Vec::new();
        match std::env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
            Some(d) => dirs.push(PathBuf::from(d)),
            None => {
                if let Some(home) = std::env::var_os("HOME") {
                    dirs.push(PathBuf::from(home).join(".local/share"));
                }
            }
        }
        let data = std::env::var("XDG_DATA_DIRS")
            .ok()
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| "/usr/local/share:/usr/share".into());
        dirs.extend(data.split(':').filter(|d| !d.is_empty()).map(PathBuf::from));
        dirs.into_iter().map(|d| d.join("applications")).collect()
    }

    /// Tern's installed desktop file: one that handles mailto and starts
    /// this very program (so a development build never claims the links).
    pub(super) fn installed_desktop_file() -> Option<String> {
        let me = crate::desktop_integration::running_program()?;
        for dir in application_dirs() {
            for name in NAMES {
                let Ok(text) = std::fs::read_to_string(dir.join(name)) else {
                    continue;
                };
                if handles_mailto(&text)
                    && exec_program(&text).is_some_and(|p| same_program(&p, &me))
                {
                    return Some(name.to_owned());
                }
            }
        }
        None
    }

    fn handles_mailto(desktop: &str) -> bool {
        desktop
            .lines()
            .filter_map(|l| l.strip_prefix("MimeType="))
            .any(|v| v.split(';').any(|m| m.trim() == MIME))
    }

    /// The program of the `Exec=` line (first word, quotes removed).
    pub(super) fn exec_program(desktop: &str) -> Option<String> {
        let exec = desktop
            .lines()
            .find_map(|l| l.strip_prefix("Exec="))?
            .trim();
        let program = match exec.strip_prefix('"') {
            Some(rest) => rest.split('"').next()?,
            None => exec.split_whitespace().next()?,
        };
        (!program.is_empty()).then(|| program.to_owned())
    }

    fn same_program(program: &str, me: &Path) -> bool {
        let path = Path::new(program);
        let found = if path.is_absolute() {
            Some(path.to_path_buf())
        } else {
            std::env::var_os("PATH").and_then(|paths| {
                std::env::split_paths(&paths)
                    .map(|d| d.join(program))
                    .find(|p| p.is_file())
            })
        };
        found
            .and_then(|p| p.canonicalize().ok())
            .is_some_and(|p| p == me)
    }

    fn current_default() -> Option<String> {
        let out = Command::new("xdg-mime")
            .args(["query", "default", MIME])
            .output()
            .ok()?;
        // xdg-mime exits with 4 when there is no default.
        if out.status.code() == Some(4) {
            return Some(String::new());
        }
        out.status.success().then(|| {
            String::from_utf8_lossy(&out.stdout)
                .lines()
                .next()
                .unwrap_or_default()
                .trim()
                .to_owned()
        })
    }

    pub fn status() -> DefaultAppStatus {
        let base = DefaultAppStatus {
            platform: "linux",
            is_default: None,
            blocked: None,
        };
        if in_flatpak() {
            return DefaultAppStatus {
                blocked: Some("flatpak"),
                ..base
            };
        }
        let Some(file) = installed_desktop_file() else {
            return DefaultAppStatus {
                blocked: Some("notInstalled"),
                ..base
            };
        };
        DefaultAppStatus {
            is_default: current_default().map(|d| d == file),
            ..base
        }
    }

    pub fn make_default() -> Result<DefaultAppStatus, CommandError> {
        let now = status();
        if now.blocked.is_some() {
            return Ok(now);
        }
        let file = installed_desktop_file().unwrap_or_default();
        let out = Command::new("xdg-mime")
            .args(["default", &file, MIME])
            .output()
            .map_err(|e| {
                CommandError::new(ErrorKind::Internal, format!("could not run xdg-mime: {e}"))
            })?;
        if !out.status.success() {
            return Err(CommandError::new(
                ErrorKind::Internal,
                format!(
                    "xdg-mime failed: {}",
                    String::from_utf8_lossy(&out.stderr).trim()
                ),
            ));
        }
        Ok(status())
    }
}

#[cfg(windows)]
mod platform {
    use std::os::windows::process::CommandExt;
    use std::process::Command;

    use super::*;

    /// The ProgID and RegisteredApplications name the installers write: the MSI
    /// machine-wide (`src-tauri/wix/mailto.wxs`, HKLM), the .exe setup per user
    /// (`src-tauri/windows/hooks.nsh`, HKCU).
    const PROG_ID: &str = "Tern.Url.mailto";
    const REGISTERED_NAME: &str = "Tern";
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;

    /// `reg query <key> /v <value>`: the value's data, if it exists.
    fn reg_value(key: &str, value: &str) -> Option<String> {
        let out = Command::new("reg")
            .args(["query", key, "/v", value])
            .creation_flags(CREATE_NO_WINDOW)
            .output()
            .ok()?;
        if !out.status.success() {
            return None;
        }
        let text = String::from_utf8_lossy(&out.stdout);
        text.lines().find_map(|l| {
            let l = l.trim();
            let rest = l.strip_prefix(value)?.trim_start();
            let rest = rest.strip_prefix("REG_SZ")?;
            Some(rest.trim().to_owned())
        })
    }

    /// Where Tern is registered: `Some(true)` machine-wide (MSI), `Some(false)` for
    /// this user only (.exe setup), `None` not at all (e.g. a portable copy).
    fn registered_machine_wide() -> Option<bool> {
        if reg_value(r"HKLM\Software\RegisteredApplications", REGISTERED_NAME).is_some() {
            Some(true)
        } else if reg_value(r"HKCU\Software\RegisteredApplications", REGISTERED_NAME).is_some() {
            Some(false)
        } else {
            None
        }
    }

    fn registered() -> bool {
        registered_machine_wide().is_some()
    }

    pub fn status() -> DefaultAppStatus {
        if !registered() {
            return DefaultAppStatus {
                platform: "windows",
                is_default: None,
                blocked: Some("notInstalled"),
            };
        }
        let choice = reg_value(
            r"HKCU\Software\Microsoft\Windows\Shell\Associations\UrlAssociations\mailto\UserChoice",
            "ProgId",
        );
        DefaultAppStatus {
            platform: "windows",
            is_default: Some(choice.as_deref() == Some(PROG_ID)),
            blocked: None,
        }
    }

    pub fn make_default() -> Result<DefaultAppStatus, CommandError> {
        // Windows 11 opens Tern's own page; older versions the list. The parameter
        // names where the registration lives (machine-wide MSI / per-user setup).
        let scope = if registered_machine_wide() == Some(false) {
            "registeredAppUser"
        } else {
            "registeredAppMachine"
        };
        let url = format!("ms-settings:defaultapps?{scope}={REGISTERED_NAME}");
        tauri_plugin_opener::open_url(url, None::<&str>).map_err(|e| {
            CommandError::new(ErrorKind::Internal, format!("could not open Settings: {e}"))
        })?;
        Ok(status())
    }
}

#[cfg(not(any(target_os = "linux", windows)))]
mod platform {
    use super::*;

    pub fn status() -> DefaultAppStatus {
        DefaultAppStatus {
            platform: "other",
            is_default: None,
            blocked: Some("unsupported"),
        }
    }

    pub fn make_default() -> Result<DefaultAppStatus, CommandError> {
        Ok(status())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn body_becomes_escaped_paragraphs() {
        assert_eq!(text_to_html(""), "");
        assert_eq!(text_to_html(" \n "), "");
        assert_eq!(
            text_to_html("Hi <b>&\n\nbye\"'"),
            "<p>Hi &lt;b&gt;&amp;</p><p><br></p><p>bye&quot;&#39;</p>"
        );
        assert_eq!(
            text_to_html("<img src=x onerror=alert(1)>"),
            "<p>&lt;img src=x onerror=alert(1)&gt;</p>"
        );
    }

    #[test]
    fn draft_from_link() {
        let m =
            tern_core::parse_mailto("mailto:a@x.org?cc=b@y.org&subject=S&body=one%0Atwo").unwrap();
        let d = MailtoDraft::from(m);
        assert_eq!(d.to[0].email, "a@x.org");
        assert_eq!(d.cc[0].email, "b@y.org");
        assert_eq!(d.subject, "S");
        assert_eq!(d.body_html, "<p>one</p><p>two</p>");
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn exec_program_of_desktop_files() {
        use platform::exec_program;
        assert_eq!(
            exec_program("[Desktop Entry]\nExec=tern %u\n").as_deref(),
            Some("tern")
        );
        assert_eq!(
            exec_program("Exec=\"/opt/My Apps/tern\" %u").as_deref(),
            Some("/opt/My Apps/tern")
        );
        assert_eq!(exec_program("Name=Tern"), None);
    }
}
