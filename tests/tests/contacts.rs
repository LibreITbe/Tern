//! JMAP Contacts against the real Stalwart: raw calls and the sync engine.
//! Each test uses its own names and cleans up, so tests don't see each other's cards.

use std::sync::{Arc, Mutex};

use serde_json::json;
use tern_core::{
    Contact, ContactEntry, Label, Secret, ServerUrl, card_for_new, contact_from_card, patch_for,
};
use tern_jmap::{CardSet, Credentials, JmapClient, JmapError};
use tern_store::Store;
use tern_sync::{Db, SyncEngine};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn alice() -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: "alice@tern.test".into(),
            password: Secret::new("alice-test-pw"),
        },
    )
    .await
    .unwrap()
}

async fn destroy_named(c: &JmapClient, given: &str) {
    let all = c.all_cards().await.unwrap();
    let ids: Vec<String> = all
        .list
        .iter()
        .filter(|card| contact_from_card(card).given == given)
        .filter_map(|card| card["id"].as_str().map(str::to_owned))
        .collect();
    if !ids.is_empty() {
        c.set_cards(&CardSet {
            destroy: ids,
            ..Default::default()
        })
        .await
        .unwrap();
    }
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn cards_round_trip_through_stalwart() {
    let c = alice().await;
    assert!(c.supports_contacts());
    let books = c.address_books().await.unwrap();
    let book = books
        .iter()
        .find(|b| b.is_default)
        .expect("default address book");
    let before = c.all_cards().await.unwrap();

    // Create (photo as data: URL; Stalwart turns it into a blob).
    let new = Contact {
        given: "Rtrip".into(),
        surname: "Test".into(),
        emails: vec![ContactEntry { key: None, value: "rtrip@example.com".into(), label: Label::Work }],
        new_photo: Some("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC".into()),
        ..Default::default()
    };
    let mut card = card_for_new(&new, &book.id);
    card["nicknames"] = json!({"k1": {"name": "set by another app"}});
    let r = c
        .set_cards(&CardSet {
            create: vec![("n1".into(), card)],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed.is_empty(), "{:?}", r.failed);
    let id = r.created["n1"]["id"].as_str().unwrap().to_owned();

    // It shows up as a change, with the photo as a blob.
    let ch = c.card_changes(&before.state).await.unwrap();
    let server = ch
        .changed
        .iter()
        .find(|x| x["id"] == id.as_str())
        .unwrap()
        .clone();
    let seen = contact_from_card(&server);
    assert_eq!(seen.display_name, "Rtrip Test");
    assert_eq!(seen.emails[0].label, Label::Work);
    assert!(seen.photo.as_ref().unwrap().blob_id.is_some(), "{server}");

    // Edit through a patch: the other app's field survives.
    let mut edited = seen.clone();
    edited.phones.push(ContactEntry {
        key: None,
        value: "+31 6 0000 0000".into(),
        label: Label::Mobile,
    });
    edited.surname = "Tested".into();
    let r = c
        .set_cards(&CardSet {
            update: vec![(id.clone(), patch_for(&server, &edited))],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(r.failed.is_empty(), "{:?}", r.failed);
    let ch2 = c.card_changes(&ch.new_state).await.unwrap();
    let after = ch2.changed.iter().find(|x| x["id"] == id.as_str()).unwrap();
    assert_eq!(after["nicknames"]["k1"]["name"], "set by another app");
    let view = contact_from_card(after);
    assert_eq!(view.display_name, "Rtrip Tested");
    assert_eq!(view.phones[0].label, Label::Mobile);

    // Delete.
    c.set_cards(&CardSet {
        destroy: vec![id.clone()],
        ..Default::default()
    })
    .await
    .unwrap();
    let ch3 = c.card_changes(&ch2.new_state).await.unwrap();
    assert_eq!(ch3.destroyed, [id]);

    // A state the server doesn't know.
    assert!(matches!(
        c.card_changes("bogus").await,
        Err(JmapError::CannotCalculateChanges) | Err(JmapError::Rejected(_))
    ));
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn the_engine_syncs_contacts_both_ways() {
    let client = Arc::new(alice().await);
    destroy_named(&client, "Engine").await;
    let db: Db = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let key = "alice@tern.test@127.0.0.1:18080";
    let engine = SyncEngine::new(client.clone(), db.clone(), key);
    engine.sync_all().await.unwrap();

    // Created locally (as if offline), pushed on sync.
    let local = Contact {
        given: "Engine".into(),
        emails: vec![ContactEntry {
            key: None,
            value: "engine@example.com".into(),
            label: Label::Other,
        }],
        ..Default::default()
    };
    db.lock().unwrap().save_contact(key, &local).unwrap();
    let report = engine.sync_all().await.unwrap();
    assert!(report.rejected.is_empty(), "{:?}", report.rejected);
    let found = db
        .lock()
        .unwrap()
        .contacts_by_address(&["engine@example.com".into()])
        .unwrap();
    assert_eq!(found.len(), 1);
    let id = found[0].1.id.clone();
    assert!(!id.starts_with("local-"), "has its server id: {id}");

    // Changed elsewhere: arrives through /changes.
    let server = client.all_cards().await.unwrap();
    let card = server.list.iter().find(|c| c["id"] == id.as_str()).unwrap();
    let mut edited = contact_from_card(card);
    edited.organization = "Elsewhere Inc".into();
    client
        .set_cards(&CardSet {
            update: vec![(id.clone(), patch_for(card, &edited))],
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(engine.sync_all().await.unwrap().contacts);
    assert_eq!(
        db.lock()
            .unwrap()
            .contact(key, &id)
            .unwrap()
            .unwrap()
            .organization,
        "Elsewhere Inc"
    );

    // Deleted locally, gone on the server after sync.
    db.lock().unwrap().delete_contact(key, &id).unwrap();
    engine.sync_all().await.unwrap();
    assert!(
        !client
            .all_cards()
            .await
            .unwrap()
            .list
            .iter()
            .any(|c| c["id"] == id.as_str())
    );
}
