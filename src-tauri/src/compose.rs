//! Writing mail: drafts (saved locally, synced by the session), replies and
//! forwards, attachments and inline images picked through Rust-side dialogs,
//! and sending (online only).

use std::collections::HashSet;
use std::hash::{BuildHasher, RandomState};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::Serialize;
use tauri::AppHandle;
use tauri_plugin_dialog::DialogExt;
use tern_core::{
    Address, BodyPart, ComposeContext, ComposeKind, Draft, DraftAttachment, EmailOp, FullEmail,
    Identity, prefixed_subject,
};
use tern_jmap::{Hold, JmapError};
use tern_render::BodyChunk;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::{CommandError, ErrorKind};

/// Per attachment and for all attachments of a message together.
const MAX_ATTACHMENTS: u64 = 25 * 1024 * 1024;

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or_default()
}

/// Locally unique id: time plus a random-seeded hash.
pub(crate) fn new_id(prefix: &str) -> String {
    let noise = RandomState::new().hash_one(now_ms());
    format!("{prefix}{:x}{:08x}", now_ms(), noise as u32)
}

async fn key(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    Ok(svc.require(account).await?.key.as_str().to_owned())
}

/// Sending identities from the cache, refreshed in the background. Only
/// waits for the server when nothing is cached yet: opening the composer must
/// never hang on a connection that died without us noticing.
pub async fn identities(
    svc: &AccountService,
    account: &str,
) -> Result<Vec<Identity>, CommandError> {
    let k = key(svc, account).await?;
    let cached = with_db(svc.db(), move |s| s.identities(&k)).await?;
    let Some(engine) = svc.engine(account) else {
        return Ok(cached);
    };
    if cached.is_empty() {
        return Ok(engine.refresh_identities().await.unwrap_or_default());
    }
    tokio::spawn(async move {
        let _ = engine.refresh_identities().await;
    });
    Ok(cached)
}

/// Create or change a sending identity (online), then re-read them all.
pub async fn save_identity(
    svc: &AccountService,
    account: &str,
    edit: tern_jmap::IdentityEdit,
) -> Result<Vec<Identity>, CommandError> {
    if edit.name.trim().chars().count() > 200 {
        return Err(CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "that name is too long",
        ));
    }
    let engine = svc.engine_or_offline(account)?;
    engine.server().save_identity(&edit).await?;
    Ok(engine.refresh_identities().await?)
}

/// Delete a sending identity (online), then re-read them all.
pub async fn delete_identity(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Vec<Identity>, CommandError> {
    let engine = svc.engine_or_offline(account)?;
    engine.server().delete_identity(id).await?;
    Ok(engine.refresh_identities().await?)
}

/// The original message, from the body cache or (online) the server.
async fn original(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    thread_id: &str,
) -> Result<FullEmail, CommandError> {
    // An encrypted message opened in the reader: its decrypted content (memory only).
    if let Some(e) = crate::pgp::decrypted(account, email_id) {
        return Ok(e);
    }
    let k = key(svc, account).await?;
    let id = email_id.to_owned();
    if let Some(e) = with_db(svc.db(), move |s| s.body(&k, &id)).await? {
        return Ok(e);
    }
    let engine = svc.engine_or_offline(account)?;
    engine
        .server()
        .thread_emails(thread_id)
        .await?
        .into_iter()
        .find(|e| e.id == email_id)
        .ok_or_else(|| CommandError::new(ErrorKind::Internal, "the message no longer exists"))
}

/// Smart reply drafts: what the open message asks (the reply coach's questions and
/// requests, the subject's echo merged) and whether it is written in Dutch. Nothing
/// for own mail, automated senders or very large bodies.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MessageAsks {
    pub asks: Vec<tern_calendar::Ask>,
    pub dutch: bool,
}

pub async fn message_asks(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    thread_id: &str,
    dutch_app: bool,
) -> Result<MessageAsks, CommandError> {
    let none = MessageAsks {
        asks: Vec::new(),
        dutch: dutch_app,
    };
    let email = original(svc, account, email_id, thread_id).await?;
    let Some(sender) = email.from.first().map(|a| a.email.to_lowercase()) else {
        return Ok(none);
    };
    if tern_core::is_automated_sender(&sender) {
        return Ok(none);
    }
    // Own addresses: the account's identities and login (also through a shared account's parent).
    let own_account = svc
        .require(account)
        .await?
        .shared_from
        .map(|p| p.as_str().to_owned());
    let mine = own_account.as_deref().unwrap_or(account);
    let ids = identities(svc, mine).await.unwrap_or_default();
    let k = key(svc, mine).await?;
    if ids.iter().any(|i| i.email.eq_ignore_ascii_case(&sender))
        || k.rsplit_once('@')
            .is_some_and(|(u, _)| u.eq_ignore_ascii_case(&sender))
    {
        return Ok(none);
    }
    let quoted = tern_render::quote_body(&chunks(&email));
    if quoted.len() > 512 * 1024 {
        return Ok(none);
    }
    let text = tern_render::html_to_text(&quoted);
    Ok(MessageAsks {
        asks: tern_calendar::asks_to_answer(&email.subject, &text, 6),
        dutch: tern_calendar::looks_dutch(&format!("{}\n{}", email.subject, text), dutch_app),
    })
}

fn chunks(email: &FullEmail) -> Vec<BodyChunk> {
    email
        .body
        .iter()
        .filter_map(|p| match p {
            BodyPart::Html(h) => Some(BodyChunk::Html(h.clone())),
            BodyPart::Text(t) => Some(BodyChunk::Text(t.clone())),
            BodyPart::Image { .. } => None,
        })
        .collect()
}

