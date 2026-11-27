use super::*;

/// The card Stalwart returned in our experiments (photo already a blob).
fn carol() -> Value {
    json!({
        "@type": "Card", "version": "1.0", "kind": "individual", "id": "b",
        "uid": "urn:uuid:1",
        "addressBookIds": {"b": true},
        "name": {"full": "Carol Jones", "isOrdered": true, "components": [
            {"kind": "title", "value": "Dr."},
            {"kind": "given", "value": "Carol"}, {"kind": "surname", "value": "Jones"}]},
        "emails": {
            "e1": {"address": "carol@example.com", "contexts": {"work": true}},
            "e2": {"address": "carol.home@example.org", "contexts": {"private": true}, "pref": 1}},
        "phones": {"p1": {"number": "+31 6 1234 5678", "features": {"mobile": true, "text": true}}},
        "organizations": {"o1": {"name": "Example BV", "units": [{"name": "R&D"}]}},
        "notes": {"n1": {"note": "Met at FOSDEM"}},
        "media": {"m1": {"kind": "photo", "blobId": "blob1", "mediaType": "image/png"},
                  "logo": {"kind": "logo", "uri": "https://example.com/l.png"}},
        "nicknames": {"k1": {"name": "CJ"}}
    })
}

#[test]
fn cards_become_contacts() {
    let c = contact_from_card(&carol());
    assert_eq!(c.id, "b");
    assert_eq!(c.address_book_ids, ["b"]);
    assert_eq!(c.display_name, "Carol Jones");
    assert_eq!((c.given.as_str(), c.surname.as_str()), ("Carol", "Jones"));
    // Preferred address first.
    assert_eq!(
        c.addresses(),
        ["carol.home@example.org", "carol@example.com"]
    );
    assert_eq!(c.emails[0].label, Label::Home);
    assert_eq!(c.emails[1].label, Label::Work);
    assert_eq!(c.phones[0].label, Label::Mobile);
    assert_eq!(c.organization, "Example BV");
    assert_eq!(c.note, "Met at FOSDEM");
    let photo = c.photo.unwrap();
    assert_eq!(
        (photo.key.as_str(), photo.blob_id.as_deref()),
        ("m1", Some("blob1"))
    );
}

#[test]
fn names_fall_back_sensibly() {
    let only_mail = json!({"id": "x", "emails": {"a": {"address": "x@y.z"}}});
    assert_eq!(contact_from_card(&only_mail).display_name, "x@y.z");
    let org = json!({"id": "x", "organizations": {"a": {"name": "ACME"}}});
    assert_eq!(contact_from_card(&org).display_name, "ACME");
    let full_only = json!({"id": "x", "name": {"full": "Prince"}});
    let c = contact_from_card(&full_only);
    assert_eq!(c.display_name, "Prince");
    assert_eq!(c.sort_name(), "prince");
}

#[test]
fn unchanged_contacts_make_empty_patches() {
    let c = contact_from_card(&carol());
    assert!(patch_for(&carol(), &c).is_empty());
}

#[test]
fn edits_patch_only_what_changed_and_keep_other_fields() {
    let mut c = contact_from_card(&carol());
    c.emails[1].value = "carol@new.example".into(); // the work address (key e1)
    c.phones[0].label = Label::Work;
    c.note = "  ".into();
    let p = patch_for(&carol(), &c);
    assert_eq!(p.keys().collect::<Vec<_>>(), ["emails", "notes", "phones"]);
    // Keys kept; the preferred (first) entry stays marked.
    assert_eq!(p["emails"]["e2"]["pref"], 1);
    assert_eq!(p["emails"]["e1"]["address"], "carol@new.example");
    assert_eq!(p["emails"]["e1"]["contexts"], json!({"work": true}));
    // The phone keeps its other features, loses "mobile", gains the work context.
    assert_eq!(p["phones"]["p1"]["features"], json!({"text": true}));
    assert_eq!(p["phones"]["p1"]["contexts"], json!({"work": true}));
    assert_eq!(p["notes"], Value::Null, "emptied note is removed");
}

