//! Calendars for the UI. Viewing works from the cache (instances computed by
//! tern-calendar, also offline); changes go to the server (online only) and
//! the session is woken to refresh the cache. Reminders: [`run_reminders`].

use serde::Serialize;
use serde_json::{Map, Value, json};
use tern_calendar::{Calendar, Event, ParticipationStatus, calendar_from_json, event_from_json};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarRow {
    pub account: String,
    #[serde(flatten)]
    pub calendar: Calendar,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OccurrenceRow {
    pub account: String,
    pub calendar_id: String,
    #[serde(flatten)]
    pub occurrence: tern_calendar::Occurrence,
    /// My answer, if I'm invited (not the organizer).
    pub my_status: Option<ParticipationStatus>,
}

/// An invitation (or reply/cancellation) attached to a mail.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Invitation {
    /// iTIP method: "request", "reply", "cancel", …
    pub method: String,
    pub title: String,
    pub start_utc: i64,
    pub end_utc: i64,
    pub all_day: bool,
    pub location: String,
    /// The video call to join, if the invitation has one.
    pub meeting: Option<tern_calendar::MeetingLink>,
    pub organizer: Option<String>,
    /// Whether one of my addresses is invited (so I can answer).
    pub invited: bool,
    /// My current answer (from my calendar if it's there, else the mail).
    pub my_status: Option<ParticipationStatus>,
    /// The event in my calendar, if it's there.
    pub event_id: Option<String>,
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "your calendar is stored on your mail server: connect to change it",
    )
}

async fn key(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    Ok(svc.require(account).await?.key.as_str().to_owned())
}

/// This account's own addresses (identities, and the login).
pub(crate) async fn own_addresses(
    svc: &AccountService,
    account: &str,
) -> Result<Vec<String>, CommandError> {
    let k = key(svc, account).await?;
    let acc = svc.require(account).await?;
    let mut out: Vec<String> = with_db(svc.db(), move |s| s.identities(&k))
        .await?
        .into_iter()
        .map(|i| i.email.to_lowercase())
        .collect();
    if acc.username.contains('@') {
        out.push(acc.username.to_lowercase());
    }
    out.dedup();
    Ok(out)
}

pub(crate) fn my_status(event: &Event, own: &[String]) -> Option<ParticipationStatus> {
    if event
        .organizer
        .as_ref()
        .is_some_and(|o| own.contains(&o.to_lowercase()))
    {
        return None;
    }
    event
        .participants
        .iter()
        .find(|p| own.contains(&p.email.to_lowercase()))
        .map(|p| p.status)
}

pub async fn calendars(svc: &AccountService) -> Result<Vec<CalendarRow>, CommandError> {
    let mut out = Vec::new();
    for info in svc.account_infos().await? {
        let k = info.account.key.as_str().to_owned();
        let k2 = k.clone();
        for c in with_db(svc.db(), move |s| s.calendars(&k2)).await? {
            out.push(CalendarRow {
                account: k.clone(),
                calendar: calendar_from_json(&c),
            });
        }
    }
    out.sort_by(|a, b| {
        a.account
            .cmp(&b.account)
            .then(b.calendar.is_default.cmp(&a.calendar.is_default))
            .then(a.calendar.sort_order.cmp(&b.calendar.sort_order))
            .then_with(|| a.calendar.name.cmp(&b.calendar.name))
    });
    Ok(out)
}

/// Every instance in [from, to) (unix seconds) of all accounts' events.
pub async fn occurrences(
    svc: &AccountService,
    from: i64,
    to: i64,
) -> Result<Vec<OccurrenceRow>, CommandError> {
    let mut out = Vec::new();
    for info in svc.account_infos().await? {
        let k = info.account.key.as_str().to_owned();
        let own = own_addresses(svc, &k).await?;
        let k2 = k.clone();
        let events = with_db(svc.db(), move |s| s.events(&k2)).await?;
        let rows = tokio::task::spawn_blocking(move || {
            let mut rows = Vec::new();
            for e in &events {
                let view = event_from_json(e);
                let status = my_status(&view, &own);
                let calendar_id = view.calendar_ids.first().cloned().unwrap_or_default();
                for occurrence in tern_calendar::occurrences(e, from, to) {
                    rows.push(OccurrenceRow {
                        account: String::new(),
                        calendar_id: calendar_id.clone(),
                        occurrence,
                        my_status: status,
                    });
                }
            }
            rows
        })
        .await?;
        out.extend(rows.into_iter().map(|mut r| {
            r.account = k.clone();
            r
        }));
    }
    out.sort_by_key(|r| (r.occurrence.start_utc, r.occurrence.end_utc));
    Ok(out)
}