/// Recipients for a reply: Reply-To (or From); reply-all adds To and Cc.
/// Our own addresses are left out; duplicates are removed.
pub fn reply_recipients(
    email: &FullEmail,
    all: bool,
    own: &HashSet<String>,
) -> (Vec<Address>, Vec<Address>) {
    let mut seen: HashSet<String> = HashSet::new();
    let mut take = |list: &[Address]| -> Vec<Address> {
        list.iter()
            .filter(|a| {
                let e = a.email.to_lowercase();
                !own.contains(&e) && seen.insert(e)
            })
            .cloned()
            .collect()
    };
    let sender = if email.reply_to.is_empty() {
        &email.from
    } else {
        &email.reply_to
    };
    let mut to = take(sender);
    let cc = if all {
        to.extend(take(&email.to));
        take(&email.cc)
    } else {
        Vec::new()
    };
    if to.is_empty() {
        // Replying to our own message: write to its recipients instead.
        to = email.to.clone();
    }
    (to, cc)
}

pub fn context(email: &FullEmail, kind: ComposeKind, own: &HashSet<String>) -> ComposeContext {
    let (to, cc, subject, attachments) = match kind {
        ComposeKind::Reply | ComposeKind::ReplyAll => {
            let (to, cc) = reply_recipients(email, kind == ComposeKind::ReplyAll, own);
            (to, cc, prefixed_subject("Re", &email.subject), Vec::new())
        }
        ComposeKind::Forward => {
            let attachments = email
                .attachments
                .iter()
                .filter(|(_, cid)| cid.is_none())
                .map(|(a, _)| DraftAttachment {
                    id: new_id("a"),
                    name: a.name.clone().unwrap_or_else(|| "attachment".into()),
                    mime_type: a.mime_type.clone(),
                    size: a.size,
                    blob_id: Some(a.blob_id.clone()),
                })
                .collect();
            (
                Vec::new(),
                Vec::new(),
                prefixed_subject("Fwd", &email.subject),
                attachments,
            )
        }
    };
    let (in_reply_to, references) = match kind {
        ComposeKind::Forward => (Vec::new(), Vec::new()),
        _ => {
            let mut refs = email.references.clone();
            refs.extend(email.message_id.iter().cloned());
            (email.message_id.clone(), refs)
        }
    };
    ComposeContext {
        to,
        cc,
        subject,
        quoted_html: tern_render::quote_body(&chunks(email)),
        original_from: email.from.clone(),
        original_to: email.to.clone(),
        original_date: email.sent_at.unwrap_or(email.received_at),
        original_subject: email.subject.clone(),
        in_reply_to,
        references,
        attachments,
    }
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NewDraft {
    pub draft: Draft,
    pub context: Option<ComposeContext>,
    /// The account the draft belongs to: replies to mail in a shared account
    /// are written from the user's own account.
    pub account: String,
}

/// Plain text → paragraphs, the way the composer writes them (HTML-escaped).
pub(crate) fn text_to_html(text: &str) -> String {
    let escape = |s: &str| {
        s.replace('&', "&amp;")
            .replace('<', "&lt;")
            .replace('>', "&gt;")
            .replace('"', "&quot;")
    };
    text.trim()
        .split("\n\n")
        .map(|p| format!("<p>{}</p>", escape(p.trim()).replace('\n', "<br>")))
        .collect()
}

/// A body written as plain text (an AI assistant's draft, a reply typed in a
/// notification), followed by the sender identity's signature like the composer adds it.
pub(crate) async fn text_with_signature(svc: &AccountService, nd: &NewDraft, text: &str) -> String {
    let signature = identities(svc, &nd.account)
        .await
        .unwrap_or_default()
        .into_iter()
        .find(|i| Some(&i.id) == nd.draft.identity_id.as_ref())
        .map(|i| i.html_signature)
        .filter(|s| !s.trim().is_empty());
    let mut html = text_to_html(text);
    if let Some(sig) = signature {
        html.push_str(&format!(
            "<p><br></p><div class=\"tern-signature\">{sig}</div>"
        ));
    }
    html
}

/// Android: a reply typed in a new-mail notification. Built like the composer's
/// reply (recipients, subject, threading), with the text and the signature, then
/// sent (held for undo send like any message). When sending fails the reply stays
/// in Drafts; the error says so.
pub async fn quick_reply(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    thread_id: &str,
    text: &str,
) -> Result<(), CommandError> {
    let mut nd = new_draft(
        svc,
        account,
        Some(ComposeKind::Reply),
        Some(email_id.to_owned()),
        Some(thread_id.to_owned()),
    )
    .await?;
    nd.draft.html = text_with_signature(svc, &nd, text).await;
    nd.draft.attachments.clear();
    let saved = save_draft(svc, &nd.account, nd.draft).await?;
    send_draft(svc, &nd.account, &saved.id, None).await?;
    Ok(())
}

/// A fresh draft (not saved until the user changes something).
pub async fn new_draft(
    svc: &AccountService,
    account: &str,
    kind: Option<ComposeKind>,
    email_id: Option<String>,
    thread_id: Option<String>,
) -> Result<NewDraft, CommandError> {
    // The message replied to lives in `source`; the draft in the user's own account.
    let source = account;
    let own_account = svc
        .require(account)
        .await?
        .shared_from
        .map(|p| p.as_str().to_owned());
    let account = own_account.as_deref().unwrap_or(account);
    let k = key(svc, account).await?;
    let ids = identities(svc, account).await.unwrap_or_default();
    let mut draft = Draft {
        request_receipt: false,
        follow_up_at: None,
        pgp_sign: false,
        pgp_encrypt: false,
        smime: false,
        merge: false,
        poll: None,
        id: new_id("d"),
        identity_id: ids.first().map(|i| i.id.clone()),
        to: vec![],
        cc: vec![],
        bcc: vec![],
        subject: String::new(),
        html: String::new(),
        in_reply_to: vec![],
        references: vec![],
        attachments: vec![],
        server_email_id: None,
        updated_at: now_ms(),
    };
    let context = match (kind, email_id, thread_id) {
        (Some(kind), Some(email_id), Some(thread_id)) => {
            let email = original(svc, source, &email_id, &thread_id).await?;
            // Answering an encrypted message: encrypted too (so the quote
            // never reaches the server in plain text).
            if crate::pgp::decrypted(source, &email_id).is_some() {
                draft.pgp_encrypt = true;
                draft.pgp_sign = true;
                draft.smime = crate::pgp::was_smime(source, &email_id);
            }
            let mut own: HashSet<String> = ids.iter().map(|i| i.email.to_lowercase()).collect();
            if let Some((user, _)) = k.rsplit_once('@') {
                own.insert(user.to_lowercase());
            }
            let mut ctx = context(&email, kind, &own);
            if source != account {
                // Attachments are blobs of the other account: not reusable from ours.
                ctx.attachments.clear();
            }
            // Decrypted attachments exist only in memory, not on the server.
            ctx.attachments
                .retain(|a| !a.blob_id.as_deref().is_some_and(crate::pgp::is_pseudo));
            // Answer from the identity the original was addressed to, if any.
            let addressed: HashSet<String> = email
                .to
                .iter()
                .chain(&email.cc)
                .map(|a| a.email.to_lowercase())
                .collect();
            if let Some(i) = ids
                .iter()
                .find(|i| addressed.contains(&i.email.to_lowercase()))
            {
                draft.identity_id = Some(i.id.clone());
            }
            draft.to = ctx.to.clone();
            draft.cc = ctx.cc.clone();
            draft.subject = ctx.subject.clone();
            draft.in_reply_to = ctx.in_reply_to.clone();
            draft.references = ctx.references.clone();
            draft.attachments = ctx.attachments.clone();
            Some(ctx)
        }
        _ => None,
    };
    Ok(NewDraft {
        draft,
        context,
        account: account.to_owned(),
    })
}

/// Save locally (sanitized) and let the session push it to the server.
pub async fn save_draft(
    svc: &AccountService,
    account: &str,
    mut draft: Draft,
) -> Result<Draft, CommandError> {
    let k = key(svc, account).await?;
    let own = crate::settings::own_signature_images(svc, Some(&k)).await;
    draft.html = tern_render::sanitize_compose_keeping(&draft.html, &own);
    draft.updated_at = now_ms().max(draft.updated_at + 1);
    let total: u64 = draft.attachments.iter().map(|a| a.size).sum();
    if total > MAX_ATTACHMENTS {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "attachments are larger than 25 MB in total",
        ));
    }
    // The server copy id and uploaded attachments' blob ids are owned by the
    // sync; never let the UI overwrite them. (The sync drops an attachment's
    // local bytes once it is uploaded, so an editor still holding it without
    // its blob id would otherwise leave it with neither.)
    let (k2, id) = (k.clone(), draft.id.clone());
    let stored = with_db(svc.db(), move |s| s.draft(&k2, &id)).await?;
    keep_synced_fields(&mut draft, stored.as_ref());
    let stored = draft.clone();
    with_db(svc.db(), move |s| s.save_draft(&k, &stored)).await?;
    svc.kick(account).await;
    Ok(draft)
}

