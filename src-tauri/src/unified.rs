//! Lists and search across all accounts. Rows carry their account key; the
//! UI sends actions on a row to that account.

use serde::Serialize;
use tern_core::{EmailSummary, parse_search};
use tern_store::UnifiedView;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::CommandError;

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UnifiedRow {
    pub account: String,
    #[serde(flatten)]
    pub email: EmailSummary,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UnifiedPage {
    pub items: Vec<UnifiedRow>,
    pub total: Option<u32>,
    /// Some accounts could only be searched in the local cache.
    pub offline: bool,
}

fn rows(list: Vec<(String, EmailSummary)>) -> Vec<UnifiedRow> {
    list.into_iter()
        .map(|(account, email)| UnifiedRow { account, email })
        .collect()
}

/// One page of a cross-account view from the cache.
///
/// "All inboxes": past the first page, every connected account first makes
/// sure its own inbox is cached that deep (the merged top N can hold at most
/// N rows of any one account). Unread/Flagged: opening the view (page 0) asks
/// each connected server for its unread/flagged mail in the background, so
/// conversations older than the cached pages show up too.
pub async fn list(
    svc: &AccountService,
    view: UnifiedView,
    position: u32,
    limit: u32,
) -> Result<UnifiedPage, CommandError> {
    let inboxes = with_db(svc.db(), |s| s.inbox_ids()).await?;
    match view {
        UnifiedView::Inboxes if position > 0 => {
            let mut fetches = tokio::task::JoinSet::new();
            for (account, inbox) in &inboxes {
                if let Some(engine) = svc.engine(account) {
                    let inbox = inbox.clone();
                    fetches.spawn(async move {
                        // A failed fetch just means we serve what's cached.
                        let _ = engine.ensure_page(&inbox, position, limit).await;
                    });
                }
            }
            fetches.join_all().await;
        }
        UnifiedView::Unread | UnifiedView::Flagged if position == 0 => {
            refresh_from_servers(svc, view, &inboxes);
        }
        _ => {}
    }

    let online: Vec<(String, String, bool)> = inboxes
        .iter()
        .map(|(a, i)| (a.clone(), i.clone(), svc.engine(a).is_some()))
        .collect();
    let threaded = crate::settings::get(svc)
        .await
        .map(|s| s.threaded)
        .unwrap_or(true);
    with_db(svc.db(), move |s| {
        let items = rows(s.unified_page(view, position, limit, threaded)?);
        let cached = s.unified_count(view, threaded)?;
        let total = if view == UnifiedView::Inboxes {
            // Connected accounts may have more on the server than is cached.
            let mut sum = 0;
            for (account, inbox, connected) in &online {
                let (here, server) = match s.mailbox(account, inbox)? {
                    Some(m) if threaded => {
                        (s.cached_thread_count(account, inbox)?, m.total_threads)
                    }
                    Some(m) => (s.cached_email_count(account, inbox)?, m.total_emails),
                    None => (0, 0),
                };
                sum += if *connected { server.max(here) } else { here };
            }
            sum.max(cached)
        } else {
            cached
        };
        Ok(UnifiedPage {
            items,
            total: Some(total),
            offline: false,
        })
    })
    .await
    .map_err(Into::into)
}

/// How often opening Unread/Flagged asks the servers again.
const REFRESH_EVERY: std::time::Duration = std::time::Duration::from_secs(60);

/// Ask every connected server for its unread (inbox) or flagged mail; the
/// results land in the cache and the UI is told to refresh.
fn refresh_from_servers(svc: &AccountService, view: UnifiedView, inboxes: &[(String, String)]) {
    let query = parse_search(if view == UnifiedView::Unread {
        "is:unread"
    } else {
        "is:flagged"
    });
    for (account, inbox) in inboxes {
        let Some(engine) = svc.engine(account) else {
            continue;
        };
        // The refresh makes the UI reload this view: without a pause that would loop.
        if !svc.throttle(&format!("{view:?}/{account}"), REFRESH_EVERY) {
            continue;
        }
        let mailbox = (view == UnifiedView::Unread).then(|| inbox.clone());
        let (query, account, events) = (query.clone(), account.clone(), svc.event_sink());
        tokio::spawn(async move {
            if engine
                .search_server(&query, mailbox.as_deref(), 0, 200)
                .await
                .is_ok()
            {
                events(AppEvent::Synced {
                    account,
                    mailboxes: false,
                    emails: true,
                    threads: true,
                    contacts: false,
                    files: false,
                    calendars: false,
                    identities: false,
                });
            }
        });
    }
}

/// Search every account (server when connected, else the local index) and
/// merge the results by date.
pub async fn search_all(
    svc: &AccountService,
    query: &str,
    position: u32,
    limit: u32,
) -> Result<UnifiedPage, CommandError> {
    let accounts = svc.account_infos().await?;
    let mut merged = Vec::new();
    let (mut total, mut offline) = (0u32, false);
    // Each account could fill the whole page: ask each for everything up to its end.
    for info in accounts {
        let key = info.account.key.as_str().to_owned();
        let r = crate::search::search(svc, &key, query, None, 0, position + limit).await?;
        offline |= r.offline;
        total += r.total.unwrap_or(r.items.len() as u32);
        merged.extend(r.items.into_iter().map(|email| UnifiedRow {
            account: key.clone(),
            email,
        }));
    }
    merged.sort_by(|a, b| {
        b.email
            .received_at
            .cmp(&a.email.received_at)
            .then_with(|| a.account.cmp(&b.account))
    });
    let items = merged
        .into_iter()
        .skip(position as usize)
        .take(limit as usize)
        .collect();
    Ok(UnifiedPage {
        items,
        total: Some(total),
        offline,
    })
}
