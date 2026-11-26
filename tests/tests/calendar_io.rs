//! Calendar import / export / subscriptions / availability against the real
//! Stalwart. Runs as temporary users made through the admin API (imports
//! upload blobs, and Stalwart limits uploads per account per hour), removed
//! again at the end.

use std::io::{Read, Write};
use std::sync::{Arc, Mutex};

use serde_json::{Value, json};
use tern_calendar::{
    PlanMode, event_from_json, export_calendar, feed_description, feed_url, occurrences,
    subscription_url,
};
use tern_core::{Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient, JmapError};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn admin(calls: Value) -> Value {
    reqwest::Client::new()
        .post(format!("{}/jmap/", url()))
        .basic_auth("admin", Some("tern-admin-pw"))
        .json(&json!({"using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"], "methodCalls": calls}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap()
}

/// A temporary user on tern.test; removed when dropped... by `remove`.
struct User {
    admin_id: String,
    client: JmapClient,
}

async fn user(prefix: &str) -> User {
    let name = format!(
        "{prefix}{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis()
    );
    let password = format!("{name}-pw-123456");
    let r = admin(json!([["x:Domain/query", {}, "0"], ["x:Domain/get",
        {"#ids": {"resultOf": "0", "name": "x:Domain/query", "path": "/ids"}}, "1"]]))
    .await;
    let domain = r["methodResponses"][1][1]["list"]
        .as_array()
        .unwrap()
        .iter()
        .find(|d| d["name"] == "tern.test")
        .unwrap()["id"]
        .clone();
    let r = admin(json!([["x:Account/set", {"create": {"u": {
        "@type": "User", "name": name, "domainId": domain,
        "credentials": {"0": {"@type": "Password", "secret": password}},
        "roles": {"@type": "User"}, "permissions": {"@type": "Inherit"}}}}, "0"]]))
    .await;
    let admin_id = r["methodResponses"][0][1]["created"]["u"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("creating the user failed: {r}"))
        .to_owned();
    let client = JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: format!("{name}@tern.test"),
            password: Secret::new(&password),
        },
    )
    .await
    .unwrap();
    User { admin_id, client }
}

impl User {
    async fn remove(self) {
        admin(json!([["x:Account/set", {"destroy": [self.admin_id]}, "0"]])).await;
    }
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

async fn events(c: &JmapClient) -> Vec<Value> {
    c.all_events().await.unwrap().list
}

fn by_uid<'a>(list: &'a [Value], uid: &str) -> &'a Value {
    list.iter()
        .find(|e| e["uid"] == uid)
        .unwrap_or_else(|| panic!("no event {uid}"))
}

fn crlf(s: &str) -> Vec<u8> {
    s.lines()
        .map(|l| format!("{}\r\n", l.trim_start()))
        .collect::<String>()
        .into_bytes()
}

const FILE: &str = "BEGIN:VCALENDAR
    VERSION:2.0
    PRODID:-//Test//EN
    BEGIN:VEVENT
    UID:kings-day@io.test
    DTSTAMP:20260101T000000Z
    DTSTART;VALUE=DATE:20270427
    DTEND;VALUE=DATE:20270428
    SUMMARY:King's Day
    END:VEVENT
    BEGIN:VEVENT
    UID:standup@io.test
    DTSTAMP:20260101T000000Z
    DTSTART;TZID=Europe/Amsterdam:20261201T090000
    DTEND;TZID=Europe/Amsterdam:20261201T091500
    RRULE:FREQ=DAILY;COUNT=10
    EXDATE;TZID=Europe/Amsterdam:20261203T090000
    SUMMARY:Standup
    DESCRIPTION:Daily\\, short\\nsecond line
    LOCATION:Room 2
    ORGANIZER;CN=Boss:mailto:boss@example.com
    ATTENDEE;CN=Ann;PARTSTAT=ACCEPTED:mailto:ann@example.com
    BEGIN:VALARM
    ACTION:DISPLAY
    TRIGGER:-PT10M
    DESCRIPTION:Reminder
    END:VALARM
    END:VEVENT
    BEGIN:VEVENT
    UID:standup@io.test
    DTSTAMP:20260101T000000Z
    RECURRENCE-ID;TZID=Europe/Amsterdam:20261204T090000
    DTSTART;TZID=Europe/Amsterdam:20261204T100000
    DTEND;TZID=Europe/Amsterdam:20261204T101500
    SUMMARY:Standup (late)
    END:VEVENT
    BEGIN:VEVENT
    UID:utc@io.test
    DTSTAMP:20260101T000000Z
    DTSTART:20261210T150000Z
    DURATION:PT30M
    SUMMARY:UTC thing
    TRANSP:TRANSPARENT
    END:VEVENT
    END:VCALENDAR";

