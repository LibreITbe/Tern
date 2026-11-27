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
            let cards = tern_core::smart_cards(&m.html);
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
