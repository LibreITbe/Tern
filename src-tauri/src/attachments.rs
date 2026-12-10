//! The attachments view: every file people sent, across accounts.
//!
//! Bodies are fetched lazily, so the list cache doesn't know attachments:
//! the server is asked (`Email/query hasAttachment` + `Email/get` of the
//! attachment parts, see `JmapClient::attachment_page`) and the answers are
//! cached (`attachment` tables), so the view loads instantly and works
//! offline. Opening the view refreshes each connected account from the top
//! (newest first, until known mail), at most once a minute; scrolling past
//! what's cached fetches older pages.

use serde::Serialize;
use std::sync::Arc;
use tern_core::{AttachmentFilter, AttachmentItem, AttachmentKind};

use tern_jmap::JmapClient;
use tern_sync::{Db, SyncEngine, with_db};

use crate::accounts::{AccountService, AppEvent};
use crate::error::CommandError;

type Engine = Arc<SyncEngine<JmapClient>>;

/// Emails per server page.
const PAGE: u32 = 100;
/// A refresh walks at most this many pages looking for known mail; past
/// that the cache would have a gap, so it starts over from these pages.
const MAX_REFRESH_PAGES: u32 = 5;
const REFRESH_EVERY: std::time::Duration = std::time::Duration::from_secs(60);
/// Thumbnails only for images up to this size (the whole file is fetched).
const MAX_THUMBNAIL: u64 = 512 * 1024;

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachmentRow {
    pub account: String,
    #[serde(flatten)]
    pub item: AttachmentItem,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachmentList {
    pub items: Vec<AttachmentRow>,
    /// Matching attachments in the cache.
    pub total: u32,
    /// Some connected account has older mail the cache doesn't hold yet
    /// (asking past `total` fetches it).
    pub more: bool,
}

/// Mail accounts in scope that have a session (and mail).
async fn mail_engines(
    svc: &AccountService,
    only: Option<&str>,
) -> Result<Vec<(String, Engine)>, CommandError> {
    let accounts = with_db(svc.db(), |s| s.accounts()).await?;
    Ok(accounts
        .into_iter()
        .map(|a| a.key.as_str().to_owned())
        .filter(|k| only.is_none_or(|o| o == k))
        .filter_map(|k| svc.engine(&k).map(|e| (k, e)))
        .filter(|(_, e)| e.server().supports_mail())
        .collect())
}

/// Trash and Junk: their mail isn't listed.
async fn excluded(db: &Db, account: &str) -> Result<Vec<String>, CommandError> {
    let a = account.to_owned();
    let boxes = with_db(db, move |s| s.mailboxes(&a)).await?;
    Ok(boxes
        .into_iter()
        .filter(|m| matches!(m.role.as_deref(), Some("trash" | "junk")))
        .map(|m| m.id)
        .collect())
}

/// Bring the top of the account's list up to date.
async fn refresh(db: &Db, account: &str, engine: &Engine) -> Result<(), CommandError> {
    let exclude = excluded(db, account).await?;
    let a = account.to_owned();
    let cached = with_db(db, move |s| s.attachment_email_count(&a)).await?;
    let mut pages = Vec::new();
    for n in 0..MAX_REFRESH_PAGES {
        let page = engine
            .server()
            .attachment_page(&exclude, n * PAGE, PAGE)
            .await?;
        let ids: Vec<String> = page.emails.iter().map(|e| e.0.clone()).collect();
        let (a, first) = (account.to_owned(), n == 0);
        let last = (page.emails.len() as u32) < PAGE;
        let known = with_db(db, move |s| s.known_attachment_emails(&a, &ids)).await?;
        pages.push(page.clone());
        let a = account.to_owned();
        with_db(db, move |s| {
            s.put_attachment_page(&a, &page.emails, &page.items, first, last)
        })
        .await?;
        // An empty cache has no gap to close: older pages come when scrolling.
        if known > 0 || last || cached == 0 {
            return Ok(());
        }
    }
    // Nothing known within reach: start over from these pages (no gap).
    let a = account.to_owned();
    with_db(db, move |s| {
        s.clear_attachments(&a)?;
        for (i, page) in pages.iter().enumerate() {
            s.put_attachment_page(&a, &page.emails, &page.items, i == 0, false)?;
        }
        Ok(())
    })
    .await?;
    Ok(())
}

/// Fetch the next older page of the account's list.
async fn load_more(db: &Db, account: &str, engine: &Engine) -> Result<(), CommandError> {
    let a = account.to_owned();
    let (position, complete) = with_db(db, move |s| {
        Ok((s.attachment_email_count(&a)?, s.attachments_complete(&a)?))
    })
    .await?;
    if complete {
        return Ok(());
    }
    let exclude = excluded(db, account).await?;
    let page = engine
        .server()
        .attachment_page(&exclude, position, PAGE)
        .await?;
    let last = (page.emails.len() as u32) < PAGE;
    let a = account.to_owned();
    with_db(db, move |s| {
        s.put_attachment_page(&a, &page.emails, &page.items, position == 0, last)
    })
    .await?;
    Ok(())
}

/// A page of the view from the cache. `position == 0` (opening, or a new
/// search) refreshes connected accounts in the background (the UI hears
/// `attachmentsChanged`); asking at or past the cached matches first fetches
/// older mail from accounts that have more.
pub async fn list(
    svc: &AccountService,
    account: Option<String>,
    query: &str,
    kind: Option<String>,
    position: u32,
    limit: u32,
) -> Result<AttachmentList, CommandError> {
    let mut filter = AttachmentFilter::from_search(query);
    filter.kind = kind.as_deref().and_then(AttachmentKind::parse);
    filter.accounts = account.iter().cloned().collect();
    let engines = mail_engines(svc, account.as_deref()).await?;

    if position == 0 {
        for (key, engine) in &engines {
            if !svc.throttle(&format!("attachments/{key}"), REFRESH_EVERY) {
                continue;
            }
            let (db, key, engine, events) = (
                svc.db().clone(),
                key.clone(),
                engine.clone(),
                svc.event_sink(),
            );
            tokio::spawn(async move {
                if refresh(&db, &key, &engine).await.is_ok() {
                    events(AppEvent::AttachmentsChanged { account: key });
                }
            });
        }
    } else {
        let f = filter.clone();
        let cached = with_db(svc.db(), move |s| s.count_attachments(&f)).await?;
        if position + limit > cached {
            let mut fetches = tokio::task::JoinSet::new();
            for (key, engine) in engines.clone() {
                let db = svc.db().clone();
                fetches.spawn(async move {
                    // A failed fetch just means we serve what's cached.
                    let _ = load_more(&db, &key, &engine).await;
                });
            }
            fetches.join_all().await;
        }
    }

    let connected: Vec<String> = engines.into_iter().map(|(k, _)| k).collect();
    with_db(svc.db(), move |s| {
        let items = s
            .list_attachments(&filter, position, limit)?
            .into_iter()
            .map(|(account, item)| AttachmentRow { account, item })
            .collect();
        let total = s.count_attachments(&filter)?;
        let mut more = false;
        for k in &connected {
            more |= !s.attachments_complete(k)?;
        }
        Ok(AttachmentList { items, total, more })
    })
    .await
    .map_err(Into::into)
}

/// A small raster image attachment as a `data:` URL for its card (from the
/// blob cache, else downloaded when online and cached). The type is sniffed
/// from the bytes; anything else (or too big) gives `None`.
/// Image attachments shown in the reader's gallery: at most this big.
const MAX_GALLERY_IMAGE: u64 = 10 * 1024 * 1024;

/// An image attachment as a `data:` URL for the reader's gallery (raster only,
/// sniffed from its bytes like mail images; ≤ 10 MB).
pub async fn gallery_image(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
    media_type: &str,
    size: u64,
) -> Option<String> {
    if !media_type.to_ascii_lowercase().starts_with("image/") || size > MAX_GALLERY_IMAGE {
        return None;
    }
    let bytes = crate::mail::cached_blob(svc, account, account, blob_id, media_type).await?;
    if bytes.len() as u64 > MAX_GALLERY_IMAGE {
        return None;
    }
    let mime = crate::remote::sniff_image(&bytes)?;
    Some(tern_render::data_url(mime, &bytes))
}

/// Office documents bigger than this aren't read for a quick look.
const MAX_DOCUMENT_PREVIEW: u64 = 15 * 1024 * 1024;

/// Quick look at a mail attachment: raster images (sniffed), text as is, and
/// the text of Word / Excel / PowerPoint / OpenDocument files. Nothing runs;
/// PDFs have their own viewer.
pub async fn preview(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
    name: Option<&str>,
    media_type: &str,
    size: u64,
) -> Result<crate::files::Preview, CommandError> {
    use crate::files::Preview;
    let lower = media_type.to_ascii_lowercase();
    let file_name = name.unwrap_or_default();
    let text = crate::files::is_text_file(file_name, Some(&lower));
    let document = tern_extract::kind_of(name, &lower)
        .filter(|k| !matches!(k, tern_extract::Kind::Pdf | tern_extract::Kind::Text));
    let wanted = (lower.starts_with("image/") && size <= MAX_GALLERY_IMAGE)
        || (text && size <= crate::files::MAX_TEXT_PREVIEW)
        || (document.is_some() && size <= MAX_DOCUMENT_PREVIEW);
    if !wanted {
        return Ok(Preview::None);
    }
    let Some(bytes) = crate::mail::cached_blob(svc, account, account, blob_id, media_type).await
    else {
        return Err(CommandError::new(
            crate::error::ErrorKind::Network,
            "couldn't download the attachment",
        ));
    };
    if let Some(mime) = crate::remote::sniff_image(&bytes) {
        return Ok(Preview::Image {
            data_url: tern_render::data_url(mime, &bytes),
        });
    }
    if let Some(kind) = document {
        let text = tokio::task::spawn_blocking(move || tern_extract::extract(kind, &bytes))
            .await
            .ok()
            .flatten();
        return Ok(text.map_or(Preview::None, |text| Preview::Document { text }));
    }
    if text {
        return Ok(Preview::Text {
            text: String::from_utf8_lossy(&bytes).into_owned(),
        });
    }
    Ok(Preview::None)
}

pub async fn thumbnail(
    svc: &AccountService,
    account: &str,
    blob_id: &str,
    media_type: &str,
    size: u64,
) -> Option<String> {
    if !media_type.to_ascii_lowercase().starts_with("image/") || size > MAX_THUMBNAIL {
        return None;
    }
    let bytes = crate::mail::cached_blob(svc, account, account, blob_id, media_type).await?;
    if bytes.len() as u64 > MAX_THUMBNAIL {
        return None;
    }
    let mime = crate::remote::sniff_image(&bytes)?;
    Some(tern_render::data_url(mime, &bytes))
}
