//! Read side for the UI, cache first: the message list always comes from
//! SQLite (fetching further pages when online), threads from cached bodies or
//! the server, and rendering goes through `tern-render` with inline and
//! (allowed) remote images from the blob cache.

use std::collections::HashMap;

use tern_core::{Attachment, EmailView, FullEmail, ThreadPage};
use tern_jmap::BodyPart;
use tern_render::{BodyChunk, InlineImage};
use tern_store::RemoteAllow;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// Inline images bigger than this aren't embedded (they stay downloadable).
pub(crate) const MAX_INLINE_IMAGE: u64 = 5 * 1024 * 1024;
/// Budget for all inline images of one email.
pub(crate) const MAX_INLINE_TOTAL: u64 = 20 * 1024 * 1024;

/// One page of the mailbox list from the cache. Further pages ("load more")
/// are fetched from the server first if they lie past what's cached and we're
/// online. The first page never waits for the network: it is kept fresh by
/// sync, and must render instantly even when the connection hangs.
pub async fn list_threads(
    svc: &AccountService,
    account: &str,
    mailbox_id: &str,
    position: u32,
    limit: u32,
) -> Result<ThreadPage, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let online = match svc.engine(account) {
        Some(_) if position == 0 => true,
        // A failed fetch just means we serve what's cached.
        Some(engine) => engine
            .ensure_page(mailbox_id, position, limit)
            .await
            .is_ok(),
        None => false,
    };
    let id = mailbox_id.to_owned();
    let threaded = crate::settings::get(svc)
        .await
        .map(|s| s.threaded)
        .unwrap_or(true);
    with_db(svc.db(), move |s| {
        let items = s.list_page(&key, &id, position, limit, threaded)?;
        let (cached, server_total) = if threaded {
            let total = s.mailbox(&key, &id)?.map(|m| m.total_threads).unwrap_or(0);
            (s.cached_thread_count(&key, &id)?, total)
        } else {
            let total = s.mailbox(&key, &id)?.map(|m| m.total_emails).unwrap_or(0);
            (s.cached_email_count(&key, &id)?, total)
        };
        Ok(ThreadPage {
            position,
            // Offline, only what's cached can be shown.
            total: Some(if online {
                server_total.max(cached)
            } else {
                cached
            }),
            items,
        })
    })
    .await
    .map_err(Into::into)
}

/// All emails of a thread, oldest first, rendered. Uses cached bodies when
/// every email of the thread has one; otherwise fetches (and caches) them.
pub async fn load_thread(
    svc: &AccountService,
    account: &str,
    thread_id: &str,
) -> Result<Vec<EmailView>, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let (k, t) = (key.clone(), thread_id.to_owned());
    let cached: Option<Vec<FullEmail>> = with_db(svc.db(), move |s| {
        let Some(thread) = s.thread(&k, &t)? else {
            return Ok(None);
        };
        let mut bodies = Vec::new();
        for id in &thread.email_ids {
            match s.body(&k, id)? {
                Some(b) if !b.needs_recheck() => bodies.push(b),
                _ => return Ok(None),
            }
        }
        Ok((!bodies.is_empty()).then_some(bodies))
    })
    .await?;

    let mut emails = match cached {
        Some(emails) => emails,
        None => {
            let engine = svc.engine(account).ok_or_else(|| {
                CommandError::new(
                    ErrorKind::NotConnected,
                    "this conversation isn't available offline yet",
                )
            })?;
            let fetched = engine.server().thread_emails(thread_id).await?;
            let (k, list) = (key.clone(), fetched.clone());
            with_db(svc.db(), move |s| {
                for e in &list {
                    s.put_body(&k, e)?;
                }
                Ok(())
            })
            .await?;
            crate::accounts::announce_brands(&svc.event_sink(), &key, &fetched);
            fetched
        }
    };
    emails.sort_by_key(|e| e.received_at);

    // Make opened messages searchable offline by their contents.
    let (k, texts): (String, Vec<(String, String)>) = (
        key.clone(),
        emails
            .iter()
            .map(|e| (e.id.clone(), crate::search::body_text(e)))
            .collect(),
    );
    let _ = with_db(svc.db(), move |s| {
        for (id, text) in &texts {
            s.set_body_text(&k, id, text)?;
        }
        Ok(())
    })
    .await;

    // Cached bodies keep the flags from when they were fetched; the list data
    // has the current ones (including optimistic local changes).
    let (k, t) = (key.clone(), vec![thread_id.to_owned()]);
    let (current, drafts) = with_db(svc.db(), move |s| {
        let drafts = s
            .mailboxes(&k)?
            .into_iter()
            .find(|m| m.role.as_deref() == Some("drafts"))
            .map(|m| m.id);
        Ok((s.emails_for_threads(&k, &t, None)?, drafts))
    })
    .await?;
    let is_draft = |id: &str| {
        current
            .iter()
            .any(|c| c.id == id && drafts.as_ref().is_some_and(|d| c.mailbox_ids.contains(d)))
    };
    for email in &mut emails {
        if let Some(now) = current.iter().find(|c| c.id == email.id) {
            email.seen = now.seen;
            email.flagged = now.flagged;
        }
    }

    let mut views = Vec::with_capacity(emails.len());
    for email in emails {
        let draft = is_draft(&email.id);
        let unsubscribe = current
            .iter()
            .find(|c| c.id == email.id)
            .and_then(|c| c.unsubscribe.as_ref())
            .and_then(tern_core::unsubscribe_method);
        let mut view = render_email(svc, account, &key, email).await?;
        view.is_draft = draft;
        view.unsubscribe = unsubscribe;
        view.follow_up = current.iter().any(|c| c.id == view.id && c.follow_up);
        view.team_note = current
            .iter()
            .any(|c| c.id == view.id && c.labels.iter().any(|l| l == tern_core::TEAM_NOTE));
        views.push(view);
    }
    Ok(views)
}