/// Carry over what only the sync writes from the stored copy of a draft.
fn keep_synced_fields(draft: &mut Draft, stored: Option<&Draft>) {
    draft.server_email_id = stored.and_then(|d| d.server_email_id.clone());
    let Some(stored) = stored else { return };
    for a in draft.attachments.iter_mut().filter(|a| a.blob_id.is_none()) {
        if let Some(blob) = stored
            .attachments
            .iter()
            .find(|s| s.id == a.id)
            .and_then(|s| s.blob_id.clone())
        {
            a.blob_id = Some(blob);
        }
    }
}

/// Move a draft to another account (the user picked a sending address of a
/// different account). Attachment bytes are copied; attachments that only
/// exist on the old account's server (forwarded ones) are downloaded first,
/// which needs a connection. The old copy is discarded (server copy too).
pub async fn move_draft(
    svc: &AccountService,
    from: &str,
    to: &str,
    mut draft: Draft,
) -> Result<Draft, CommandError> {
    if from == to {
        return save_draft(svc, to, draft).await;
    }
    let (from_key, to_key) = (key(svc, from).await?, key(svc, to).await?);
    let mut data = Vec::with_capacity(draft.attachments.len());
    for a in &draft.attachments {
        let (k, d, id) = (from_key.clone(), draft.id.clone(), a.id.clone());
        let local = with_db(svc.db(), move |s| s.draft_attachment_data(&k, &d, &id)).await?;
        let bytes = match (local, &a.blob_id) {
            (Some(bytes), _) => bytes,
            (None, Some(blob)) => {
                let engine = svc.engine(from).ok_or_else(|| {
                    CommandError::new(
                        ErrorKind::NotConnected,
                        format!(
                            "can only be moved to another account while online: {}",
                            a.name
                        ),
                    )
                })?;
                engine.server().download(blob).await?
            }
            (None, None) => {
                return Err(CommandError::new(
                    ErrorKind::Internal,
                    format!("attachment missing: {}", a.name),
                ));
            }
        };
        data.push((a.id.clone(), bytes));
    }
    for a in &mut draft.attachments {
        // Blob ids belong to the old account; upload again from the new one.
        a.blob_id = None;
    }
    let (k, d) = (to_key.clone(), draft.id.clone());
    with_db(svc.db(), move |s| {
        for (id, bytes) in &data {
            s.put_draft_attachment(&k, &d, id, bytes)?;
        }
        Ok(())
    })
    .await?;
    // `save_draft` takes the server copy id from the new account's (absent)
    // stored draft, so the old account's copy isn't carried over.
    let moved = save_draft(svc, to, draft).await?;
    discard_draft(svc, from, &moved.id).await?;
    Ok(moved)
}

