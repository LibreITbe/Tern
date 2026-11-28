//! Updates from GitHub Releases (`tauri-plugin-updater`, used from Rust only:
//! the UI's capability stays `core:default`).
//!
//! The endpoint (`latest.json` of the newest published release) and the public
//! key are in `tauri.conf.json`; every download is checked against that key
//! (minisign) and, with `requireSignedVersion`, against the version it was
//! signed for. Checked 30 s after start and every 6 hours when
//! `Settings::check_updates` is on, or on demand (Settings › System). An update
//! is downloaded in the background and installed when the user picks
//! "Restart to update". Progress and results go to the UI as `tern-update`
//! events carrying [`UpdateStatus`].
//!
//! Where Tern can't replace itself the update is only announced: Flatpak
//! (Flatpak updates it, so nothing is checked at all) and builds that weren't
//! bundled (development).

use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};
use tauri_plugin_updater::{Update, UpdaterExt};

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// Where people can read about and download a release by hand.
pub const RELEASES_PAGE: &str = "https://github.com/LibreITbe/Tern/releases/latest";
const FIRST_CHECK: Duration = Duration::from_secs(30);
const EVERY: Duration = Duration::from_secs(6 * 60 * 60);
const TICK: Duration = Duration::from_secs(10 * 60);

/// How this copy of Tern gets updated.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Mode {
    /// Downloaded and installed by Tern (AppImage, .deb, .rpm, MSI).
    Install,
    /// Announced only; the user downloads it (unbundled builds).
    Announce,
    /// Updated by Flatpak; Tern doesn't check.
    Flatpak,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Phase {
    Idle,
    Checking,
    Downloading,
    /// Downloaded: "Restart to update".
    Ready,
    Installing,
    Failed,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Available {
    pub version: String,
    /// Release notes from the manifest (Markdown as written; shown as text).
    pub notes: Option<String>,
    /// RFC 3339.
    pub date: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateStatus {
    pub current: String,
    pub mode: Mode,
    pub phase: Phase,
    pub available: Option<Available>,
    pub downloaded: u64,
    pub total: Option<u64>,
    /// Last check, unix milliseconds.
    pub checked_at: Option<i64>,
    pub error: Option<String>,
    pub releases_page: &'static str,
}

struct Inner {
    status: UpdateStatus,
    update: Option<Update>,
    bytes: Option<Vec<u8>>,
    last_check: Option<Instant>,
}

pub struct Updates(Mutex<Inner>);

impl Updates {
    pub fn new(app: &AppHandle) -> Self {
        Self(Mutex::new(Inner {
            status: UpdateStatus {
                current: app.package_info().version.to_string(),
                mode: mode(),
                phase: Phase::Idle,
                available: None,
                downloaded: 0,
                total: None,
                checked_at: None,
                error: None,
                releases_page: RELEASES_PAGE,
            },
            update: None,
            bytes: None,
            last_check: None,
        }))
    }

    fn snapshot(&self) -> Option<UpdateStatus> {
        self.0.lock().ok().map(|i| i.status.clone())
    }

    /// Change the status and tell the UI.
    fn change(&self, app: &AppHandle, f: impl FnOnce(&mut Inner)) {
        let status = match self.0.lock() {
            Ok(mut inner) => {
                f(&mut inner);
                inner.status.clone()
            }
            Err(_) => return,
        };
        let _ = app.emit("tern-update", status);
    }
}

fn mode() -> Mode {
    // Android: the app store (or a new APK) updates Tern, like Flatpak does;
    // nothing is checked (Settings › System isn't shown there).
    if cfg!(mobile) {
        return Mode::Flatpak;
    }
    #[cfg(target_os = "linux")]
    if std::path::Path::new("/.flatpak-info").exists() {
        return Mode::Flatpak;
    }
    if tauri::utils::platform::bundle_type().is_some() {
        Mode::Install
    } else {
        Mode::Announce
    }
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or_default()
}

/// Ask the server; download the update when Tern can install it.
async fn check(app: &AppHandle) -> Result<(), CommandError> {
    let updates = app.state::<Updates>();
    let Some(before) = updates.snapshot() else {
        return Ok(());
    };
    if before.mode == Mode::Flatpak
        || matches!(
            before.phase,
            Phase::Checking | Phase::Downloading | Phase::Ready | Phase::Installing
        )
    {
        return Ok(());
    }
    updates.change(app, |i| {
        i.status.phase = Phase::Checking;
        i.status.error = None;
        i.last_check = Some(Instant::now());
    });
    let found = async {
        app.updater_builder()
            .timeout(Duration::from_secs(30))
            .build()?
            .check()
            .await
    }
    .await;
    let update = match found {
        Ok(u) => u,
        Err(e) => {
            let message = format!("could not check for updates: {e}");
            updates.change(app, |i| {
                i.status.phase = Phase::Failed;
                i.status.error = Some(message.clone());
                i.status.checked_at = Some(now_ms());
            });
            return Err(CommandError::new(ErrorKind::Network, message));
        }
    };
    let Some(update) = update else {
        updates.change(app, |i| {
            i.status.phase = Phase::Idle;
            i.status.available = None;
            i.status.checked_at = Some(now_ms());
        });
        return Ok(());
    };
    let available = Available {
        version: update.version.clone(),
        notes: update.body.clone().filter(|n| !n.trim().is_empty()),
        date: update
            .raw_json
            .get("pub_date")
            .and_then(|d| d.as_str())
            .map(str::to_owned),
    };
    let install = before.mode == Mode::Install;
    updates.change(app, |i| {
        i.status.available = Some(available);
        i.status.checked_at = Some(now_ms());
        i.status.phase = if install {
            Phase::Downloading
        } else {
            Phase::Idle
        };
        i.status.downloaded = 0;
        i.status.total = None;
        i.update = Some(update.clone());
    });
    if install {
        download(app, update).await?;
    }
    Ok(())
}

async fn download(app: &AppHandle, update: Update) -> Result<(), CommandError> {
    let updates = app.state::<Updates>();
    let mut last_emit = Instant::now();
    let mut downloaded = 0u64;
    let result = update
        .download(
            |chunk, total| {
                downloaded += chunk as u64;
                // A few progress events per second are plenty.
                if last_emit.elapsed() >= Duration::from_millis(250) {
                    last_emit = Instant::now();
                    updates.change(app, |i| {
                        i.status.downloaded = downloaded;
                        i.status.total = total;
                    });
                }
            },
            || {},
        )
        .await;
    match result {
        Ok(bytes) => {
            updates.change(app, |i| {
                i.status.downloaded = bytes.len() as u64;
                i.status.total = Some(bytes.len() as u64);
                i.status.phase = Phase::Ready;
                i.bytes = Some(bytes);
            });
            Ok(())
        }
        Err(e) => {
            let message = format!("could not download the update: {e}");
            updates.change(app, |i| {
                i.status.phase = Phase::Failed;
                i.status.error = Some(message.clone());
            });
            Err(CommandError::new(ErrorKind::Network, message))
        }
    }
}

/// The background schedule: shortly after start, then every 6 hours, while
/// the preference is on.
pub fn run(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(FIRST_CHECK).await;
        loop {
            let wanted = {
                let svc = app.state::<AccountService>();
                crate::settings::get(&svc)
                    .await
                    .map(|s| s.check_updates)
                    .unwrap_or(true)
            };
            let due = app
                .state::<Updates>()
                .0
                .lock()
                .map(|i| i.last_check.is_none_or(|t| t.elapsed() >= EVERY))
                .unwrap_or(false);
            if wanted
                && due
                && let Err(e) = check(&app).await
            {
                eprintln!("update check: {}", e.message);
            }
            tokio::time::sleep(TICK).await;
        }
    });
}