/// A contact's birthday on a day in the calendar (the computed "Birthdays" calendar).
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BirthdayRow {
    pub account: String,
    pub contact_id: String,
    pub name: String,
    /// `YYYY-MM-DD` (local), and the day after (exclusive end, like all-day events).
    pub date: String,
    pub end_date: String,
    pub start_utc: i64,
    pub end_utc: i64,
    pub age: Option<u32>,
}

/// Contacts' birthdays between `from` and `to` (cache only).
pub async fn birthdays(
    svc: &AccountService,
    from: i64,
    to: i64,
) -> Result<Vec<BirthdayRow>, CommandError> {
    let contacts = with_db(svc.db(), |s| s.contacts(None, None, "", 100_000)).await?;
    let mut out: Vec<BirthdayRow> = Vec::new();
    for (account, c) in contacts {
        let Some((year, month, day)) = tern_core::parse_birthday(&c.birthday) else {
            continue;
        };
        for d in tern_calendar::birthday_days(year, month, day, from, to) {
            out.push(BirthdayRow {
                account: account.clone(),
                contact_id: c.id.clone(),
                name: c.display_name.clone(),
                date: d.date.format("%Y-%m-%d").to_string(),
                end_date: d
                    .date
                    .succ_opt()
                    .unwrap_or(d.date)
                    .format("%Y-%m-%d")
                    .to_string(),
                start_utc: d.start,
                end_utc: d.end,
                age: d.age,
            });
        }
    }
    out.sort_by(|a, b| a.start_utc.cmp(&b.start_utc).then(a.name.cmp(&b.name)));
    Ok(out)
}

pub async fn get(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Option<Event>, CommandError> {
    let (k, i) = (key(svc, account).await?, id.to_owned());
    Ok(with_db(svc.db(), move |s| s.event(&k, &i))
        .await?
        .map(|e| event_from_json(&e)))
}

async fn server_event(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Value, CommandError> {
    let (k, i) = (key(svc, account).await?, id.to_owned());
    with_db(svc.db(), move |s| s.event(&k, &i))
        .await?
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "that event is gone"))
}

fn check(event: &Event) -> Result<(), CommandError> {
    let bad = |m: &str| Err(CommandError::new(ErrorKind::InvalidInput, m));
    if event.title.trim().is_empty() {
        return bad("give the event a title");
    }
    if tern_calendar::utc_of(&event.start, event.time_zone.as_deref()).is_none() {
        return bad("the start time isn't valid");
    }
    if event.duration_secs < 0 {
        return bad("the event ends before it starts");
    }
    for p in &event.participants {
        if tern_core::parse_addresses(&p.email).map(|a| a.len()).ok() != Some(1) {
            return bad(&format!("not a valid email address: {}", p.email));
        }
    }
    Ok(())
}

/// The override for one instance: the fields that differ from the series.
fn instance_override(server: &Value, recurrence_id: &str, edited: &Event) -> Value {
    let base = event_from_json(server);
    let mut o = Map::new();
    if edited.start != recurrence_id {
        o.insert("start".into(), json!(edited.start));
    }
    if edited.duration_secs != base.duration_secs {
        o.insert(
            "duration".into(),
            json!(tern_calendar::format_duration(edited.duration_secs)),
        );
    }
    if edited.title.trim() != base.title {
        o.insert("title".into(), json!(edited.title.trim()));
    }
    if edited.description.trim() != base.description.trim() {
        o.insert("description".into(), json!(edited.description.trim()));
    }
    if edited.location.trim() != base.location {
        o.insert(
            "locations".into(),
            if edited.location.trim().is_empty() {
                Value::Null
            } else {
                json!({ "l1": { "@type": "Location", "name": edited.location.trim() } })
            },
        );
    }
    Value::Object(o)
}

