use super::*;

fn server() -> Value {
    json!({
        "id": "ev1", "uid": "u1", "@type": "Event", "calendarIds": {"cal": true},
        "title": "Planning", "description": "Agenda", "start": "2026-12-03T14:00:00",
        "timeZone": "Europe/Amsterdam", "duration": "PT30M",
        "locations": {"loc": {"@type": "Location", "name": "Room 2", "coordinates": "geo:1,2"}},
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "weekly", "byDay": [{"@type": "NDay", "day": "th"}]}],
        "alerts": {"a1": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": "-PT15M"}}},
        "organizerCalendarAddress": "mailto:alice@tern.test",
        "participants": {
            "o": {"@type": "Participant", "name": "Alice", "calendarAddress": "mailto:alice@tern.test",
                  "roles": {"owner": true, "attendee": true}, "participationStatus": "accepted"},
            "p": {"@type": "Participant", "name": "Bob", "calendarAddress": "mailto:bob@tern.test",
                  "roles": {"attendee": true}, "participationStatus": "needs-action", "expectReply": true,
                  "x-other-app": "kept"}
        },
        "categories": {"work": true}
    })
}

#[test]
fn events_from_json() {
    let e = event_from_json(&server());
    assert_eq!(
        (e.title.as_str(), e.location.as_str(), e.duration_secs),
        ("Planning", "Room 2", 1800)
    );
    assert_eq!(e.calendar_ids, ["cal"]);
    assert_eq!(e.recurrence.as_ref().unwrap().by_day, ["th"]);
    assert!(!e.recurrence_custom);
    assert_eq!(
        e.alerts,
        [Alert {
            key: Some("a1".into()),
            minutes_before: 15
        }]
    );
    assert_eq!(e.organizer.as_deref(), Some("alice@tern.test"));
    assert_eq!(e.participants.len(), 2);
    assert_eq!(e.participants[0].role, Role::Owner, "organizer first");
    assert_eq!(e.participants[1].status, ParticipationStatus::NeedsAction);
    assert!(e.busy);

    let mut custom = server();
    custom["recurrenceRules"] =
        json!([{"frequency": "monthly", "byDay": [{"day": "fr", "nthOfPeriod": -1}]}]);
    assert!(event_from_json(&custom).recurrence_custom);
}

#[test]
fn unchanged_events_make_empty_patches() {
    assert!(event_patch(&server(), &event_from_json(&server())).is_empty());
}

#[test]
fn patches_carry_only_changes_and_keep_other_data() {
    let mut e = event_from_json(&server());
    e.title = "Planning (moved)".into();
    e.start = "2026-12-03T15:00:00".into();
    e.location = "Room 5".into();
    e.alerts = vec![Alert {
        key: None,
        minutes_before: 60,
    }];
    e.participants[1].role = Role::Optional;
    let p = event_patch(&server(), &e);
    let mut keys: Vec<&String> = p.keys().collect();
    keys.sort();
    assert_eq!(
        keys,
        [
            "alerts",
            "locations",
            "participants",
            "start",
            "title",
            "useDefaultAlerts"
        ]
    );
    assert_eq!(p["locations"]["loc"]["name"], "Room 5", "same key");
    assert_eq!(p["alerts"]["a1"]["trigger"]["offset"], "-PT1H");
    assert_eq!(p["participants"]["p"]["x-other-app"], "kept");
    assert_eq!(
        p["participants"]["p"]["roles"],
        json!({"attendee": true, "optional": true})
    );
    assert!(p.get("recurrenceRules").is_none());

    // A custom rule is never rewritten, even if the simple view differs.
    let mut custom = server();
    custom["recurrenceRules"] =
        json!([{"frequency": "monthly", "byDay": [{"day": "fr", "nthOfPeriod": -1}]}]);
    let mut c = event_from_json(&custom);
    c.recurrence = None;
    assert!(event_patch(&custom, &c).get("recurrenceRules").is_none());

    // Stop repeating; all day.
    let mut once = event_from_json(&server());
    once.recurrence = None;
    once.all_day = true;
    let p = event_patch(&server(), &once);
    assert_eq!(p["recurrenceRules"], Value::Null);
    assert_eq!(p["showWithoutTime"], true);
    assert_eq!(p["timeZone"], Value::Null, "all-day events float");
}

