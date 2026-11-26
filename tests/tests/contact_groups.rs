//! Contact groups and vCard import / export against the real Stalwart.
//! Each test runs as a temporary user made through the admin API (alice's
//! cards belong to the demo, and Stalwart limits uploads per account per
//! hour), removed again at the end.

use serde_json::{Value, json};
use tern_core::{
    Contact, ContactEntry, Label, Secret, ServerUrl, card_for_new, cards_to_vcard,
    contact_from_card, merge_patch, new_uid, normalize_imported, patch_for,
};
use tern_jmap::{CardSet, Credentials, JmapClient};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

/// Stalwart's management API (admin account from docker-compose).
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

/// A temporary user on tern.test: (admin id, client).
async fn temp_user(prefix: &str) -> (String, JmapClient) {
    let name = format!(
        "{prefix}{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis()
    );
    let password = "groups-test-pw-1";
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
    let id = r["methodResponses"][0][1]["created"]["u"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("creating the user failed: {r}"))
        .to_owned();
    let client = JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: format!("{name}@tern.test"),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap();
    (id, client)
}

async fn remove_user(id: &str) {
    admin(json!([["x:Account/set", {"destroy": [id]}, "0"]])).await;
}

async fn default_book(c: &JmapClient) -> String {
    let books = c.address_books().await.unwrap();
    books
        .iter()
        .find(|b| b.is_default)
        .or(books.first())
        .unwrap()
        .id
        .clone()
}

fn person(given: &str, email: &str) -> Contact {
    Contact {
        given: given.into(),
        surname: "Tester".into(),
        uid: new_uid(),
        emails: vec![ContactEntry {
            key: None,
            value: email.into(),
            label: Label::Work,
        }],
        ..Default::default()
    }
}

