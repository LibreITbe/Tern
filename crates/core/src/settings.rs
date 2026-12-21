//! App preferences (per device, not per account).

use serde::{Deserialize, Serialize};

/// New-mail sounds an account can have: the desktop's mail sound, a bell, or none.
pub const NOTIFY_SOUNDS: &[&str] = &["default", "bell", "none"];

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Theme {
    #[default]
    System,
    Light,
    Dark,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Density {
    #[default]
    Comfortable,
    Compact,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum MarkRead {
    #[default]
    Immediately,
    /// After the conversation stayed open for `mark_read_delay` seconds.
    AfterDelay,
    Manually,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ReplyPosition {
    /// Write above the quoted message (top-posting), the common default.
    #[default]
    Above,
    Below,
}

/// Accent colours offered in Settings (CSS hex).
pub const ACCENTS: [&str; 7] = [
    "#4f46e5", "#2563eb", "#0d9488", "#16a34a", "#e11d48", "#d97706", "#475569",
];

/// A search kept as a smart folder (sidebar "Saved searches").
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedSearch {
    pub name: String,
    /// The search box text (`tern_core::parse_search` syntax).
    pub query: String,
    /// Search all accounts (true) or only `account`.
    #[serde(default)]
    pub account: Option<String>,
}

/// The title bar a new device starts with: Windows apps commonly draw their own;
/// on Linux the desktop's own fits best unless the user chooses otherwise.
pub fn default_title_bar() -> &'static str {
    if cfg!(windows) {
        "integrated"
    } else {
        "system"
    }
}

/// What a sideways swipe on a message row can do ("read" and "flag" switch the
/// state; "later" is Reply later).
pub const SWIPE_ACTIONS: &[&str] = &[
    "archive", "delete", "read", "flag", "snooze", "later", "none",
];

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Settings {
    pub theme: Theme,
    pub accent: String,
    pub density: Density,
    /// Lines of preview text per message row (0–2).
    pub preview_lines: u8,
    pub mark_read: MarkRead,
    pub mark_read_delay: u8,
    /// Address to send from by default, as `account key|identity id`
    /// (None: the first address of the current account).
    pub default_identity: Option<String>,
    pub reply_position: ReplyPosition,
    pub include_quote: bool,
    /// Underline spelling mistakes while writing.
    pub spell_check: bool,
    /// "All inboxes", "Unread" and "Flagged" on top of the sidebar (with
    /// several accounts).
    pub unified_views: bool,
    /// Seconds a sent message is held so it can be undone (0 = off).
    pub undo_send_secs: u32,
    /// What to do when a sender asks for a read receipt.
    pub read_receipts: ReceiptPolicy,
    /// Lists show conversations (true) or every message on its own.
    pub threaded: bool,
    /// The agenda panel on the right of Mail.
    pub agenda_panel: bool,
    /// "system", "en" or "nl".
    pub language: String,
    /// Text size in percent (80–150).
    pub text_scale: u16,
    /// Width of the mail sidebar in CSS pixels (0 = default; else 180–480).
    pub sidebar_width: u16,
    /// In the dark theme, show messages without colours of their own (and the
    /// composer) dark too. Designed mail always keeps its own look.
    pub dark_messages: bool,
    /// The app's look: "glass" (default), "aurora", "business", "classic" or "minimal". Light/dark
    /// and the accent colour apply to each.
    pub style: String,
    /// Load profile pictures from Gravatar (opt-in), only for people written
    /// to and contacts; contact photos win.
    pub gravatar: bool,
    /// Show companies' verified logos (BIMI, opt-in): only for mail whose DMARC
    /// check passed, from domains with a mark certificate.
    #[serde(default)]
    pub brand_logos: bool,
    /// Inbox tabs: All / People / Newsletters / Notifications.
    pub split_inbox: bool,
    /// Label names and colours (the keywords live on the server's emails).
    pub labels: Vec<crate::LabelDef>,
    /// Searches kept as smart folders in the sidebar.
    pub saved_searches: Vec<SavedSearch>,
    /// Spaces: a page per client or project (`crate::spaces`).
    pub spaces: Vec<crate::Space>,
    /// People to keep in touch with (Today reminds after so many days without mail).
    pub keep_in_touch: Vec<crate::KeepInTouch>,
    /// A sound with new-mail notifications.
    pub new_mail_sound: bool,
    /// Swiping a message row sideways (two fingers on a touchpad, a finger on a touch
    /// screen) acts on it: [`swipe_left`](Self::swipe_left) / [`swipe_right`](Self::swipe_right).
    pub swipe_actions: bool,
    /// What a left swipe does: `SWIPE_ACTIONS` (default archive).
    pub swipe_left: String,
    /// What a right swipe does: `SWIPE_ACTIONS` (default snooze).
    pub swipe_right: String,
    /// Important people (addresses, lower-case): their mail bypasses batched delivery.
    pub vips: Vec<String>,
    /// New-mail notifications only for VIPs.
    pub vip_notify_only: bool,
    /// New-mail notifications only for mail from people (the People tab), not
    /// newsletters or automated mail. VIPs always count.
    pub notify_people_only: bool,
    /// Batched delivery: new mail shows and notifies only at these times (`HH:MM`); empty = off.
    pub delivery_times: Vec<String>,
    /// Do not disturb: no new-mail notifications from `quiet_from` to `quiet_to`
    /// (local `HH:MM`, may pass midnight), and all weekend with `quiet_weekends`.
    pub quiet_hours: bool,
    pub quiet_from: String,
    pub quiet_to: String,
    pub quiet_weekends: bool,
    /// VIPs still notify during quiet hours.
    pub quiet_vips: bool,
    /// Folders whose new mail notifies, per account key (mailbox ids). An account
    /// not listed: its Inbox only; an empty list: none of its mail.
    pub notify_folders: std::collections::BTreeMap<String, Vec<String>>,
    /// The new-mail sound per account key: one of [`NOTIFY_SOUNDS`]; not listed =
    /// "default". Only with [`new_mail_sound`](Self::new_mail_sound) on.
    pub notify_sounds: std::collections::BTreeMap<String, String>,
    /// Morning briefing: one notification at this local time (`HH:MM`) with
    /// today's meetings, tasks due and unread mail from people; "" = off.
    pub briefing: String,
    /// Invoice collector: invoices' PDFs into Files, optionally forwarded.
    pub invoices: crate::InvoiceCollector,
    /// World clocks in the calendar (IANA zone names, e.g. `America/New_York`).
    pub world_clocks: Vec<String>,
    /// The Jitsi Meet server for new video calls (`https://host[/path]`, no
    /// trailing slash). Synced.
    pub video_server: String,
    /// Quick compose from anywhere: a system-wide shortcut ("Ctrl+Alt+M") that
    /// opens a new message; empty = off. Per device.
    pub compose_shortcut: String,
    /// AI assistants on this computer (Claude Desktop, Copilot in VS Code…) may
    /// use Tern's mail, calendar and contacts through MCP. Per device, off.
    pub ai_access: bool,
    /// … and may save drafts (never send). Per device, off.
    pub ai_drafts: bool,
    /// Accounts they may see (account keys); empty = all. Per device.
    pub ai_accounts: Vec<String>,
    /// Windows 11: the desktop shows through the window (Mica) in Glass and Aurora
    /// with the integrated title bar. Per device.
    pub mica: bool,
    /// A desktop notification when new mail arrives in an inbox.
    pub notify_new_mail: bool,
    /// Closing the main window hides it to the tray instead of quitting.
    pub close_to_tray: bool,
    /// Android: keep the connection to the server open in the background (a
    /// foreground service with its required notification), so new mail is
    /// announced while Tern isn't on screen. Per device.
    pub stay_connected: bool,
    /// Android: ask for the fingerprint / face / screen lock when Tern starts or
    /// comes back after `lock_after` seconds away. Per device.
    pub app_lock: bool,
    /// 0 (at once), 60 or 300 seconds. Per device.
    pub lock_after: u32,
    /// Mail of conversations active in the last this many days is fetched in full,
    /// so it opens without a connection (0 = only what was opened). Per device.
    pub offline_days: u32,
    /// Phones: fetch offline copies only on Wi-Fi (an unmetered network). Per device.
    pub offline_wifi_only: bool,
    /// This device keeps its own look (`settings_sync::LOOK`: style, theme,
    /// accent, density, text size) instead of sharing it through settings sync.
    /// Per device.
    pub own_look: bool,
    /// This device keeps its own notification preferences
    /// (`settings_sync::NOTIFY`). Per device.
    pub own_notifications: bool,
    /// "integrated" (the app draws the title bar: window buttons and drag area in
    /// its own top strip) or "system" (the desktop's title bar). Per device; the
    /// default is integrated on Windows, the system's on Linux.
    pub title_bar: String,
    /// Keep the preferences that aren't about this device in a file on the
    /// user's own server (Files, `.tern/settings.json`); see `settings_sync`.
    pub sync_settings: bool,
    /// The account whose Files hold the synced preferences (account key;
    /// None: the first own account with Files).
    pub sync_account: Option<String>,
    /// Where conversations open: "right" of the list, "bottom" (below it) or
    /// "off" (the list takes the whole width; a conversation replaces it).
    pub reading_pane: String,
    /// Reading pane at the bottom: the list's share of the height in percent
    /// (0 = default; else 20–80). Per device.
    pub reading_split: u8,
    /// Under the Aurora look's glows: "" (nothing), "image" (a picture picked
    /// on this device), or a built-in gradient: "northern", "sunset", "deepSea".
    pub aurora_backdrop: String,
    /// The welcome tour was shown (or skipped) on this device.
    pub tour_seen: bool,
    /// Look for a new version of Tern on start and every 6 hours (this
    /// device; Flatpak installs are updated by Flatpak instead).
    pub check_updates: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum ReceiptPolicy {
    #[default]
    Ask,
    Always,
    Never,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            theme: Theme::System,
            accent: ACCENTS[0].to_owned(),
            density: Density::Comfortable,
            preview_lines: 1,
            mark_read: MarkRead::Immediately,
            mark_read_delay: 3,
            default_identity: None,
            reply_position: ReplyPosition::Above,
            include_quote: true,
            spell_check: true,
            unified_views: true,
            undo_send_secs: 10,
            read_receipts: ReceiptPolicy::Ask,
            threaded: true,
            agenda_panel: false,
            language: "system".into(),
            text_scale: 100,
            sidebar_width: 0,
            dark_messages: true,
            style: "glass".into(),
            gravatar: false,
            brand_logos: false,
            split_inbox: true,
            labels: crate::default_labels(),
            saved_searches: Vec::new(),
            spaces: Vec::new(),
            keep_in_touch: Vec::new(),
            new_mail_sound: false,
            swipe_actions: true,
            swipe_left: "archive".into(),
            swipe_right: "snooze".into(),
            vips: Vec::new(),
            vip_notify_only: false,
            notify_people_only: false,
            delivery_times: Vec::new(),
            quiet_hours: false,
            quiet_from: "22:00".into(),
            quiet_to: "07:00".into(),
            quiet_weekends: true,
            quiet_vips: true,
            notify_folders: Default::default(),
            notify_sounds: Default::default(),
            briefing: String::new(),
            invoices: crate::InvoiceCollector::default(),
            world_clocks: Vec::new(),
            video_server: DEFAULT_VIDEO_SERVER.into(),
            compose_shortcut: String::new(),
            ai_access: false,
            ai_drafts: false,
            ai_accounts: Vec::new(),
            mica: true,
            notify_new_mail: true,
            close_to_tray: false,
            stay_connected: true,
            app_lock: false,
            lock_after: 60,
            offline_days: 30,
            offline_wifi_only: true,
            own_look: false,
            own_notifications: false,
            title_bar: default_title_bar().into(),
            sync_settings: true,
            sync_account: None,
            reading_pane: "right".into(),
            reading_split: 0,
            aurora_backdrop: String::new(),
            tour_seen: false,
            check_updates: true,
        }
    }
}

impl Settings {
    /// Clamp values from storage or the UI into their valid ranges.
    pub fn normalized(mut self) -> Self {
        if !matches!(self.title_bar.as_str(), "integrated" | "system") {
            self.title_bar = default_title_bar().into();
        }
        self.preview_lines = self.preview_lines.min(2);
        if !matches!(self.offline_days, 0 | 7 | 30 | 90 | 365) {
            self.offline_days = 30;
        }
        self.notify_sounds
            .retain(|_, v| NOTIFY_SOUNDS.contains(&v.as_str()) && v != "default");
        for ids in self.notify_folders.values_mut() {
            ids.sort();
            ids.dedup();
            ids.truncate(200);
        }
        if !matches!(self.lock_after, 0 | 60 | 300) {
            self.lock_after = 60;
        }
        self.mark_read_delay = self.mark_read_delay.clamp(1, 30);
        self.undo_send_secs = self.undo_send_secs.min(30);
        self.text_scale = self.text_scale.clamp(80, 150);
        if self.sidebar_width != 0 {
            self.sidebar_width = self.sidebar_width.clamp(180, 480);
        }
        if !matches!(
            self.style.as_str(),
            "aurora" | "glass" | "business" | "classic" | "minimal"
        ) {
            self.style = "glass".into();
        }
        if !matches!(self.reading_pane.as_str(), "right" | "bottom" | "off") {
            self.reading_pane = "right".into();
        }
        if self.reading_split != 0 {
            self.reading_split = self.reading_split.clamp(20, 80);
        }
        if !matches!(
            self.aurora_backdrop.as_str(),
            "" | "image" | "northern" | "sunset" | "deepSea"
        ) {
            self.aurora_backdrop = String::new();
        }
        if !SWIPE_ACTIONS.contains(&self.swipe_left.as_str()) {
            self.swipe_left = "archive".into();
        }
        if !SWIPE_ACTIONS.contains(&self.swipe_right.as_str()) {
            self.swipe_right = "snooze".into();
        }
        if !matches!(self.language.as_str(), "system" | "en" | "nl") {
            self.language = "system".into();
        }
        self.labels = crate::normalize_labels(self.labels);
        self.saved_searches
            .retain(|s| !s.name.trim().is_empty() && !s.query.trim().is_empty());
        for s in &mut self.saved_searches {
            s.name = s.name.trim().chars().take(60).collect();
            s.query = s.query.trim().chars().take(500).collect();
        }
        self.saved_searches.truncate(30);
        self.spaces = crate::spaces::normalize_spaces(std::mem::take(&mut self.spaces));
        self.keep_in_touch =
            crate::spaces::normalize_keep_in_touch(std::mem::take(&mut self.keep_in_touch));
        let mut vips: Vec<String> = self
            .vips
            .iter()
            .map(|v| v.trim().to_lowercase())
            .filter(|v| v.contains('@') && v.len() <= 254)
            .collect();
        vips.sort();
        vips.dedup();
        vips.truncate(500);
        self.vips = vips;
        let mut times: Vec<String> = self
            .delivery_times
            .iter()
            .filter_map(|t| {
                let (h, m) = t.trim().split_once(':')?;
                let (h, m): (u32, u32) = (h.parse().ok()?, m.parse().ok()?);
                (h < 24 && m < 60).then(|| format!("{h:02}:{m:02}"))
            })
            .collect();
        times.sort();
        times.dedup();
        times.truncate(8);
        self.delivery_times = times;
        let time = |t: &str, default: &str| {
            t.trim()
                .split_once(':')
                .and_then(|(h, m)| Some((h.parse::<u32>().ok()?, m.parse::<u32>().ok()?)))
                .filter(|&(h, m)| h < 24 && m < 60)
                .map_or_else(|| default.to_owned(), |(h, m)| format!("{h:02}:{m:02}"))
        };
        // Zone names only (checked again by the UI's Intl); they go into no markup.
        let mut clocks: Vec<String> = self
            .world_clocks
            .iter()
            .map(|z| z.trim().to_owned())
            .filter(|z| {
                !z.is_empty()
                    && z.len() <= 64
                    && z.chars()
                        .all(|c| c.is_ascii_alphanumeric() || "/_+-".contains(c))
            })
            .collect();
        clocks.dedup();
        clocks.truncate(6);
        self.world_clocks = clocks;
        self.video_server = video_server(&self.video_server);
        self.compose_shortcut = self.compose_shortcut.trim().chars().take(64).collect();
        self.ai_accounts.retain(|a| !a.trim().is_empty());
        self.ai_accounts.sort();
        self.ai_accounts.dedup();
        self.quiet_from = time(&self.quiet_from, "22:00");
        self.quiet_to = time(&self.quiet_to, "07:00");
        self.invoices = self.invoices.normalized();
        if !self.briefing.is_empty() {
            self.briefing = time(&self.briefing, "08:00");
        }
        let hex = self.accent.trim_start_matches('#');
        // "auto": the system's accent colour (resolved by the app; `#rrggbb` otherwise).
        if self.accent != "auto" && !(hex.len() == 6 && hex.chars().all(|c| c.is_ascii_hexdigit()))
        {
            self.accent = ACCENTS[0].to_owned();
        }
        self
    }
}

/// The public Jitsi Meet server: the default until an own one is set.
pub const DEFAULT_VIDEO_SERVER: &str = "https://meet.jit.si";

/// A Jitsi server address as typed ("meet.example.org", "https://…/jitsi/")
/// → `https://host[:port][/path]`; anything else (http, user names, queries,
/// odd hosts) falls back to the public server.
pub fn video_server(input: &str) -> String {
    let t = input.trim();
    let with_scheme = if t.contains("://") {
        t.to_owned()
    } else {
        format!("https://{t}")
    };
    let Ok(u) = url::Url::parse(&with_scheme) else {
        return DEFAULT_VIDEO_SERVER.into();
    };
    let host_ok = u.host_str().is_some_and(|h| {
        h.contains('.')
            && h.chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-')
    });
    if u.scheme() != "https"
        || !host_ok
        || !u.username().is_empty()
        || u.password().is_some()
        || u.query().is_some()
        || u.fragment().is_some()
        || with_scheme.len() > 200
    {
        return DEFAULT_VIDEO_SERVER.into();
    }
    u.as_str().trim_end_matches('/').to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn swipe_actions_default_and_checked() {
        let s: Settings = serde_json::from_str("{}").unwrap();
        assert_eq!(
            (s.swipe_left.as_str(), s.swipe_right.as_str()),
            ("archive", "snooze")
        );
        let s: Settings =
            serde_json::from_str(r#"{"swipeLeft":"read","swipeRight":"rm -rf"}"#).unwrap();
        let s = s.normalized();
        assert_eq!(
            (s.swipe_left.as_str(), s.swipe_right.as_str()),
            ("read", "snooze")
        );
    }

    #[test]
    fn video_servers() {
        assert_eq!(video_server("meet.libreit.be"), "https://meet.libreit.be");
        assert_eq!(
            video_server(" https://Meet.LibreIT.be/ "),
            "https://meet.libreit.be"
        );
        assert_eq!(
            video_server("https://example.org/jitsi/"),
            "https://example.org/jitsi"
        );
        assert_eq!(
            video_server("https://example.org:8443"),
            "https://example.org:8443"
        );
        for bad in [
            "",
            "http://meet.example.org",
            "https://u:p@meet.example.org",
            "https://meet.example.org/?x=1",
            "javascript:alert(1)",
            "localhost",
        ] {
            assert_eq!(video_server(bad), DEFAULT_VIDEO_SERVER, "{bad}");
        }
        let s: Settings = serde_json::from_str("{}").unwrap();
        assert_eq!(s.video_server, DEFAULT_VIDEO_SERVER);
    }

    #[test]
    fn missing_fields_take_defaults() {
        let s: Settings = serde_json::from_str(r#"{"theme":"dark"}"#).unwrap();
        assert_eq!(s.theme, Theme::Dark);
        assert_eq!(s.preview_lines, 1);
        assert!(s.include_quote);
        assert!(s.unified_views);
        assert!(!s.gravatar, "Gravatar is opt-in");
        assert!(s.split_inbox, "the inbox is split by default");
        assert!(
            s.notify_new_mail,
            "new-mail notifications are on by default"
        );
        assert!(!s.close_to_tray, "closing the window quits by default");
        assert_eq!(s.title_bar, default_title_bar());
        let odd = Settings {
            title_bar: "fancy".into(),
            ..Settings::default()
        }
        .normalized();
        assert_eq!(odd.title_bar, default_title_bar());
        assert!(s.sync_settings, "settings sync is on by default");
        assert_eq!(s.reading_pane, "right");
        assert!(!s.tour_seen);
        assert!(s.check_updates, "update checks are on by default");
    }

    #[test]
    fn layout_and_backdrop_are_checked() {
        let s = Settings {
            reading_pane: "left".into(),
            reading_split: 95,
            aurora_backdrop: "url(x)".into(),
            ..Settings::default()
        }
        .normalized();
        assert_eq!(
            (
                s.reading_pane.as_str(),
                s.reading_split,
                s.aurora_backdrop.as_str()
            ),
            ("right", 80, "")
        );
        let s = Settings {
            reading_pane: "off".into(),
            aurora_backdrop: "deepSea".into(),
            ..Settings::default()
        }
        .normalized();
        assert_eq!(
            (
                s.reading_pane.as_str(),
                s.reading_split,
                s.aurora_backdrop.as_str()
            ),
            ("off", 0, "deepSea")
        );
    }

    #[test]
    fn text_size_and_language_are_kept_in_range() {
        let s = Settings {
            text_scale: 400,
            language: "fr".into(),
            ..Settings::default()
        }
        .normalized();
        assert_eq!((s.text_scale, s.language.as_str()), (150, "system"));
        let s = Settings {
            text_scale: 10,
            language: "nl".into(),
            ..Settings::default()
        }
        .normalized();
        assert_eq!((s.text_scale, s.language.as_str()), (80, "nl"));
    }

    #[test]
    fn unknown_styles_fall_back_to_glass() {
        let style = |s: &str| {
            Settings {
                style: s.into(),
                ..Settings::default()
            }
            .normalized()
            .style
        };
        assert_eq!(
            (style("minimal"), style("neon")),
            ("minimal".into(), "glass".into())
        );
        let old: Settings = serde_json::from_str(r#"{"theme":"dark"}"#).unwrap();
        assert_eq!(
            old.style, "glass",
            "settings saved before themes get the default"
        );
    }

    #[test]
    fn sidebar_width_is_default_or_in_range() {
        let width = |w| {
            Settings {
                sidebar_width: w,
                ..Settings::default()
            }
            .normalized()
            .sidebar_width
        };
        assert_eq!(
            (width(0), width(50), width(300), width(2000)),
            (0, 180, 300, 480)
        );
    }

    #[test]
    fn normalizing_clamps_and_rejects_bad_colours() {
        let s = Settings {
            preview_lines: 9,
            mark_read_delay: 0,
            accent: "red; background:url(x)".into(),
            ..Settings::default()
        }
        .normalized();
        assert_eq!((s.preview_lines, s.mark_read_delay), (2, 1));
        assert_eq!(s.accent, ACCENTS[0]);
        assert_eq!(
            Settings {
                accent: "#ABCdef".into(),
                ..Settings::default()
            }
            .normalized()
            .accent,
            "#ABCdef"
        );
    }
}