/// A blob from the cache, or downloaded (when online) and cached.
pub(crate) async fn cached_blob(
    svc: &AccountService,
    account: &str,
    key: &str,
    blob_id: &str,
    mime: &str,
) -> Option<Vec<u8>> {
    // Parts of a decrypted message exist only in memory (never cached or fetched).
    if crate::pgp::is_pseudo(blob_id) {
        return crate::pgp::memory_blob(account, blob_id).map(|(_, data)| data);
    }
    let (k, b) = (key.to_owned(), blob_id.to_owned());
    if let Ok(Some((_, data))) = with_db(svc.db(), move |s| s.blob(&k, &b)).await {
        return Some(data);
    }
    let data = svc.engine(account)?.server().download(blob_id).await.ok()?;
    let (k, b, m, d) = (
        key.to_owned(),
        blob_id.to_owned(),
        mime.to_owned(),
        data.clone(),
    );
    let _ = with_db(svc.db(), move |s| s.put_blob(&k, &b, &m, &d)).await;
    Some(data)
}

async fn remote_allowed(svc: &AccountService, key: &str, email: &FullEmail) -> bool {
    let (k, id) = (key.to_owned(), email.id.clone());
    let senders: Vec<String> = email.from.iter().map(|a| a.email.clone()).collect();
    with_db(svc.db(), move |s| {
        if s.is_remote_allowed(&k, RemoteAllow::Message, &id)? {
            return Ok(true);
        }
        for sender in &senders {
            if s.is_remote_allowed(&k, RemoteAllow::Sender, sender)? {
                return Ok(true);
            }
        }
        Ok(false)
    })
    .await
    .unwrap_or(false)
}

/// Remote images for an allowed message: cached ones from the blob table
/// (key `remote:<url>`), the rest fetched (if online) and cached.
async fn remote_images(
    svc: &AccountService,
    account: &str,
    key: &str,
    urls: Vec<String>,
) -> HashMap<String, InlineImage> {
    let (k, list) = (key.to_owned(), urls.clone());
    let mut found: HashMap<String, InlineImage> = with_db(svc.db(), move |s| {
        let mut out = HashMap::new();
        for url in list {
            if let Some((mime_type, data)) = s.blob(&k, &format!("remote:{url}"))? {
                out.insert(url, InlineImage { mime_type, data });
            }
        }
        Ok(out)
    })
    .await
    .unwrap_or_default();

    let missing: Vec<String> = urls
        .into_iter()
        .filter(|u| !found.contains_key(u))
        .collect();
    if !missing.is_empty() && svc.engine(account).is_some() {
        let fetched = crate::remote::fetch_images(missing).await;
        let (k, store) = (key.to_owned(), fetched.clone());
        let _ = with_db(svc.db(), move |s| {
            for (url, img) in &store {
                s.put_blob(&k, &format!("remote:{url}"), &img.mime_type, &img.data)?;
            }
            Ok(())
        })
        .await;
        found.extend(fetched);
    }
    found
}

const DELIVERY_STATUS: &[&str] = &["message/delivery-status", "message/global-delivery-status"];
const RETURNED: &[&str] = &[
    "message/rfc822",
    "message/global",
    "text/rfc822-headers",
    "message/global-headers",
];

