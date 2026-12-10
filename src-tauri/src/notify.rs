//! New-mail notifications and the tray icon.
//!
//! The sync engine knows nothing about this: after a sync that changed emails
//! (an `AppEvent::Synced`), the app looks in the cache for unread inbox mail
//! that arrived since the session started and that it hasn't announced yet.
//!
//! A notification about one message has the buttons Archive, Mark as read and Reply
//! (in the user's language); clicking a notification opens the message (several
//! messages: the inbox). Archive and Mark as read are queued in Rust like any action
//! (so they work offline, and on Android without opening Tern); clicking and Reply
//! show the main window and tell it (`tern-notification`) what to open. Clicks and
//! buttons work on Android, Linux (the notification server must report them) and
//! Windows (while the toast is on screen, not from the Action Center).
//!
//! The notification plugin's Android half doesn't send the notification back with an
//! action (its `sourceJson` is never set), so nothing is read from it: each
//! notification gets its own action type whose button ids carry its id
//! (`archive:17`), and `TARGETS` (memory) knows what each id was about. Android
//! reports a tap on the notification itself without an id: MainActivity reads it from
//! the intent and the page asks `notification_tapped`. After a restart the targets are
//! gone and a button only opens Tern.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};

use tauri::Emitter;
#[cfg(desktop)]
use tauri::Wry;
#[cfg(desktop)]
use tauri::menu::{Menu, MenuItem};
#[cfg(desktop)]
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager};
use tern_core::{EmailSummary, Settings};
use tern_sync::with_db;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender};

use crate::accounts::AccountService;
use crate::calendar::Lang;

/// Mail older than this is never announced (e.g. after a long time offline).
const MAX_AGE_SECS: i64 = 10 * 60;
/// Inbox emails looked at per check (newest first).
const LOOK_AT: u32 = 50;
/// Action types are reused in this many slots (Android keeps registered types).
const ACTION_SLOTS: i32 = 32;

/// What a shown notification is about (by notification id).
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Target {
    pub account: String,
    /// One message (None: a summary of several; opens the inbox).
    pub email: Option<(String, String)>, // email id, thread id
    pub mailbox: Option<String>,
}

static TARGETS: std::sync::Mutex<Vec<(i32, Target)>> = std::sync::Mutex::new(Vec::new());

fn remember(id: i32, target: Target) {
    let mut t = TARGETS.lock().unwrap_or_else(|e| e.into_inner());
    t.retain(|(i, _)| *i != id);
    t.push((id, target));
    let len = t.len();
    if len > 100 {
        t.drain(..len - 100);
    }
}

fn target(id: i32) -> Option<Target> {
    TARGETS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .iter()
        .find(|(i, _)| *i == id)
        .map(|(_, t)| t.clone())
}

/// "archive:17" → ("archive", 17).
pub(crate) fn split_action(id: &str) -> Option<(&str, i32)> {
    let (verb, n) = id.split_once(':')?;
    Some((verb, n.parse().ok()?))
}
/// Lines listed in a summary notification.
const SUMMARY_LINES: usize = 3;
#[cfg(desktop)]
const TRAY_ID: &str = "main";

/// Tray state shared with the window handlers and `save_settings`.
#[derive(Default)]
pub struct Tray {
    /// The tray icon was created (closing to the tray is only possible then).
    pub available: AtomicBool,
    pub close_to_tray: AtomicBool,
}

impl Tray {
    /// Should closing the main window hide it instead of quitting?
    pub fn hides_on_close(&self) -> bool {
        self.available.load(Ordering::Relaxed) && self.close_to_tray.load(Ordering::Relaxed)
    }
}

/// Asks the notifier to look again: `Some(account)` after that account's
/// emails changed, `None` to refresh only the tray.
#[derive(Clone)]
pub struct Wake(pub UnboundedSender<Option<String>>);

impl Wake {
    pub fn poke(&self, account: Option<String>) {
        let _ = self.0.send(account);
    }
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

/// The emails of `inbox` worth announcing: unread, received at or after
/// `since`, not announced before and not sent by one of `own` addresses
/// (lowercase).
pub fn select_new<'a>(
    inbox: &'a [EmailSummary],
    since: i64,
    announced: &HashSet<String>,
    own: &HashSet<String>,
) -> Vec<&'a EmailSummary> {
    inbox
        .iter()
        .filter(|e| !e.seen && e.received_at >= since && !announced.contains(&e.id))
        .filter(|e| {
            !e.from
                .iter()
                .any(|a| own.contains(&a.email.to_ascii_lowercase()))
        })
        .collect()
}