fn ts(s: &str) -> i64 {
    // "YYYY-MM-DDTHH:MM:SSZ" → unix seconds, via the calendar crate (UTC zone).
    tern_calendar::utc_of(s.trim_end_matches('Z'), Some("Etc/UTC")).unwrap()
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn import_creates_then_updates_by_uid_without_duplicates() {
    let u = user("calimport").await;
    let c = &u.client;
    let cal = default_calendar(c).await;

    let sum = tern_sync::import_ics(c, &[], crlf(FILE), &cal, PlanMode::Import)
        .await
        .unwrap();
    assert_eq!((sum.created, sum.updated, sum.failed), (3, 0, 0), "{sum:?}");
    let list = events(c).await;
    assert_eq!(list.len(), 3);
    let standup = by_uid(&list, "standup@io.test");
    assert_eq!(standup["calendarIds"][&cal], true);
    assert!(standup["recurrenceRules"].is_array(), "{standup}");
    assert!(standup["recurrenceRule"].is_null());
    // Expanded by Tern: 10 days, minus the excluded one; the 4th moved to 10:00.
    let occ = occurrences(
        standup,
        ts("2026-11-30T00:00:00Z"),
        ts("2026-12-31T00:00:00Z"),
    );
    assert_eq!(occ.len(), 9);
    assert!(
        occ.iter()
            .any(|o| o.start_utc == ts("2026-12-04T09:00:00Z"))
    );
    let view = event_from_json(standup);
    assert_eq!(view.location, "Room 2");
    assert_eq!(view.description, "Daily, short\nsecond line");
    assert_eq!(view.alerts[0].minutes_before, 10);
    assert_eq!(view.organizer.as_deref(), Some("boss@example.com"));

    // The same file again (even with an empty cache): nothing changes.
    let again = tern_sync::import_ics(c, &list, crlf(FILE), &cal, PlanMode::Import)
        .await
        .unwrap();
    assert_eq!(
        (again.created, again.updated, again.unchanged),
        (0, 0, 3),
        "{again:?}"
    );
    let blind = tern_sync::import_ics(c, &[], crlf(FILE), &cal, PlanMode::Import)
        .await
        .unwrap();
    assert_eq!(
        (blind.created, blind.failed, blind.unchanged),
        (0, 0, 3),
        "{blind:?}"
    );

    // A changed file updates in place (same ids).
    let changed = FILE.replace("SUMMARY:UTC thing", "SUMMARY:UTC thing (moved)");
    let sum = tern_sync::import_ics(c, &list, crlf(&changed), &cal, PlanMode::Import)
        .await
        .unwrap();
    assert_eq!(
        (sum.created, sum.updated, sum.unchanged),
        (0, 1, 2),
        "{sum:?}"
    );
    let after = events(c).await;
    assert_eq!(after.len(), 3);
    assert_eq!(by_uid(&after, "utc@io.test")["title"], "UTC thing (moved)");
    assert_eq!(
        by_uid(&after, "utc@io.test")["id"],
        by_uid(&list, "utc@io.test")["id"]
    );
    u.remove().await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn export_round_trips_through_the_servers_parser() {
    let u = user("calexport").await;
    let c = &u.client;
    let cal = default_calendar(c).await;
    let originals = [
        json!({"@type": "Event", "calendarIds": {&cal: true}, "uid": "series@io.test",
               "title": "Weekly; sync, with \"quotes\"", "description": "Line 1\nLine 2",
               "start": "2026-12-01T10:00:00", "timeZone": "America/New_York", "duration": "PT1H30M",
               "locations": {"l1": {"@type": "Location", "name": "Room, 1"}},
               "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "weekly", "until": "2027-03-31T23:59:59"}],
               "recurrenceOverrides": {
                   "2026-12-08T10:00:00": {"excluded": true},
                   "2026-12-15T10:00:00": {"start": "2026-12-15T11:00:00", "title": "Moved"}},
               "alerts": {"a1": {"@type": "Alert", "action": "display",
                                 "trigger": {"@type": "OffsetTrigger", "offset": "-PT15M"}}},
               "organizerCalendarAddress": "mailto:org@example.com",
               "participants": {
                   "o": {"@type": "Participant", "name": "Org", "calendarAddress": "mailto:org@example.com",
                         "roles": {"owner": true, "attendee": true}, "participationStatus": "accepted"},
                   "p": {"@type": "Participant", "name": "Pat", "calendarAddress": "mailto:pat@example.com",
                         "roles": {"attendee": true, "optional": true}, "participationStatus": "needs-action",
                         "expectReply": true}},
               "status": "tentative"}),
        json!({"@type": "Event", "calendarIds": {&cal: true}, "uid": "allday@io.test",
               "title": "Trip", "start": "2027-01-10T00:00:00", "showWithoutTime": true,
               "duration": "P3D", "freeBusyStatus": "free"}),
        json!({"@type": "Event", "calendarIds": {&cal: true}, "uid": "utc@io.test",
               "title": "Call", "start": "2026-12-20T15:00:00", "timeZone": "Etc/UTC",
               "duration": "PT30M"}),
    ];
    for o in &originals {
        c.create_event(o.clone(), false).await.unwrap();
    }
    let stored = events(c).await;
    let ics = export_calendar("Round trip", &stored, 1_800_000_000);
    let parsed = c.parse_ics(ics.into_bytes()).await.unwrap();
    assert_eq!(parsed.len(), 3, "{parsed:?}");
    for uid in ["series@io.test", "allday@io.test", "utc@io.test"] {
        let (a, b) = (
            event_from_json(by_uid(&stored, uid)),
            event_from_json(&tern_calendar::normalize_parsed(by_uid(&parsed, uid))),
        );
        assert_eq!(a.title, b.title, "{uid}");
        assert_eq!(a.description, b.description, "{uid}");
        assert_eq!(a.location, b.location, "{uid}");
        assert_eq!(a.start, b.start, "{uid}");
        assert_eq!(a.all_day, b.all_day, "{uid}");
        assert_eq!(a.duration_secs, b.duration_secs, "{uid}");
        assert_eq!(a.recurrence, b.recurrence, "{uid}");
        assert_eq!(a.alerts.len(), b.alerts.len(), "{uid}");
        assert_eq!(
            a.alerts.first().map(|x| x.minutes_before),
            b.alerts.first().map(|x| x.minutes_before)
        );
        assert_eq!(a.organizer, b.organizer, "{uid}");
        assert_eq!(a.status, b.status, "{uid}");
        assert_eq!(a.busy, b.busy, "{uid}");
        let emails = |e: &tern_calendar::Event| {
            let mut v: Vec<(String, String)> = e
                .participants
                .iter()
                .map(|p| (p.email.clone(), format!("{:?}", p.status)))
                .collect();
            v.sort();
            v
        };
        assert_eq!(emails(&a), emails(&b), "{uid}");
    }
    let series = by_uid(&parsed, "series@io.test");
    assert_eq!(series["timeZone"], "America/New_York");
    // The instances are the same on both sides (overrides included).
    let window = (ts("2026-11-01T00:00:00Z"), ts("2027-05-01T00:00:00Z"));
    let times = |v: &Value| {
        occurrences(v, window.0, window.1)
            .into_iter()
            .map(|o| (o.start_utc, o.end_utc, o.title))
            .collect::<Vec<_>>()
    };
    assert_eq!(
        times(by_uid(&stored, "series@io.test")),
        times(&tern_calendar::normalize_parsed(series))
    );
    assert_eq!(
        by_uid(&parsed, "utc@io.test")["start"],
        "2026-12-20T15:00:00"
    );
    u.remove().await;
}

/// A tiny HTTP server for one feed (whatever `body` holds at request time).
fn serve(body: Arc<Mutex<String>>) -> String {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let Ok(mut s) = stream else { continue };
            let mut buf = [0u8; 4096];
            let _ = s.read(&mut buf);
            let b = body.lock().unwrap().clone();
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Type: text/calendar\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{b}",
                b.len()
            );
        }
    });
    format!("webcal://127.0.0.1:{}/holidays.ics", addr.port()).replace("webcal://", "http://")
}