pub async fn list_drafts(svc: &AccountService, account: &str) -> Result<Vec<Draft>, CommandError> {
    let k = key(svc, account).await?;
    Ok(with_db(svc.db(), move |s| s.drafts(&k)).await?)
}

pub async fn get_draft(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<Option<Draft>, CommandError> {
    let (k, id) = (key(svc, account).await?, id.to_owned());
    Ok(with_db(svc.db(), move |s| s.draft(&k, &id)).await?)
}

/// Throw a draft away, including its server copy (queued, works offline).
pub async fn discard_draft(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<(), CommandError> {
    let (k, id) = (key(svc, account).await?, id.to_owned());
    let had_server_copy = with_db(svc.db(), move |s| {
        let server = s.draft(&k, &id)?.and_then(|d| d.server_email_id);
        if let Some(email_id) = &server {
            s.enqueue(
                &k,
                &EmailOp::Destroy {
                    email_ids: vec![email_id.clone()],
                },
            )?;
        }
        s.delete_draft(&k, &id)?;
        Ok(server.is_some())
    })
    .await?;
    if had_server_copy {
        svc.emit(AppEvent::Synced {
            account: account.to_owned(),
            mailboxes: true,
            emails: true,
            threads: false,
            contacts: false,
            files: false,
            calendars: false,
            identities: false,
        });
        svc.kick(account).await;
    }
    Ok(())
}

/// What the UI needs to offer "Undo" (or to show when a message will go).
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SendResult {
    pub email_id: String,
    pub thread_id: String,
    pub submission_id: String,
    /// Unix seconds when it leaves the server (None: right away).
    pub send_at: Option<i64>,
}

/// Send a draft now (held `undoSendSecs` for undo) or at `send_at` (unix seconds).
pub async fn send_draft(
    svc: &AccountService,
    account: &str,
    id: &str,
    send_at: Option<i64>,
) -> Result<SendResult, CommandError> {
    let engine = svc.engine(account).ok_or_else(|| {
        CommandError::new(
            ErrorKind::NotConnected,
            "you're offline: the message is saved as a draft and can be sent once you're connected",
        )
    })?;
    let (k, d) = (account.to_owned(), id.to_owned());
    let stored = with_db(svc.db(), move |s| s.draft(&k, &d)).await?;
    let recipients = stored
        .as_ref()
        .map(|d| [d.to.clone(), d.cc.clone(), d.bcc.clone()].concat())
        .unwrap_or_default();
    let now = now_ms() / 1000;
    let undo = crate::settings::get(svc)
        .await
        .map(|s| s.undo_send_secs)
        .unwrap_or(0);
    let hold = match send_at {
        Some(at) if at > now + 60 => {
            if !engine.server().can_hold_until(at).await? {
                return Err(CommandError::new(
                    ErrorKind::Rejected,
                    "your mail server can't send that far ahead",
                ));
            }
            Hold::Until(at)
        }
        _ if undo > 0 => Hold::For(undo),
        _ => Hold::Now,
    };
    let sent = match &stored {
        Some(d) if (d.pgp_sign || d.pgp_encrypt) && d.smime => {
            crate::smime::send(svc, account, d, hold).await?
        }
        Some(d) if d.pgp_sign || d.pgp_encrypt => crate::pgp::send(svc, account, d, hold).await?,
        _ => {
            let from = sender_address(svc, account, stored.as_ref()).await;
            // A scheduling poll's times go along in a header (checked first).
            let poll: Vec<(String, String)> = stored
                .as_ref()
                .and_then(|d| d.poll.as_deref())
                .and_then(tern_calendar::decode_poll)
                .map(|o| {
                    (
                        tern_calendar::POLL_HEADER.to_owned(),
                        tern_calendar::encode_poll(&o),
                    )
                })
                .into_iter()
                .collect();
            let had_poll = !poll.is_empty();
            if let Some(from) = &from {
                crate::pgp::prepare_plain_send(svc, account, from, poll).await;
            }
            let sent = engine.send_draft(id, hold).await;
            // The headers stay for this sender: other sends mustn't carry the poll.
            if had_poll && let Some(from) = &from {
                crate::pgp::prepare_plain_send(svc, account, from, Vec::new()).await;
            }
            sent?
        }
    };
    // Remembered for address suggestions.
    let k = account.to_owned();
    let _ = with_db(svc.db(), move |s| {
        s.record_recipients(&k, &recipients, now_ms() / 1000)
    })
    .await;
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(SendResult {
        email_id: sent.email_id,
        thread_id: sent.thread_id,
        submission_id: sent.submission_id,
        send_at: match hold {
            Hold::Now => None,
            Hold::For(secs) => Some(now + i64::from(secs)),
            Hold::Until(at) => Some(at),
        },
    })
}

/// A mail merge that went out (held for undo).
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MergeResult {
    /// How many personal copies were sent.
    pub sent: usize,
    pub total: usize,
    /// Why it stopped early (the draft keeps the people not reached).
    pub stopped: Option<String>,
    /// For "Undo" while the copies are held (None when nothing can be undone).
    pub undo: Option<String>,
    /// Unix seconds when the copies leave the server (None: right away).
    pub send_at: Option<i64>,
}

type MergeUndo = (String, Draft, Vec<(String, String)>);

fn merges() -> &'static std::sync::Mutex<std::collections::HashMap<String, MergeUndo>> {
    static M: std::sync::OnceLock<std::sync::Mutex<std::collections::HashMap<String, MergeUndo>>> =
        std::sync::OnceLock::new();
    M.get_or_init(Default::default)
}

/// Mail merge: send the draft to each To recipient on their own, with
/// `{first name}` / `{name}` / `{email}` filled in (first names from their
/// contact, else from the name in the address). Held like any send (undo
/// send), so all copies can be stopped together.
pub async fn send_merge(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<MergeResult, CommandError> {
    let engine = svc.engine(account).ok_or_else(|| {
        CommandError::new(
            ErrorKind::NotConnected,
            "you're offline: the message is saved as a draft and can be sent once you're connected",
        )
    })?;
    let k = key(svc, account).await?;
    let (k2, d) = (k.clone(), id.to_owned());
    let draft = with_db(svc.db(), move |s| s.draft(&k2, &d))
        .await?
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "the draft no longer exists"))?;
    if draft.pgp_sign || draft.pgp_encrypt {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "a mail merge can't be signed or encrypted",
        ));
    }
    if draft.to.len() > 500 {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "a mail merge goes to at most 500 people",
        ));
    }
    // One copy per address, in the order written.
    let mut seen = HashSet::new();
    let to: Vec<Address> = draft
        .to
        .iter()
        .filter(|a| seen.insert(a.email.to_lowercase()))
        .cloned()
        .collect();
    let addresses: Vec<String> = to.iter().map(|a| a.email.to_lowercase()).collect();
    let contacts = with_db(svc.db(), move |s| s.contacts_by_address(&addresses)).await?;
    let people: Vec<(Address, tern_core::MergePerson)> = to
        .iter()
        .map(|a| {
            let contact = contacts.iter().find(|(acc, c)| {
                acc == &k
                    && c.emails
                        .iter()
                        .any(|e| e.value.eq_ignore_ascii_case(&a.email))
            });
            let given = contact.map(|(_, c)| c.given.as_str());
            let name = a
                .name
                .clone()
                .filter(|n| !n.trim().is_empty())
                .or_else(|| contact.map(|(_, c)| c.display_name.clone()))
                .unwrap_or_default();
            (
                a.clone(),
                tern_core::MergePerson {
                    first_name: tern_core::first_name_for(given, Some(&name)),
                    name,
                    email: a.email.clone(),
                },
            )
        })
        .collect();
    let undo_secs = crate::settings::get(svc)
        .await
        .map(|s| s.undo_send_secs)
        .unwrap_or(0);
    let hold = if undo_secs > 0 {
        Hold::For(undo_secs)
    } else {
        Hold::Now
    };
    let total = people.len();
    let (sent, stopped) = engine.send_merge(id, hold, &people).await?;
    let now = now_ms() / 1000;
    let reached: Vec<Address> = people[..sent.len()]
        .iter()
        .map(|(a, _)| a.clone())
        .collect();
    let k2 = k.clone();
    let _ = with_db(svc.db(), move |s| s.record_recipients(&k2, &reached, now)).await;
    let undo = (undo_secs > 0 && !sent.is_empty() && stopped.is_none()).then(|| {
        let token = format!("{account}#{}", now_ms());
        let list = sent
            .iter()
            .map(|x| (x.email_id.clone(), x.submission_id.clone()))
            .collect();
        if let Ok(mut m) = merges().lock() {
            m.retain(|_, (acc, _, _)| acc != account);
            m.insert(token.clone(), (account.to_owned(), draft.clone(), list));
        }
        token
    });
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(MergeResult {
        sent: sent.len(),
        total,
        stopped,
        undo,
        send_at: (undo_secs > 0).then(|| now + i64::from(undo_secs)),
    })
}