fn sender(e: &EmailSummary, lang: Lang) -> String {
    match e.from.first() {
        Some(a) => match a.name.as_deref().map(str::trim) {
            Some(n) if !n.is_empty() => n.to_owned(),
            _ => a.email.clone(),
        },
        None => match lang {
            Lang::En => "(unknown sender)".into(),
            Lang::Nl => "(onbekende afzender)".into(),
        },
    }
}

fn subject(e: &EmailSummary, lang: Lang) -> String {
    match e.subject.trim() {
        "" => match lang {
            Lang::En => "(no subject)".into(),
            Lang::Nl => "(geen onderwerp)".into(),
        },
        s => s.to_owned(),
    }
}

/// Title and body of the notification for `new` (not empty), newest first.
/// `account` names the account when there are several.
pub fn wording(new: &[&EmailSummary], account: Option<&str>, lang: Lang) -> (String, String) {
    if let [one] = new {
        let mut body = subject(one, lang);
        if let Some(code) = &one.code {
            // "Code" in both languages.
            body = format!("Code: {code}\n{body}");
        }
        if let Some(a) = account {
            body = format!("{body}\n{a}");
        }
        return (sender(one, lang), body);
    }
    let n = new.len();
    let mut title = match lang {
        Lang::En => format!("{n} new messages"),
        Lang::Nl => format!("{n} nieuwe berichten"),
    };
    if let Some(a) = account {
        title = format!("{title} ({a})");
    }
    let mut lines: Vec<String> = new
        .iter()
        .take(SUMMARY_LINES)
        .map(|e| format!("{}: {}", sender(e, lang), subject(e, lang)))
        .collect();
    if n > SUMMARY_LINES {
        lines.push("…".into());
    }
    (title, lines.join("\n"))
}

/// Tray tooltip for `unread` inbox messages.
pub fn tooltip(unread: u32, lang: Lang) -> String {
    match (unread, lang) {
        (0, _) => "Tern".into(),
        (n, Lang::En) => format!("Tern — {n} unread"),
        (n, Lang::Nl) => format!("Tern — {n} ongelezen"),
    }
}

/// What one check needs from the cache.
#[derive(Clone)]
struct Snapshot {
    /// The account whose inbox this is.
    key: Option<String>,
    settings: Settings,
    /// The newest mail of the folders that notify (Settings › Notifications; the
    /// Inbox by default), newest first. None: unknown or shared account (not announced).
    inbox: Option<Vec<EmailSummary>>,
    /// Those folders' ids.
    folders: Vec<String>,
    own: HashSet<String>,
    label: String,
    own_accounts: usize,
    unread: u32,
}

/// The folders of `account` whose new mail notifies: the ones chosen in
/// Settings › Notifications that still exist, else the Inbox.
fn notify_mailboxes(
    settings: &Settings,
    account: &str,
    boxes: &[tern_core::Mailbox],
) -> Vec<String> {
    match settings.notify_folders.get(account) {
        Some(ids) => ids
            .iter()
            .filter(|id| boxes.iter().any(|m| &m.id == *id))
            .cloned()
            .collect(),
        None => boxes
            .iter()
            .filter(|m| m.role.as_deref() == Some("inbox"))
            .map(|m| m.id.clone())
            .collect(),
    }
}