fn feed(events: &[(&str, &str, &str)]) -> String {
    let mut s = String::from("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Feed//EN\r\n");
    for (uid, date, title) in events {
        s.push_str(&format!(
            "BEGIN:VEVENT\r\nUID:{uid}\r\nDTSTAMP:20260101T000000Z\r\nDTSTART;VALUE=DATE:{date}\r\nSUMMARY:{title}\r\nEND:VEVENT\r\n"
        ));
    }
    s.push_str("END:VCALENDAR\r\n");
    s
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn subscriptions_refresh_by_uid_and_unsubscribe_removes_them() {
    let u = user("calfeed").await;
    let c = &u.client;
    let home = default_calendar(c).await;
    // An event of mine whose UID the feed will also use.
    c.create_event(
        json!({"@type": "Event", "calendarIds": {&home: true}, "uid": "mine@feed.test",
               "title": "Mine", "start": "2027-02-01T00:00:00", "showWithoutTime": true,
               "duration": "P1D"}),
        false,
    )
    .await
    .unwrap();

    let body = Arc::new(Mutex::new(feed(&[
        ("ny@feed.test", "20270101", "New Year"),
        ("kd@feed.test", "20270427", "King's Day"),
        ("lib@feed.test", "20270505", "Liberation Day"),
    ])));
    let url = feed_url(&serve(body.clone())).unwrap();
    let data = tern_jmap::fetch_feed(&url).await.unwrap();
    let cal = c
        .create_calendar("Holidays", Some("#16a34a"), Some(&feed_description(&url)))
        .await
        .unwrap();
    let listed = c.calendars().await.unwrap();
    let mine = listed.iter().find(|x| x["id"] == cal.as_str()).unwrap();
    assert_eq!(
        subscription_url(mine["description"].as_str()).as_deref(),
        Some(url.as_str())
    );
    let sum = tern_sync::import_ics(c, &events(c).await, data, &cal, PlanMode::Feed)
        .await
        .unwrap();
    assert_eq!((sum.created, sum.deleted), (3, 0), "{sum:?}");

    // The feed changes: one renamed, one gone, one new, one clashing with mine.
    *body.lock().unwrap() = feed(&[
        ("ny@feed.test", "20270101", "New Year's Day"),
        ("kd@feed.test", "20270427", "King's Day"),
        ("xmas@feed.test", "20271225", "Christmas"),
        ("mine@feed.test", "20270201", "Not mine"),
    ]);
    let data = tern_jmap::fetch_feed(&url).await.unwrap();
    let sum = tern_sync::import_ics(c, &events(c).await, data.clone(), &cal, PlanMode::Feed)
        .await
        .unwrap();
    assert_eq!(
        (
            sum.created,
            sum.updated,
            sum.unchanged,
            sum.deleted,
            sum.skipped
        ),
        (1, 1, 1, 1, 1),
        "{sum:?}"
    );
    let list = events(c).await;
    let in_feed: Vec<&str> = list
        .iter()
        .filter(|e| e["calendarIds"][&cal] == true)
        .map(|e| e["title"].as_str().unwrap())
        .collect();
    assert_eq!(in_feed.len(), 3, "{in_feed:?}");
    assert!(in_feed.contains(&"New Year's Day") && in_feed.contains(&"Christmas"));
    assert_eq!(
        by_uid(&list, "mine@feed.test")["title"],
        "Mine",
        "mine untouched"
    );
    // Refreshing the same feed again does nothing.
    let sum = tern_sync::import_ics(c, &list, data, &cal, PlanMode::Feed)
        .await
        .unwrap();
    assert_eq!(
        (sum.created, sum.updated, sum.deleted, sum.unchanged),
        (0, 0, 0, 3),
        "{sum:?}"
    );

    // Unsubscribe: the calendar goes with its events.
    c.destroy_calendar(&cal).await.unwrap();
    let left = events(c).await;
    assert_eq!(left.len(), 1);
    assert!(
        !c.calendars()
            .await
            .unwrap()
            .iter()
            .any(|x| x["id"] == cal.as_str())
    );
    u.remove().await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn availability_of_another_user_without_sharing() {
    let a = user("calfba").await;
    let b = user("calfbb").await;
    let cal = default_calendar(&b.client).await;
    b.client
        .create_event(
            json!({"@type": "Event", "calendarIds": {&cal: true}, "title": "Private dentist",
                   "start": "2026-12-02T10:00:00", "timeZone": "Europe/Amsterdam",
                   "duration": "PT2H"}),
            false,
        )
        .await
        .unwrap();
    b.client
        .create_event(
            json!({"@type": "Event", "calendarIds": {&cal: true}, "title": "Free time",
                   "start": "2026-12-02T15:00:00", "timeZone": "Europe/Amsterdam",
                   "duration": "PT1H", "freeBusyStatus": "free"}),
            false,
        )
        .await
        .unwrap();
    assert!(a.client.supports_availability());
    let list = a
        .client
        .availability(
            &b.client.own_principal_id(),
            "2026-12-02T00:00:00Z",
            "2026-12-03T00:00:00Z",
        )
        .await
        .unwrap();
    assert_eq!(list.len(), 1, "only the busy event: {list:?}");
    assert_eq!(list[0]["utcStart"], "2026-12-02T09:00:00Z");
    assert_eq!(list[0]["utcEnd"], "2026-12-02T11:00:00Z");
    assert!(list[0]["event"].is_null(), "no details for others");
    // Looking the principal up by address needs directory queries (off by default).
    match a.client.find_principal("someone@tern.test").await {
        Err(JmapError::Rejected(_)) | Ok(_) => {}
        Err(e) => panic!("{e}"),
    }
    a.remove().await;
    b.remove().await;
}
