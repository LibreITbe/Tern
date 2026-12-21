//! Preferences that follow the user between devices: a small JSON file in the
//! user's own server storage (JMAP Files, `.tern/settings.json`).
//!
//! Only the fields in [`SYNCED`] travel; things about this device (sidebar
//! width, reading-pane split, close to tray, the Aurora backdrop, the tour,
//! the sync switch itself) never do. Conflicts: the newest file wins as a
//! whole (`updated`, milliseconds), and a device ignores its own writes.

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::Settings;

/// Folder (top level of the user's Files) and file name.
pub const SETTINGS_FOLDER: &str = ".tern";
pub const SETTINGS_FILE: &str = "settings.json";

/// Preferences (camelCase JSON names) that are synced. New fields are
/// per device until they're added here.
pub const SYNCED: &[&str] = &[
    "theme",
    "accent",
    "density",
    "previewLines",
    "markRead",
    "markReadDelay",
    "defaultIdentity",
    "replyPosition",
    "includeQuote",
    "spellCheck",
    "unifiedViews",
    "undoSendSecs",
    "readReceipts",
    "threaded",
    "agendaPanel",
    "language",
    "textScale",
    "darkMessages",
    "style",
    "gravatar",
    "brandLogos",
    "splitInbox",
    "labels",
    "savedSearches",
    "spaces",
    "keepInTouch",
    "newMailSound",
    "swipeActions",
    "swipeLeft",
    "swipeRight",
    "vips",
    "vipNotifyOnly",
    "notifyPeopleOnly",
    "deliveryTimes",
    "quietHours",
    "quietFrom",
    "quietTo",
    "quietWeekends",
    "quietVips",
    "notifyFolders",
    "notifySounds",
    "worldClocks",
    "videoServer",
    "briefing",
    "invoices",
    "notifyNewMail",
    "readingPane",
];

/// Look and layout: synced unless the device keeps its own (`Settings::own_look`).
pub const LOOK: &[&str] = &[
    "theme",
    "accent",
    "density",
    "style",
    "textScale",
    "threaded",
    "previewLines",
    "readingPane",
    "agendaPanel",
];

/// Notifications: synced unless the device keeps its own
/// (`Settings::own_notifications`).
pub const NOTIFY: &[&str] = &[
    "notifyNewMail",
    "newMailSound",
    "vipNotifyOnly",
    "notifyPeopleOnly",
    "deliveryTimes",
    "quietHours",
    "quietFrom",
    "quietTo",
    "quietWeekends",
    "quietVips",
    "notifyFolders",
    "notifySounds",
    "briefing",
];

/// The part of synced preferences a device may keep for itself (both groups):
/// what it writes back unchanged while it keeps its own.
pub fn look_part(settings: &Map<String, Value>) -> Map<String, Value> {
    settings
        .iter()
        .filter(|(k, _)| LOOK.contains(&k.as_str()) || NOTIFY.contains(&k.as_str()))
        .map(|(k, v)| (k.clone(), v.clone()))
        .collect()
}

impl Settings {
    /// This device keeps `key` for itself (not shared through settings sync).
    pub fn keeps_own(&self, key: &str) -> bool {
        (self.own_look && LOOK.contains(&key)) || (self.own_notifications && NOTIFY.contains(&key))
    }
}

/// The file on the server.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SettingsFile {
    pub app: String,
    pub format: u32,
    /// When the preferences were last changed (unix milliseconds).
    pub updated: i64,
    /// The device that changed them (random id per installation).
    pub device: String,
    pub settings: Map<String, Value>,
}

/// This device's side of the sync (stored next to the preferences).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SyncMeta {
    pub device: String,
    /// When the local synced preferences last changed or were taken from
    /// the server (unix milliseconds; 0 = never: a new device adopts the
    /// server's file).
    pub updated: i64,
    /// Changed here and not uploaded yet.
    pub dirty: bool,
    /// The account the file was last read from / written to.
    pub account: Option<String>,
    /// The server blob last looked at (unchanged: nothing to download).
    pub seen_blob: Option<String>,
    /// The shared look as last seen on the server: what this device writes back
    /// while it keeps its own look, so the others keep theirs.
    pub shared_look: Map<String, Value>,
}

/// What to do after reading the server's file.
#[derive(Debug, Clone, PartialEq)]
pub enum SyncStep {
    /// Take these preferences (the server's file is newer).
    Apply(Box<Settings>),
    /// Upload ours (no file yet, or ours is newer and not uploaded).
    Upload,
    /// In step already (or our own write coming back).
    Nothing,
}

