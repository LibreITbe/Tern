//! "Someone shared something with you" and "someone changed an event in your
//! calendar" as notifications (tern_jmap::notices). Checked with the shared-account
//! rediscovery (every 2 minutes, and soon after start), per own connected account.
//! Seen ids are kept per device (setting row `notices_seen:<account>`); the first
//! check of an account only marks what's there (no backlog). Own changes are never
//! announced; do not disturb holds them back (they stay marked as seen).

use std::collections::HashSet;

use tauri::{AppHandle, Manager};
use tern_jmap::{EventChange, EventNotice, ShareNotice};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::calendar::Lang;

/// Ids remembered per account (the server keeps notifications for a while).
const MAX_SEEN: usize = 500;

fn setting_key(account: &str) -> String {
    format!("notices_seen:{account}")
}

fn who(by: &tern_jmap::Actor) -> String {
    if !by.name.is_empty() && !by.name.contains("admin") {
        by.name.clone()
    } else if !by.email.is_empty() && by.email.contains('@') {
        by.email.clone()
    } else {
        // Stalwart's admin ("Recovery admin account", email "admin") shares on
        // a user's behalf: say what happened, not who.
        String::new()
    }
}

/// Title and body of a share notification (None: nothing worth saying).
/// `owner`: the name of the account the object belongs to, when known (Stalwart
/// names its admin as the sharer of mail folders).
pub fn share_wording(n: &ShareNotice, owner: Option<&str>, lang: Lang) -> Option<(String, String)> {
    if n.could_read == n.can_read {
        return None; // rights changed, but not whether it can be seen
    }
    let what = match (lang, n.object_type.as_str()) {
        (Lang::En, "Mailbox") => "a mail folder",
        (Lang::En, "Calendar") => "a calendar",
        (Lang::En, "AddressBook") => "an address book",
        (Lang::En, "FileNode") => "a folder in Files",
        (Lang::En, _) => "something",
        (Lang::Nl, "Mailbox") => "een mailmap",
        (Lang::Nl, "Calendar") => "een agenda",
        (Lang::Nl, "AddressBook") => "een adresboek",
        (Lang::Nl, "FileNode") => "een map in Bestanden",
        (Lang::Nl, _) => "iets",
    };
    let what = if n.name.is_empty() {
        what.to_owned()
    } else {
        format!("“{}”", n.name)
    };
    let by = match who(&n.by) {
        by if by.is_empty() => owner.unwrap_or_default().to_owned(),
        by => by,
    };
    let title = match (lang, n.can_read) {
        (Lang::En, true) => "Shared with you",
        (Lang::En, false) => "No longer shared",
        (Lang::Nl, true) => "Met je gedeeld",
        (Lang::Nl, false) => "Niet meer gedeeld",
    };
    let body = match (lang, n.can_read, by.is_empty()) {
        (Lang::En, true, false) => format!("{by} shared {what} with you."),
        (Lang::En, true, true) => format!("You now have access to {what}."),
        (Lang::En, false, false) => format!("{by} stopped sharing {what} with you."),
        (Lang::En, false, true) => format!("You no longer have access to {what}."),
        (Lang::Nl, true, false) => format!("{by} heeft {what} met je gedeeld."),
        (Lang::Nl, true, true) => format!("Je hebt nu toegang tot {what}."),
        (Lang::Nl, false, false) => format!("{by} deelt {what} niet meer met je."),
        (Lang::Nl, false, true) => format!("Je hebt geen toegang meer tot {what}."),
    };
    Some((title.to_owned(), body))
}

/// Title and body of an event notification.
pub fn event_wording(n: &EventNotice, lang: Lang) -> (String, String) {
    let by = who(&n.by);
    let by = if by.is_empty() {
        match lang {
            Lang::En => "Someone".to_owned(),
            Lang::Nl => "Iemand".to_owned(),
        }
    } else {
        by
    };
    let title = if n.title.is_empty() {
        match lang {
            Lang::En => "an event".to_owned(),
            Lang::Nl => "een afspraak".to_owned(),
        }
    } else {
        format!("“{}”", n.title)
    };
    let when = n
        .start
        .as_deref()
        .and_then(|s| when_text(s, lang))
        .unwrap_or_default();
    let body = match (lang, n.change) {
        (Lang::En, EventChange::Created) => format!("{by} added {title}{when}."),
        (Lang::En, EventChange::Updated) => format!("{by} changed {title}{when}."),
        (Lang::En, EventChange::Destroyed) => format!("{by} removed {title}{when}."),
        (Lang::Nl, EventChange::Created) => format!("{by} heeft {title}{when} toegevoegd."),
        (Lang::Nl, EventChange::Updated) => format!("{by} heeft {title}{when} gewijzigd."),
        (Lang::Nl, EventChange::Destroyed) => format!("{by} heeft {title}{when} verwijderd."),
    };
    let head = match lang {
        Lang::En => "Calendar",
        Lang::Nl => "Agenda",
    };
    (head.to_owned(), body)
}

/// " (Dec 5, 11:00)" / " (5/12, 11:00)" for a JSCalendar local date-time
/// "YYYY-MM-DDTHH:MM:SS" (the event's own zone; good enough for a heads-up).
fn when_text(start: &str, lang: Lang) -> Option<String> {
    const MONTHS: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    let month: usize = start.get(5..7)?.parse().ok()?;
    let day: u32 = start.get(8..10)?.parse().ok()?;
    let time = start.get(11..16)?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) || start.get(10..11)? != "T" {
        return None;
    }
    Some(match lang {
        Lang::En => format!(" ({} {day}, {time})", MONTHS[month - 1]),
        Lang::Nl => format!(" ({day}/{month}, {time})"),
    })
}

