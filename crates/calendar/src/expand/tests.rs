use super::*;
use serde_json::json;

fn ts(s: &str) -> i64 {
    DateTime::parse_from_rfc3339(s).unwrap().timestamp()
}

fn starts(list: &[Occurrence]) -> Vec<String> {
    list.iter()
        .map(|o| {
            DateTime::<Utc>::from_timestamp(o.start_utc, 0)
                .unwrap()
                .format("%m-%dT%H:%MZ")
                .to_string()
        })
        .collect()
}

#[test]
fn a_single_event_in_a_time_zone() {
    let e = json!({"id": "e1", "title": "Lunch", "start": "2026-12-01T12:30:00",
                   "timeZone": "Europe/Amsterdam", "duration": "PT1H"});
    let got = occurrences(&e, ts("2026-12-01T00:00:00Z"), ts("2026-12-02T00:00:00Z"));
    assert_eq!(got.len(), 1);
    assert_eq!(got[0].start_utc, ts("2026-12-01T11:30:00Z"));
    assert_eq!(got[0].end_utc, ts("2026-12-01T12:30:00Z"));
    assert!(!got[0].recurring && got[0].recurrence_id.is_none());
    assert!(occurrences(&e, ts("2026-12-02T00:00:00Z"), ts("2026-12-03T00:00:00Z")).is_empty());
    // Overlapping the window start counts.
    assert_eq!(
        occurrences(&e, ts("2026-12-01T12:00:00Z"), ts("2026-12-01T13:00:00Z")).len(),
        1
    );
}

#[test]
fn weekly_across_the_switch_to_summer_time_keeps_local_time() {
    let e = json!({"id": "e1", "title": "Sync", "start": "2027-03-15T10:00:00", "timeZone": "Europe/Amsterdam",
                   "duration": "PT1H", "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "weekly", "count": 4}]});
    let got = occurrences(&e, ts("2027-03-01T00:00:00Z"), ts("2027-05-01T00:00:00Z"));
    assert_eq!(
        starts(&got),
        [
            "03-15T09:00Z",
            "03-22T09:00Z",
            "03-29T08:00Z",
            "04-05T08:00Z"
        ]
    );
    assert_eq!(got[2].recurrence_id.as_deref(), Some("2027-03-29T10:00:00"));
    assert!(
        got.iter()
            .all(|o| o.recurring && o.end_utc - o.start_utc == 3600)
    );
    // Only what's in the window.
    let mid = occurrences(&e, ts("2027-03-20T00:00:00Z"), ts("2027-03-30T00:00:00Z"));
    assert_eq!(starts(&mid), ["03-22T09:00Z", "03-29T08:00Z"]);
}

#[test]
fn overrides_exclude_move_change_and_add_instances() {
    let e = json!({"id": "e1", "title": "Standup", "start": "2026-12-07T09:00:00", "timeZone": "UTC",
        "duration": "PT15M",
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "count": 5}],
        "recurrenceOverrides": {
            "2026-12-08T09:00:00": {"excluded": true},
            "2026-12-09T09:00:00": {"start": "2026-12-09T11:00:00", "title": "Standup (late)"},
            "2026-12-10T09:00:00": {"locations/l1/name": "Room 9", "duration": "PT30M"},
            "2026-12-20T09:00:00": {}
        },
        "locations": {"l1": {"name": "Room 1"}}});
    let got = occurrences(&e, ts("2026-12-01T00:00:00Z"), ts("2027-01-01T00:00:00Z"));
    assert_eq!(
        starts(&got),
        [
            "12-07T09:00Z",
            "12-09T11:00Z",
            "12-10T09:00Z",
            "12-11T09:00Z",
            "12-20T09:00Z"
        ]
    );
    assert_eq!(got[1].title, "Standup (late)");
    assert_eq!(
        got[1].recurrence_id.as_deref(),
        Some("2026-12-09T09:00:00"),
        "keeps its original id"
    );
    assert_eq!(
        (got[2].location.as_str(), got[2].end_utc - got[2].start_utc),
        ("Room 9", 1800)
    );
    assert_eq!(got[3].location, "Room 1");
}