impl Settings {
    /// The synced preferences as JSON.
    pub fn synced_part(&self) -> Map<String, Value> {
        let Ok(Value::Object(all)) = serde_json::to_value(self) else {
            return Map::new();
        };
        all.into_iter()
            .filter(|(k, _)| SYNCED.contains(&k.as_str()))
            .filter(|(k, _)| !self.keeps_own(k))
            .collect()
    }

    /// These preferences with the synced ones taken from `remote`. Unknown
    /// keys are ignored; a value this version can't read keeps ours.
    pub fn with_synced(&self, remote: &Map<String, Value>) -> Settings {
        let mut current = self.clone();
        for key in SYNCED {
            if self.keeps_own(key) {
                continue;
            }
            let Some(v) = remote.get(*key) else { continue };
            let Ok(Value::Object(mut all)) = serde_json::to_value(&current) else {
                break;
            };
            all.insert((*key).to_owned(), v.clone());
            if let Ok(next) = serde_json::from_value::<Settings>(Value::Object(all)) {
                current = next;
            }
        }
        current.normalized()
    }

    /// Do the synced preferences differ?
    pub fn synced_differs(&self, other: &Settings) -> bool {
        self.synced_part() != other.synced_part()
    }
}

impl SettingsFile {
    pub fn new(settings: &Settings, meta: &SyncMeta) -> Self {
        Self {
            app: "Tern".into(),
            format: 1,
            updated: meta.updated,
            device: meta.device.clone(),
            settings: {
                // What this device keeps for itself goes back as last shared.
                let mut part = settings.synced_part();
                for (k, v) in &meta.shared_look {
                    if settings.keeps_own(k) {
                        part.insert(k.clone(), v.clone());
                    }
                }
                part
            },
        }
    }

    /// Parse the server's file (None: not ours or not readable).
    pub fn parse(bytes: &[u8]) -> Option<Self> {
        serde_json::from_slice::<Self>(bytes)
            .ok()
            .filter(|f| f.format == 1)
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        serde_json::to_vec_pretty(self).unwrap_or_default()
    }
}