/// Undo a mail merge: stop every held copy and reopen the draft. Fails when
/// they have already gone.
pub async fn undo_merge(
    svc: &AccountService,
    account: &str,
    token: &str,
) -> Result<Draft, CommandError> {
    let entry = merges().lock().ok().and_then(|mut m| m.remove(token));
    let Some((acc, mut draft, sent)) = entry.filter(|(acc, _, _)| acc == account) else {
        return Err(CommandError::new(
            ErrorKind::Rejected,
            "Too late: it has already been sent.",
        ));
    };
    let engine = svc
        .engine(&acc)
        .ok_or_else(|| CommandError::new(ErrorKind::NotConnected, "you're offline"))?;
    let stopped = engine.server().cancel_and_destroy(&sent).await?;
    if stopped == 0 {
        return Err(CommandError::new(
            ErrorKind::Rejected,
            "Too late: it has already been sent.",
        ));
    }
    draft.server_email_id = None;
    draft.updated_at = now_ms();
    let (k, stored) = (key(svc, account).await?, draft.clone());
    with_db(svc.db(), move |s| s.save_draft(&k, &stored)).await?;
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(draft)
}

/// The address a draft is sent from (its identity, else the first one).
async fn sender_address(
    svc: &AccountService,
    account: &str,
    draft: Option<&Draft>,
) -> Option<String> {
    let k = key(svc, account).await.ok()?;
    let ids = with_db(svc.db(), move |s| s.identities(&k)).await.ok()?;
    ids.iter()
        .find(|i| draft.is_some_and(|d| d.identity_id.as_ref() == Some(&i.id)))
        .or_else(|| ids.first())
        .map(|i| i.email.clone())
}

