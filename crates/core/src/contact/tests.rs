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
