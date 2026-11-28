//! Morning briefing: at the time chosen in Settings › Notifications, one
//! notification with today's meetings, tasks due and unread mail from people
//! (all from the cache). Once a day; not when Tern starts more than three
//! hours after that time (an old briefing isn't news).

use tauri::{AppHandle, Manager};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::calendar::Lang;

const SETTING: &str = "briefing_last";
const LATE: i64 = 3 * 3600;

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// What the day holds.
#[derive(Debug, Default, Clone, PartialEq)]
pub struct Day {
    /// Meetings still to come today: (local "HH:MM", title), first first; all-day ones without time.
    pub meetings: Vec<(Option<String>, String)>,
    pub tasks_due: usize,
    pub overdue: usize,
    pub unread_people: u32,
}

/// The notification's title and body.
pub fn wording(day: &Day, lang: Lang) -> (String, String) {
    let title = match lang {
        Lang::En => "Good morning".to_owned(),
        Lang::Nl => "Goedemorgen".to_owned(),
    };
    let mut parts = Vec::new();
    let n = day.meetings.len();
    if n > 0 {
        let first = day
            .meetings
            .iter()
            .find_map(|(t, title)| t.as_ref().map(|t| format!("{t} {title}")));
        parts.push(match (lang, n, first) {
            (Lang::En, 1, Some(f)) => format!("1 meeting today: {f}"),
            (Lang::En, n, Some(f)) => format!("{n} meetings today, first at {f}"),
            (Lang::En, 1, None) => "1 event today".into(),
            (Lang::En, n, None) => format!("{n} events today"),
            (Lang::Nl, 1, Some(f)) => format!("1 afspraak vandaag: {f}"),
            (Lang::Nl, n, Some(f)) => format!("{n} afspraken vandaag, de eerste om {f}"),
            (Lang::Nl, 1, None) => "1 afspraak vandaag".into(),
            (Lang::Nl, n, None) => format!("{n} afspraken vandaag"),
        });
    }
    if day.tasks_due > 0 {
        parts.push(match (lang, day.tasks_due, day.overdue) {
            (Lang::En, 1, 0) => "1 task due".into(),
            (Lang::En, n, 0) => format!("{n} tasks due"),
            (Lang::En, n, o) => format!("{n} tasks due ({o} overdue)"),
            (Lang::Nl, 1, 0) => "1 taak te doen".into(),
            (Lang::Nl, n, 0) => format!("{n} taken te doen"),
            (Lang::Nl, n, o) => format!("{n} taken te doen ({o} te laat)"),
        });
    }
    if day.unread_people > 0 {
        parts.push(match (lang, day.unread_people) {
            (Lang::En, 1) => "1 unread message from people".into(),
            (Lang::En, n) => format!("{n} unread messages from people"),
            (Lang::Nl, 1) => "1 ongelezen bericht van mensen".into(),
            (Lang::Nl, n) => format!("{n} ongelezen berichten van mensen"),
        });
    }
    let body = if parts.is_empty() {
        match lang {
            Lang::En => "Nothing planned and nothing waiting. Enjoy the day.".into(),
            Lang::Nl => "Niets gepland en niets dat wacht. Geniet van de dag.".into(),
        }
    } else {
        parts.join(" · ")
    };
    (title, body)
}

async fn today(svc: &AccountService, now: i64) -> Option<Day> {
    // Local midnight and the next one (via the slot helper: "00:00" today).
    let midnight = tern_calendar::last_slot(&["00:00".into()], now)?;
    let end = tern_calendar::last_slot(&["00:00".into()], midnight + 30 * 3600)?;
    let (_, date) = tern_calendar::local_hm_date(now);
    let mut day = Day::default();
    let rows = crate::calendar::occurrences(svc, midnight, end)
        .await
        .ok()?;
    for r in rows {
        let o = &r.occurrence;
        if o.status == "cancelled"
            || o.end_utc <= now
            || r.my_status == Some(tern_calendar::ParticipationStatus::Declined)
        {
            continue;
        }
        let time = (!o.all_day).then(|| tern_calendar::local_hm_date(o.start_utc).0);
        day.meetings.push((time, o.title.clone()));
    }
    for t in crate::calendar::tasks(svc).await.ok()? {
        let Some(due) = t.task.due.as_deref().filter(|_| !t.task.done) else {
            continue;
        };
        let d = due.get(..10).unwrap_or(due);
        if d <= date.as_str() {
            day.tasks_due += 1;
            if d < date.as_str() {
                day.overdue += 1;
            }
        }
    }
    for info in svc.account_infos().await.ok()? {
        if info.account.shared_from.is_some() {
            continue;
        }
        let k = info.account.key.as_str().to_owned();
        let unread = with_db(svc.db(), move |s| {
            let Some(inbox) = s
                .mailboxes(&k)?
                .into_iter()
                .find(|m| m.role.as_deref() == Some("inbox"))
            else {
                return Ok(0);
            };
            Ok(s.category_counts(&k, &inbox.id, true)?.people.unread)
        })
        .await
        .unwrap_or(0);
        day.unread_people += unread;
    }
    Some(day)
}

pub fn run(app: AppHandle) {
    use tauri_plugin_notification::NotificationExt;
    tauri::async_runtime::spawn(async move {
        loop {
            tokio::time::sleep(std::time::Duration::from_secs(30)).await;
            let svc = app.state::<AccountService>();
            let Ok(settings) = with_db(svc.db(), |s| s.settings()).await else {
                continue;
            };
            if settings.briefing.is_empty() {
                continue;
            }
            let now = now();
            let Some(slot) =
                tern_calendar::last_slot(std::slice::from_ref(&settings.briefing), now)
            else {
                continue;
            };
            let last: i64 = with_db(svc.db(), |s| s.raw_setting(SETTING))
                .await
                .ok()
                .flatten()
                .and_then(|v| v.parse().ok())
                .unwrap_or(0);
            if slot <= last {
                continue;
            }
            // Remembered first, so a failure doesn't repeat it every 30 s.
            let _ = with_db(svc.db(), move |s| {
                s.put_raw_setting(SETTING, &slot.to_string())
            })
            .await;
            if now - slot > LATE {
                continue;
            }
            let Some(day) = today(&svc, now).await else {
                continue;
            };
            let (title, body) = wording(&day, Lang::resolve(&settings.language));
            if let Err(e) =
                crate::notify::styled(app.notification().builder().title(title).body(body)).show()
            {
                eprintln!("morning briefing: {e}");
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn words() {
        let day = Day {
            meetings: vec![
                (None, "Holiday".into()),
                (Some("09:30".into()), "Standup".into()),
                (Some("15:00".into()), "Review".into()),
            ],
            tasks_due: 2,
            overdue: 1,
            unread_people: 4,
        };
        assert_eq!(
            wording(&day, Lang::En),
            (
                "Good morning".into(),
                "3 meetings today, first at 09:30 Standup · 2 tasks due (1 overdue) · 4 unread messages from people".into()
            )
        );
        assert_eq!(
            wording(&day, Lang::Nl).1,
            "3 afspraken vandaag, de eerste om 09:30 Standup · 2 taken te doen (1 te laat) · 4 ongelezen berichten van mensen"
        );
        assert_eq!(
            wording(&Day::default(), Lang::En).1,
            "Nothing planned and nothing waiting. Enjoy the day."
        );
    }
}