fn is_report_part(mime: &str) -> bool {
    let m = mime.to_ascii_lowercase();
    DELIVERY_STATUS.contains(&m.as_str()) || RETURNED.contains(&m.as_str())
}

/// A bounce: its delivery-status part, the returned message's headers, and
/// (online, best effort) the original in this account.
async fn bounce_info(
    svc: &AccountService,
    account: &str,
    key: &str,
    email: &FullEmail,
    text: &str,
) -> Option<tern_core::Bounce> {
    let (status_part, _) = email.attachments.iter().find(|(a, _)| {
        DELIVERY_STATUS.contains(&a.mime_type.to_ascii_lowercase().as_str()) && a.size <= 64 * 1024
    })?;
    let status = cached_blob(
        svc,
        account,
        key,
        &status_part.blob_id,
        &status_part.mime_type,
    )
    .await?;
    let recipients = tern_core::parse_bounce(&String::from_utf8_lossy(&status), text);
    if recipients.is_empty() {
        return None;
    }
    let mut bounce = tern_core::Bounce {
        recipients,
        ..Default::default()
    };
    if let Some((returned, _)) = email.attachments.iter().find(|(a, _)| {
        RETURNED.contains(&a.mime_type.to_ascii_lowercase().as_str()) && a.size <= 25 * 1024 * 1024
    }) && let Some(raw) =
        cached_blob(svc, account, key, &returned.blob_id, &returned.mime_type).await
    {
        let head = String::from_utf8_lossy(&raw[..raw.len().min(64 * 1024)]).into_owned();
        (bounce.original_message_id, bounce.original_subject) = tern_core::returned_headers(&head);
    }
    if let (Some(id), Some(subject), Some(engine)) = (
        bounce.original_message_id.clone(),
        bounce.original_subject.clone(),
        svc.engine(account),
    ) {
        let server = engine.server().clone();
        let found = tokio::time::timeout(std::time::Duration::from_secs(5), async move {
            server.find_by_message_id(&subject, &id).await
        })
        .await;
        if let Ok(Ok(Some((email_id, thread_id)))) = found {
            bounce.original_email_id = Some(email_id);
            bounce.original_thread_id = Some(thread_id);
        }
    }
    Some(bounce)
}

/// "Fwd: …", "Fw: …", Dutch "Doorst: …", German "WG: …", French "TR: …".
fn is_forward(subject: &str) -> bool {
    let s = subject.trim_start().to_lowercase();
    ["fwd:", "fw:", "doorst:", "wg:", "tr:", "fwd :", "tr :"]
        .iter()
        .any(|p| s.starts_with(p))
}

