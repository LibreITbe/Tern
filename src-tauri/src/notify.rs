//! New-mail notifications and the tray icon.
//!
//! The sync engine knows nothing about this: after a sync that changed emails
//! (an `AppEvent::Synced`), the app looks in the cache for unread inbox mail
//! that arrived since the session started and that it hasn't announced yet.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};

#[cfg(desktop)]
use tauri::menu::{Menu, MenuItem};
#[cfg(desktop)]
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager};
#[cfg(desktop)]
use tauri::{Emitter, Wry};
use tern_core::{EmailSummary, Settings};
use tern_sync::with_db;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender};

use crate::accounts::AccountService;
use crate::calendar::Lang;

/// Mail older than this is never announced (e.g. after a long time offline).
const MAX_AGE_SECS: i64 = 10 * 60;
/// Inbox emails looked at per check (newest first).
const LOOK_AT: u32 = 50;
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
    /// None: unknown or shared account (not announced).
    inbox: Option<Vec<EmailSummary>>,
    own: HashSet<String>,
    label: String,
    own_accounts: usize,
    unread: u32,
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
        let mut own = HashSet::new();
        let mut label = String::new();
        for a in &own_accounts {
            let k = a.key.as_str();
            let boxes = s.mailboxes(k)?;
            let inbox_box = boxes.iter().find(|m| m.role.as_deref() == Some("inbox"));
            unread += inbox_box.map(|m| m.unread_emails).unwrap_or(0);
            if key.as_deref() == Some(k) {
                if let Some(m) = inbox_box {
                    inbox = Some(s.list_page(k, &m.id, 0, LOOK_AT, false)?);
                }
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

/// A notification with Tern's look on Android: the status bar icon
/// (res/drawable/ic_stat_tern in the Android project). Desktop uses the app icon.
pub(crate) fn styled(
    note: tauri_plugin_notification::NotificationBuilder<tauri::Wry>,
) -> tauri_plugin_notification::NotificationBuilder<tauri::Wry> {
    if cfg!(mobile) {
        note.icon("ic_stat_tern")
    } else {
        note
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
                let mut note = styled(app.notification().builder().id(id).title(title).body(body));
                // Android: the notification channel has the sound (the user sets it there).
                if snap.settings.new_mail_sound && cfg!(desktop) {
                    // The desktop's own new-mail sound (freedesktop sound theme / Windows "Mail").
                    note = note.sound(if cfg!(windows) {
                        "Mail"
                    } else {
                        "message-new-email"
                    });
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

/// A new-mail notification on screen.
struct Showing {
    id: i32,
    account: String,
    emails: Vec<String>,
}

/// Remove the account's notifications whose mail is all read or no longer among
/// the newest inbox mail (moved, deleted). Android only: the desktop plugin can't
/// take a notification back (the system's notification centre keeps it).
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
    #[cfg(mobile)]
    {
        use tauri_plugin_notification::NotificationExt;
        if let Err(e) = app.notification().remove_active(done) {
            eprintln!("removing read-mail notifications: {e}");
        }
    }
    #[cfg(desktop)]
    let _ = (app, done);
}

#[cfg_attr(mobile, allow(dead_code))] // tray, quick compose, second launch: desktop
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
    fn tooltip_counts_unread() {
        assert_eq!(tooltip(0, Lang::En), "Tern");
        assert_eq!(tooltip(3, Lang::En), "Tern — 3 unread");
        assert_eq!(tooltip(3, Lang::Nl), "Tern — 3 ongelezen");
    }
}