async fn snapshot(svc: &AccountService, key: Option<String>) -> Option<Snapshot> {
    let wanted = key.clone();
    with_db(svc.db(), move |s| {
        let settings = s.settings()?;
        let accounts = s.accounts()?;
        let own_accounts: Vec<_> = accounts
            .iter()
            .filter(|a| a.shared_from.is_none())
            .collect();
        let mut unread = 0u32;
        let mut inbox = None;
        let mut folders = Vec::new();
        let mut own = HashSet::new();
        let mut label = String::new();
        for a in &own_accounts {
            let k = a.key.as_str();
            let boxes = s.mailboxes(k)?;
            let inbox_box = boxes.iter().find(|m| m.role.as_deref() == Some("inbox"));
            unread += inbox_box.map(|m| m.unread_emails).unwrap_or(0);
            if key.as_deref() == Some(k) {
                folders = notify_mailboxes(&settings, k, &boxes);
                let mut mail: Vec<EmailSummary> = Vec::new();
                for id in &folders {
                    for e in s.list_page(k, id, 0, LOOK_AT, false)? {
                        if !mail.iter().any(|m| m.id == e.id) {
                            mail.push(e);
                        }
                    }
                }
                mail.sort_by_key(|e| std::cmp::Reverse(e.received_at));
                inbox = Some(mail);
                label = if a.display_name.trim().is_empty() {
                    a.username.clone()
                } else {
                    a.display_name.clone()
                };
            }
        }
        // Mail from any of the user's own addresses (all accounts) is not news.
        for a in &own_accounts {
            for i in s.identities(a.key.as_str())? {
                own.insert(i.email.to_ascii_lowercase());
            }
        }
        Ok(Snapshot {
            key: wanted,
            settings,
            inbox,
            folders,
            own,
            label,
            own_accounts: own_accounts.len(),
            unread,
        })
    })
    .await
    .ok()
}

fn main_window_focused(app: &AppHandle) -> bool {
    if cfg!(mobile) {
        // Android's window can't say (always "not focused"): the page tells us.
        return ON_SCREEN.load(Ordering::Relaxed);
    }
    app.get_webview_window("main")
        .is_some_and(|w| w.is_focused().unwrap_or(false) && w.is_visible().unwrap_or(true))
}

/// The sender's picture as a file the notification server can read
/// (`<cache>/notify-photos/<sha256 of the address>`), rewritten each time.
#[cfg(target_os = "linux")]
async fn sender_picture(app: &AppHandle, svc: &AccountService, address: &str) -> Option<String> {
    let bytes = match crate::contacts::photo_for_address(svc, address).await {
        Some(b) => b,
        None => crate::gravatar::cached_bytes(svc, address).await?,
    };
    let ext = match crate::remote::sniff_image(&bytes)? {
        "image/png" => "png",
        "image/jpeg" => "jpg",
        "image/gif" => "gif",
        _ => "webp",
    };
    let dir = app.path().app_cache_dir().ok()?.join("notify-photos");
    std::fs::create_dir_all(&dir).ok()?;
    let file = dir.join(format!("{}.{ext}", crate::gravatar::hash(address)));
    std::fs::write(&file, &bytes).ok()?;
    Some(format!("file://{}", file.display()))
}

/// A notification with Tern's look on Android: the status bar icon
/// (res/drawable/ic_stat_tern in the Android project). Desktop uses the app icon.
/// Our look and the text of a notification. Android: the text also as the long text,
/// or the expanded notification (always expanded once it has buttons) shows the
/// plugin's empty inbox list instead of it.
pub(crate) fn styled(
    note: tauri_plugin_notification::NotificationBuilder<tauri::Wry>,
    body: impl Into<String>,
) -> tauri_plugin_notification::NotificationBuilder<tauri::Wry> {
    let body = body.into();
    if cfg!(mobile) {
        note.icon("ic_stat_tern")
            .large_body(body.clone())
            .body(body)
    } else {
        note.body(body)
    }
}

/// Android: Tern is on screen (set by the page's visibility, `app_on_screen`).
static ON_SCREEN: AtomicBool = AtomicBool::new(true);

/// The page became visible or hidden (Android: new mail is announced only while
/// Tern isn't on screen; desktop asks the window instead). Back on screen, every
/// session is woken: Android may have paused Tern or cut its network, and the
/// connection should come back now rather than at the next retry.
#[tauri::command]
pub async fn app_on_screen(svc: tauri::State<'_, AccountService>, on: bool) -> Result<(), ()> {
    let was = ON_SCREEN.swap(on, Ordering::Relaxed);
    if on && !was {
        svc.kick_all().await;
    }
    Ok(())
}