/// Patch `recurrenceOverrides/<rid>` (or the whole map, if it doesn't exist yet).
fn override_patch(server: &Value, recurrence_id: &str, value: Value) -> Map<String, Value> {
    let mut p = Map::new();
    if server["recurrenceOverrides"].is_object() {
        // JSON pointer escaping for the key ("~" and "/").
        let k = recurrence_id.replace('~', "~0").replace('/', "~1");
        p.insert(format!("recurrenceOverrides/{k}"), value);
    } else {
        p.insert(
            "recurrenceOverrides".into(),
            json!({ recurrence_id: value }),
        );
    }
    p
}

/// Create or change an event. `recurrence_id`: change only that instance of
/// a series. `notify`: send invitations / updates to the participants.
pub async fn save(
    svc: &AccountService,
    account: &str,
    event: Event,
    recurrence_id: Option<String>,
    notify: bool,
) -> Result<String, CommandError> {
    check(&event)?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let k = key(svc, account).await?;
    let scheduling = notify && !event.participants.is_empty();
    let id = if event.id.is_empty() {
        let calendar = match event.calendar_ids.first() {
            Some(c) => c.clone(),
            None => {
                let k2 = k.clone();
                let cals = with_db(svc.db(), move |s| s.calendars(&k2)).await?;
                cals.iter()
                    .find(|c| c["isDefault"] == true)
                    .or_else(|| cals.first())
                    .and_then(|c| c["id"].as_str().map(str::to_owned))
                    .ok_or_else(|| {
                        CommandError::new(
                            ErrorKind::InvalidInput,
                            "there's no calendar to add it to",
                        )
                    })?
            }
        };
        let own = own_addresses(svc, account).await?;
        let card =
            tern_calendar::card_for_new_event(&event, &calendar, own.first().map(String::as_str));
        engine.server().create_event(card, scheduling).await?
    } else {
        let server = server_event(svc, account, &event.id).await?;
        let patch = match &recurrence_id {
            Some(rid) => override_patch(&server, rid, instance_override(&server, rid, &event)),
            None => tern_calendar::event_patch(&server, &event),
        };
        if !patch.is_empty() {
            engine
                .server()
                .update_event(&event.id, patch, scheduling)
                .await?;
        }
        event.id.clone()
    };
    svc.kick(account).await;
    Ok(id)
}

/// Delete an event, or only one instance of a series.
pub async fn delete(
    svc: &AccountService,
    account: &str,
    id: &str,
    recurrence_id: Option<String>,
    notify: bool,
) -> Result<(), CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    let server = server_event(svc, account, id).await?;
    let scheduling = notify
        && server["participants"]
            .as_object()
            .is_some_and(|p| !p.is_empty());
    match recurrence_id {
        Some(rid) => {
            let patch = override_patch(&server, &rid, json!({ "excluded": true }));
            engine.server().update_event(id, patch, scheduling).await?;
        }
        None => engine.server().destroy_event(id, scheduling).await?,
    }
    svc.kick(account).await;
    Ok(())
}

/// Answer an invitation that's in my calendar (the organizer is told).
pub async fn respond(
    svc: &AccountService,
    account: &str,
    id: &str,
    status: ParticipationStatus,
) -> Result<(), CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    let server = server_event(svc, account, id).await?;
    let own = own_addresses(svc, account).await?;
    let patch = tern_calendar::rsvp_patch(&server, &own, status).ok_or_else(|| {
        CommandError::new(ErrorKind::InvalidInput, "you aren't invited to this event")
    })?;
    engine.server().update_event(id, patch, true).await?;
    svc.kick(account).await;
    Ok(())
}