#[test]
fn new_entries_get_free_keys_and_removed_ones_go() {
    let mut c = contact_from_card(&carol());
    c.emails.remove(0);
    c.emails.push(ContactEntry {
        key: None,
        value: " new@example.com ".into(),
        label: Label::Other,
    });
    c.organization = "Other Corp".into();
    let p = patch_for(&carol(), &c);
    let emails = p["emails"].as_object().unwrap();
    assert_eq!(emails.len(), 2);
    assert!(emails.get("e2").is_none(), "removed");
    assert_eq!(emails["e3"]["address"], "new@example.com", "e1/e2 taken");
    // Organization keeps its key and units.
    assert_eq!(p["organizations"]["o1"]["name"], "Other Corp");
    assert_eq!(p["organizations"]["o1"]["units"][0]["name"], "R&D");
}

#[test]
fn name_and_photo_changes() {
    let mut c = contact_from_card(&carol());
    c.surname = "Smith".into();
    c.new_photo = Some("data:image/jpeg;base64,AAAA".into());
    let p = patch_for(&carol(), &c);
    assert_eq!(p["name"]["full"], "Carol Smith");
    assert_eq!(p["media/m1"], Value::Null, "old photo removed");
    assert_eq!(p["media/p1"]["mediaType"], "image/jpeg");
    assert!(p.get("media/logo").is_none(), "the logo stays");

    c.new_photo = Some(String::new());
    let p = patch_for(&carol(), &c);
    assert_eq!(p["media/m1"], Value::Null);
    assert!(p.keys().all(|k| k != "media/p1"));

    // A card without media gets the whole map.
    let mut bare = contact_from_card(&json!({"id": "x"}));
    bare.new_photo = Some("data:image/png;base64,AA".into());
    let p = patch_for(&json!({"id": "x"}), &bare);
    assert_eq!(p["media"]["p1"]["kind"], "photo");
}

#[test]
fn new_cards() {
    let c = Contact {
        given: " Dave ".into(),
        emails: vec![
            ContactEntry {
                key: None,
                value: "dave@example.com".into(),
                label: Label::Work,
            },
            ContactEntry {
                key: None,
                value: "".into(),
                label: Label::Home,
            },
        ],
        phones: vec![ContactEntry {
            key: None,
            value: "123".into(),
            label: Label::Mobile,
        }],
        ..Default::default()
    };
    let card = card_for_new(&c, "book1");
    assert_eq!(card["addressBookIds"], json!({"book1": true}));
    assert_eq!(card["name"]["full"], "Dave");
    assert_eq!(
        card["emails"],
        json!({"e1": {"address": "dave@example.com", "contexts": {"work": true}}})
    );
    assert_eq!(card["phones"]["p1"]["features"], json!({"mobile": true}));
    assert!(card.get("notes").is_none() && card.get("media").is_none());
    // Round trip.
    let back = contact_from_card(&card);
    assert_eq!(back.display_name, "Dave");
    assert_eq!(back.emails[0].label, Label::Work);
}

#[test]
fn address_books() {
    let b = address_book_from_json(&json!({"id": "b", "name": "Personal", "isDefault": true,
        "sortOrder": 2, "myRights": {"mayWrite": false}}));
    assert_eq!(
        b,
        AddressBook {
            id: "b".into(),
            name: "Personal".into(),
            is_default: true,
            sort_order: 2,
            may_write: false
        }
    );
}

// --- groups ---------------------------------------------------------------------

fn team() -> Value {
    json!({"@type": "Card", "version": "1.0", "kind": "group", "id": "g", "uid": "urn:uuid:g",
        "addressBookIds": {"b": true},
        "name": {"full": "Team", "x-other": 1},
        "members": {"urn:uuid:1": true, "urn:uuid:2": true},
        "keywords": {"keep": true}})
}