/// Decide what to do with the server's file (`None`: there is none).
pub fn sync_step(local: &Settings, meta: &SyncMeta, remote: Option<&SettingsFile>) -> SyncStep {
    let Some(remote) = remote else {
        return SyncStep::Upload;
    };
    if remote.device == meta.device && remote.updated == meta.updated {
        return SyncStep::Nothing;
    }
    if remote.updated > meta.updated {
        let next = local.with_synced(&remote.settings);
        return if next == *local {
            SyncStep::Nothing
        } else {
            SyncStep::Apply(Box::new(next))
        };
    }
    let mut theirs = remote.settings.clone();
    theirs.retain(|k, _| !local.keeps_own(k));
    if meta.dirty || theirs != local.synced_part() {
        SyncStep::Upload
    } else {
        SyncStep::Nothing
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Theme;

    fn meta(device: &str, updated: i64, dirty: bool) -> SyncMeta {
        SyncMeta {
            device: device.into(),
            updated,
            dirty,
            ..SyncMeta::default()
        }
    }

    #[test]
    fn a_device_with_its_own_look_keeps_it_and_passes_the_shared_one_on() {
        let windows = Settings {
            style: "aurora".into(),
            theme: Theme::Dark,
            undo_send_secs: 20,
            ..Settings::default()
        };
        let shared = SettingsFile::new(&windows, &meta("win", 10, false));
        // The phone keeps Business but takes the other preferences.
        let phone = Settings {
            style: "business".into(),
            threaded: false,
            own_look: true,
            notify_new_mail: false,
            own_notifications: true,
            ..Settings::default()
        };
        let SyncStep::Apply(next) = sync_step(&phone, &meta("phone", 5, false), Some(&shared))
        else {
            panic!("the newer file applies");
        };
        assert_eq!(next.style, "business");
        assert!(!next.threaded, "\"Show mail as\" stays as set on the phone");
        assert!(!next.notify_new_mail, "so do its notifications");
        assert_eq!(next.theme, phone.theme);
        assert_eq!(next.undo_send_secs, 20);
        // Its part has no look, and a later upload writes the shared look back.
        assert!(!next.synced_part().contains_key("style"));
        let phone_meta = SyncMeta {
            shared_look: look_part(&shared.settings),
            ..meta("phone", 20, true)
        };
        let upload = SettingsFile::new(&next, &phone_meta);
        assert_eq!(upload.settings.get("style"), Some(&Value::from("aurora")));
        assert_eq!(upload.settings.get("threaded"), Some(&Value::from(true)));
        assert_eq!(
            upload.settings.get("notifyNewMail"),
            Some(&Value::from(true))
        );
        // In step: the look on the server is not a reason to upload again.
        let in_step = SettingsFile::new(&next, &meta("win", 20, false));
        let mut in_step = in_step;
        in_step.settings.extend(look_part(&shared.settings));
        assert_eq!(
            sync_step(&next, &meta("phone", 20, false), Some(&in_step)),
            SyncStep::Nothing
        );
    }

    #[test]
    fn only_device_independent_preferences_travel() {
        let s = Settings {
            sidebar_width: 300,
            close_to_tray: true,
            reading_split: 40,
            aurora_backdrop: "sunset".into(),
            tour_seen: true,
            sync_account: Some("a@b".into()),
            ..Settings::default()
        };
        let part = s.synced_part();
        for device_only in [
            "sidebarWidth",
            "closeToTray",
            "readingSplit",
            "auroraBackdrop",
            "tourSeen",
            "syncSettings",
            "syncAccount",
        ] {
            assert!(!part.contains_key(device_only), "{device_only}");
        }
        assert!(part.contains_key("theme") && part.contains_key("undoSendSecs"));
        assert!(part.contains_key("readingPane"));
        assert_eq!(part.len(), SYNCED.len(), "every synced key is a real field");
    }

    #[test]
    fn applying_keeps_device_fields_and_skips_bad_values() {
        let local = Settings {
            sidebar_width: 300,
            aurora_backdrop: "image".into(),
            ..Settings::default()
        };
        let mut remote = Settings {
            theme: Theme::Dark,
            accent: "#e11d48".into(),
            sidebar_width: 200,
            ..Settings::default()
        }
        .synced_part();
        remote.insert("previewLines".into(), Value::String("lots".into()));
        remote.insert("sidebarWidth".into(), Value::from(222));
        remote.insert("futureThing".into(), Value::Bool(true));
        remote.insert("textScale".into(), Value::from(900));
        let next = local.with_synced(&remote);
        assert_eq!(next.theme, Theme::Dark);
        assert_eq!(next.accent, "#e11d48");
        assert_eq!(next.sidebar_width, 300, "device field kept");
        assert_eq!(next.aurora_backdrop, "image");
        assert_eq!(next.preview_lines, 1, "unreadable value keeps ours");
        assert_eq!(next.text_scale, 150, "values are normalized");
    }

    #[test]
    fn newer_file_wins_and_own_writes_are_ignored() {
        let local = Settings::default();
        let theirs = Settings {
            theme: Theme::Light,
            ..Settings::default()
        };
        let file = SettingsFile::new(&theirs, &meta("other", 2000, false));
        // A new device (never synced) takes the server's preferences.
        assert_eq!(
            sync_step(&local, &meta("me", 0, false), Some(&file)),
            SyncStep::Apply(Box::new(theirs.clone()))
        );
        // Ours changed later: ours wins and is uploaded.
        assert_eq!(
            sync_step(&local, &meta("me", 3000, true), Some(&file)),
            SyncStep::Upload
        );
        // Our own write coming back.
        let mine = SettingsFile::new(&local, &meta("me", 3000, false));
        assert_eq!(
            sync_step(&local, &meta("me", 3000, false), Some(&mine)),
            SyncStep::Nothing
        );
        // No file yet: create it.
        assert_eq!(
            sync_step(&local, &meta("me", 0, false), None),
            SyncStep::Upload
        );
        // Newer but the same preferences: nothing to change.
        let same = SettingsFile::new(&local, &meta("other", 9000, false));
        assert_eq!(
            sync_step(&local, &meta("me", 3000, false), Some(&same)),
            SyncStep::Nothing
        );
    }

    #[test]
    fn file_round_trips_and_rejects_others() {
        let f = SettingsFile::new(&Settings::default(), &meta("me", 5, false));
        assert_eq!(SettingsFile::parse(&f.to_bytes()), Some(f));
        assert_eq!(SettingsFile::parse(b"{\"something\":1}"), None);
        assert_eq!(SettingsFile::parse(b"not json"), None);
    }
}