async fn parsed(svc: &AccountService, account: &str, blob_id: &str) -> Result<Value, CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine
        .server()
        .parse_events(blob_id)
        .await?
        .into_iter()
        .next()
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "no event in this invitation"))
}

/// What an attached invitation is about (needs the server to read it).
pub async fn invitation(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
) -> Result<Invitation, CommandError> {
    let ev = parsed(svc, account, blob_id).await?;
    let own = own_addresses(svc, account).await?;
    let view = event_from_json(&ev);
    let (k, uid) = (key(svc, account).await?, view.uid.clone());
    let mine = with_db(svc.db(), move |s| s.event_by_uid(&k, &uid)).await?;
    let occ = tern_calendar::occurrences(&ev, i64::MIN / 4, i64::MAX / 4)
        .into_iter()
        .next();
    let current = mine.as_ref().map(event_from_json);
    Ok(Invitation {
        method: ev["method"].as_str().unwrap_or("publish").to_owned(),
        title: view.title.clone(),
        start_utc: occ.as_ref().map_or(0, |o| o.start_utc),
        end_utc: occ.as_ref().map_or(0, |o| o.end_utc),
        all_day: view.all_day,
        location: view.location.clone(),
        meeting: tern_calendar::meeting_link(&ev),
        organizer: view.organizer.clone(),
        invited: my_status(&view, &own).is_some(),
        my_status: current
            .as_ref()
            .and_then(|c| my_status(c, &own))
            .or_else(|| my_status(&view, &own)),
        event_id: mine.and_then(|m| m["id"].as_str().map(str::to_owned)),
    })
}

/// Answer an invitation from a mail. If the event isn't in my calendar yet
/// (organizer on another server), it's added there with my answer, and the
/// server tells the organizer.
pub async fn answer_invitation(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
    status: ParticipationStatus,
) -> Result<(), CommandError> {
    let ev = parsed(svc, account, blob_id).await?;
    let (k, uid) = (
        key(svc, account).await?,
        ev["uid"].as_str().unwrap_or_default().to_owned(),
    );
    if let Some(mine) = with_db(svc.db(), move |s| s.event_by_uid(&k, &uid)).await? {
        return respond(
            svc,
            account,
            mine["id"].as_str().unwrap_or_default(),
            status,
        )
        .await;
    }
    let own = own_addresses(svc, account).await?;
    let patch = tern_calendar::rsvp_patch(&ev, &own, status).ok_or_else(|| {
        CommandError::new(ErrorKind::InvalidInput, "you aren't invited to this event")
    })?;
    // Import: the parsed event, minus server/iTIP fields, with my answer.
    let mut event = ev.clone();
    if let Some(o) = event.as_object_mut() {
        for f in [
            "id",
            "method",
            "baseEventId",
            "calendarIds",
            "isDraft",
            "isOrigin",
            "blobId",
        ] {
            o.remove(f);
        }
    }
    for (path, value) in patch {
        let parts: Vec<&str> = path.split('/').collect();
        event[parts[0]][parts[1]][parts[2]] = value;
    }
    let k = key(svc, account).await?;
    let cals = with_db(svc.db(), move |s| s.calendars(&k)).await?;
    let calendar = cals
        .iter()
        .find(|c| c["isDefault"] == true)
        .or_else(|| cals.first())
        .and_then(|c| c["id"].as_str())
        .ok_or_else(|| {
            CommandError::new(ErrorKind::InvalidInput, "there's no calendar to add it to")
        })?;
    event["calendarIds"] = json!({ calendar: true });
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().create_event(event, true).await?;
    svc.kick(account).await;
    Ok(())
}

// --- reminders -----------------------------------------------------------------------

/// A reminder to show now.
#[derive(Debug, Clone, PartialEq)]
pub struct Reminder {
    pub title: String,
    pub body: String,
}

/// Language of the desktop notifications (the UI translates itself; these
/// are built in Rust).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Lang {
    En,
    Nl,
}