#[test]
fn group_cards_become_groups() {
    let g = contact_from_card(&team());
    assert!(g.is_group);
    assert_eq!(g.display_name, "Team");
    assert_eq!(g.uid, "urn:uuid:g");
    assert_eq!(g.members, ["urn:uuid:1", "urn:uuid:2"]);
    let c = contact_from_card(&carol());
    assert!(!c.is_group);
    assert_eq!(c.uid, "urn:uuid:1");
}

#[test]
fn group_edits_patch_only_names_and_changed_members() {
    let mut g = contact_from_card(&team());
    g.display_name = " Team 2 ".into();
    g.members.retain(|m| m != "urn:uuid:1");
    g.members.push("urn:uuid:3".into());
    let patch = patch_for(&team(), &g);
    assert_eq!(
        Value::Object(patch),
        json!({"name/full": "Team 2", "members/urn:uuid:1": null, "members/urn:uuid:3": true})
    );
    // Unchanged: nothing to send (order doesn't matter).
    let mut same = contact_from_card(&team());
    same.members.reverse();
    assert!(patch_for(&team(), &same).is_empty());
}

#[test]
fn a_group_without_members_gets_the_whole_map() {
    let mut card = team();
    card.as_object_mut().unwrap().remove("members");
    let mut g = contact_from_card(&card);
    g.members = vec!["urn:uuid:9".into()];
    assert_eq!(
        Value::Object(patch_for(&card, &g)),
        json!({"members": {"urn:uuid:9": true}})
    );
    // Uids that can't be a patch path also get the whole map.
    let mut g = contact_from_card(&team());
    g.members.push("odd/uid".into());
    let patch = patch_for(&team(), &g);
    assert_eq!(patch["members"]["odd/uid"], json!(true));
    assert_eq!(patch["members"]["urn:uuid:1"], json!(true));
}

#[test]
fn new_groups_are_group_cards() {
    let g = Contact {
        display_name: "Book club".into(),
        is_group: true,
        uid: "urn:uuid:new".into(),
        members: vec!["urn:uuid:1".into()],
        ..Default::default()
    };
    let card = card_for_new(&g, "b");
    assert_eq!(card["kind"], "group");
    assert_eq!(card["uid"], "urn:uuid:new");
    assert_eq!(card["name"], json!({"full": "Book club"}));
    assert_eq!(card["members"], json!({"urn:uuid:1": true}));
    assert!(card.get("emails").is_none());
    assert_eq!(g.cleaned().display_name, "Book club");
}

#[test]
fn new_uids_look_like_uuids_and_differ() {
    let a = new_uid();
    let b = new_uid();
    assert_ne!(a, b);
    assert!(a.starts_with("urn:uuid:"));
    let hex = &a["urn:uuid:".len()..];
    assert_eq!(hex.len(), 36);
    assert_eq!(&hex[14..15], "4");
}

// --- import -----------------------------------------------------------------------

#[test]
fn imported_vcard3_preferences_become_pref() {
    // What Stalwart's ContactCard/parse made of a vCard 3.0 EMAIL;TYPE=INTERNET,WORK,PREF.
    let mut card = json!({"id": "x", "emails": {
        "k1": {"address": "a@b.c", "contexts": {"internet": true, "work": true, "pref": true}},
        "k2": {"address": "d@e.f", "contexts": {"internet": true}}}});
    normalize_imported(&mut card);
    assert_eq!(
        card,
        json!({"emails": {
            "k1": {"address": "a@b.c", "contexts": {"work": true}, "pref": 1},
            "k2": {"address": "d@e.f"}}})
    );
}