/// The notifier task: wakes on synced emails (and every 30 s for the tray).
pub fn run(app: AppHandle, mut wake: UnboundedReceiver<Option<String>>) {
    use tauri_plugin_notification::NotificationExt;
    tauri::async_runtime::spawn(async move {
        let started = now();
        // When each account was first seen: mail received before isn't news.
        let mut since: HashMap<String, i64> = HashMap::new();
        {
            let svc = app.state::<AccountService>();
            if let Ok(accounts) = with_db(svc.db(), |s| s.accounts()).await {
                for a in accounts {
                    since.insert(a.key.as_str().to_owned(), started);
                }
            }
        }
        let mut announced: HashMap<String, HashSet<String>> = HashMap::new();
        // Notifications still showing and the mail they're about: removed once all of
        // it is read (here or anywhere else) or gone from the inbox.
        let mut showing: Vec<Showing> = Vec::new();
        let mut next_id: i32 = 1;
        let mut last_tooltip = String::new();
        #[cfg(target_os = "android")]
        let mut last_widget = String::new();
        // Batched delivery: the delivery time last acted on.
        let mut last_release: Option<i64> = None;
        loop {
            let key = tokio::select! {
                k = wake.recv() => match k {
                    Some(k) => k,
                    None => return,
                },
                _ = tokio::time::sleep(std::time::Duration::from_secs(30)) => None,
            };
            let svc = app.state::<AccountService>();
            let Some(snap) = snapshot(&svc, key.clone()).await else {
                continue;
            };
            let lang = Lang::resolve(&snap.settings.language);
            let tip = tooltip(snap.unread, lang);
            if tip != last_tooltip {
                #[cfg(desktop)]
                if let Some(tray) = app.tray_by_id(TRAY_ID) {
                    let _ = tray.set_tooltip(Some(&tip));
                }
                last_tooltip = tip;
            }
            // Android: the home-screen widget, when its content changed.
            #[cfg(target_os = "android")]
            if let Some(data) = crate::widget::current(&svc, LOOK_AT).await {
                let text = data.to_string();
                if text != last_widget {
                    crate::widget::push(&data);
                    last_widget = text;
                }
            }
            // A delivery time just passed: announce what waited, for every account.
            let release = tern_calendar::last_slot(&snap.settings.delivery_times, now());
            let mut keys: Vec<String> = key.into_iter().collect();
            for s in &showing {
                if !keys.contains(&s.account) {
                    keys.push(s.account.clone());
                }
            }
            if release.is_some() && release != last_release {
                if last_release.is_some() || keys.is_empty() {
                    keys = since.keys().cloned().collect();
                }
                last_release = release;
            }
            for key in keys {
                let Some(snap) = (if snap.key.as_deref() == Some(key.as_str()) {
                    Some(snap.clone())
                } else {
                    snapshot(&svc, Some(key.clone())).await
                }) else {
                    continue;
                };
                let Some(inbox) = snap.inbox.as_ref() else {
                    continue;
                };
                clear_read(&app, &mut showing, &key, inbox);
                let first = *since.entry(key.clone()).or_insert_with(now);
                let seen = announced.entry(key).or_default();
                // Batched: held mail waits for the delivery time (VIPs never wait), so the
                // window is the whole session instead of the last ten minutes.
                let window = if release.is_some() {
                    first
                } else {
                    first.max(now() - MAX_AGE_SECS)
                };
                let vips = &snap.settings.vips;
                let is_vip = |e: &EmailSummary| {
                    e.from
                        .iter()
                        .any(|a| vips.contains(&a.email.to_lowercase()))
                };
                let new: Vec<&EmailSummary> = select_new(inbox, window, seen, &snap.own)
                    .into_iter()
                    .filter(|e| is_vip(e) || release.is_none_or(|r| e.received_at <= r))
                    .collect();
                if new.is_empty() {
                    continue;
                }
                seen.extend(new.iter().map(|e| e.id.clone()));
                let quiet = snap.settings.quiet_hours
                    && tern_calendar::is_quiet(
                        &snap.settings.quiet_from,
                        &snap.settings.quiet_to,
                        snap.settings.quiet_weekends,
                        now(),
                    );
                // Do not disturb: nothing (or only VIPs); what arrived stays unannounced.
                let new: Vec<&EmailSummary> = if quiet && !snap.settings.quiet_vips {
                    Vec::new()
                } else if snap.settings.vip_notify_only || quiet {
                    new.into_iter().filter(|e| is_vip(e)).collect()
                } else if snap.settings.notify_people_only {
                    // Newsletters and automated mail stay quiet (known senders are people).
                    new.into_iter()
                        .filter(|e| is_vip(e) || e.category == tern_core::MailCategory::People)
                        .collect()
                } else {
                    new
                };
                if new.is_empty() || !snap.settings.notify_new_mail || main_window_focused(&app) {
                    continue;
                }
                let label = (snap.own_accounts > 1).then_some(snap.label.as_str());
                let (title, body) = wording(&new, label, lang);
                let id = next_id;
                next_id = next_id.wrapping_add(1).max(1);
                let account = snap.key.clone().unwrap_or_default();
                let mut note = styled(app.notification().builder().id(id).title(title), body);
                let one = match new.as_slice() {
                    [one] => Some((one.id.clone(), one.thread_id.clone())),
                    _ => None,
                };
                // Linux: the sender's picture (contact photo, else a cached Gravatar) as
                // the icon. Windows toasts ignore it (the plugin sets no image there).
                #[cfg(target_os = "linux")]
                if let [one] = new.as_slice()
                    && let Some(from) = one.from.first()
                    && let Some(path) = sender_picture(&app, &svc, &from.email).await
                {
                    note = note.icon(path);
                }
                // The folder the mail is in (one message), else the first that notifies.
                let mailbox = match new.as_slice() {
                    [e] => snap
                        .folders
                        .iter()
                        .find(|f| e.mailbox_ids.contains(f))
                        .cloned(),
                    _ => snap.folders.first().cloned(),
                };
                // One message in a known folder: the buttons.
                if one.is_some() && mailbox.is_some() {
                    note = note.action_type_id(register_actions(&app, lang, id));
                }
                remember(
                    id,
                    Target {
                        account: account.clone(),
                        email: one,
                        mailbox,
                    },
                );
                // Android: the notification channel has the sound (the user sets it there).
                if snap.settings.new_mail_sound
                    && cfg!(desktop)
                    && let Some(sound) = sound_name(
                        snap.settings
                            .notify_sounds
                            .get(&account)
                            .map_or("default", String::as_str),
                        cfg!(windows),
                    )
                {
                    note = note.sound(sound);
                }
                match note.show() {
                    Ok(()) => showing.push(Showing {
                        id,
                        account: snap.key.clone().unwrap_or_default(),
                        emails: new.iter().map(|e| e.id.clone()).collect(),
                    }),
                    Err(e) => eprintln!("new-mail notification: {e}"),
                }
            }
        }
    });
}