impl Lang {
    /// The `language` setting: "en", "nl", or "system" (the environment's locale).
    pub fn resolve(pref: &str) -> Self {
        match pref {
            "nl" => Lang::Nl,
            "en" => Lang::En,
            _ => Self::from_locale(|k| std::env::var(k).ok()),
        }
    }

    /// POSIX precedence: LC_ALL, then LC_MESSAGES, then LANG. Dutch if it starts
    /// with "nl", otherwise English (also when nothing is set, as on Windows).
    fn from_locale(var: impl Fn(&str) -> Option<String>) -> Self {
        let locale = ["LC_ALL", "LC_MESSAGES", "LANG"]
            .into_iter()
            .find_map(|k| var(k).filter(|v| !v.is_empty()))
            .unwrap_or_default();
        if locale.to_ascii_lowercase().starts_with("nl") {
            Lang::Nl
        } else {
            Lang::En
        }
    }

    /// When the event starts, relative to now ("in 10 min").
    fn when(self, all_day: bool, minutes: i64) -> String {
        match (self, all_day, minutes) {
            (Lang::En, true, _) => "today".into(),
            (Lang::Nl, true, _) => "vandaag".into(),
            (Lang::En, false, m) if m > 0 => format!("in {m} min"),
            (Lang::Nl, false, m) if m > 0 => format!("over {m} min"),
            (Lang::En, false, 0) => "now".into(),
            (Lang::Nl, false, 0) => "nu".into(),
            (Lang::En, false, _) => "started".into(),
            (Lang::Nl, false, _) => "begonnen".into(),
        }
    }

    fn untitled(self) -> &'static str {
        match self {
            Lang::En => "(no title)",
            Lang::Nl => "(geen titel)",
        }
    }
}

/// Reminders due since the last check (at most `LOOKBACK` late), each once.
pub async fn due_reminders(svc: &AccountService, now: i64) -> Result<Vec<Reminder>, CommandError> {
    const LOOKBACK: i64 = 10 * 60;
    let lang = match crate::settings::get(svc).await {
        Ok(settings) => Lang::resolve(&settings.language),
        Err(_) => Lang::resolve("system"),
    };
    let mut out = Vec::new();
    for info in svc.account_infos().await? {
        if info.account.shared_from.is_some() {
            continue; // someone else's calendar: their reminders, not ours
        }
        let k = info.account.key.as_str().to_owned();
        let own = own_addresses(svc, &k).await?;
        let k2 = k.clone();
        let (events, calendars) =
            with_db(svc.db(), move |s| Ok((s.events(&k2)?, s.calendars(&k2)?))).await?;
        let mut due = Vec::new();
        for e in &events {
            let view = event_from_json(e);
            if my_status(&view, &own) == Some(ParticipationStatus::Declined) {
                continue;
            }
            let calendar = view
                .calendar_ids
                .first()
                .and_then(|c| calendars.iter().find(|x| x["id"] == c.as_str()));
            due.extend(tern_calendar::due_alerts(
                e,
                calendar,
                now - LOOKBACK,
                now + 1,
            ));
        }
        for d in due {
            let (k3, key, at) = (k.clone(), d.key.clone(), now);
            if !with_db(svc.db(), move |s| s.mark_alert_fired(&k3, &key, at)).await? {
                continue;
            }
            let o = &d.occurrence;
            // Rounded up: 9 min 55 s reads "in 10 min".
            let minutes = (o.start_utc - now + 59).div_euclid(60);
            let when = lang.when(o.all_day, minutes);
            let body = if o.location.is_empty() {
                when
            } else {
                format!("{when} · {}", o.location)
            };
            out.push(Reminder {
                title: if o.title.is_empty() {
                    lang.untitled().into()
                } else {
                    o.title.clone()
                },
                body,
            });
        }
    }
    let _ = with_db(svc.db(), move |s| s.prune_fired_alerts(now - 30 * 86_400)).await;
    Ok(out)
}

// --- tasks ----------------------------------------------------------------------

/// A task with the account it belongs to.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TaskRow {
    pub account: String,
    #[serde(flatten)]
    pub task: tern_calendar::Task,
}

