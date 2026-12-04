//! Calendars against the real Stalwart: events through Tern's model,
//! recurrence expansion with overrides, and invitations between alice and
//! bob (RSVP included). Cleans up events and the scheduling mail.

use std::time::Duration;

use serde_json::{Value, json};
use tern_calendar::{
    Event, Participant, ParticipationStatus, Recurrence, Role, card_for_new_event, event_from_json,
    occurrences, rsvp_patch, utc_of,
};
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn connect(user: &str, password: &str) -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: user.into(),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap()
}

async fn alice() -> JmapClient {
    connect("alice@tern.test", "alice-test-pw").await
}

async fn bob() -> JmapClient {
    let pw = std::env::var("BOB_APP_PASSWORD")
        .expect("BOB_APP_PASSWORD not set; run via scripts/integration.sh");
    connect("bob@tern.test", &pw).await
}

fn unique(s: &str) -> String {
    format!(
        "{s} {}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    )
}

async fn default_calendar(c: &JmapClient) -> String {
    let cals = c.calendars().await.unwrap();
    cals.iter()
        .find(|x| x["isDefault"] == true)
        .unwrap_or(&cals[0])["id"]
        .as_str()
        .unwrap()
        .to_owned()
}

/// 14:00 (local wall time) a week from today, as a JSCalendar LocalDateTime.
fn week_ahead_at_14() -> String {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64;
    // Days since 1970-01-01 to a civil date (Howard Hinnant's algorithm).
    let z = secs.div_euclid(86_400) + 7 + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + i64::from(month <= 2);
    format!("{year:04}-{month:02}-{day:02}T14:00:00")
}

async fn event_titled(c: &JmapClient, title: &str) -> Option<Value> {
    for _ in 0..30 {
        if let Some(e) = c
            .all_events()
            .await
            .unwrap()
            .list
            .into_iter()
            .find(|e| e["title"] == title)
        {
            return Some(e);
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    None
}

async fn purge_mail(c: &JmapClient, subject: &str) {
    let account = c.account("x").jmap_account_id;
    c.raw_call(
        &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
        vec![
            ("Email/query", json!({"accountId": account, "filter": {"subject": subject}})),
            ("Email/set", json!({"accountId": account, "#destroy": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}})),
        ],
    )
    .await
    .unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn recurring_events_round_trip_and_expand() {
    let c = alice().await;
    assert!(c.supports_calendars());
    let cal = default_calendar(&c).await;
    let title = unique("Weekly sync");
    let new = Event {
        title: title.clone(),
        start: "2027-03-15T10:00:00".into(),
        time_zone: Some("Europe/Amsterdam".into()),
        duration_secs: 3600,
        busy: true,
        recurrence: Some(Recurrence {
            frequency: "weekly".into(),
            interval: 1,
            count: Some(4),
            until: None,
            by_day: vec![],
        }),
        ..Default::default()
    };
    let id = c
        .create_event(card_for_new_event(&new, &cal, None), false)
        .await
        .unwrap();
    let server = c
        .all_events()
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|e| e["id"] == id.as_str())
        .unwrap();
    let seen = event_from_json(&server);
    assert_eq!(seen.recurrence, new.recurrence);

    let from = utc_of("2027-03-01T00:00:00", Some("UTC")).unwrap();
    let to = utc_of("2027-05-01T00:00:00", Some("UTC")).unwrap();
    let got = occurrences(&server, from, to);
    assert_eq!(got.len(), 4);
    // Across the switch to summer time: still 10:00 in Amsterdam.
    assert_eq!(
        got[3].start_utc,
        utc_of("2027-04-05T08:00:00", Some("UTC")).unwrap()
    );

    // Skip one instance (an override), as "delete this occurrence" does.
    let mut patch = serde_json::Map::new();
    patch.insert(
        "recurrenceOverrides".into(),
        json!({ got[1].recurrence_id.clone().unwrap(): { "excluded": true } }),
    );
    c.update_event(&id, patch, false).await.unwrap();
    let server = c
        .all_events()
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|e| e["id"] == id.as_str())
        .unwrap();
    assert_eq!(occurrences(&server, from, to).len(), 3);

    c.destroy_event(&id, false).await.unwrap();
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn invitations_reach_bob_and_his_answer_comes_back() {
    let (a, b) = (alice().await, bob().await);
    let cal = default_calendar(&a).await;
    let title = unique("Budget review");
    let new = Event {
        title: title.clone(),
        // Stalwart sends no invitation for a meeting that has already started: always a week ahead.
        start: week_ahead_at_14(),
        time_zone: Some("Europe/Amsterdam".into()),
        duration_secs: 1800,
        busy: true,
        participants: vec![Participant {
            key: None,
            name: "Bob".into(),
            email: "bob@tern.test".into(),
            role: Role::Required,
            status: ParticipationStatus::NeedsAction,
        }],
        ..Default::default()
    };
    let id = a
        .create_event(
            card_for_new_event(&new, &cal, Some("alice@tern.test")),
            true,
        )
        .await
        .unwrap();

    // Bob: the event is in his calendar, and the invitation mail parses.
    let his = event_titled(&b, &title).await.expect("in bob's calendar");
    let view = event_from_json(&his);
    assert_eq!(view.organizer.as_deref(), Some("alice@tern.test"));
    let bob_account = b.account("x").jmap_account_id;
    let mut ics = None;
    for _ in 0..30 {
        let r = b
            .raw_call(
                &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                vec![
                    ("Email/query", json!({"accountId": bob_account, "filter": {"subject": title}})),
                    ("Email/get", json!({"accountId": bob_account, "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}, "properties": ["attachments"]})),
                ],
            )
            .await
            .unwrap();
        ics = r[1]["list"][0]["attachments"]
            .as_array()
            .and_then(|a| a.iter().find(|x| x["type"] == "text/calendar").cloned());
        if ics.is_some() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    let parsed = b
        .parse_events(ics.unwrap()["blobId"].as_str().unwrap())
        .await
        .unwrap();
    assert_eq!(parsed[0]["method"], "request");
    assert_eq!(parsed[0]["uid"], his["uid"]);

    // Bob accepts; alice sees it.
    let patch = rsvp_patch(
        &his,
        &["bob@tern.test".into()],
        ParticipationStatus::Accepted,
    )
    .unwrap();
    b.update_event(his["id"].as_str().unwrap(), patch, true)
        .await
        .unwrap();
    let mut accepted = false;
    for _ in 0..30 {
        let mine = a
            .all_events()
            .await
            .unwrap()
            .list
            .into_iter()
            .find(|e| e["id"] == id.as_str())
            .unwrap();
        if event_from_json(&mine)
            .participants
            .iter()
            .any(|p| p.email == "bob@tern.test" && p.status == ParticipationStatus::Accepted)
        {
            accepted = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    assert!(accepted, "alice sees bob's answer");

    // Clean up: cancel (removes bob's copy too) and the scheduling mail.
    a.destroy_event(&id, true).await.unwrap();
    tokio::time::sleep(Duration::from_millis(500)).await;
    if let Some(left) = event_titled(&b, &title).await {
        b.destroy_event(left["id"].as_str().unwrap(), false)
            .await
            .unwrap();
    }
    for subject in [&title] {
        purge_mail(&a, subject).await;
        purge_mail(&b, subject).await;
    }
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn tasks_live_in_the_calendar_and_can_be_completed() {
    let a = alice().await;
    let calendar = a.calendars().await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let task = tern_calendar::Task {
        title: "Water the plants".into(),
        due: Some("2026-12-01T09:00:00".into()),
        time_zone: Some("Europe/Amsterdam".into()),
        ..Default::default()
    };
    let id = a
        .create_event(tern_calendar::card_for_new_task(&task, &calendar), false)
        .await
        .unwrap();
    let all = a.all_events().await.unwrap().list;
    let server = all.iter().find(|e| e["id"] == id.as_str()).unwrap().clone();
    assert!(tern_calendar::is_task(&server));
    assert!(
        tern_calendar::occurrences(&server, 0, i64::MAX / 4).is_empty(),
        "not shown as an event"
    );
    let mut read = tern_calendar::task_from_json(&server);
    assert_eq!(
        (read.title.as_str(), read.due.as_deref(), read.done),
        ("Water the plants", Some("2026-12-01T09:00:00"), false)
    );

    read.done = true;
    a.update_event(&id, tern_calendar::task_patch(&server, &read), false)
        .await
        .unwrap();
    let after = a.all_events().await.unwrap().list;
    let after = after.iter().find(|e| e["id"] == id.as_str()).unwrap();
    assert!(tern_calendar::task_from_json(after).done);

    a.destroy_event(&id, false).await.unwrap();
}