#[tauri::command]
pub fn update_status(updates: State<'_, Updates>) -> Option<UpdateStatus> {
    updates.snapshot()
}

/// "Check now": returns the status afterwards (also sent as an event).
#[tauri::command]
pub async fn check_for_update(app: AppHandle) -> Result<Option<UpdateStatus>, CommandError> {
    // A failed check is reported in the status; retrying is allowed.
    let _ = check(&app).await;
    Ok(app.state::<Updates>().snapshot())
}

/// Install the downloaded update and start the new version. On Windows the
/// installer closes Tern itself.
#[tauri::command]
pub async fn restart_to_update(app: AppHandle) -> Result<(), CommandError> {
    let updates = app.state::<Updates>();
    let taken = updates
        .0
        .lock()
        .ok()
        .and_then(|mut i| Some((i.update.clone()?, i.bytes.take()?)));
    let Some((update, bytes)) = taken else {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "no update is ready to install",
        ));
    };
    updates.change(&app, |i| i.status.phase = Phase::Installing);
    // .deb/.rpm ask for the administrator password (pkexec): don't block the runtime.
    let result = tokio::task::spawn_blocking(move || update.install(bytes)).await?;
    if let Err(e) = result {
        let message = format!("could not install the update: {e}");
        updates.change(&app, |i| {
            i.status.phase = Phase::Failed;
            i.status.error = Some(message.clone());
        });
        return Err(CommandError::new(ErrorKind::Internal, message));
    }
    app.restart();
}

/// The release page in the browser (updates Tern can't install itself).
#[tauri::command]
pub fn open_releases_page() -> Result<(), CommandError> {
    tauri_plugin_opener::open_url(RELEASES_PAGE, None::<&str>).map_err(|e| {
        CommandError::new(ErrorKind::Internal, format!("could not open the page: {e}"))
    })
}