/// Every account's tasks, from the cache (works offline).
pub async fn tasks(svc: &AccountService) -> Result<Vec<TaskRow>, CommandError> {
    let mut out = Vec::new();
    for info in svc.account_infos().await? {
        let k = info.account.key.as_str().to_owned();
        let k2 = k.clone();
        let events = with_db(svc.db(), move |s| s.events(&k2)).await?;
        out.extend(
            events
                .iter()
                .filter(|e| tern_calendar::is_task(e))
                .map(|e| TaskRow {
                    account: k.clone(),
                    task: tern_calendar::task_from_json(e),
                }),
        );
    }
    Ok(out)
}

/// Create (empty id) or change a task. Returns its id.
pub async fn save_task(
    svc: &AccountService,
    account: &str,
    task: tern_calendar::Task,
) -> Result<String, CommandError> {
    if task.title.trim().is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "give the task a name",
        ));
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    let k = key(svc, account).await?;
    let (id, cached) = if task.id.is_empty() {
        let calendar = if task.calendar_id.is_empty() {
            let k2 = k.clone();
            let cals = with_db(svc.db(), move |s| s.calendars(&k2)).await?;
            cals.iter()
                .find(|c| c["isDefault"] == true)
                .or_else(|| cals.first())
                .and_then(|c| c["id"].as_str().map(str::to_owned))
                .ok_or_else(|| {
                    CommandError::new(ErrorKind::InvalidInput, "there's no calendar for tasks")
                })?
        } else {
            task.calendar_id.clone()
        };
        let mut card = tern_calendar::card_for_new_task(&task, &calendar);
        let id = engine.server().create_event(card.clone(), false).await?;
        card["id"] = json!(id);
        (id, card)
    } else {
        let mut server = server_event(svc, account, &task.id).await?;
        let patch = tern_calendar::task_patch(&server, &task);
        if !patch.is_empty() {
            engine
                .server()
                .update_event(&task.id, patch.clone(), false)
                .await?;
        }
        for (k, v) in patch {
            server[k] = v;
        }
        (task.id.clone(), server)
    };
    let _ = with_db(svc.db(), move |s| s.put_event(&k, &cached)).await;
    svc.kick(account).await;
    Ok(id)
}

pub async fn delete_task(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<(), CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().destroy_event(id, false).await?;
    let (k, id) = (key(svc, account).await?, id.to_owned());
    let _ = with_db(svc.db(), move |s| s.drop_event(&k, &id)).await;
    svc.kick(account).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::Lang;

    #[test]
    fn reminder_wording() {
        assert_eq!(Lang::Nl.when(false, 10), "over 10 min");
        assert_eq!(Lang::Nl.when(false, 0), "nu");
        assert_eq!(Lang::Nl.when(false, -2), "begonnen");
        assert_eq!(Lang::Nl.when(true, 30), "vandaag");
        assert_eq!(Lang::Nl.untitled(), "(geen titel)");
        assert_eq!(Lang::En.when(false, 10), "in 10 min");
        assert_eq!(Lang::En.when(true, 0), "today");
    }

    #[test]
    fn language_setting() {
        assert_eq!(Lang::resolve("nl"), Lang::Nl);
        assert_eq!(Lang::resolve("en"), Lang::En);
        let env = |vars: &'static [(&'static str, &'static str)]| {
            move |k: &str| {
                vars.iter()
                    .find(|(name, _)| *name == k)
                    .map(|(_, v)| (*v).to_owned())
            }
        };
        assert_eq!(Lang::from_locale(env(&[("LANG", "nl_NL.UTF-8")])), Lang::Nl);
        assert_eq!(
            Lang::from_locale(env(&[("LANG", "nl_BE.UTF-8"), ("LC_ALL", "en_US.UTF-8")])),
            Lang::En
        );
        assert_eq!(
            Lang::from_locale(env(&[("LC_ALL", ""), ("LC_MESSAGES", "nl_NL")])),
            Lang::Nl
        );
        assert_eq!(Lang::from_locale(env(&[])), Lang::En);
    }
}