/// The platform's sound for an account's choice (`tern_core::NOTIFY_SOUNDS`):
/// the freedesktop sound theme on Linux, Windows' toast sounds.
fn sound_name(choice: &str, windows: bool) -> Option<&'static str> {
    match (choice, windows) {
        ("none", _) => None,
        ("bell", true) => Some("Reminder"),
        ("bell", false) => Some("bell"),
        (_, true) => Some("Mail"),
        (_, false) => Some("message-new-email"),
    }
}

/// A new-mail notification on screen.
struct Showing {
    id: i32,
    account: String,
    emails: Vec<String>,
}

/// Remove the account's notifications whose mail is all read or no longer among
/// the newest inbox mail (moved, deleted). Android and Linux; Windows keeps them
/// (the plugin can't take a toast back there).
fn clear_read(app: &AppHandle, showing: &mut Vec<Showing>, account: &str, inbox: &[EmailSummary]) {
    let unread: HashSet<&str> = inbox
        .iter()
        .filter(|e| !e.seen)
        .map(|e| e.id.as_str())
        .collect();
    let done: Vec<i32> = showing
        .iter()
        .filter(|s| s.account == account && !s.emails.iter().any(|id| unread.contains(id.as_str())))
        .map(|s| s.id)
        .collect();
    if done.is_empty() {
        return;
    }
    showing.retain(|s| !done.contains(&s.id));
    use tauri_plugin_notification::NotificationExt;
    if let Err(e) = app.notification().remove_active(done) {
        eprintln!("removing read-mail notifications: {e}");
    }
}

