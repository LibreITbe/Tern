//! Calendar files and feeds: import an .ics file, export a calendar, subscribe
//! to a calendar URL (refreshed every 12 hours while online), and free/busy
//! for the people invited to an event.
//!
//! Stalwart parses iCalendar (`CalendarEvent/parse`); Tern writes it
//! (`tern_calendar::export_calendar`). A subscription is a normal server
//! calendar whose description says "Subscribed calendar: <url>", so every
//! device (and other apps) see it; Tern shows it read-only.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use serde::Serialize;
use serde_json::Value;
use tauri::{AppHandle, Manager};
use tauri_plugin_dialog::DialogExt;
use tern_calendar::{Busy, ImportSummary, PlanMode};
use tern_jmap::JmapError;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// Largest file Tern imports.
const MAX_IMPORT: u64 = 10 * 1024 * 1024;
/// How often subscribed calendars are refreshed.
pub const REFRESH_EVERY: i64 = 12 * 3600;
/// After a failed refresh, try again after this long.
const RETRY_AFTER: i64 = 3600;

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

fn invalid(m: &str) -> CommandError {
    CommandError::new(ErrorKind::InvalidInput, m)
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "your calendar is stored on your mail server: connect to change it",
    )
}

/// Fetch errors read as the user's problem (bad feed) or the network's.
fn feed_error(e: JmapError) -> CommandError {
    match e {
        JmapError::Rejected(m) => CommandError::new(ErrorKind::InvalidInput, m),
        JmapError::Network(m) => CommandError::new(
            ErrorKind::Network,
            format!("couldn't download the calendar: {m}"),
        ),
        other => other.into(),
    }
}

async fn own_key(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(invalid("this works for your own calendars only"));
    }
    Ok(acc.key.as_str().to_owned())
}

/// Re-read the calendar list into the cache (a new or deleted calendar may
/// bring no event changes, which is what normally refreshes it).
async fn refresh_calendar_list(svc: &AccountService, account: &str) {
    if let Some(engine) = svc.engine(account)
        && let Ok(list) = engine.server().calendars().await
    {
        let k = account.to_owned();
        let _ = with_db(svc.db(), move |s| s.replace_calendars(&k, &list)).await;
    }
}

// --- import -------------------------------------------------------------------------

/// A file picked for importing, waiting for the user to choose a calendar.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PickedFile {
    pub token: String,
    pub file_name: String,
    /// Events (and tasks) in it, counted locally.
    pub events: usize,
}

fn pending() -> &'static Mutex<HashMap<String, Vec<u8>>> {
    static P: OnceLock<Mutex<HashMap<String, Vec<u8>>>> = OnceLock::new();
    P.get_or_init(Default::default)
}

/// Let the user pick an .ics file; it's read and kept (one at a time) until
/// [`import`]. None if cancelled.
pub async fn pick_file(app: AppHandle) -> Result<Option<PickedFile>, CommandError> {
    let dialog_app = app.clone();
    let picked = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app
            .dialog()
            .file()
            .add_filter("iCalendar", &["ics", "ical", "ifb", "icalendar"]);
        if let Some(window) = crate::windows::dialog_parent(&dialog_app) {
            dialog = dialog.set_parent(&window);
        }
        dialog.blocking_pick_file()
    })
    .await?;
    let Some(path) = picked.and_then(|p| p.into_path().ok()) else {
        return Ok(None);
    };
    let file_name = path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| "calendar.ics".into());
    let p = path.clone();
    let data = tokio::task::spawn_blocking(move || -> std::io::Result<Option<Vec<u8>>> {
        if std::fs::metadata(&p)?.len() > MAX_IMPORT {
            return Ok(None);
        }
        std::fs::read(&p).map(Some)
    })
    .await?
    .map_err(|e| {
        CommandError::new(
            ErrorKind::Storage,
            format!("could not read {file_name}: {e}"),
        )
    })?
    .ok_or_else(|| invalid("that file is too big to import (more than 10 MB)"))?;
    if !tern_calendar::looks_like_icalendar(&data) {
        return Err(invalid("that isn't a calendar file (iCalendar, .ics)"));
    }
    let events = tern_calendar::count_events(&data);
    let token = format!("{:x}", now() ^ (data.len() as i64) << 20);
    let mut map = pending().lock().map_err(|_| invalid("try again"))?;
    map.clear();
    map.insert(token.clone(), data);
    Ok(Some(PickedFile {
        token,
        file_name,
        events,
    }))
}

