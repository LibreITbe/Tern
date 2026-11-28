//! Search: on the server when connected (results get cached), otherwise —
//! or if the server search fails — in the local FTS5 index.

use serde::Serialize;
use tern_core::{BodyPart, EmailSummary, FullEmail, parse_search};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchResult {
    pub items: Vec<EmailSummary>,
    pub total: Option<u32>,
    /// Results come from the local cache (offline or the server failed).
    pub offline: bool,
}

pub async fn search(
    svc: &AccountService,
    account: &str,
    input: &str,
    mailbox: Option<String>,
    position: u32,
    limit: u32,
) -> Result<SearchResult, CommandError> {
    let prefs = crate::settings::get(svc).await.unwrap_or_default();
    let query = parse_search(input)
        .resolve_labels(&prefs.labels)
        .resolve_vips(&prefs.vips);
    if query.is_empty() {
        return Ok(SearchResult {
            items: vec![],
            total: Some(0),
            offline: false,
        });
    }
    let key = svc.require(account).await?.key.as_str().to_owned();
    if let Some(engine) = svc.engine(account)
        && let Ok((mut items, total)) = engine
            .search_server(&query, mailbox.as_deref(), position, limit)
            .await
    {
        // The server matches whole words; the cache also finds parts of words
        // ("contact" → "Contactformulier", Dutch compounds). Those come after the
        // server's results.
        let Some(server_total) = total else {
            return Ok(SearchResult {
                items,
                total,
                offline: false,
            });
        };
        let end = position + items.len() as u32;
        let room = limit.saturating_sub(items.len() as u32);
        let take = if end >= server_total { room } else { 0 };
        let offset = position.saturating_sub(server_total);
        let (q, mb) = (query.clone(), mailbox.clone());
        let (extra, extra_total) = with_db(svc.db(), move |s| {
            s.search_word_parts(&key, &q, mb.as_deref(), offset, take.max(1))
        })
        .await
        .unwrap_or_default();
        if take > 0 {
            let shown: std::collections::HashSet<String> =
                items.iter().map(|e| e.thread_id.clone()).collect();
            items.extend(
                extra
                    .into_iter()
                    .filter(|e| !shown.contains(&e.thread_id))
                    .take(take as usize),
            );
        }
        return Ok(SearchResult {
            items,
            total: Some(server_total + extra_total),
            offline: false,
        });
    }
    let (items, total) = with_db(svc.db(), move |s| {
        s.search(&key, &query, mailbox.as_deref(), position, limit)
    })
    .await?;
    Ok(SearchResult {
        items,
        total: Some(total),
        offline: true,
    })
}

/// Plain text of a message body for the offline index.
pub fn body_text(email: &FullEmail) -> String {
    let mut out = String::new();
    for part in &email.body {
        match part {
            BodyPart::Html(h) => out.push_str(&tern_render::html_to_text(h)),
            BodyPart::Text(t) => out.push_str(t),
            BodyPart::Image { .. } => {}
        }
        out.push('\n');
    }
    out
}