async fn create(c: &JmapClient, cards: Vec<(String, Value)>) -> Vec<Value> {
    let r = c
        .set_cards(&CardSet {
            create: cards.clone(),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed.is_empty(), "{:?}", r.failed);
    cards.iter().map(|(k, _)| r.created[k].clone()).collect()
}

async fn card(c: &JmapClient, id: &str) -> Value {
    c.all_cards()
        .await
        .unwrap()
        .list
        .into_iter()
        .find(|x| x["id"] == id)
        .unwrap_or_else(|| panic!("card {id} is gone"))
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn groups_keep_members_by_uid() {
    let (user, c) = temp_user("groups").await;
    let book = default_book(&c).await;
    let ann = person("Ann", "ann@example.com");
    let bob = person("Bob", "bob@example.com");
    let cat = person("Cat", "cat@example.com");
    let group = Contact {
        display_name: "Book club".into(),
        is_group: true,
        uid: new_uid(),
        members: vec![ann.uid.clone(), bob.uid.clone()],
        ..Default::default()
    };
    let created = create(
        &c,
        vec![
            ("a".into(), card_for_new(&ann, &book)),
            ("b".into(), card_for_new(&bob, &book)),
            ("c".into(), card_for_new(&cat, &book)),
            ("g".into(), card_for_new(&group, &book)),
        ],
    )
    .await;
    // Our uids are kept (so members can be named before the server has them).
    assert_eq!(created[0]["uid"], ann.uid.as_str());
    let gid = created[3]["id"].as_str().unwrap().to_owned();

    let server = card(&c, &gid).await;
    assert_eq!(server["kind"], "group");
    let g = contact_from_card(&server);
    assert!(g.is_group);
    assert_eq!(g.display_name, "Book club");
    let mut expected = vec![ann.uid.clone(), bob.uid.clone()];
    expected.sort();
    assert_eq!(g.members, expected);

    // Rename, drop Bob, add Cat: a patch of only those keys.
    let mut edit = g.clone();
    edit.display_name = "Reading club".into();
    edit.members.retain(|m| m != &bob.uid);
    edit.members.push(cat.uid.clone());
    let patch = patch_for(&server, &edit);
    assert!(patch.contains_key(&format!("members/{}", cat.uid)));
    let r = c
        .set_cards(&CardSet {
            update: vec![(gid.clone(), patch)],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed.is_empty(), "{:?}", r.failed);
    let after = contact_from_card(&card(&c, &gid).await);
    assert_eq!(after.display_name, "Reading club");
    let mut expected = vec![ann.uid.clone(), cat.uid.clone()];
    expected.sort();
    assert_eq!(after.members, expected);

    // An empty group (no members map yet) gets its first member.
    let empty = Contact {
        display_name: "Empty".into(),
        is_group: true,
        uid: new_uid(),
        ..Default::default()
    };
    let e = create(&c, vec![("e".into(), card_for_new(&empty, &book))]).await;
    let eid = e[0]["id"].as_str().unwrap().to_owned();
    let mut server_empty = card(&c, &eid).await;
    server_empty.as_object_mut().unwrap().remove("members");
    let mut add = contact_from_card(&server_empty);
    add.members.push(ann.uid.clone());
    let r = c
        .set_cards(&CardSet {
            update: vec![(eid.clone(), patch_for(&server_empty, &add))],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed.is_empty(), "{:?}", r.failed);
    assert_eq!(
        contact_from_card(&card(&c, &eid).await).members,
        std::slice::from_ref(&ann.uid)
    );

    remove_user(&user).await;
}

const VCARDS: &str = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Dora Day\r\nN:Day;Dora;;;\r\n\
EMAIL;TYPE=INTERNET,WORK,PREF:dora@example.com\r\nEMAIL;TYPE=HOME:dora@home.example\r\n\
TEL;TYPE=CELL:+31 6 1111\r\nORG:Acme;Sales\r\nTITLE:Chief\r\nNOTE:Line one\\nLine two\\, comma\r\n\
BDAY:1980-02-03\r\nUID:dora-1\r\nEND:VCARD\r\n\
BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Erik\r\nEMAIL:erik@example.com\r\nUID:urn:uuid:erik-1\r\nEND:VCARD\r\n\
BEGIN:VCARD\r\nVERSION:4.0\r\nKIND:group\r\nFN:Friends\r\nMEMBER:dora-1\r\nMEMBER:urn:uuid:erik-1\r\nEND:VCARD\r\n";

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn vcards_import_through_parse_and_merge() {
    let (user, c) = temp_user("vcfimport").await;
    assert!(c.supports_contacts_parse());
    let book = default_book(&c).await;
    let mut cards = c.parse_vcards(VCARDS.as_bytes().to_vec()).await.unwrap();
    assert_eq!(cards.len(), 3);
    for card in &mut cards {
        normalize_imported(card);
    }
    // vCard 3.0 TYPE=PREF / INTERNET became pref: 1 / nothing.
    let dora = &cards[0];
    let first = dora["emails"]
        .as_object()
        .unwrap()
        .values()
        .find(|e| e["address"] == "dora@example.com")
        .unwrap();
    assert_eq!(first["pref"], 1);
    assert_eq!(first["contexts"], json!({"work": true}));
    assert_eq!(cards[2]["kind"], "group");

    let to_create = cards
        .iter()
        .enumerate()
        .map(|(i, card)| {
            let mut card = card.clone();
            card["addressBookIds"] = json!({ book.as_str(): true });
            (format!("i{i}"), card)
        })
        .collect();
    let created = create(&c, to_create).await;
    let dora_id = created[0]["id"].as_str().unwrap().to_owned();
    let server = card(&c, &dora_id).await;
    let view = contact_from_card(&server);
    assert_eq!(view.display_name, "Dora Day");
    assert_eq!(view.addresses()[0], "dora@example.com", "preferred first");
    assert_eq!(view.emails[0].label, Label::Work);
    assert_eq!(view.phones[0].label, Label::Mobile);
    assert_eq!(view.organization, "Acme");
    assert_eq!(view.note, "Line one\nLine two, comma");
    assert_eq!(server["anniversaries"].as_object().unwrap().len(), 1);
    let group = contact_from_card(&card(&c, created[2]["id"].as_str().unwrap()).await);
    assert_eq!(group.members, ["dora-1", "urn:uuid:erik-1"]);

    // The same uid twice in one address book is refused ("import anyway"
    // drops the uid for that reason).
    let mut again = cards[1].clone();
    again["addressBookIds"] = json!({ book.as_str(): true });
    let r = c
        .set_cards(&CardSet {
            create: vec![("x".into(), again)],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed["x"].contains("UID"), "{:?}", r.failed);

    // Merge: a newer card with another address and a nickname.
    let newer = c
        .parse_vcards(
            b"BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Dora Day\r\nEMAIL:dora@example.com\r\n\
EMAIL:dora@new.example\r\nNICKNAME:Do\r\nEND:VCARD\r\n"
                .to_vec(),
        )
        .await
        .unwrap();
    let patch = merge_patch(&server, &newer[0]);
    let r = c
        .set_cards(&CardSet {
            update: vec![(dora_id.clone(), patch)],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed.is_empty(), "{:?}", r.failed);
    let merged = card(&c, &dora_id).await;
    let mut addresses = contact_from_card(&merged).addresses();
    addresses.sort();
    assert_eq!(
        addresses,
        ["dora@example.com", "dora@home.example", "dora@new.example"]
    );
    assert!(merged["nicknames"].is_object());
    assert_eq!(merged["organizations"], server["organizations"], "kept");

    remove_user(&user).await;
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn exported_vcards_parse_back_the_same() {
    let (user, c) = temp_user("vcfexport").await;
    let book = default_book(&c).await;
    // A 1×1 PNG: Stalwart turns the data: URI into a blob.
    let png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";
    let rich = json!({
        "@type": "Card", "version": "1.0", "kind": "individual",
        "uid": "urn:uuid:rich-1", "addressBookIds": { book.as_str(): true },
        "name": {"full": "Dr. Fay O'Neil-Smith", "components": [
            {"kind": "title", "value": "Dr."}, {"kind": "given", "value": "Fay"},
            {"kind": "surname", "value": "O'Neil-Smith; Jr"}]},
        "nicknames": {"n": {"name": "Fifi"}},
        "emails": {"w": {"address": "fay@work.example", "contexts": {"work": true}},
                   "h": {"address": "fay@home.example", "contexts": {"private": true}, "pref": 1}},
        "phones": {"m": {"number": "+31 6 2222", "features": {"mobile": true}},
                   "w": {"number": "+31 20 333", "contexts": {"work": true}, "features": {"voice": true}}},
        "organizations": {"o": {"name": "Big, Corp; Ltd", "units": [{"name": "R&D"}]}},
        "titles": {"t": {"name": "Head of things", "kind": "title"}},
        "addresses": {"a": {"contexts": {"private": true}, "components": [
            {"kind": "name", "value": "Long Street"}, {"kind": "number", "value": "12"},
            {"kind": "locality", "value": "Amsterdam"}, {"kind": "postcode", "value": "1011 AB"},
            {"kind": "country", "value": "Netherlands"}]}},
        "anniversaries": {"b": {"kind": "birth", "date": {"@type": "PartialDate", "year": 1975, "month": 12, "day": 24}}},
        "notes": {"n": {"note": "Line one\nLine two, with; punctuation \\ and a very long sentence that has to be folded because it is longer than seventy-five octets — ünïcödé too."}},
        "keywords": {"friends": true},
        "media": {"p": {"kind": "photo", "uri": png}},
    });
    let group_uid = "urn:uuid:group-1";
    let group = json!({"@type": "Card", "version": "1.0", "kind": "group", "uid": group_uid,
        "addressBookIds": { book.as_str(): true }, "name": {"full": "Team, A"},
        "members": {"urn:uuid:rich-1": true}});
    let created = create(&c, vec![("r".into(), rich), ("g".into(), group)]).await;
    let server = card(&c, created[0]["id"].as_str().unwrap()).await;
    assert!(
        server["media"]["p"]["blobId"].is_string(),
        "photo became a blob"
    );
    let server_group = card(&c, created[1]["id"].as_str().unwrap()).await;

    let photo = {
        let blob = server["media"]["p"]["blobId"].as_str().unwrap();
        let bytes = c.download(blob).await.unwrap();
        use base64::Engine;
        format!(
            "data:image/png;base64,{}",
            base64::engine::general_purpose::STANDARD.encode(bytes)
        )
    };
    let text = cards_to_vcard(&[(server.clone(), Some(photo)), (server_group, None)]);
    for line in text.split("\r\n") {
        assert!(line.len() <= 75, "folded: {line}");
    }
    let back = c.parse_vcards(text.into_bytes()).await.unwrap();
    assert_eq!(back.len(), 2);
    let (a, b) = (contact_from_card(&server), contact_from_card(&back[0]));
    assert_eq!(b.display_name, a.display_name);
    assert_eq!(
        (b.given.as_str(), b.surname.as_str()),
        ("Fay", "O'Neil-Smith; Jr")
    );
    assert_eq!(b.addresses(), a.addresses());
    assert_eq!(
        b.emails.iter().map(|e| e.label).collect::<Vec<_>>(),
        [Label::Home, Label::Work]
    );
    assert_eq!(
        b.phones
            .iter()
            .map(|p| (p.value.as_str(), p.label))
            .collect::<Vec<_>>(),
        a.phones
            .iter()
            .map(|p| (p.value.as_str(), p.label))
            .collect::<Vec<_>>()
    );
    assert_eq!(b.organization, "Big, Corp; Ltd");
    assert_eq!(b.note, a.note);
    assert_eq!(back[0]["uid"], "urn:uuid:rich-1");
    assert_eq!(
        back[0]["nicknames"]
            .as_object()
            .unwrap()
            .values()
            .next()
            .unwrap()["name"],
        "Fifi"
    );
    assert_eq!(
        back[0]["titles"]
            .as_object()
            .unwrap()
            .values()
            .next()
            .unwrap()["name"],
        "Head of things"
    );
    assert_eq!(
        back[0]["anniversaries"]
            .as_object()
            .unwrap()
            .values()
            .next()
            .unwrap()["date"],
        json!({"@type": "PartialDate", "year": 1975, "month": 12, "day": 24})
    );
    let adr = back[0]["addresses"]
        .as_object()
        .unwrap()
        .values()
        .next()
        .unwrap()
        .clone();
    let parts: Vec<(&str, &str)> = adr["components"]
        .as_array()
        .unwrap()
        .iter()
        .map(|p| (p["kind"].as_str().unwrap(), p["value"].as_str().unwrap()))
        .collect();
    assert!(parts.contains(&("locality", "Amsterdam")), "{parts:?}");
    assert!(parts.contains(&("postcode", "1011 AB")), "{parts:?}");
    assert!(parts.contains(&("country", "Netherlands")), "{parts:?}");
    assert!(
        parts.iter().any(|(_, v)| v.contains("Long Street")),
        "{parts:?}"
    );
    assert_eq!(back[0]["keywords"], json!({"friends": true}));
    let photo_back = back[0]["media"]
        .as_object()
        .unwrap()
        .values()
        .next()
        .unwrap()
        .clone();
    assert_eq!(photo_back["kind"], "photo");
    assert!(
        photo_back["uri"]
            .as_str()
            .unwrap()
            .starts_with("data:image/png;base64,iVBOR")
    );

    let g = contact_from_card(&back[1]);
    assert!(g.is_group);
    assert_eq!(g.display_name, "Team, A");
    assert_eq!(g.members, ["urn:uuid:rich-1"]);
    assert_eq!(back[1]["uid"], group_uid);

    remove_user(&user).await;
}
