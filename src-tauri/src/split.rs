//! Smart inbox split: inbox lists limited to one tab (People / Newsletters /
//! Notifications) and the per-tab counts. Tabs are a cache filter: the server
//! knows nothing about them, so "load more" in a tab pulls further server
//! pages of the whole inbox until the tab has enough rows (or a few pages).

use tern_core::{MailCategory, ThreadPage};
use tern_store::{CategoryCounts, UnifiedView};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;
use crate::unified::{UnifiedPage, UnifiedRow};

/// Server pages fetched at most per "load more" in a tab.
const MAX_PAGES: usize = 4;

async fn threaded(svc: &AccountService) -> bool {
    crate::settings::get(svc)
        .await
        .map(|s| s.threaded)
        .unwrap_or(true)
}

/// Rows fetched from the server for the mailbox so far, and its server total.
fn fetched_and_total(
    s: &tern_store::Store,
    account: &str,
    mailbox: &str,
) -> Result<(u32, u32), tern_store::StoreError> {
    let fetched = s.page_cursor(account, mailbox)?.map_or(0, |c| c.1);
    let total = s
        .mailbox(account, mailbox)?
        .map(|m| m.total_threads)
        .unwrap_or(0);
    Ok((fetched, total))
}

/// Make the mailbox's cached list deep enough for `wanted` rows of the tab
/// (online only; failures just mean the cache is served).
async fn fill_tab(
    svc: &AccountService,
    account: &str,
    key: &str,
    mailbox: &str,
    category: MailCategory,
    wanted: u32,
    threaded: bool,
) {
    let Some(engine) = svc.engine(account) else {
        return;
    };
    for _ in 0..MAX_PAGES {
        let (k, m) = (key.to_owned(), mailbox.to_owned());
        let Ok((have, fetched)) = with_db(svc.db(), move |s| {
            let have = s
                .category_counts(&k, &m, threaded)?
                .get(Some(category))
                .total;
            Ok((have, fetched_and_total(s, &k, &m)?.0))
        })
        .await
        else {
            return;
        };
        if have >= wanted {
            return;
        }
        match engine.ensure_page(mailbox, fetched, 50).await {
            Ok(true) => {}
            _ => return,
        }
    }
}

/// A page of one tab of a mailbox (from the cache).
pub async fn list_threads(
    svc: &AccountService,
    account: &str,
    mailbox_id: &str,
    category: MailCategory,
    position: u32,
    limit: u32,
) -> Result<ThreadPage, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let threaded = threaded(svc).await;
    // Page 0 never waits for the network (see `mail::list_threads`).
    if position > 0 {
        fill_tab(
            svc,
            account,
            &key,
            mailbox_id,
            category,
            position + limit,
            threaded,
        )
        .await;
    }
    let online = svc.engine(account).is_some();
    let id = mailbox_id.to_owned();
    with_db(svc.db(), move |s| {
        let items = s.list_page_in(&key, &id, position, limit, threaded, Some(category))?;
        let here = s
            .category_counts(&key, &id, threaded)?
            .get(Some(category))
            .total;
        let (fetched, server) = fetched_and_total(s, &key, &id)?;
        // More may lie on the server: one extra row keeps "load more" going;
        // the UI stops when a page brings nothing new.
        let more = online && fetched < server;
        Ok(ThreadPage {
            position,
            total: Some(here + u32::from(more)),
            items,
        })
    })
    .await
    .map_err(Into::into)
}

/// A page of one tab of "All inboxes".
pub async fn list_unified(
    svc: &AccountService,
    category: MailCategory,
    position: u32,
    limit: u32,
) -> Result<UnifiedPage, CommandError> {
    let threaded = threaded(svc).await;
    let inboxes = with_db(svc.db(), |s| s.inbox_ids()).await?;
    if position > 0 {
        let mut fills = Vec::new();
        for (account, inbox) in &inboxes {
            if svc.engine(account).is_some() {
                fills.push(fill_tab(
                    svc,
                    account,
                    account,
                    inbox,
                    category,
                    position + limit,
                    threaded,
                ));
            }
        }
        futures_util::future::join_all(fills).await;
    }
    let online: Vec<(String, String, bool)> = inboxes
        .iter()
        .map(|(a, i)| (a.clone(), i.clone(), svc.engine(a).is_some()))
        .collect();
    with_db(svc.db(), move |s| {
        let items = s
            .unified_page_in(
                UnifiedView::Inboxes,
                position,
                limit,
                threaded,
                Some(category),
            )?
            .into_iter()
            .map(|(account, email)| UnifiedRow { account, email })
            .collect();
        let here = s
            .unified_category_counts(threaded)?
            .get(Some(category))
            .total;
        let mut more = false;
        for (account, inbox, connected) in &online {
            let (fetched, server) = fetched_and_total(s, account, inbox)?;
            more |= *connected && fetched < server;
        }
        Ok(UnifiedPage {
            items,
            total: Some(here + u32::from(more)),
            offline: false,
        })
    })
    .await
    .map_err(Into::into)
}

/// Per-tab counts of a mailbox, or of every inbox (`None`), from the cache.
pub async fn counts(
    svc: &AccountService,
    place: Option<(&str, &str)>,
) -> Result<CategoryCounts, CommandError> {
    let threaded = threaded(svc).await;
    let place = match place {
        Some((account, mailbox)) => Some((
            svc.require(account).await?.key.as_str().to_owned(),
            mailbox.to_owned(),
        )),
        None => None,
    };
    with_db(svc.db(), move |s| match &place {
        Some((key, mailbox)) => s.category_counts(key, mailbox, threaded),
        None => s.unified_category_counts(threaded),
    })
    .await
    .map_err(Into::into)
}