pub async fn render_email(
    svc: &AccountService,
    account: &str,
    key: &str,
    email: FullEmail,
) -> Result<EmailView, CommandError> {
    // Encrypted or signed: the decrypted content (memory only) and the badge.
    let (email, pgp) = if crate::smime::applies(&email) {
        crate::smime::open(svc, account, key, email).await
    } else {
        crate::pgp::open(svc, account, key, email).await
    };
    let mut chunks = Vec::with_capacity(email.body.len());
    let mut wanted: Vec<(String, String, String, u64)> = Vec::new(); // key, blob, mime, size
    for part in &email.body {
        match part {
            BodyPart::Html(h) => chunks.push(BodyChunk::Html(h.clone())),
            BodyPart::Text(t) => chunks.push(BodyChunk::Text(t.clone())),
            BodyPart::Image {
                blob_id,
                mime_type,
                size,
            } => {
                let cid_key = format!("blob:{blob_id}");
                wanted.push((cid_key.clone(), blob_id.clone(), mime_type.clone(), *size));
                chunks.push(BodyChunk::Image { cid_key });
            }
        }
    }

    let referenced = tern_render::referenced_cids(&chunks);
    for part in &email.inline_parts {
        if referenced.contains(&part.cid) {
            wanted.push((
                part.cid.clone(),
                part.blob_id.clone(),
                part.mime_type.clone(),
                part.size,
            ));
        }
    }

    let mut images = HashMap::new();
    let mut budget = MAX_INLINE_TOTAL;
    for (cid_key, blob_id, mime_type, size) in wanted {
        if !tern_render::is_safe_image_type(&mime_type) || size > MAX_INLINE_IMAGE || size > budget
        {
            continue;
        }
        // A missing inline image shouldn't make the whole message unreadable.
        if let Some(data) = cached_blob(svc, account, key, &blob_id, &mime_type).await {
            budget = budget.saturating_sub(data.len() as u64);
            images.insert(cid_key, InlineImage { mime_type, data });
        }
    }

    let allowed = remote_allowed(svc, key, &email).await;
    let remote = if allowed {
        remote_images(
            svc,
            account,
            key,
            tern_render::referenced_remote_images(&chunks),
        )
        .await
    } else {
        HashMap::new()
    };

    // Replies fold the quoted history; a forward's quote is the point of it.
    let rendered =
        tern_render::render_folding(&chunks, &images, &remote, !is_forward(&email.subject));
    let text: String = email
        .body
        .iter()
        .map(|part| match part {
            BodyPart::Html(h) => tern_render::html_to_text(h),
            BodyPart::Text(t) => t.clone(),
            BodyPart::Image { .. } => String::new(),
        })
        .collect::<Vec<_>>()
        .join("\n");
    let code = tern_core::one_time_code(&email.subject, &text);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64);
    // Not for drafts or one-time codes (their "valid until" times aren't plans).
    let dates = if code.is_none() {
        tern_calendar::find_dates(&text, email.sent_at.unwrap_or(email.received_at), now, 3)
            .into_iter()
            .map(|d| tern_core::MailDate {
                phrase: d.phrase,
                start_utc: d.start_utc,
                end_utc: d.end_utc,
                all_day: d.all_day,
            })
            .collect()
    } else {
        Vec::new()
    };
    let mut cards: Vec<tern_core::SmartCard> = email
        .body
        .iter()
        .flat_map(|part| match part {
            BodyPart::Html(h) => tern_core::smart_cards(h),
            _ => Vec::new(),
        })
        .take(6)
        .collect();
    // Shops without schema.org data (Amazon), not when the sender check failed.
    let failed = email
        .sender_check
        .as_ref()
        .is_some_and(|c| c.verdict == tern_core::SenderVerdict::Failed);
    if cards.is_empty()
        && !failed
        && let Some(sender) = email.from.first()
    {
        let html = email
            .body
            .iter()
            .filter_map(|part| match part {
                BodyPart::Html(h) => Some(h.as_str()),
                _ => None,
            })
            .collect::<Vec<_>>()
            .join("\n");
        cards = crate::orders::shop_cards(
            &sender.email,
            &email.subject,
            &html,
            email.sent_at.unwrap_or(email.received_at),
        );
    }
    let bounce = bounce_info(svc, account, key, &email, &text).await;
    let attachments: Vec<Attachment> = email
        .attachments
        .into_iter()
        .filter(|(_, cid)| !cid.as_ref().is_some_and(|c| rendered.used_cids.contains(c)))
        // A bounce's report parts are shown as its banner.
        .filter(|(a, _)| bounce.is_none() || !is_report_part(&a.mime_type))
        .map(|(a, _)| a)
        .collect();

    let k = key.to_owned();
    let mine = with_db(svc.db(), move |s| s.identities(&k))
        .await
        .unwrap_or_default();
    let from_me = email
        .from
        .iter()
        .any(|f| mine.iter().any(|i| i.email.eq_ignore_ascii_case(&f.email)));
    // A receipt request is offered for others' mail only, and only once.
    let receipt_requested = match email.receipt_to.first() {
        Some(to) if !email.mdn_sent && !from_me => Some(to.clone()),
        _ => None,
    };
    // Sent to one of my masked addresses (`me+tag@…`)?
    let masked_tag = if from_me {
        None
    } else {
        email.to.iter().chain(&email.cc).find_map(|a| {
            mine.iter()
                .find_map(|i| tern_core::tag_of(&a.email, &i.email))
        })
    };
    let signature = match email.from.first() {
        Some(sender) if !from_me && !tern_core::is_automated_sender(&sender.email) => {
            signature_offer(svc, key, &text, sender).await
        }
        _ => None,
    };
    Ok(EmailView {
        poll: email.poll.is_some(),
        is_receipt: email.receipt_report.is_some(),
        bounce,
        receipt_requested,
        masked_tag,
        dates,
        signature,
        id: email.id,
        thread_id: email.thread_id,
        from: email.from,
        to: email.to,
        cc: email.cc,
        reply_to: email.reply_to,
        subject: email.subject,
        preview: email.preview,
        received_at: email.received_at,
        sent_at: email.sent_at,
        seen: email.seen,
        flagged: email.flagged,
        body_document: rendered.document,
        remote_blocked: rendered.remote_blocked,
        own_colors: rendered.own_colors,
        link_warnings: rendered.link_warnings,
        trackers: rendered.trackers,
        code,
        cards,
        spam: email.spam.clone(),
        risky_attachments: attachments
            .iter()
            .filter(|a| tern_render::risky_attachment(a.name.as_deref(), &a.mime_type).is_some())
            .map(|a| a.blob_id.clone())
            .collect(),
        unsubscribe: None,
        follow_up: false,
        remote_allowed: allowed,
        truncated: email.truncated,
        sender_check: email.sender_check.clone(),
        attachments,
        message_id: email.message_id.first().cloned(),
        references: email.references,
        is_draft: false,
        team_note: false,
        pgp,
    })
}