/// The buttons of notification `id` (one message), in the user's language: an action
/// type of its own (in one of `ACTION_SLOTS`), button ids carrying `id`.
fn register_actions(app: &AppHandle, lang: Lang, id: i32) -> String {
    use tauri_plugin_notification::{Action, ActionType, NotificationExt};
    let say = |en: &str, nl: &str| match lang {
        Lang::En => en.to_owned(),
        Lang::Nl => nl.to_owned(),
    };
    let kind = format!("tern-mail-{}", id.rem_euclid(ACTION_SLOTS));
    // Android: Reply is typed in the notification itself ("send", sent in the
    // background, `act`). Desktop: Reply opens the message with a reply started.
    let reply = if cfg!(mobile) {
        Action::builder(format!("send:{id}"), say("Reply", "Beantwoorden"))
            .input(true)
            .input_placeholder(say("Your reply", "Je antwoord"))
            .build()
    } else {
        Action::builder(format!("reply:{id}"), say("Reply", "Beantwoorden"))
            .foreground(true)
            .build()
    };
    let mail = ActionType::builder(kind.clone())
        .actions(vec![
            Action::builder(format!("archive:{id}"), say("Archive", "Archiveren")).build(),
            Action::builder(format!("read:{id}"), say("Mark as read", "Gelezen")).build(),
            reply,
        ])
        .build();
    if let Err(e) = app.notification().register_action_types(vec![mail]) {
        eprintln!("notification buttons: {e}");
    }
    kind
}

/// Archive / Mark as read: queued like any action (works offline; the session is
/// woken). A click or Reply: the main window opens the message ("reply" also
/// starts the reply). Unknown targets (after a restart): just the window.
/// Android's "send" carries the reply typed in the notification (`text`): it is sent
/// in the background and the conversation marked read; if that fails, the reply
/// stays in Drafts and a notification says so.
pub(crate) async fn act(app: AppHandle, verb: &str, target: Option<Target>, text: Option<String>) {
    use crate::actions::{Action, perform};
    if verb == "send" {
        let text = text.unwrap_or_default();
        if let Some(t) = &target
            && let Some((email, thread)) = &t.email
            && !text.trim().is_empty()
        {
            let svc = app.state::<AccountService>();
            match crate::compose::quick_reply(&svc, &t.account, email, thread, &text).await {
                Ok(()) => {
                    if let Some(mailbox) = &t.mailbox {
                        let read = Action::MarkRead {
                            thread_ids: vec![thread.clone()],
                            mailbox_id: mailbox.clone(),
                            seen: true,
                        };
                        let _ = perform(&svc, &t.account, read, None).await;
                    }
                }
                Err(e) => {
                    eprintln!("notification reply: {}", e.message);
                    reply_failed(&app).await;
                }
            }
            app.state::<Wake>().poke(Some(t.account.clone()));
            return;
        }
        // Nothing typed, or the message is unknown (after a restart): open it instead.
        return Box::pin(act(app, "reply", target, None)).await;
    }
    if let Some(t) = &target
        && let (Some((_, thread)), Some(mailbox)) = (&t.email, &t.mailbox)
    {
        let action = match verb {
            "archive" => Some(Action::Archive {
                thread_ids: vec![thread.clone()],
                mailbox_id: mailbox.clone(),
            }),
            "read" => Some(Action::MarkRead {
                thread_ids: vec![thread.clone()],
                mailbox_id: mailbox.clone(),
                seen: true,
            }),
            _ => None,
        };
        if let Some(action) = action {
            let svc = app.state::<AccountService>();
            if let Err(e) = perform(&svc, &t.account, action, None).await {
                eprintln!("notification action: {}", e.message);
            }
            app.state::<Wake>().poke(Some(t.account.clone()));
            return;
        }
    }
    if verb == "dismiss" {
        return;
    }
    show_main(&app);
    if let Some(t) = target {
        let _ = app.emit_to(
            "main",
            "tern-notification",
            serde_json::json!({
                "account": t.account,
                "emailId": t.email.as_ref().map(|e| &e.0),
                "threadId": t.email.as_ref().map(|e| &e.1),
                "mailboxId": t.mailbox,
                "reply": verb == "reply",
            }),
        );
    }
}

/// Buttons and clicks: registered once at start.
fn listen_actions(app: &AppHandle) {
    use tauri_plugin_notification::NotificationExt;
    let handle = app.clone();
    let result = app.notification().on_action(move |performed| {
        let action = performed.action_id().to_owned();
        // Desktop reports which notification was clicked; Android doesn't (the page
        // asks `notification_tapped` instead).
        let clicked = performed.notification().map(|n| n.id());
        let (verb, target) = match split_action(&action) {
            Some((verb, id)) => (verb.to_owned(), target(id)),
            None if action == "tap" && clicked.is_none() && cfg!(mobile) => return,
            None => (action.clone(), clicked.and_then(target)),
        };
        let text = performed.input_value().map(str::to_owned);
        let handle = handle.clone();
        tauri::async_runtime::spawn(async move { act(handle, &verb, target, text).await });
    });
    if let Err(e) = result {
        eprintln!("notification clicks: {e}");
    }
}

