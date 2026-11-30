//! Orders & parcels: the smart cards (schema.org data) of recent order,
//! delivery and booking mail, gathered in one view. Candidates are found by
//! subject (Stalwart doesn't index the JSON-LD), their HTML is fetched and
//! read here; the result is cached per account (setting `orders:<account>`)
//! and only newer mail is fetched next time.

use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Manager};
use tern_core::{Address, SmartCard};
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::CommandError;

/// The first scan looks this far back.
const FIRST_SCAN: i64 = 183 * 86_400;
/// Entries older than this are forgotten.
const KEEP: i64 = 400 * 86_400;
const BATCH: u32 = 40;

/// Cards of shops that send no schema.org data (`tern_core::shop_orders`, Amazon),
/// with the delivery dates read by the calendar's date finder relative to `sent`.
pub(crate) fn shop_cards(from: &str, subject: &str, html: &str, sent: i64) -> Vec<SmartCard> {
    let text = tern_render::html_to_text(html);
    let day = tern_calendar::local_date;
    tern_core::shop_orders(from, subject, &text, html)
        .into_iter()
        .map(|o| {
            let mut card = o.card;
            if let Some(line) = o.delivery {
                let dates = tern_calendar::find_dates(&line, sent, sent, 2);
                card.start = dates.first().and_then(|d| day(d.start_utc));
                card.end = dates.get(1).and_then(|d| day(d.start_utc));
            }
            card
        })
        .collect()
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct OrderEntry {
    pub email_id: String,
    pub thread_id: String,
    pub subject: String,
    pub from: Option<Address>,
    pub received_at: i64,
    pub mailbox_ids: Vec<String>,
    pub cards: Vec<SmartCard>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct OrdersCache {
    scanned_until: i64,
    entries: Vec<OrderEntry>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderRow {
    pub account: String,
    #[serde(flatten)]
    pub entry: OrderEntry,
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

fn key_of(account: &str) -> String {
    format!("orders:{account}")
}

async fn own_keys(svc: &AccountService) -> Result<Vec<String>, CommandError> {
    Ok(svc
        .account_infos()
        .await?
        .into_iter()
        .filter(|i| i.account.shared_from.is_none())
        .map(|i| i.account.key.as_str().to_owned())
        .collect())
}

/// Every own account's cached orders, newest mail first; refreshes in the
/// background (at most every 10 minutes per account; `ordersChanged` after).
pub async fn list(app: &AppHandle) -> Result<Vec<OrderRow>, CommandError> {
    let svc = app.state::<AccountService>();
    let mut out = Vec::new();
    for k in own_keys(&svc).await? {
        let k2 = k.clone();
        let cache: OrdersCache = with_db(svc.db(), move |s| s.raw_setting(&key_of(&k2)))
            .await?
            .and_then(|v| serde_json::from_str(&v).ok())
            .unwrap_or_default();
        out.extend(cache.entries.into_iter().map(|entry| OrderRow {
            account: k.clone(),
            entry,
        }));
        if svc.engine(&k).is_some()
            && svc.throttle(&format!("orders/{k}"), std::time::Duration::from_secs(600))
        {
            let app = app.clone();
            tauri::async_runtime::spawn(async move {
                match refresh(&app, &k).await {
                    Ok(true) => app
                        .state::<AccountService>()
                        .emit(AppEvent::OrdersChanged { account: k.clone() }),
                    Ok(false) => {}
                    Err(e) => eprintln!("orders: {}", e.message),
                }
            });
        }
    }
    out.sort_by_key(|r| std::cmp::Reverse(r.entry.received_at));
    Ok(out)
}

/// Fetch and read newer candidate mail. Returns whether anything was added.
async fn refresh(app: &AppHandle, key: &str) -> Result<bool, CommandError> {
    let svc = app.state::<AccountService>();
    let Some(engine) = svc.engine(key) else {
        return Ok(false);
    };
    let client = engine.server().clone();
    let k = key.to_owned();
    let (cache, mailboxes) = with_db(svc.db(), move |s| {
        Ok((s.raw_setting(&key_of(&k))?, s.mailboxes(&k)?))
    })
    .await?;
    let mut cache: OrdersCache = cache
        .and_then(|v| serde_json::from_str(&v).ok())
        .unwrap_or_default();
    if cache.scanned_until == 0 {
        cache.scanned_until = now() - FIRST_SCAN;
    }
    let exclude: Vec<String> = mailboxes
        .iter()
        .filter(|m| {
            matches!(
                m.role.as_deref(),
                Some("trash" | "junk" | "drafts" | "sent")
            )
        })
        .map(|m| m.id.clone())
        .collect();
    let mut added = false;
    for _ in 0..15 {
        let mails = client
            .order_candidates(&exclude, cache.scanned_until, BATCH)
            .await?;
        let full = mails.len() as u32 == BATCH;
        for m in mails {
            cache.scanned_until = cache.scanned_until.max(m.received_at);
            let mut cards = tern_core::smart_cards(&m.html);
            if cards.is_empty()
                && let Some(from) = &m.from
            {
                cards = shop_cards(&from.email, &m.subject, &m.html, m.received_at);
            }
            if cards.is_empty() || cache.entries.iter().any(|e| e.email_id == m.id) {
                continue;
            }
            cache.entries.push(OrderEntry {
                email_id: m.id,
                thread_id: m.thread_id,
                subject: m.subject,
                from: m.from,
                received_at: m.received_at,
                mailbox_ids: m.mailbox_ids,
                cards,
            });
            added = true;
        }
        if !full {
            break;
        }
    }
    let cutoff = now() - KEEP;
    cache.entries.retain(|e| e.received_at >= cutoff);
    cache
        .entries
        .sort_by_key(|e| std::cmp::Reverse(e.received_at));
    cache.entries.truncate(500);
    let (k, json) = (
        key.to_owned(),
        serde_json::to_string(&cache).unwrap_or_default(),
    );
    with_db(svc.db(), move |s| s.put_raw_setting(&key_of(&k), &json)).await?;
    Ok(added)
}

#[cfg(test)]
mod tests {
    #[test]
    fn amazon_delivery_window_becomes_dates() {
        // Amazon.com.be's layout (2026-11-29), as HTML.
        let html = r#"<table><tr><td><h2>Bedankt voor je bestelling.</h2></td></tr>
<tr><td><p>Besteld</p></td><td><p>Verzonden</p></td><td><p>Onderweg voor bezorging</p></td><td><p>Bezorgd</p></td></tr>
<tr><td><h3>Wordt bezorgd tussen 17 december en 22 december</h3><p><b>Matija - Kruibeke, OV</b></p>
<p>Bestelnummer<br>403-0049404-9427520</p>
<a href="https://www.amazon.com.be/your-orders/order-details?orderID=403-0049404-9427520&amp;ref_=p_btn_fed_veo">Bestelling bekijken of bewerken</a></td></tr>
<tr><td><a href="https://www.amazon.com.be/dp/X">Kpop Illit Fotokaarten, 55 stuks</a><p>Aantal: 1</p><p>13.99 EUR</p></td></tr>
<tr><td><h3>Wordt bezorgd op vrijdag</h3><p>Bestelnummer<br>403-3194124-2511548</p></td></tr>
<tr><td><a href="https://www.amazon.com.be/dp/Y">SGILE Ordner</a><p>Aantal: 1</p></td></tr>
<tr><td><a href="https://www.amazon.com.be/dp/Z">Jesebang Oordopjes</a><p>Aantal: 1</p></td></tr></table>"#;
        // Sunday 29 November 2026, 20:12 in Belgium.
        let sent = 1_795_979_544;
        let cards = super::shop_cards(
            "auto-confirm@amazon.com.be",
            "Besteld: ‘Jesebang Draadloze...‘ en 2 meer items",
            html,
            sent,
        );
        assert_eq!(cards.len(), 2, "{cards:?}");
        assert_eq!(cards[0].start.as_deref(), Some("2026-12-17"));
        assert_eq!(cards[0].end.as_deref(), Some("2026-12-22"));
        assert_eq!(
            cards[0].title.as_deref(),
            Some("Kpop Illit Fotokaarten, 55 stuks")
        );
        assert!(
            cards[0]
                .tracking_url
                .as_deref()
                .unwrap()
                .contains("orderID=403-0049404-9427520")
        );
        assert_eq!(cards[1].start.as_deref(), Some("2026-12-04"));
        assert_eq!(cards[1].end, None);
        assert_eq!(cards[1].title.as_deref(), Some("SGILE Ordner"));
        assert_eq!(cards[1].more_items, 1);
    }
}