/// Allow remote content for one message, or for everything from a sender.
pub async fn allow_remote(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    sender: Option<&str>,
) -> Result<(), CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let (kind, value) = match sender {
        Some(s) => (RemoteAllow::Sender, s.to_owned()),
        None => (RemoteAllow::Message, email_id.to_owned()),
    };
    with_db(svc.db(), move |s| s.allow_remote(&key, kind, &value)).await?;
    Ok(())
}

/// A safe file name for the save dialog: no path separators, reserved or
/// control characters, no leading dots, bounded length.
pub fn safe_file_name(name: Option<&str>) -> String {
    let raw = name.unwrap_or("").trim();
    let mut out: String = raw
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    out = out
        .trim_start_matches(['.', ' '])
        .trim_end_matches(['.', ' '])
        .to_owned();
    if out.chars().count() > 200 {
        out = out.chars().take(200).collect();
    }
    // Windows reserved device names.
    let stem = out.split('.').next().unwrap_or("").to_ascii_uppercase();
    let reserved = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (stem.len() == 4
            && (stem.starts_with("COM") || stem.starts_with("LPT"))
            && stem.as_bytes()[3].is_ascii_digit());
    if out.is_empty() || reserved {
        format!(
            "attachment{}",
            if out.is_empty() {
                String::new()
            } else {
                format!("-{out}")
            }
        )
    } else {
        out
    }
}

/// What the sender's signature adds to their contact in this account.
async fn signature_offer(
    svc: &AccountService,
    key: &str,
    text: &str,
    sender: &tern_core::Address,
) -> Option<tern_core::SignatureOffer> {
    let found = tern_core::signature_details(text, sender.name.as_deref(), &sender.email);
    if found.is_empty() {
        return None;
    }
    let (k, email) = (key.to_owned(), sender.email.to_lowercase());
    let contact = with_db(svc.db(), move |s| s.contacts_by_address(&[email]))
        .await
        .ok()?
        .into_iter()
        .find(|(acc, c)| acc == &k && !c.is_group)
        .map(|(_, c)| c);
    // The same number written differently (+32 470… / 0470…): the last 9 digits.
    let tail = |p: &str| {
        let d: String = p.chars().filter(char::is_ascii_digit).collect();
        d[d.len().saturating_sub(9)..].to_owned()
    };
    let known: Vec<String> = contact
        .iter()
        .flat_map(|c| c.phones.iter().map(|p| tail(&p.value)))
        .collect();
    let offer = tern_core::SignatureOffer {
        contact_id: contact.as_ref().map(|c| c.id.clone()),
        phones: found
            .phones
            .into_iter()
            .filter(|(p, _)| !known.contains(&tail(p)))
            .map(|(value, label)| tern_core::ContactEntry {
                key: None,
                value,
                label,
            })
            .collect(),
        title: found
            .title
            .filter(|_| contact.as_ref().is_none_or(|c| c.title.trim().is_empty())),
        organization: found.organization.filter(|_| {
            contact
                .as_ref()
                .is_none_or(|c| c.organization.trim().is_empty())
        }),
    };
    (!offer.phones.is_empty() || offer.title.is_some() || offer.organization.is_some())
        .then_some(offer)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_names_are_made_safe() {
        assert_eq!(safe_file_name(Some("report.pdf")), "report.pdf");
        assert_eq!(safe_file_name(Some("../../etc/passwd")), "_.._etc_passwd");
        assert_eq!(safe_file_name(Some("..\\..\\win.ini")), "_.._win.ini");
        assert_eq!(safe_file_name(Some("a\u{0}b\nc.txt")), "a_b_c.txt");
        assert_eq!(safe_file_name(Some("  .hidden ")), "hidden");
        assert_eq!(safe_file_name(Some("CON.txt")), "attachment-CON.txt");
        assert_eq!(safe_file_name(Some("com1")), "attachment-com1");
        assert_eq!(safe_file_name(None), "attachment");
        assert_eq!(safe_file_name(Some("...")), "attachment");
        assert_eq!(safe_file_name(Some(&"x".repeat(300))).len(), 200);
    }
}
