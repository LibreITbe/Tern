use serde_json::json;

use super::*;

/// Unfold and split into lines (for checking).
fn lines(ics: &str) -> Vec<String> {
    ics.replace("\r\n ", "")
        .split("\r\n")
        .filter(|l| !l.is_empty())
        .map(str::to_owned)
        .collect()
}

fn has(ics: &str, line: &str) -> bool {
    lines(ics).iter().any(|l| l == line)
}

fn series() -> Value {
    json!({
        "id": "e1", "uid": "standup@test", "@type": "Event", "calendarIds": {"c": true},
        "title": "Standup; daily, short", "description": "Line 1\nLine 2 \\ end",
        "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam", "duration": "PT15M",
        "locations": {"l": {"@type": "Location", "name": "Room 2"}},
        "virtualLocations": {"v": {"@type": "VirtualLocation", "name": "Video call",
            "uri": "https://meet.jit.si/TernStandup", "features": {"video": true, "audio": true}},
            "x": {"@type": "VirtualLocation", "uri": "javascript:alert(1)"}},
        "updated": "2026-11-20T10:00:00Z", "created": "2026-11-01T08:00:00Z",
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "until": "2026-12-20T23:59:59"}],
        "recurrenceOverrides": {
            "2026-12-03T09:00:00": {"excluded": true},
            "2026-12-04T09:00:00": {"start": "2026-12-04T10:00:00", "title": "Standup (late)"},
            "2026-12-25T09:00:00": {"title": "Extra"}
        },
        "alerts": {
            "a": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": "-PT10M"}},
            "b": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": "PT0S", "relativeTo": "end"}},
            "c": {"@type": "Alert", "trigger": {"@type": "AbsoluteTrigger", "when": "2026-11-30T08:00:00Z"}}
        },
        "organizerCalendarAddress": "mailto:boss@example.com",
        "participants": {
            "o": {"@type": "Participant", "name": "The Boss", "calendarAddress": "mailto:boss@example.com",
                  "roles": {"owner": true, "attendee": true}, "participationStatus": "accepted"},
            "p": {"@type": "Participant", "name": "Ann, A.", "calendarAddress": "mailto:ann@example.com",
                  "roles": {"attendee": true, "optional": true}, "participationStatus": "tentative",
                  "expectReply": true}
        },
        "status": "confirmed", "freeBusyStatus": "busy", "keywords": {"work": true}
    })
}

#[test]
fn escaping_and_folding() {
    assert_eq!(escape_text("a;b,c\\d\ne"), r"a\;b\,c\\d\ne");
    assert_eq!(param("Ann, A."), "\"Ann, A.\"");
    assert_eq!(param("Plain \"Q\""), "Plain Q");
    let mut out = String::new();
    let long = format!("SUMMARY:{}", "é".repeat(60));
    fold(&long, &mut out);
    for l in out.split("\r\n").filter(|l| !l.is_empty()) {
        assert!(l.len() <= 75, "{} octets", l.len());
        assert!(std::str::from_utf8(l.as_bytes()).is_ok());
    }
    assert_eq!(out.replace("\r\n ", "").trim_end(), long);
}

#[test]
fn exports_a_series_with_overrides_alerts_and_people() {
    let ics = export_calendar("Work, mine", &[series()], 1_800_000_000);
    assert!(ics.starts_with("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"));
    assert!(ics.ends_with("END:VCALENDAR\r\n"));
    assert!(has(&ics, "X-WR-CALNAME:Work\\, mine"));
    // The zone is defined, with its daylight-saving changes.
    assert!(has(&ics, "TZID:Europe/Amsterdam"));
    assert!(has(&ics, "BEGIN:DAYLIGHT"));
    assert!(has(&ics, "DTSTART:20261025T030000"), "{ics}");
    assert!(has(&ics, "TZOFFSETFROM:+0200"));
    assert!(has(&ics, "TZNAME:CET"));
    // The series.
    assert!(has(&ics, "UID:standup@test"));
    assert!(has(&ics, r"SUMMARY:Standup\; daily\, short"));
    assert!(has(&ics, "DESCRIPTION:Line 1\\nLine 2 \\\\ end"));
    assert!(has(&ics, "LOCATION:Room 2"));
    assert!(has(
        &ics,
        "CONFERENCE;VALUE=URI;FEATURE=AUDIO,VIDEO;LABEL=Video call:https://meet.jit.si/TernStandup"
    ));
    assert!(!ics.contains("javascript"));
    assert!(has(&ics, "DTSTART;TZID=Europe/Amsterdam:20261201T090000"));
    assert!(has(&ics, "DURATION:PT15M"));
    assert!(has(&ics, "DTSTAMP:20261120T100000Z"));
    // UNTIL in UTC (23:59:59 in Amsterdam = 22:59:59Z in winter).
    assert!(
        has(&ics, "RRULE:FREQ=DAILY;UNTIL=20261220T225959Z"),
        "{ics}"
    );
    assert!(has(&ics, "EXDATE;TZID=Europe/Amsterdam:20261203T090000"));
    // An override outside the rule is an extra date; one inside isn't.
    assert!(has(&ics, "RDATE;TZID=Europe/Amsterdam:20261225T090000"));
    assert!(!has(&ics, "RDATE;TZID=Europe/Amsterdam:20261204T090000"));
    assert!(has(
        &ics,
        "RECURRENCE-ID;TZID=Europe/Amsterdam:20261204T090000"
    ));
    assert!(has(&ics, "DTSTART;TZID=Europe/Amsterdam:20261204T100000"));
    assert!(has(&ics, "SUMMARY:Standup (late)"));
    assert_eq!(
        lines(&ics).iter().filter(|l| *l == "BEGIN:VEVENT").count(),
        3
    );
    // Alerts.
    assert!(has(&ics, "TRIGGER:-PT10M"));
    assert!(has(&ics, "TRIGGER;RELATED=END:PT0S"));
    assert!(has(&ics, "TRIGGER;VALUE=DATE-TIME:20261130T080000Z"));
    // People.
    assert!(has(&ics, "ORGANIZER;CN=The Boss:mailto:boss@example.com"));
    assert!(has(
        &ics,
        "ATTENDEE;CN=The Boss;ROLE=CHAIR;PARTSTAT=ACCEPTED:mailto:boss@example.com"
    ));
    assert!(has(
        &ics,
        "ATTENDEE;CN=\"Ann, A.\";ROLE=OPT-PARTICIPANT;PARTSTAT=TENTATIVE;RSVP=TRUE:mailto:ann@example.com"
    ));
    assert!(has(&ics, "STATUS:CONFIRMED"));
    assert!(has(&ics, "TRANSP:OPAQUE"));
    assert!(has(&ics, "CATEGORIES:work"));
}