/// Import the picked file into a calendar: events with a UID already in the
/// account are updated (where they are), the rest created.
pub async fn import(
    svc: &AccountService,
    account: &str,
    calendar_id: &str,
    token: &str,
) -> Result<ImportSummary, CommandError> {
    let k = own_key(svc, account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let data = pending()
        .lock()
        .map_err(|_| invalid("try again"))?
        .get(token)
        .cloned()
        .ok_or_else(|| invalid("choose the file again"))?;
    let existing = with_db(svc.db(), move |s| s.events(&k)).await?;
    let sum = tern_sync::import_ics(
        engine.server(),
        &existing,
        data,
        calendar_id,
        PlanMode::Import,
    )
    .await?;
    if let Ok(mut map) = pending().lock() {
        map.remove(token);
    }
    svc.kick(account).await;
    Ok(sum)
}

// --- export -------------------------------------------------------------------------

/// Write a calendar (from the cache: works offline) to an .ics file the user
/// picks. Returns the path, or None if cancelled.
pub async fn export(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    calendar_id: &str,
) -> Result<Option<String>, CommandError> {
    let k = svc.require(account).await?.key.as_str().to_owned();
    let cal = calendar_id.to_owned();
    let (calendars, events) =
        with_db(svc.db(), move |s| Ok((s.calendars(&k)?, s.events(&k)?))).await?;
    let calendar = calendars
        .iter()
        .find(|c| c["id"] == cal.as_str())
        .ok_or_else(|| invalid("that calendar is gone"))?;
    let name = calendar["name"].as_str().unwrap_or("Calendar").to_owned();
    let mine: Vec<Value> = events
        .into_iter()
        .filter(|e| e["calendarIds"][&cal] == true)
        .collect();
    let ics = tokio::task::spawn_blocking({
        let name = name.clone();
        move || tern_calendar::export_calendar(&name, &mine, now())
    })
    .await?;
    let file_name = crate::mail::safe_file_name(Some(&format!("{name}.ics")));
    let dialog_app = app.clone();
    let Some(target) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app
            .dialog()
            .file()
            .set_file_name(file_name)
            .add_filter("iCalendar", &["ics"]);
        let path = dialog_app.path();
        if let Ok(dir) = path.download_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        if let Some(window) = crate::windows::dialog_parent(&dialog_app) {
            dialog = dialog.set_parent(&window);
        }
        dialog.blocking_save_file()
    })
    .await?
    else {
        return Ok(None);
    };
    let path = target
        .into_path()
        .map_err(|e| CommandError::new(ErrorKind::Storage, e.to_string()))?;
    let written = path.clone();
    tokio::task::spawn_blocking(move || std::fs::write(&written, ics))
        .await?
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Storage,
                format!("could not save {}: {e}", path.display()),
            )
        })?;
    Ok(Some(path.display().to_string()))
}

// --- subscriptions -----------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Subscribed {
    pub calendar_id: String,
    pub name: String,
    pub summary: ImportSummary,
}

/// Subscribe to a calendar URL: a new server calendar holding the feed's
/// events. `name`: chosen by the user, else the feed's own, else its host.
pub async fn subscribe(
    svc: &AccountService,
    account: &str,
    url: &str,
    name: Option<String>,
    color: Option<String>,
) -> Result<Subscribed, CommandError> {
    let k = own_key(svc, account).await?;
    let url = tern_calendar::feed_url(url).map_err(invalid)?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let k2 = k.clone();
    let calendars = with_db(svc.db(), move |s| s.calendars(&k2)).await?;
    if calendars.iter().any(|c| {
        tern_calendar::subscription_url(c["description"].as_str()).as_deref() == Some(&url)
    }) {
        return Err(invalid("you're already subscribed to this calendar"));
    }
    let data = tern_jmap::fetch_feed(&url).await.map_err(feed_error)?;
    let name = name
        .map(|n| n.trim().chars().take(100).collect::<String>())
        .filter(|n| !n.is_empty())
        .or_else(|| tern_calendar::calendar_name(&data))
        .unwrap_or_else(|| {
            url.split("://")
                .nth(1)
                .and_then(|r| r.split(['/', ':', '?']).next())
                .unwrap_or("Subscription")
                .to_owned()
        });
    // A colour goes into CSS: only "#rrggbb".
    let color = color.filter(|c| {
        c.len() == 7 && c.starts_with('#') && c[1..].chars().all(|x| x.is_ascii_hexdigit())
    });
    let server = engine.server();
    let id = server
        .create_calendar(
            &name,
            color.as_deref(),
            Some(&tern_calendar::feed_description(&url)),
        )
        .await?;
    let existing = with_db(svc.db(), move |s| s.events(&k)).await?;
    let summary = match tern_sync::import_ics(server, &existing, data, &id, PlanMode::Feed).await {
        Ok(s) => s,
        Err(e) => {
            // Don't leave an empty, half-made subscription behind.
            let _ = server.destroy_calendar(&id).await;
            return Err(e.into());
        }
    };
    let (k3, id2, at) = (account.to_owned(), id.clone(), now());
    let _ = with_db(svc.db(), move |s| s.set_feed_refreshed(&k3, &id2, at)).await;
    refresh_calendar_list(svc, account).await;
    svc.kick(account).await;
    Ok(Subscribed {
        calendar_id: id,
        name,
        summary,
    })
}

