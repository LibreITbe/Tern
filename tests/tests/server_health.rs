//! "My server" health page against the real Stalwart: admin detection, the
//! management view (domains with their expected DNS records, queue, reports,
//! disk use) and the zone comparison. Read only: nothing is changed on the server.

use tern_core::health::dns::RecordType;
use tern_core::health::zone::{Match, compare, purpose};
use tern_core::{Secret, ServerUrl};
use tern_jmap::health::tls_certificate;
use tern_jmap::{Credentials, JmapClient};

fn url() -> String {
    std::env::var("TERN_STALWART_URL").unwrap_or("http://127.0.0.1:18080".into())
}

async fn connect(username: &str, password: &str) -> JmapClient {
    JmapClient::connect(
        &ServerUrl::parse(&url()).unwrap(),
        &Credentials::Basic {
            username: username.into(),
            password: Secret::new(password),
        },
    )
    .await
    .unwrap()
}

#[tokio::test]
#[ignore = "needs the test Stalwart (scripts/integration.sh)"]
async fn a_normal_user_is_no_admin_but_sees_the_session() {
    let alice = connect("alice@tern.test", "alice-test-pw").await;
    // Stalwart lists urn:stalwart:jmap for every user…
    let facts = alice.session_facts().await.unwrap();
    assert!(facts.capabilities.iter().any(|c| c == "urn:stalwart:jmap"));
    assert!(
        facts
            .capabilities
            .iter()
            .any(|c| c == "urn:ietf:params:jmap:mail:share")
    );
    assert_eq!(facts.software.as_deref(), Some("Stalwart"));
    assert!(facts.websocket_push);
    // …but refuses its management objects to non-admins.
    assert_eq!(alice.admin_overview().await.unwrap(), None);
    // Header fetch for DKIM selectors works (locally delivered mail has none).
    alice.recent_dkim_signatures().await.unwrap();
    // The test server is plain http: no certificate to look at.
    let server = ServerUrl::parse(&url()).unwrap();
    assert_eq!(tls_certificate(&server).await.unwrap(), None);
}

#[tokio::test]
#[ignore = "needs the test Stalwart (scripts/integration.sh)"]
async fn the_admin_sees_domains_queue_reports_and_storage() {
    let admin = connect("admin", "tern-admin-pw").await;
    let overview = admin.admin_overview().await.unwrap().expect("admin view");

    let domain = overview
        .domains
        .iter()
        .find(|d| d.name == "tern.test")
        .expect("the seeded domain");
    assert_eq!(domain.certificate_management, "Manual");
    assert_eq!(domain.dkim_management, "Automatic");
    let kinds: Vec<&str> = domain.zone.iter().map(purpose).collect();
    for kind in [
        "dkim",
        "spf",
        "mx",
        "dmarc",
        "mtaSts",
        "tlsRpt",
        "srv",
        "autoconfig",
    ] {
        assert!(kinds.contains(&kind), "{kind} in {kinds:?}");
    }
    let spf = domain.zone.iter().find(|r| purpose(r) == "spf").unwrap();
    assert_eq!(
        (spf.name.as_str(), spf.rtype),
        ("tern.test", RecordType::Txt)
    );
    assert!(spf.value.starts_with("v=spf1"));
    let dkim: Vec<_> = domain
        .zone
        .iter()
        .filter(|r| purpose(r) == "dkim")
        .collect();
    assert!(
        dkim.iter()
            .all(|r| r.name.ends_with("._domainkey.tern.test"))
    );
    assert!(
        dkim.iter().all(|r| r.value.contains("p=")),
        "keys joined: {dkim:?}"
    );

    // Compared with "live" DNS made from the zone itself: everything matches;
    // a rotated DKIM key and a missing DMARC record don't.
    for r in &domain.zone {
        assert_eq!(
            compare(r, std::slice::from_ref(&r.value)),
            Match::Same,
            "{r:?}"
        );
    }
    assert_eq!(
        compare(dkim[0], &["v=DKIM1; k=rsa; p=OTHERKEY".into()]),
        Match::Different
    );
    let dmarc = domain.zone.iter().find(|r| purpose(r) == "dmarc").unwrap();
    assert_eq!(compare(dmarc, &["v=spf1 -all".into()]), Match::Missing);

    let queue = overview.queue.expect("queue readable");
    assert!(queue.failing.iter().all(|f| !f.domain.contains('@')));
    assert!(overview.reports.is_some(), "report counts readable");
    let storage = overview.storage.expect("disk use readable");
    assert!(storage.accounts >= 2 && storage.used > 0, "{storage:?}");
}