/// Stop a held message (undo send, or a scheduled one) and reopen it as a
/// draft. Fails when it has already gone.
pub async fn cancel_send(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    thread_id: &str,
    submission_id: Option<&str>,
) -> Result<Draft, CommandError> {
    let engine = svc
        .engine(account)
        .ok_or_else(|| CommandError::new(ErrorKind::NotConnected, "you're offline"))?;
    engine
        .server()
        .cancel_send(email_id, submission_id)
        .await
        .map_err(|e| match e {
            JmapError::Rejected(m) => {
                CommandError::new(ErrorKind::Rejected, format!("Too late: {m}."))
            }
            other => other.into(),
        })?;
    let draft = match crate::pgp::take_sent_draft(account, email_id) {
        // A PGP message: the server copy is encrypted; reopen the local draft.
        Some(mut local) => {
            local.server_email_id = Some(email_id.to_owned());
            local.updated_at = now_ms();
            let (k, stored) = (key(svc, account).await?, local.clone());
            with_db(svc.db(), move |s| s.save_draft(&k, &stored)).await?;
            local
        }
        None => edit_server_draft(svc, account, email_id, thread_id).await?,
    };
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(draft)
}

/// When a scheduled message will be sent (None: not pending, or offline).
pub async fn scheduled_send(
    svc: &AccountService,
    account: &str,
    email_id: &str,
) -> Result<Option<i64>, CommandError> {
    let Some(engine) = svc.engine(account) else {
        return Ok(None);
    };
    Ok(engine
        .server()
        .pending_submissions(email_id)
        .await?
        .into_iter()
        .map(|(_, at)| at)
        .min())
}

/// Turn an existing server draft (e.g. from another device) into a local one.
pub async fn edit_server_draft(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    thread_id: &str,
) -> Result<Draft, CommandError> {
    let (k, id) = (key(svc, account).await?, email_id.to_owned());
    if let Some(local) = with_db(svc.db(), move |s| s.draft_by_server_email(&k, &id)).await? {
        return Ok(local);
    }
    let email = original(svc, account, email_id, thread_id).await?;
    let draft = draft_from(svc, account, &email).await?;
    let (k, stored) = (key(svc, account).await?, draft.clone());
    with_db(svc.db(), move |s| {
        s.save_draft(&k, &stored)?;
        // It already is on the server as-is.
        s.mark_draft_synced(
            &k,
            &stored.id,
            stored.updated_at,
            &stored.server_email_id.clone().unwrap_or_default(),
        )
    })
    .await?;
    Ok(draft)
}

/// A sent message again as a new draft, to `to` only (a bounce's recipients,
/// typos fixed). The original stays where it is.
pub async fn resend_draft(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    thread_id: &str,
    to: Vec<Address>,
) -> Result<Draft, CommandError> {
    let email = original(svc, account, email_id, thread_id).await?;
    let mut draft = draft_from(svc, account, &email).await?;
    draft.to = to;
    draft.cc = Vec::new();
    draft.bcc = Vec::new();
    draft.server_email_id = None;
    let (k, stored) = (key(svc, account).await?, draft.clone());
    with_db(svc.db(), move |s| s.save_draft(&k, &stored)).await?;
    Ok(draft)
}

/// The editable draft of a message on the server (its body, inline images and
/// attachments by blob id).
async fn draft_from(
    svc: &AccountService,
    account: &str,
    email: &FullEmail,
) -> Result<Draft, CommandError> {
    let email_id = email.id.as_str();
    let was_encrypted = crate::pgp::decrypted(account, email_id).is_some();
    let ids = identities(svc, account).await.unwrap_or_default();
    let from = email.from.first().map(|a| a.email.to_lowercase());
    let identity_id = ids
        .iter()
        .find(|i| Some(i.email.to_lowercase()) == from)
        .or_else(|| ids.first())
        .map(|i| i.id.clone());

    // Inline images: bring the cid: parts back as data: URLs for the editor.
    let mut html = String::new();
    for chunk in chunks(email) {
        match chunk {
            BodyChunk::Html(h) => html.push_str(&h),
            BodyChunk::Text(t) => {
                html.push_str("<div style=\"white-space: pre-wrap\">");
                html.push_str(&tern_render::text_to_html(&t));
                html.push_str("</div>");
            }
            BodyChunk::Image { .. } => {}
        }
    }
    if let Some(engine) = svc.engine(account) {
        for part in &email.inline_parts {
            if tern_render::is_safe_image_type(&part.mime_type)
                && let Ok(data) = engine.server().download(&part.blob_id).await
            {
                let url = tern_render::data_url(&part.mime_type, &data);
                html = html.replace(&format!("cid:{}", part.cid), &url);
            }
        }
    }
    let draft = Draft {
        request_receipt: !email.receipt_to.is_empty(),
        follow_up_at: None,
        pgp_sign: was_encrypted,
        pgp_encrypt: was_encrypted,
        smime: was_encrypted && crate::pgp::was_smime(account, email_id),
        merge: false,
        poll: None,
        id: new_id("d"),
        identity_id,
        to: email.to.clone(),
        cc: email.cc.clone(),
        bcc: email.bcc.clone(),
        subject: email.subject.clone(),
        html: tern_render::sanitize_compose_keeping(
            &html,
            &crate::settings::own_signature_images(svc, None).await,
        ),
        in_reply_to: vec![],
        references: email.references.clone(),
        attachments: email
            .attachments
            .iter()
            // Decrypted parts live in memory only: they can't be sent by blob id.
            .filter(|(a, cid)| cid.is_none() && !crate::pgp::is_pseudo(&a.blob_id))
            .map(|(a, _)| DraftAttachment {
                id: new_id("a"),
                name: a.name.clone().unwrap_or_else(|| "attachment".into()),
                mime_type: a.mime_type.clone(),
                size: a.size,
                blob_id: Some(a.blob_id.clone()),
            })
            .collect(),
        server_email_id: Some(email.id.clone()),
        updated_at: now_ms(),
    };
    Ok(draft)
}