/// Fetch a subscribed calendar again and apply what changed.
pub async fn refresh(
    svc: &AccountService,
    account: &str,
    calendar_id: &str,
) -> Result<ImportSummary, CommandError> {
    let k = own_key(svc, account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let k2 = k.clone();
    let calendars = with_db(svc.db(), move |s| s.calendars(&k2)).await?;
    let url = calendars
        .iter()
        .find(|c| c["id"] == calendar_id)
        .and_then(|c| tern_calendar::subscription_url(c["description"].as_str()))
        .ok_or_else(|| invalid("that calendar isn't a subscription"))?;
    let (k3, id, at) = (account.to_owned(), calendar_id.to_owned(), now());
    // Remember the attempt too: a broken feed isn't retried every few minutes.
    let _ = with_db(svc.db(), move |s| {
        s.set_feed_refreshed(&k3, &id, at - REFRESH_EVERY + RETRY_AFTER)
    })
    .await;
    let data = tern_jmap::fetch_feed(&url).await.map_err(feed_error)?;
    let existing = with_db(svc.db(), move |s| s.events(&k)).await?;
    let sum = tern_sync::import_ics(
        engine.server(),
        &existing,
        data,
        calendar_id,
        PlanMode::Feed,
    )
    .await?;
    let (k4, id, at) = (account.to_owned(), calendar_id.to_owned(), now());
    let _ = with_db(svc.db(), move |s| s.set_feed_refreshed(&k4, &id, at)).await;
    if sum.created + sum.updated + sum.deleted > 0 {
        svc.kick(account).await;
    }
    Ok(sum)
}

/// Stop a subscription: the calendar and its events are deleted.
pub async fn unsubscribe(
    svc: &AccountService,
    account: &str,
    calendar_id: &str,
) -> Result<(), CommandError> {
    own_key(svc, account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().destroy_calendar(calendar_id).await?;
    refresh_calendar_list(svc, account).await;
    svc.kick(account).await;
    Ok(())
}

/// Refresh every subscription that's due (connected own accounts only).
pub async fn refresh_due(svc: &AccountService) {
    let Ok(infos) = svc.account_infos().await else {
        return;
    };
    for info in infos {
        if info.account.shared_from.is_some() {
            continue;
        }
        let k = info.account.key.as_str().to_owned();
        if svc.engine(&k).is_none() {
            continue;
        }
        let k2 = k.clone();
        let Ok(calendars) = with_db(svc.db(), move |s| s.calendars(&k2)).await else {
            continue;
        };
        for c in calendars {
            let Some(id) = c["id"].as_str().map(str::to_owned) else {
                continue;
            };
            if tern_calendar::subscription_url(c["description"].as_str()).is_none() {
                continue;
            }
            let (k3, id2) = (k.clone(), id.clone());
            let last = with_db(svc.db(), move |s| s.feed_refreshed(&k3, &id2))
                .await
                .ok()
                .flatten()
                .unwrap_or(0);
            if now() - last >= REFRESH_EVERY {
                let _ = refresh(svc, &k, &id).await;
            }
        }
    }
}

// --- free/busy ------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PersonBusy {
    pub email: String,
    /// False: Tern can't see this person's calendar ("availability unknown").
    pub known: bool,
    pub busy: Vec<Busy>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Availability {
    /// Me first, then each attendee.
    pub people: Vec<PersonBusy>,
    /// The first time from the event's start when everyone known is free
    /// (working hours, two weeks ahead).
    pub suggestion: Option<i64>,
}

/// Principal ids by (account, address); None = can't be found. Kept for the session.
type PrincipalIds = HashMap<(String, String), Option<String>>;

fn principals() -> &'static Mutex<PrincipalIds> {
    static P: OnceLock<Mutex<PrincipalIds>> = OnceLock::new();
    P.get_or_init(Default::default)
}

/// Busy periods from an account's cached events (my own; or a shared one's).
async fn cached_busy(
    svc: &AccountService,
    key: &str,
    own: Vec<String>,
    from: i64,
    to: i64,
) -> Result<Vec<Busy>, CommandError> {
    let k = key.to_owned();
    let (events, calendars) =
        with_db(svc.db(), move |s| Ok((s.events(&k)?, s.calendars(&k)?))).await?;
    Ok(tokio::task::spawn_blocking(move || {
        tern_calendar::busy_from_events(&events, &calendars, from, to, |e| {
            // Events I declined don't make me busy.
            let view = tern_calendar::event_from_json(e);
            view.participants.iter().any(|p| {
                own.contains(&p.email.to_lowercase())
                    && p.status == tern_calendar::ParticipationStatus::Declined
            })
        })
    })
    .await?)
}

/// Free times to propose in a mail: my own calendars (all own accounts,
/// from the cache, so offline too), working hours, from an hour from now.
pub async fn propose_times(
    svc: &AccountService,
    duration: i64,
    count: usize,
) -> Result<Vec<i64>, CommandError> {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64);
    let from = now + 3600;
    let until = from + 22 * 86_400;
    let mut busy = Vec::new();
    for info in svc.account_infos().await? {
        let acc = info.account;
        if acc.shared_from.is_some() {
            continue;
        }
        let k = acc.key.as_str().to_owned();
        let own = crate::calendar::own_addresses(svc, &k).await?;
        busy.extend(cached_busy(svc, &k, own, from, until).await?);
    }
    let busy = tern_calendar::merge_busy(busy);
    let duration = duration.clamp(900, 8 * 3600);
    Ok(tokio::task::spawn_blocking(move || {
        tern_calendar::propose_slots(&busy, from, duration, count.min(8))
    })
    .await?)
}