/// Android: a tap on notification `id` (MainActivity → page → here).
#[tauri::command]
pub async fn notification_tapped(app: AppHandle, id: i32) -> Result<(), ()> {
    act(app, "tap", target(id), None).await;
    Ok(())
}

/// A reply typed in a notification couldn't be sent: say where it went.
async fn reply_failed(app: &AppHandle) {
    use tauri_plugin_notification::NotificationExt;
    let svc = app.state::<AccountService>();
    let lang = match crate::settings::get(&svc).await {
        Ok(s) => Lang::resolve(&s.language),
        Err(_) => Lang::resolve("system"),
    };
    let (title, body) = match lang {
        Lang::En => (
            "Your reply wasn't sent",
            "It's saved in Drafts: open Tern to send it.",
        ),
        Lang::Nl => (
            "Je antwoord is niet verstuurd",
            "Het staat bij Concepten: open Tern om het te versturen.",
        ),
    };
    let note = styled(app.notification().builder().title(title), body);
    if let Err(e) = note.show() {
        eprintln!("reply-failed notification: {e}");
    }
}

pub(crate) fn show_main(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        #[cfg(desktop)]
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

#[cfg(desktop)]
fn menu(app: &AppHandle, lang: Lang) -> tauri::Result<Menu<Wry>> {
    let (open, new, quit) = match lang {
        Lang::En => ("Open Tern", "New message", "Quit"),
        Lang::Nl => ("Tern openen", "Nieuw bericht", "Afsluiten"),
    };
    Menu::with_items(
        app,
        &[
            &MenuItem::with_id(app, "open", open, true, None::<&str>)?,
            &MenuItem::with_id(app, "compose", new, true, None::<&str>)?,
            &MenuItem::with_id(app, "quit", quit, true, None::<&str>)?,
        ],
    )
}

#[cfg(desktop)]
fn build_tray(app: &AppHandle, lang: Lang) -> tauri::Result<()> {
    let mut builder = TrayIconBuilder::with_id(TRAY_ID)
        .tooltip("Tern")
        .menu(&menu(app, lang)?)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id().as_ref() {
            "open" => show_main(app),
            "compose" => {
                show_main(app);
                // The UI opens the composer (App.svelte).
                let _ = app.emit_to("main", "tern-compose", ());
            }
            "quit" => app.exit(0),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_main(tray.app_handle());
            }
        });
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    Ok(())
}

/// Create the tray icon. Without one (e.g. no AppIndicator library on Linux,
/// which makes the tray code panic) the app runs on without it. Android has no tray.
pub fn setup(app: &AppHandle, settings: &Settings) {
    listen_actions(app);
    let tray = app.state::<Tray>();
    tray.close_to_tray
        .store(settings.close_to_tray, Ordering::Relaxed);
    #[cfg(desktop)]
    {
        let lang = Lang::resolve(&settings.language);
        let built =
            std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| build_tray(app, lang)));
        match built {
            Ok(Ok(())) => tray.available.store(true, Ordering::Relaxed),
            Ok(Err(e)) => eprintln!("tray icon: {e}"),
            Err(_) => eprintln!("tray icon: not available on this system"),
        }
    }
}

/// Preferences changed: closing behaviour, menu language, tooltip.
pub fn apply_settings(app: &AppHandle, settings: &Settings) {
    let tray = app.state::<Tray>();
    tray.close_to_tray
        .store(settings.close_to_tray, Ordering::Relaxed);
    #[cfg(desktop)]
    if let Some(icon) = app.tray_by_id(TRAY_ID)
        && let Ok(m) = menu(app, Lang::resolve(&settings.language))
    {
        let _ = icon.set_menu(Some(m));
    }
    app.state::<Wake>().poke(None);
}

#[cfg(test)]
mod tests {
    use super::*;
    use tern_core::Address;

    fn mail(id: &str, at: i64, seen: bool, from: &str) -> EmailSummary {
        EmailSummary {
            category: Default::default(),
            unsubscribe: None,
            id: id.into(),
            thread_id: id.into(),
            mailbox_ids: vec!["inbox".into()],
            from: vec![Address {
                name: None,
                email: from.into(),
            }],
            subject: format!("about {id}"),
            received_at: at,
            seen,
            thread_size: 1,
            ..EmailSummary::default()
        }
    }