#[test]
fn new_events_with_and_without_attendees() {
    let mut e = Event {
        title: " Review ".into(),
        start: "2026-12-05T09:00:00".into(),
        time_zone: Some("Europe/Amsterdam".into()),
        duration_secs: 3600,
        busy: true,
        recurrence: Some(Recurrence {
            frequency: "weekly".into(),
            interval: 2,
            count: None,
            until: Some("2027-01-31".into()),
            by_day: vec!["sa".into()],
        }),
        alerts: vec![Alert {
            key: None,
            minutes_before: 10,
        }],
        ..Default::default()
    };
    let v = card_for_new_event(&e, "cal", Some("alice@tern.test"));
    assert_eq!(v["title"], "Review");
    assert_eq!(v["calendarIds"], json!({"cal": true}));
    assert_eq!(
        v["recurrenceRules"][0],
        json!({"@type": "RecurrenceRule", "frequency": "weekly", "interval": 2,
            "until": "2027-01-31T23:59:59", "byDay": [{"@type": "NDay", "day": "sa"}]})
    );
    assert!(
        v.get("participants").is_none(),
        "no attendees: no scheduling"
    );
    // Round trip.
    let back = event_from_json(&v);
    assert_eq!(back.recurrence, e.recurrence);
    assert_eq!(back.alerts[0].minutes_before, 10);

    e.participants = vec![Participant {
        key: None,
        name: "Bob".into(),
        email: "bob@tern.test".into(),
        role: Role::Required,
        status: ParticipationStatus::NeedsAction,
    }];
    let v = card_for_new_event(&e, "cal", Some("alice@tern.test"));
    assert_eq!(v["replyTo"], json!({"imip": "mailto:alice@tern.test"}));
    let ps = v["participants"].as_object().unwrap();
    assert_eq!(ps.len(), 2);
    assert_eq!(ps["p1"]["roles"]["owner"], true);
    assert_eq!(ps["p2"]["calendarAddress"], "mailto:bob@tern.test");
    assert_eq!(ps["p2"]["expectReply"], true);
}

#[test]
fn rsvp() {
    let p = rsvp_patch(
        &server(),
        &["BOB@tern.test".into()],
        ParticipationStatus::Accepted,
    )
    .unwrap();
    assert_eq!(p.len(), 1);
    assert_eq!(p["participants/p/participationStatus"], "accepted");
    assert!(
        rsvp_patch(
            &server(),
            &["carol@x".into()],
            ParticipationStatus::Declined
        )
        .is_none()
    );
}

#[test]
fn calendars() {
    let c = calendar_from_json(
        &json!({"id": "b", "name": "Work", "color": "#ff0000", "isDefault": true,
        "myRights": {"mayWriteAll": false}}),
    );
    assert_eq!(
        (
            c.name.as_str(),
            c.color.as_deref(),
            c.may_write,
            c.is_visible
        ),
        ("Work", Some("#ff0000"), false, true)
    );
    assert_eq!(c.subscription, None);
    // A subscription is read-only, whatever the rights.
    let feed = calendar_from_json(&json!({"id": "f", "name": "Holidays",
        "description": "Subscribed calendar: https://example.com/h.ics",
        "myRights": {"mayWriteAll": true}}));
    assert_eq!(
        feed.subscription.as_deref(),
        Some("https://example.com/h.ics")
    );
    assert!(!feed.may_write);
}

#[test]
fn video_calls() {
    // Added to an event without virtual locations: the whole map.
    let mut e = event_from_json(&server());
    assert_eq!(e.video_call, "");
    e.video_call = "https://meet.jit.si/TernBlueFox".into();
    let p = event_patch(&server(), &e);
    assert_eq!(p.len(), 1);
    assert_eq!(
        p["virtualLocations"]["v1"]["uri"],
        "https://meet.jit.si/TernBlueFox"
    );
    assert_eq!(p["virtualLocations"]["v1"]["features"]["video"], true);

    // Changed or removed: only that entry, a phone dial-in stays.
    let mut s = server();
    s["virtualLocations"] = json!({
        "tel": {"@type": "VirtualLocation", "uri": "tel:+3212345"},
        "vid": {"@type": "VirtualLocation", "uri": "https://meet.jit.si/Old", "features": {"video": true}}
    });
    let mut e = event_from_json(&s);
    assert_eq!(e.video_call, "https://meet.jit.si/Old");
    assert!(event_patch(&s, &e).is_empty());
    e.video_call = "https://meet.libreit.be/New".into();
    let p = event_patch(&s, &e);
    assert_eq!(
        p["virtualLocations/vid"]["uri"],
        "https://meet.libreit.be/New"
    );
    e.video_call = String::new();
    assert_eq!(event_patch(&s, &e)["virtualLocations/vid"], Value::Null);

    // Only a dial-in: a new entry beside it.
    s["virtualLocations"] = json!({"tel": {"@type": "VirtualLocation", "uri": "tel:+3212345"}});
    let mut e = event_from_json(&s);
    e.video_call = "https://meet.jit.si/X".into();
    assert_eq!(
        event_patch(&s, &e)["virtualLocations/tern-video"]["uri"],
        "https://meet.jit.si/X"
    );

    // Not https: never written.
    let mut e = event_from_json(&server());
    e.video_call = "javascript:alert(1)".into();
    assert!(event_patch(&server(), &e).is_empty());
    let card = card_for_new_event(&e, "cal", None);
    assert!(card.get("virtualLocations").is_none());
    e.video_call = "https://meet.jit.si/Y".into();
    let card = card_for_new_event(&e, "cal", None);
    assert_eq!(
        card["virtualLocations"]["v1"]["uri"],
        "https://meet.jit.si/Y"
    );
}
