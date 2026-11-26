use serde_json::json;

use super::*;

/// What Stalwart's CalendarEvent/parse returns for a recurring event.
fn parsed() -> Value {
    json!({
        "@type": "Event", "uid": "standup@test", "title": "Standup",
        "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam", "duration": "PT15M",
        "updated": "2026-01-01T00:00:00Z", "version": "2.0",
        "recurrenceRule": {"frequency": "daily", "count": 10},
        "iCalendar": {"name": "vevent"},
        "id": null, "baseEventId": null, "calendarIds": null, "isDraft": null, "isOrigin": null
    })
}

#[test]
fn parsed_events_are_made_ready_to_create() {
    let v = normalize_parsed(&parsed());
    assert_eq!(
        v,
        json!({
            "@type": "Event", "uid": "standup@test", "title": "Standup",
            "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam", "duration": "PT15M",
            "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "count": 10}]
        })
    );
    // No UID: one made from the content, the same every time.
    let a = normalize_parsed(&json!({"title": "x", "start": "2026-01-01T00:00:00"}));
    let b = normalize_parsed(&json!({"title": "x", "start": "2026-01-01T00:00:00"}));
    assert!(a["uid"].as_str().unwrap().starts_with("tern-"));
    assert_eq!(a["uid"], b["uid"]);
}

#[test]
fn replacing_an_event_sets_and_removes_content_only() {
    let server = json!({
        "id": "e1", "uid": "standup@test", "calendarIds": {"c": true}, "@type": "Event",
        "title": "Old", "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam",
        "duration": "PT15M", "recurrenceRule": {"frequency": "daily", "count": 10},
        "description": "gone", "created": "x", "updated": "y", "isOrigin": true,
        "useDefaultAlerts": false
    });
    let new = normalize_parsed(&parsed());
    let p = replace_patch(&server, &new);
    assert_eq!(p["title"], "Standup");
    assert_eq!(p["description"], Value::Null);
    assert_eq!(p["recurrenceRule"], Value::Null);
    assert!(p["recurrenceRules"].is_array());
    assert!(!p.contains_key("start") && !p.contains_key("calendarIds"));
    assert!(!p.contains_key("useDefaultAlerts") && !p.contains_key("updated"));
    // Same content (server additions ignored): nothing to do.
    let mut same = new.clone();
    same["id"] = json!("e1");
    same["updated"] = json!("2026-11-26T11:49:21Z");
    same["calendarIds"] = json!({"c": true});
    same["isOrigin"] = json!(false);
    assert!(replace_patch(&same, &new).is_empty());
}

fn ev(id: &str, uid: &str, cal: &str, title: &str) -> Value {
    json!({"id": id, "uid": uid, "calendarIds": {cal: true}, "@type": "Event", "title": title,
           "start": "2026-12-01T09:00:00", "duration": "PT1H"})
}

fn new(uid: &str, title: &str) -> Value {
    json!({"uid": uid, "@type": "Event", "title": title,
           "start": "2026-12-01T09:00:00", "duration": "PT1H"})
}

#[test]
fn import_updates_by_uid_anywhere_and_creates_the_rest() {
    let existing = [ev("1", "a", "home", "A"), ev("2", "b", "work", "B")];
    let parsed = [
        new("a", "A"),
        new("b", "B2"),
        new("c", "C"),
        new("c", "C again"),
    ];
    let plan = plan_import(&existing, &parsed, "home", PlanMode::Import);
    assert_eq!(plan.unchanged, 1);
    assert_eq!(plan.update.len(), 1);
    assert_eq!(plan.update[0].0, "2", "updated where it is");
    assert_eq!(plan.create.len(), 1);
    assert_eq!(plan.create[0]["calendarIds"], json!({"home": true}));
    assert_eq!(plan.skipped, 1);
    assert!(plan.destroy.is_empty());
}

#[test]
fn feed_refresh_replaces_changed_deletes_vanished_and_skips_foreign_uids() {
    let existing = [
        ev("1", "a", "feed", "A"),
        ev("2", "b", "feed", "B"),
        ev("3", "gone", "feed", "Gone"),
        ev("4", "mine", "home", "Mine"),
    ];
    let parsed = [
        new("a", "A"),
        new("b", "B changed"),
        new("n", "New"),
        new("mine", "Mine"),
    ];
    let plan = plan_import(&existing, &parsed, "feed", PlanMode::Feed);
    assert_eq!(plan.unchanged, 1);
    assert_eq!(plan.update.len(), 1);
    assert_eq!(plan.update[0].0, "2");
    assert_eq!(plan.create.len(), 1);
    assert_eq!(plan.create[0]["uid"], "n");
    assert_eq!(plan.skipped, 1, "the UID belongs to another calendar");
    assert_eq!(plan.destroy, ["3"]);
}

#[test]
fn feed_urls() {
    assert_eq!(
        feed_url(" webcal://example.com/cal.ics ").unwrap(),
        "https://example.com/cal.ics"
    );
    assert_eq!(
        feed_url("WEBCALS://Example.com/a?b=c").unwrap(),
        "https://Example.com/a?b=c"
    );
    assert_eq!(feed_url("https://x.org").unwrap(), "https://x.org");
    assert_eq!(
        feed_url("http://127.0.0.1:8080/f.ics").unwrap(),
        "http://127.0.0.1:8080/f.ics"
    );
    assert!(feed_url("http://example.com/f.ics").is_err());
    assert!(feed_url("ftp://example.com/f.ics").is_err());
    assert!(feed_url("https://user:pw@example.com/").is_err());
    assert!(feed_url("https:///nohost").is_err());
    assert!(feed_url("https://a b").is_err());
    assert!(feed_url("").is_err());
}

#[test]
fn subscription_descriptions() {
    let d = feed_description("https://example.com/h.ics");
    assert_eq!(d, "Subscribed calendar: https://example.com/h.ics");
    assert_eq!(
        subscription_url(Some(&d)).as_deref(),
        Some("https://example.com/h.ics")
    );
    assert_eq!(subscription_url(Some("My calendar")), None);
    assert_eq!(subscription_url(None), None);
    assert_eq!(subscription_url(Some("Subscribed calendar: ftp://x")), None);
}
