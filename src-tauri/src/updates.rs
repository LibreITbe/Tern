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
//!
//! Android (installed from the APK, no store yet): Android can be released on its
//! own (tag `android-v…`, a release that is never marked "latest", so the desktop
//! manifest and download page keep pointing at the newest desktop release).
//! `check_apk` therefore asks GitHub's release list for the newest published
//! release carrying `Tern_<version>_android-arm64.apk` and announces it when it
//! is newer; "Download" opens that APK in the browser, and Android offers to
//! install it over Tern (same signing key).

use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};
use tauri_plugin_updater::{Update, UpdaterExt};

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// Where people can read about and download a release by hand.
pub const RELEASES_PAGE: &str = "https://github.com/LibreITbe/Tern/releases/latest";
/// The newest release's manifest (as in tauri.conf.json's updater endpoint).
/// The newest releases (Android looks for the newest one with an APK).
const RELEASES_API: &str = "https://api.github.com/repos/LibreITbe/Tern/releases?per_page=30";
/// APK downloads are only ever opened from this repository's releases.
const DOWNLOADS: &str = "https://github.com/LibreITbe/Tern/releases/download/";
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
    /// Android from the APK: announced, "Download" opens the new APK.
    Apk,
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
    /// Android: the APK's download link.
    #[serde(skip)]
    pub apk: Option<String>,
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
    // Android: installed from the APK (no store yet); a newer one is announced.
    if cfg!(mobile) {
        return Mode::Apk;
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
    if before.mode == Mode::Apk {
        return check_apk(app, &before.current).await;
    }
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
        apk: None,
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

/// `a` is a newer version than `b` ("0.1.10" > "0.1.9"; anything after "-" ignored).
fn newer(a: &str, b: &str) -> bool {
    let parts = |v: &str| -> Vec<u64> {
        v.trim_start_matches('v')
            .split('-')
            .next()
            .unwrap_or("")
            .split('.')
            .map(|p| p.parse().unwrap_or(0))
            .collect()
    };
    parts(a) > parts(b)
}

/// Android: find the newest released APK and announce it when it is newer.
async fn check_apk(app: &AppHandle, current: &str) -> Result<(), CommandError> {
    let updates = app.state::<Updates>();
    let fetched = async {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .user_agent("Tern")
            .build()?;
        let r = client
            .get(RELEASES_API)
            .header("accept", "application/vnd.github+json")
            .send()
            .await?
            .error_for_status()?;
        r.json::<serde_json::Value>().await
    }
    .await;
    let releases = match fetched {
        Ok(m) => m,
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
    let available = newest_apk(&releases).filter(|a| newer(&a.version, current));
    updates.change(app, |i| {
        i.status.phase = Phase::Idle;
        i.status.available = available;
        i.status.checked_at = Some(now_ms());
    });
    Ok(())
}

/// The newest published (not draft, not pre-release) release with an Android APK,
/// from GitHub's release list. The version comes from the APK's name, so desktop
/// (`v…`) and Android-only (`android-v…`) releases count alike.
fn newest_apk(releases: &serde_json::Value) -> Option<Available> {
    let text = |v: &serde_json::Value| {
        v.as_str()
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .map(str::to_owned)
    };
    releases
        .as_array()?
        .iter()
        .filter(|r| r["draft"] != true && r["prerelease"] != true)
        .filter_map(|r| {
            let asset = r["assets"].as_array()?.iter().find_map(|a| {
                let name = a["name"].as_str()?;
                let version = name
                    .strip_prefix("Tern_")?
                    .strip_suffix("_android-arm64.apk")?;
                let url = a["browser_download_url"].as_str()?;
                (url.starts_with(DOWNLOADS) && !version.is_empty())
                    .then(|| (version.to_owned(), url.to_owned()))
            })?;
            Some(Available {
                version: asset.0,
                notes: text(&r["body"]),
                date: text(&r["published_at"]),
                apk: Some(asset.1),
            })
        })
        .reduce(|a, b| if newer(&b.version, &a.version) { b } else { a })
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

/// The release page in the browser (updates Tern can't install itself); on
/// Android the new APK itself (the browser downloads it, Android installs it).
#[tauri::command]
pub fn open_releases_page(updates: State<'_, Updates>) -> Result<(), CommandError> {
    let url = match updates.snapshot() {
        Some(UpdateStatus {
            mode: Mode::Apk,
            available: Some(Available { apk: Some(url), .. }),
            ..
        }) => url,
        _ => RELEASES_PAGE.to_owned(),
    };
    crate::browser::open(&url).map_err(|e| {
        CommandError::new(ErrorKind::Internal, format!("could not open the page: {e}"))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions_compare_by_number() {
        assert!(newer("0.1.10", "0.1.9"));
        assert!(newer("0.2.0", "0.1.6"));
        assert!(!newer("0.1.6", "0.1.6"));
        assert!(!newer("0.1.5", "0.1.6"));
        assert!(newer("v1.0.0", "0.9.9-dev"));
    }

    #[test]
    fn newest_apk_across_desktop_and_android_releases() {
        let apk = |tag: &str, v: &str| {
            serde_json::json!({
                "name": format!("Tern_{v}_android-arm64.apk"),
                "browser_download_url": format!("{DOWNLOADS}{tag}/Tern_{v}_android-arm64.apk"),
            })
        };
        let releases = serde_json::json!([
            { "draft": true, "prerelease": false, "assets": [apk("android-v0.1.25", "0.1.25")] },
            { "draft": false, "prerelease": false, "body": "Desktop only", "assets": [{ "name": "latest.json", "browser_download_url": "x" }] },
            { "draft": false, "prerelease": false, "body": " Phone fixes ", "published_at": "2026-12-04T10:00:00Z",
              "assets": [apk("android-v0.1.23", "0.1.23")] },
            { "draft": false, "prerelease": false, "assets": [apk("v0.1.22", "0.1.22")] },
            { "draft": false, "prerelease": false, "assets": [{
                "name": "Tern_9.9.9_android-arm64.apk",
                "browser_download_url": "https://example.test/Tern_9.9.9_android-arm64.apk" }] },
        ]);
        let a = newest_apk(&releases).unwrap();
        assert_eq!(a.version, "0.1.23");
        assert_eq!(a.notes.as_deref(), Some("Phone fixes"));
        assert_eq!(
            a.apk.as_deref(),
            Some(
                "https://github.com/LibreITbe/Tern/releases/download/android-v0.1.23/Tern_0.1.23_android-arm64.apk"
            )
        );
        assert!(newest_apk(&serde_json::json!([])).is_none());
    }
}
