//! Synced preferences: `.tern/settings.json` in the user's Files on the real
//! Stalwart. Runs as a temporary user made through the admin API (alice's
//! Files may hold a running Tern's real file, and Stalwart limits uploads per
//! account per hour), which is removed again at the end.

use serde_json::{Value, json};
use tern_core::{
    SETTINGS_FILE, SETTINGS_FOLDER, Secret, ServerUrl, Settings, SettingsFile, SyncMeta, SyncStep,
    Theme, sync_step,
};
use tern_jmap::{Credentials, JmapClient};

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

/// A new user on tern.test (returns the admin id, for removing it).
async fn create_user(name: &str, password: &str) -> String {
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
    r["methodResponses"][0][1]["created"]["u"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("creating the user failed: {r}"))
        .to_owned()
}

async fn connect(user: &str, password: &str) -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: format!("{user}@tern.test"),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap()
}

async fn read(c: &JmapClient, id: &str) -> SettingsFile {
    let node = c.file_node(id).await.unwrap().expect("the file exists");
    let bytes = c.download(node["blobId"].as_str().unwrap()).await.unwrap();
    SettingsFile::parse(&bytes).expect("our file")
}

#[tokio::test]
#[ignore = "needs Stalwart: scripts/integration.sh"]
async fn settings_file_is_written_replaced_and_read_back() {
    let name = format!(
        "settings{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis()
    );
    let user = create_user(&name, "settings-test-pw-1").await;
    let c = connect(&name, "settings-test-pw-1").await;
    assert!(c.supports_files());
    let folder = c.ensure_folder(None, SETTINGS_FOLDER).await.unwrap();
    assert_eq!(
        c.ensure_folder(None, SETTINGS_FOLDER).await.unwrap(),
        folder,
        "an existing folder is found, not duplicated"
    );

    // Device A writes its preferences.
    let a = SyncMeta {
        device: "device-a".into(),
        updated: 1_000,
        ..SyncMeta::default()
    };
    let dark = Settings {
        theme: Theme::Dark,
        sidebar_width: 333,
        ..Settings::default()
    };
    let first = SettingsFile::new(&dark, &a);
    let id = c
        .put_file(
            Some(&folder),
            SETTINGS_FILE,
            None,
            first.to_bytes(),
            "application/json",
        )
        .await
        .unwrap();
    assert_eq!(read(&c, &id).await, first);

    // A second write replaces the content of the same file, also when the
    // writer doesn't know the id (another device: the name clash finds it).
    let a2 = SyncMeta {
        updated: 2_000,
        ..a.clone()
    };
    let light = Settings {
        theme: Theme::Light,
        accent: "#16a34a".into(),
        ..Settings::default()
    };
    let second = SettingsFile::new(&light, &a2);
    let again = c
        .put_file(
            Some(&folder),
            SETTINGS_FILE,
            None,
            second.to_bytes(),
            "application/json",
        )
        .await
        .unwrap();
    assert_eq!(again, id, "same file, new content");
    let third = SettingsFile::new(
        &light,
        &SyncMeta {
            updated: 3_000,
            ..a.clone()
        },
    );
    c.put_file(
        Some(&folder),
        SETTINGS_FILE,
        Some(&id),
        third.to_bytes(),
        "application/json",
    )
    .await
    .unwrap();
    let back = read(&c, &id).await;
    assert_eq!(back, third);
    assert!(
        !back.settings.contains_key("sidebarWidth"),
        "device preferences stay home"
    );

    // Device B (new, never synced) takes them; A ignores its own write.
    let b = SyncMeta {
        device: "device-b".into(),
        ..SyncMeta::default()
    };
    match sync_step(&Settings::default(), &b, Some(&back)) {
        SyncStep::Apply(s) => assert_eq!((s.theme, s.accent.as_str()), (Theme::Light, "#16a34a")),
        other => panic!("expected Apply, got {other:?}"),
    }
    let a3 = SyncMeta {
        updated: 3_000,
        ..a
    };
    assert_eq!(sync_step(&light, &a3, Some(&back)), SyncStep::Nothing);

    c.destroy_file_nodes(&[folder], true).await.unwrap();
    assert!(c.file_node(&id).await.unwrap().is_none(), "cleaned up");
    admin(json!([["x:Account/set", {"destroy": [user]}, "0"]])).await;
}