#[test]
fn exports_all_day_utc_floating_and_tasks() {
    let events = [
        json!({"id": "a", "uid": "day@t", "@type": "Event", "title": "Holiday",
               "start": "2027-04-27T00:00:00", "showWithoutTime": true, "duration": "P2D",
               "freeBusyStatus": "free",
               "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "yearly", "until": "2030-04-27T00:00:00"}]}),
        json!({"id": "b", "uid": "utc@t", "@type": "Event", "title": "UTC",
               "start": "2026-12-10T15:00:00", "timeZone": "Etc/UTC", "duration": "PT30M",
               // Stalwart's single-rule form.
               "recurrenceRule": {"frequency": "weekly", "count": 2}}),
        json!({"id": "c", "uid": "float@t", "@type": "Event", "title": "Floating",
               "start": "2026-12-11T08:00:00", "duration": "PT1H"}),
        json!({"id": "d", "@type": "Task", "title": "Do it", "due": "2026-12-12T17:00:00",
               "timeZone": "Europe/Amsterdam", "progress": "completed"}),
    ];
    let ics = export_calendar("x", &events, 1_800_000_000);
    assert!(has(&ics, "DTSTART;VALUE=DATE:20270427"));
    assert!(has(&ics, "DTEND;VALUE=DATE:20270429"));
    assert!(has(&ics, "RRULE:FREQ=YEARLY;UNTIL=20300427"));
    assert!(has(&ics, "TRANSP:TRANSPARENT"));
    assert!(has(&ics, "DTSTART:20261210T150000Z"));
    assert!(has(&ics, "RRULE:FREQ=WEEKLY;COUNT=2"));
    assert!(has(&ics, "DTSTART:20261211T080000"));
    assert!(has(&ics, "BEGIN:VTODO"));
    assert!(has(&ics, "UID:d@tern"), "a stand-in UID");
    assert!(has(&ics, "DUE;TZID=Europe/Amsterdam:20261212T170000"));
    assert!(has(&ics, "STATUS:COMPLETED"));
    // Only zones in use get a VTIMEZONE (UTC needs none).
    assert_eq!(
        lines(&ics)
            .iter()
            .filter(|l| l.starts_with("TZID:"))
            .count(),
        1
    );
    // Stamped with "now" when there's no `updated`.
    assert!(has(&ics, "DTSTAMP:20270115T080000Z"));
}

#[test]
fn zones_without_daylight_saving() {
    let ev = json!({"id": "a", "uid": "t@t", "@type": "Event", "title": "Tokyo",
                    "start": "2026-12-10T15:00:00", "timeZone": "Asia/Tokyo", "duration": "PT1H"});
    let ics = export_calendar("x", &[ev], 1_800_000_000);
    assert!(has(&ics, "TZOFFSETTO:+0900"));
    assert!(!has(&ics, "BEGIN:DAYLIGHT"));
}

#[test]
fn sniffing_and_counting() {
    assert!(looks_like_icalendar(
        b"\xEF\xBB\xBFBEGIN:VCALENDAR\r\nVERSION:2.0"
    ));
    assert!(looks_like_icalendar(b"  begin:vcalendar\n"));
    assert!(!looks_like_icalendar(b"<html><body>BEGIN:VCALENDAR"));
    assert!(!looks_like_icalendar(b""));
    let ics = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:a\r\n END\r\nEND:VEVENT\r\n\
               BEGIN:VEVENT\r\nUID:aEND\r\nRECURRENCE-ID:20260101T000000\r\nEND:VEVENT\r\n\
               BEGIN:VEVENT\r\nUID:b\r\nEND:VEVENT\r\nBEGIN:VTODO\r\nSUMMARY:no uid\r\nEND:VTODO\r\n\
               END:VCALENDAR\r\n";
    // "a" + folded "END" = "aEND" (one series with an override), "b", and the task.
    assert_eq!(count_events(ics.as_bytes()), 3);
}

#[test]
fn calendar_names() {
    let ics = b"BEGIN:VCALENDAR\r\nX-WR-CALNAME:Dutch \\, holidays\r\n  2027\r\nEND:VCALENDAR\r\n";
    assert_eq!(calendar_name(ics).as_deref(), Some("Dutch , holidays 2027"));
    assert_eq!(calendar_name(b"BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n"), None);
    let round = export_calendar("Mine; yes", &[], 0);
    assert_eq!(
        calendar_name(round.as_bytes()).as_deref(),
        Some("Mine; yes")
    );
}