#[test]
fn all_day_events_are_dates() {
    let e = json!({"id": "e1", "title": "Holiday", "start": "2026-12-24T00:00:00",
                   "showWithoutTime": true, "duration": "P2D"});
    let got = occurrences(&e, ts("2026-12-20T00:00:00Z"), ts("2026-12-31T00:00:00Z"));
    assert_eq!(got.len(), 1);
    assert!(got[0].all_day);
    assert_eq!(
        (got[0].start_date.as_deref(), got[0].end_date.as_deref()),
        (Some("2026-12-24"), Some("2026-12-26"))
    );
    // No duration: one day.
    let one = json!({"id": "e2", "start": "2026-12-24T00:00:00", "showWithoutTime": true});
    assert_eq!(
        occurrences(&one, ts("2026-12-20T00:00:00Z"), ts("2026-12-31T00:00:00Z"))[0]
            .end_date
            .as_deref(),
        Some("2026-12-25")
    );
}

#[test]
fn until_interval_and_monthly_last_friday() {
    let e = json!({"id": "e1", "start": "2026-01-01T08:00:00", "timeZone": "UTC", "duration": "PT1H",
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "interval": 2, "until": "2026-01-07T23:59:59"}]});
    assert_eq!(
        starts(&occurrences(
            &e,
            ts("2026-01-01T00:00:00Z"),
            ts("2026-02-01T00:00:00Z")
        )),
        [
            "01-01T08:00Z",
            "01-03T08:00Z",
            "01-05T08:00Z",
            "01-07T08:00Z"
        ]
    );
    let last_friday = json!({"id": "e2", "start": "2026-01-30T16:00:00", "timeZone": "UTC", "duration": "PT1H",
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "monthly",
            "byDay": [{"@type": "NDay", "day": "fr", "nthOfPeriod": -1}]}]});
    assert_eq!(
        starts(&occurrences(
            &last_friday,
            ts("2026-01-01T00:00:00Z"),
            ts("2026-04-01T00:00:00Z")
        )),
        ["01-30T16:00Z", "02-27T16:00Z", "03-27T16:00Z"]
    );
}

#[test]
fn open_ended_rules_are_bounded_by_the_window() {
    let e = json!({"id": "e1", "start": "2020-01-01T08:00:00", "timeZone": "UTC", "duration": "PT1H",
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily"}]});
    let got = occurrences(&e, ts("2026-06-01T00:00:00Z"), ts("2026-06-08T00:00:00Z"));
    assert_eq!(got.len(), 7);
    assert_eq!(
        utc_of("2026-06-01T10:00:00", Some("Europe/Amsterdam")),
        Some(ts("2026-06-01T08:00:00Z"))
    );
    assert_eq!(
        offset_at("Europe/Amsterdam", ts("2026-01-01T00:00:00Z")),
        Some(3600)
    );
}

#[test]
fn stalwarts_single_recurrence_rule_is_expanded() {
    // What Stalwart stores for events from iCalendar (CalDAV, parse).
    let e = json!({"id": "e1", "title": "From CalDAV", "start": "2026-12-01T10:00:00",
                   "timeZone": "Etc/UTC", "duration": "PT1H",
                   "recurrenceRule": {"frequency": "weekly", "count": 3}});
    let got = occurrences(&e, ts("2026-11-01T00:00:00Z"), ts("2027-01-01T00:00:00Z"));
    assert_eq!(
        starts(&got),
        ["12-01T10:00Z", "12-08T10:00Z", "12-15T10:00Z"]
    );
    assert!(got[0].recurring);
    let view = crate::event_from_json(&e);
    assert_eq!(view.recurrence.as_ref().unwrap().frequency, "weekly");
    // Editing the repeat replaces the single rule with the list.
    let mut edited = view.clone();
    edited.recurrence.as_mut().unwrap().count = Some(5);
    let p = crate::event_patch(&e, &edited);
    assert_eq!(p["recurrenceRule"], Value::Null);
    assert_eq!(p["recurrenceRules"][0]["count"], 5);
}