    #[test]
    fn only_unread_recent_unannounced_mail_from_others_is_new() {
        let inbox = vec![
            mail("new", 1_000, false, "carol@example.com"),
            mail("read", 1_000, true, "carol@example.com"),
            mail("old", 999, false, "carol@example.com"),
            mail("mine", 1_000, false, "Alice@Tern.test"),
            mail("told", 1_001, false, "dave@example.com"),
        ];
        let announced: HashSet<String> = ["told".to_owned()].into();
        let own: HashSet<String> = ["alice@tern.test".to_owned()].into();
        let new: Vec<_> = select_new(&inbox, 1_000, &announced, &own)
            .into_iter()
            .map(|e| e.id.as_str())
            .collect();
        assert_eq!(new, ["new"]);
    }

    #[test]
    fn one_message_names_sender_and_subject() {
        let mut m = mail("a", 0, false, "carol@example.com");
        m.from[0].name = Some("Carol".into());
        assert_eq!(
            wording(&[&m], None, Lang::En),
            ("Carol".into(), "about a".into())
        );
        m.subject = " ".into();
        assert_eq!(
            wording(&[&m], Some("alice@tern.test"), Lang::Nl).1,
            "(geen onderwerp)\nalice@tern.test"
        );
    }

    #[test]
    fn several_messages_are_summed_up() {
        let all: Vec<_> = (0..5)
            .map(|i| mail(&i.to_string(), 0, false, "carol@example.com"))
            .collect();
        let refs: Vec<_> = all.iter().collect();
        let (title, body) = wording(&refs, Some("work"), Lang::En);
        assert_eq!(title, "5 new messages (work)");
        assert_eq!(body.lines().count(), SUMMARY_LINES + 1);
        assert!(body.starts_with("carol@example.com: about 0"));
        assert_eq!(wording(&refs[..2], None, Lang::Nl).0, "2 nieuwe berichten");
    }

    #[test]
    fn button_ids_carry_the_notification() {
        assert_eq!(split_action("archive:17"), Some(("archive", 17)));
        assert_eq!(split_action("reply:3"), Some(("reply", 3)));
        assert_eq!(split_action("tap"), None);
        assert_eq!(split_action("read:x"), None);
        remember(
            5,
            Target {
                account: "a".into(),
                email: Some(("e".into(), "t".into())),
                mailbox: Some("inbox".into()),
            },
        );
        assert_eq!(target(5).map(|t| t.account), Some("a".into()));
        assert_eq!(target(6), None);
    }

    #[test]
    fn chosen_folders_notify_else_the_inbox() {
        let mb = |id: &str, role: Option<&str>| tern_core::Mailbox {
            id: id.into(),
            name: id.into(),
            parent_id: None,
            role: role.map(Into::into),
            sort_order: 0,
            total_emails: 0,
            unread_emails: 0,
            total_threads: 0,
            unread_threads: 0,
            rights: None,
        };
        let boxes = [mb("in", Some("inbox")), mb("clients", None)];
        let mut s = Settings::default();
        assert_eq!(notify_mailboxes(&s, "a", &boxes), ["in"]);
        s.notify_folders
            .insert("a".into(), vec!["clients".into(), "gone".into()]);
        assert_eq!(notify_mailboxes(&s, "a", &boxes), ["clients"]);
        s.notify_folders.insert("a".into(), vec![]);
        assert!(notify_mailboxes(&s, "a", &boxes).is_empty());
        assert_eq!(notify_mailboxes(&s, "b", &boxes), ["in"]);
    }

    #[test]
    fn sounds_per_platform() {
        assert_eq!(sound_name("default", false), Some("message-new-email"));
        assert_eq!(sound_name("bell", true), Some("Reminder"));
        assert_eq!(sound_name("none", false), None);
        assert_eq!(sound_name("anything", true), Some("Mail"));
    }

    #[test]
    fn tooltip_counts_unread() {
        assert_eq!(tooltip(0, Lang::En), "Tern");
        assert_eq!(tooltip(3, Lang::En), "Tern — 3 unread");
        assert_eq!(tooltip(3, Lang::Nl), "Tern — 3 ongelezen");
    }
}