#[test]
fn merging_adds_what_is_new_and_removes_nothing() {
    let existing = carol();
    let imported = json!({"@type": "Card", "uid": "other",
        "name": {"full": "Carol Jones-Smith"},
        "emails": {"e1": {"address": "CAROL@example.com"}, "k2": {"address": "new@example.com", "pref": 1}},
        "phones": {"p1": {"number": "+31612345678"}},
        "anniversaries": {"k1": {"kind": "birth", "date": {"year": 1980}}},
        "media": {"k1": {"kind": "photo", "uri": "data:image/png;base64,AA"}},
        "keywords": {"vip": true}});
    let patch = Value::Object(merge_patch(&existing, &imported));
    assert_eq!(
        patch,
        json!({
            "name": {"full": "Carol Jones-Smith"},
            "emails/k2": {"address": "new@example.com"},
            "anniversaries": {"k1": {"kind": "birth", "date": {"year": 1980}}},
            "keywords": {"vip": true}
        })
    );
    // A clashing key gets a new one.
    let imported = json!({"notes": {"n1": {"note": "Second note"}}});
    assert_eq!(
        Value::Object(merge_patch(&existing, &imported)),
        json!({"notes/n1-2": {"note": "Second note"}})
    );
}

#[test]
fn birthdays_read_and_patch() {
    assert_eq!(parse_birthday("1990-05-12"), Some((Some(1990), 5, 12)));
    assert_eq!(parse_birthday("--02-29"), Some((None, 2, 29)));
    assert_eq!(parse_birthday("2023-02-29"), None);
    assert_eq!(parse_birthday("2024-02-29"), Some((Some(2024), 2, 29)));
    assert_eq!(parse_birthday("1990-13-01"), None);
    let card = json!({"id": "c1", "anniversaries": {
        "w": {"@type": "Anniversary", "kind": "wedding", "date": {"@type": "PartialDate", "year": 2010, "month": 6, "day": 1}},
        "x": {"@type": "Anniversary", "kind": "birth", "date": {"@type": "PartialDate", "month": 3, "day": 7}}}});
    let mut c = contact_from_card(&card);
    assert_eq!(c.birthday, "--03-07");
    c.birthday = "1985-03-07".into();
    let patch = patch_for(&card, &c);
    assert_eq!(patch["anniversaries/x"]["date"]["year"], 1985);
    assert_eq!(patch.len(), 1);
    c.birthday = String::new();
    assert_eq!(patch_for(&card, &c)["anniversaries/x"], Value::Null);
    // No anniversaries yet: the whole map; Timestamp dates are read too.
    let plain = json!({"id": "c2"});
    let mut d = contact_from_card(&plain);
    d.birthday = "2001-12-24".into();
    assert_eq!(
        patch_for(&plain, &d)["anniversaries"]["b1"]["date"]["month"],
        12
    );
    let ts = json!({"anniversaries": {"b": {"kind": "birth", "date": {"@type": "Timestamp", "utc": "1970-01-02T00:00:00Z"}}}});
    assert_eq!(contact_from_card(&ts).birthday, "1970-01-02");
}

#[test]
fn titles_read_and_patch() {
    let card = json!({"id": "c1", "titles": {
        "r": {"@type": "Title", "kind": "role", "name": "Project lead"},
        "j": {"@type": "Title", "kind": "title", "name": "Engineer"}}});
    let mut c = contact_from_card(&card);
    assert_eq!(c.title, "Engineer");
    c.title = "Senior engineer".into();
    let patch = patch_for(&card, &c);
    assert_eq!(patch.len(), 1);
    assert_eq!(patch["titles/j/name"], "Senior engineer");
    c.title = String::new();
    assert_eq!(patch_for(&card, &c)["titles/j"], Value::Null);
    // Only a role: a new title beside it; nothing at all: the whole map.
    let role = json!({"id": "c2", "titles": {"t1": {"kind": "role", "name": "Chair"}}});
    let mut d = contact_from_card(&role);
    assert_eq!(d.title, "");
    d.title = "CEO".into();
    assert_eq!(patch_for(&role, &d)["titles/t2"]["name"], "CEO");
    let plain = json!({"id": "c3"});
    let mut e = contact_from_card(&plain);
    e.title = "CEO".into();
    assert_eq!(patch_for(&plain, &e)["titles"]["t1"]["kind"], "title");
    assert_eq!(card_for_new(&e, "ab")["titles"]["t1"]["name"], "CEO");
}