pub(crate) fn mime_for(name: &str) -> &'static str {
    let ext = name
        .rsplit_once('.')
        .map(|(_, e)| e.to_ascii_lowercase())
        .unwrap_or_default();
    match ext.as_str() {
        "pdf" => "application/pdf",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "svg" => "image/svg+xml",
        "txt" | "log" => "text/plain",
        "csv" => "text/csv",
        "md" => "text/markdown",
        "ics" => "text/calendar",
        "vcf" => "text/vcard",
        "json" => "application/json",
        "xml" => "application/xml",
        "zip" => "application/zip",
        "gz" => "application/gzip",
        "tar" => "application/x-tar",
        "7z" => "application/x-7z-compressed",
        "doc" => "application/msword",
        "docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" => "application/vnd.ms-excel",
        "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" => "application/vnd.ms-powerpoint",
        "pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" => "application/vnd.oasis.opendocument.text",
        "ods" => "application/vnd.oasis.opendocument.spreadsheet",
        "odp" => "application/vnd.oasis.opendocument.presentation",
        "mp3" => "audio/mpeg",
        "mp4" => "video/mp4",
        _ => "application/octet-stream",
    }
}

pub(crate) fn pick_files(app: &AppHandle, images_only: bool) -> Vec<crate::picked::Picked> {
    let mut dialog = app.dialog().file();
    if images_only {
        dialog = dialog.add_filter("Images", &["png", "jpg", "jpeg", "gif", "webp"]);
    }
    // The composer may be in a window of its own: the dialog goes over that one.
    dialog = crate::windows::parented(dialog, crate::windows::dialog_parent(app));
    let picked = if images_only {
        dialog.blocking_pick_file().map(|f| vec![f])
    } else {
        dialog.blocking_pick_files()
    };
    crate::picked::all(picked)
}

/// Let the user pick files; their bytes are stored with the draft.
pub async fn add_attachments(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    draft_id: &str,
) -> Result<Vec<DraftAttachment>, CommandError> {
    let files = tokio::task::spawn_blocking(move || pick_files(&app, false)).await?;
    store_files(svc, account, draft_id, files).await
}

/// Read picked or shared files into the draft (25 MB each).
pub async fn store_files(
    svc: &AccountService,
    account: &str,
    draft_id: &str,
    files: Vec<crate::picked::Picked>,
) -> Result<Vec<DraftAttachment>, CommandError> {
    let k = key(svc, account).await?;
    let mut added = Vec::new();
    for file in files {
        let (name, data) = tokio::task::spawn_blocking(move || {
            let name = file.name();
            let data = file.read_max(MAX_ATTACHMENTS);
            (name, data)
        })
        .await?;
        let data = data
            .map_err(|e| {
                CommandError::new(ErrorKind::Storage, format!("could not read {name}: {e}"))
            })?
            .ok_or_else(|| {
                CommandError::new(
                    ErrorKind::InvalidInput,
                    format!("larger than 25 MB: {name}"),
                )
            })?;
        let attachment = DraftAttachment {
            id: new_id("a"),
            mime_type: mime_for(&name).to_owned(),
            size: data.len() as u64,
            name,
            blob_id: None,
        };
        let (k, d, a) = (k.clone(), draft_id.to_owned(), attachment.id.clone());
        with_db(svc.db(), move |s| s.put_draft_attachment(&k, &d, &a, &data)).await?;
        added.push(attachment);
    }
    Ok(added)
}

/// Store bytes the UI already has (dropped or pasted files) as an attachment.
pub async fn add_attachment_bytes(
    svc: &AccountService,
    account: &str,
    draft_id: &str,
    name: &str,
    data: Vec<u8>,
) -> Result<DraftAttachment, CommandError> {
    if data.len() as u64 > MAX_ATTACHMENTS {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            format!("larger than 25 MB: {name}"),
        ));
    }
    let name = std::path::Path::new(name)
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .filter(|n| !n.is_empty())
        .unwrap_or_else(|| "attachment".into());
    let attachment = DraftAttachment {
        id: new_id("a"),
        mime_type: mime_for(&name).to_owned(),
        size: data.len() as u64,
        name,
        blob_id: None,
    };
    let (k, d, a) = (
        key(svc, account).await?,
        draft_id.to_owned(),
        attachment.id.clone(),
    );
    with_db(svc.db(), move |s| s.put_draft_attachment(&k, &d, &a, &data)).await?;
    Ok(attachment)
}

pub async fn remove_attachment(
    svc: &AccountService,
    account: &str,
    draft_id: &str,
    attachment_id: &str,
) -> Result<(), CommandError> {
    let (k, d, a) = (
        key(svc, account).await?,
        draft_id.to_owned(),
        attachment_id.to_owned(),
    );
    Ok(with_db(svc.db(), move |s| s.delete_draft_attachment(&k, &d, &a)).await?)
}

/// Pick an image to insert into the body; returned as a `data:` URL.
pub async fn pick_inline_image(app: AppHandle) -> Result<Option<String>, CommandError> {
    let Some(file) = tokio::task::spawn_blocking(move || pick_files(&app, true))
        .await?
        .into_iter()
        .next()
    else {
        return Ok(None);
    };
    let data = tokio::task::spawn_blocking(move || file.read())
        .await?
        .map_err(|e| CommandError::new(ErrorKind::Storage, e.to_string()))?;
    image_data_url(&data).map(Some)
}