/// Who's busy when, for an event in `account` with these attendees.
/// [from, to): the day shown; the suggestion looks from `start` on.
pub async fn availability(
    svc: &AccountService,
    account: &str,
    attendees: Vec<String>,
    from: i64,
    to: i64,
    start: i64,
    duration: i64,
) -> Result<Availability, CommandError> {
    let acc = svc.require(account).await?;
    let k = acc.key.as_str().to_owned();
    let own = crate::calendar::own_addresses(svc, &k).await?;
    let until = to.max(start + 14 * 86_400);
    let me = cached_busy(svc, &k, own.clone(), from, until).await?;
    let mut people = vec![PersonBusy {
        email: own.first().cloned().unwrap_or_default(),
        known: true,
        busy: me,
    }];
    let engine = svc.engine(account).filter(|_| acc.shared_from.is_none());
    let shared: Vec<(String, String)> = svc
        .account_infos()
        .await?
        .into_iter()
        .filter(|i| i.account.shared_from.as_ref().map(|p| p.as_str()) == Some(k.as_str()))
        .map(|i| {
            (
                i.account.display_name.to_lowercase(),
                i.account.key.as_str().to_owned(),
            )
        })
        .collect();
    let mut seen = Vec::new();
    for raw in attendees {
        let email = raw.trim().to_lowercase();
        if email.is_empty() || own.contains(&email) || seen.contains(&email) {
            continue;
        }
        seen.push(email.clone());
        let shared_key = shared
            .iter()
            .find(|(n, _)| *n == email)
            .map(|(_, k)| k.clone());
        let mut busy = None;
        if let Some(engine) = engine
            .as_ref()
            .filter(|e| e.server().supports_availability())
        {
            let server = engine.server();
            let cache_key = (k.clone(), email.clone());
            let cached = principals()
                .lock()
                .ok()
                .and_then(|m| m.get(&cache_key).cloned());
            let id = match cached {
                Some(id) => id,
                None => {
                    // A shared account's id is its owner's principal id.
                    let found = match &shared_key {
                        Some(sk) => Ok(svc.require(sk).await.ok().map(|a| a.jmap_account_id)),
                        // Refused unless the admin allows directory queries.
                        None => match server.find_principal(&email).await {
                            Err(JmapError::Rejected(_)) => Ok(None),
                            other => other,
                        },
                    };
                    match found {
                        Ok(id) => {
                            if let Ok(mut m) = principals().lock() {
                                m.insert(cache_key, id.clone());
                            }
                            id
                        }
                        Err(_) => None, // offline for a moment: ask again next time
                    }
                }
            };
            if let Some(id) = id
                && let Ok(list) = server
                    .availability(
                        &id,
                        &tern_calendar::utc_text(from.min(start)),
                        &tern_calendar::utc_text(until),
                    )
                    .await
            {
                busy = Some(tern_calendar::busy_from_availability(&list));
            }
        }
        // Offline (or no answer): calendars they share with me, from the cache.
        if busy.is_none()
            && let Some(sk) = &shared_key
        {
            let addr = vec![email.clone()];
            if let Ok(b) = cached_busy(svc, sk, addr, from, until).await {
                busy = Some(b);
            }
        }
        people.push(PersonBusy {
            email,
            known: busy.is_some(),
            busy: busy.unwrap_or_default(),
        });
    }
    let all =
        tern_calendar::merge_busy(people.iter().flat_map(|p| p.busy.iter().copied()).collect());
    let suggestion = tern_calendar::suggest_slot(&all, start, duration.max(900));
    for p in &mut people {
        p.busy.retain(|b| b.end > from && b.start < to);
    }
    Ok(Availability { people, suggestion })
}