/// Check every own connected account; announce what's new.
pub async fn check(app: &AppHandle) {
    let svc = app.state::<AccountService>();
    let Ok(accounts) = with_db(svc.db(), |s| s.accounts()).await else {
        return;
    };
    let Ok(settings) = with_db(svc.db(), |s| s.settings()).await else {
        return;
    };
    let lang = Lang::resolve(&settings.language);
    let quiet = settings.quiet_hours
        && tern_calendar::is_quiet(
            &settings.quiet_from,
            &settings.quiet_to,
            settings.quiet_weekends,
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_or(0, |d| d.as_secs() as i64),
        );
    for account in accounts.iter().filter(|a| a.shared_from.is_none()) {
        let key = account.key.as_str().to_owned();
        let Some(engine) = svc.engine(&key) else {
            continue;
        };
        let client = engine.server();
        let own = client.own_principal_id();
        let (shares, events) = futures_util::join!(client.share_notices(), client.event_notices());
        let (Ok(shares), Ok(events)) = (shares, events) else {
            continue; // offline or refused: try again next time
        };
        // Owners' names (shared accounts are named after their owner).
        let owners: std::collections::HashMap<String, String> =
            if shares.iter().any(|n| !n.owner_account.is_empty()) {
                client
                    .current_shared_accounts()
                    .await
                    .unwrap_or_default()
                    .into_iter()
                    .map(|a| (a.id, a.name))
                    .collect()
            } else {
                Default::default()
            };
        let k = setting_key(&key);
        let stored = with_db(svc.db(), move |s| s.raw_setting(&k))
            .await
            .ok()
            .flatten();
        let first = stored.is_none();
        let mut seen: Vec<String> = stored
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        let known: HashSet<String> = seen.iter().cloned().collect();

        let mut notes: Vec<(String, String)> = Vec::new();
        for n in shares.iter().filter(|n| !known.contains(&n.id)) {
            seen.push(n.id.clone());
            let owner = owners.get(&n.owner_account).map(String::as_str);
            if n.by.principal_id != own
                && let Some(w) = share_wording(n, owner, lang)
            {
                notes.push(w);
            }
        }
        for n in events.iter().filter(|n| !known.contains(&n.id)) {
            seen.push(n.id.clone());
            if n.by.principal_id != own {
                notes.push(event_wording(n, lang));
            }
        }
        if seen.len() == known.len() && !first {
            continue;
        }
        if seen.len() > MAX_SEEN {
            seen.drain(..seen.len() - MAX_SEEN);
        }
        let (k, value) = (
            setting_key(&key),
            serde_json::to_string(&seen).unwrap_or_default(),
        );
        let _ = with_db(svc.db(), move |s| s.put_raw_setting(&k, &value)).await;
        if first || quiet {
            continue;
        }
        show(app, &notes);
    }
}

fn show(app: &AppHandle, notes: &[(String, String)]) {
    use tauri_plugin_notification::NotificationExt;
    for (title, body) in notes.iter().take(5) {
        let _ = crate::notify::styled(app.notification().builder().title(title).body(body)).show();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tern_jmap::Actor;

    fn bob() -> Actor {
        Actor {
            name: "Bob de Vries".into(),
            email: "bob@tern.test".into(),
            principal_id: "c".into(),
        }
    }

    fn share(object_type: &str, name: &str, could: bool, can: bool, by: Actor) -> ShareNotice {
        ShareNotice {
            id: "x".into(),
            created: String::new(),
            by,
            object_type: object_type.into(),
            name: name.into(),
            owner_account: "d".into(),
            could_read: could,
            can_read: can,
        }
    }

    #[test]
    fn share_messages() {
        let n = share("Mailbox", "", false, true, bob());
        assert_eq!(
            share_wording(&n, None, Lang::En).unwrap(),
            (
                "Shared with you".into(),
                "Bob de Vries shared a mail folder with you.".into()
            )
        );
        let n = share("Calendar", "Team", true, false, bob());
        assert_eq!(
            share_wording(&n, None, Lang::Nl).unwrap().1,
            "Bob de Vries deelt “Team” niet meer met je."
        );
        // Stalwart's admin shared it: no name.
        let admin = Actor {
            name: "Recovery admin account".into(),
            email: "admin".into(),
            principal_id: "d333333".into(),
        };
        let n = share("Mailbox", "", false, true, admin);
        assert_eq!(
            share_wording(&n, None, Lang::En).unwrap().1,
            "You now have access to a mail folder."
        );
        // ...but the folder's owner is known from the session.
        assert_eq!(
            share_wording(&n, Some("support@tern.test"), Lang::En)
                .unwrap()
                .1,
            "support@tern.test shared a mail folder with you."
        );
        // Only the rights changed: nothing to say.
        assert!(share_wording(&share("Mailbox", "", true, true, bob()), None, Lang::En).is_none());
    }

    #[test]
    fn event_messages() {
        let n = EventNotice {
            id: "b".into(),
            created: String::new(),
            by: bob(),
            change: EventChange::Created,
            title: "Planning session".into(),
            start: Some("2026-12-05T11:00:00".into()),
        };
        assert_eq!(
            event_wording(&n, Lang::En).1,
            "Bob de Vries added “Planning session” (Dec 5, 11:00)."
        );
        let n = EventNotice {
            change: EventChange::Destroyed,
            title: String::new(),
            start: None,
            ..n
        };
        assert_eq!(
            event_wording(&n, Lang::Nl).1,
            "Bob de Vries heeft een afspraak verwijderd."
        );
    }
}