/// A `data:` URL for raster image bytes (size and type checked).
pub fn image_data_url(data: &[u8]) -> Result<String, CommandError> {
    if data.len() > tern_render::MAX_INLINE_IMAGE {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "images in the message body can be at most 5 MB",
        ));
    }
    let mime = crate::remote::sniff_image(data).ok_or_else(|| {
        CommandError::new(
            ErrorKind::InvalidInput,
            "only PNG, JPEG, GIF and WebP images can be inserted",
        )
    })?;
    Ok(tern_render::data_url(mime, data))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn saving_keeps_blob_ids_the_sync_recorded() {
        let draft = |blob: Option<&str>, server: Option<&str>| -> Draft {
            serde_json::from_value(serde_json::json!({
                "id": "d1", "identityId": null, "to": [], "cc": [], "bcc": [],
                "subject": "", "html": "", "inReplyTo": [], "references": [],
                "attachments": [
                    {"id": "a1", "name": "signed.pdf", "mimeType": "application/pdf",
                     "size": 4, "blobId": blob},
                    {"id": "a2", "name": "new.txt", "mimeType": "text/plain",
                     "size": 1, "blobId": null}
                ],
                "serverEmailId": server, "updatedAt": 1
            }))
            .unwrap()
        };
        let stored = draft(Some("blob-1"), Some("srv1"));
        let mut from_editor = draft(None, None);
        keep_synced_fields(&mut from_editor, Some(&stored));
        assert_eq!(
            from_editor.attachments[0].blob_id.as_deref(),
            Some("blob-1")
        );
        assert_eq!(from_editor.attachments[1].blob_id, None);
        assert_eq!(from_editor.server_email_id.as_deref(), Some("srv1"));
        let mut first = draft(None, Some("x"));
        keep_synced_fields(&mut first, None);
        assert_eq!(first.server_email_id, None);
    }

    fn a(email: &str) -> Address {
        Address {
            name: None,
            email: email.into(),
        }
    }

    fn email() -> FullEmail {
        FullEmail {
            receipt_to: vec![],
            mdn_sent: false,
            receipt_report: None,
            blob_id: None,
            autocrypt: None,
            poll: None,
            id: "e1".into(),
            thread_id: "t1".into(),
            message_id: vec!["m2@x".into()],
            references: vec!["m1@x".into()],
            bcc: vec![],
            from: vec![a("carol@x.org")],
            to: vec![a("alice@tern.test"), a("dave@x.org")],
            cc: vec![a("Erin@x.org"), a("carol@x.org")],
            reply_to: vec![],
            subject: "Plan".into(),
            preview: String::new(),
            received_at: 100,
            sent_at: Some(90),
            seen: true,
            flagged: false,
            body: vec![BodyPart::Html("<p>Hi <script>x()</script></p>".into())],
            inline_parts: vec![],
            attachments: vec![
                (
                    tern_core::Attachment {
                        blob_id: "b1".into(),
                        name: Some("r.pdf".into()),
                        mime_type: "application/pdf".into(),
                        size: 3,
                    },
                    None,
                ),
                (
                    tern_core::Attachment {
                        blob_id: "b2".into(),
                        name: None,
                        mime_type: "image/png".into(),
                        size: 3,
                    },
                    Some("logo".into()),
                ),
            ],
            truncated: false,
            sender_check: None,
            spam: None,
            trusted_check: false,
        }
    }

    fn own() -> HashSet<String> {
        HashSet::from(["alice@tern.test".to_string()])
    }

    fn emails(v: &[Address]) -> Vec<&str> {
        v.iter().map(|a| a.email.as_str()).collect()
    }

    #[test]
    fn reply_goes_to_sender_with_threading_headers() {
        let c = context(&email(), ComposeKind::Reply, &own());
        assert_eq!(emails(&c.to), ["carol@x.org"]);
        assert!(c.cc.is_empty());
        assert_eq!(c.subject, "Re: Plan");
        assert_eq!(c.in_reply_to, ["m2@x"]);
        assert_eq!(c.references, ["m1@x", "m2@x"]);
        assert!(!c.quoted_html.contains("script"));
        assert_eq!(c.original_date, 90);
    }

    #[test]
    fn reply_all_adds_everyone_but_us_once() {
        let c = context(&email(), ComposeKind::ReplyAll, &own());
        assert_eq!(emails(&c.to), ["carol@x.org", "dave@x.org"]);
        assert_eq!(emails(&c.cc), ["Erin@x.org"], "carol is already in To");
    }

    #[test]
    fn reply_to_header_wins() {
        let mut e = email();
        e.reply_to = vec![a("list@x.org")];
        assert_eq!(
            emails(&context(&e, ComposeKind::Reply, &own()).to),
            ["list@x.org"]
        );
    }

    #[test]
    fn replying_to_own_message_writes_to_its_recipients() {
        let mut e = email();
        e.from = vec![a("alice@tern.test")];
        let c = context(&e, ComposeKind::Reply, &own());
        assert_eq!(emails(&c.to), ["alice@tern.test", "dave@x.org"]);
    }

    #[test]
    fn forward_carries_real_attachments_only() {
        let c = context(&email(), ComposeKind::Forward, &own());
        assert!(c.to.is_empty());
        assert_eq!(c.subject, "Fwd: Plan");
        assert_eq!(c.attachments.len(), 1, "inline logo isn't re-attached");
        assert_eq!(c.attachments[0].blob_id.as_deref(), Some("b1"));
        assert!(c.in_reply_to.is_empty());
    }

    #[test]
    fn mime_types_by_extension() {
        assert_eq!(mime_for("Report.PDF"), "application/pdf");
        assert_eq!(mime_for("notes"), "application/octet-stream");
        assert_eq!(
            mime_for("a.docx"),
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        );
    }

    #[test]
    fn inline_images_must_be_small_rasters() {
        assert!(
            image_data_url(b"\x89PNG\r\n")
                .unwrap()
                .starts_with("data:image/png;base64,")
        );
        assert!(image_data_url(b"<svg/>").is_err());
        assert!(image_data_url(&vec![0u8; tern_render::MAX_INLINE_IMAGE + 1]).is_err());
    }

    #[test]
    fn ids_are_unique() {
        let ids: HashSet<String> = (0..1000).map(|_| new_id("d")).collect();
        assert_eq!(ids.len(), 1000);
    }
}
