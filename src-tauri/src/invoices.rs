//! Invoice collector (Settings › System): after each sync, incoming mail with attachments since the collector was
//! switched on is checked; an invoice's PDFs become files in
//! `<folder>/<year>/<month>` (the attachment's blob is reused, nothing is
//! uploaded), it is optionally forwarded, and the mail gets `$tern-invoice`
//! so no device handles it twice.

use tauri::{AppHandle, Manager};
use tern_core::{Address, EmailOp, INVOICE_KEYWORD};
use tern_jmap::{Hold, MailServer, OutgoingMessage, OutgoingPart, PartContent};
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent, ConnStatus};
use crate::error::{CommandError, ErrorKind};

const FILES_CAPABILITY: &str = "urn:ietf:params:jmap:filenode";
/// At most this many mails per run (the next sync goes on).
const BATCH: u32 = 50;

#[derive(Default)]
pub struct InvoiceRun {
    busy: tokio::sync::Mutex<()>,
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

fn since_key(key: &str) -> String {
    format!("invoices_since:{key}")
}

/// New mail arrived, or the account connected.
pub fn wants(event: &AppEvent) -> Option<String> {
    match event {
        AppEvent::Synced {
            account,
            emails: true,
            ..
        }
        | AppEvent::Status {
            account,
            status: ConnStatus::Online,
        } => Some(account.clone()),
        _ => None,
    }
}

/// Look at new mail of `key`. Returns how many invoices were filed.
pub async fn check(app: &AppHandle, key: &str) -> Result<usize, CommandError> {
    Ok(check_once(app, key).await?.0)
}

/// One batch: invoices filed, and whether more mail may be waiting.
async fn check_once(app: &AppHandle, key: &str) -> Result<(usize, bool), CommandError> {
    let run = app.state::<InvoiceRun>();
    let _busy = run.busy.lock().await;
    let svc = app.state::<AccountService>();
    let settings = with_db(svc.db(), |s| s.settings()).await?;
    let c = settings.invoices.clone();
    if !c.enabled {
        return Ok((0, false));
    }
    let acc = svc.require(key).await?;
    if acc.shared_from.is_some() || !acc.capabilities.iter().any(|x| x == FILES_CAPABILITY) {
        return Ok((0, false));
    }
    let Some(engine) = svc.engine(key) else {
        return Ok((0, false));
    };
    let client = engine.server().clone();
    let k = key.to_owned();
    let (since, mailboxes, identities) = with_db(svc.db(), move |s| {
        Ok((
            s.raw_setting(&since_key(&k))?,
            s.mailboxes(&k)?,
            s.identities(&k)?,
        ))
    })
    .await?;
    // Switched on now: from a day back (mail that just came in counts).
    let since: i64 = match since.and_then(|v| v.parse().ok()) {
        Some(t) => t,
        None => {
            let t = now() - 86_400;
            let k = key.to_owned();
            with_db(svc.db(), move |s| {
                s.put_raw_setting(&since_key(&k), &t.to_string())
            })
            .await?;
            t
        }
    };
    let exclude: Vec<String> = mailboxes
        .iter()
        .filter(|m| {
            matches!(
                m.role.as_deref(),
                Some("sent" | "drafts" | "trash" | "junk" | "scheduled")
            )
        })
        .map(|m| m.id.clone())
        .collect();
    let own: Vec<String> = identities.iter().map(|i| i.email.to_lowercase()).collect();
    let login = acc.username.to_lowercase();
    let sender = identities
        .iter()
        .find(|i| i.email.eq_ignore_ascii_case(&login))
        .or_else(|| identities.first())
        .cloned();
    let mails = client.invoice_candidates(&exclude, since, BATCH).await?;
    let more = mails.len() as u32 == BATCH;
    let mut filed = 0;
    let mut last = since;
    let mut folders: std::collections::HashMap<(String, String), String> = Default::default();
    for m in mails {
        last = last.max(m.received_at);
        let from_me = m
            .from
            .as_ref()
            .is_some_and(|a| own.contains(&a.email.to_lowercase()));
        let kinds: Vec<(String, Option<String>)> = m
            .attachments
            .iter()
            .map(|(_, t, n, _)| (t.clone(), n.clone()))
            .collect();
        if m.done || from_me || !tern_core::is_invoice(&m.subject, &kinds) {
            continue;
        }
        let (_, date) = tern_calendar::local_hm_date(m.received_at);
        let (year, month) = (date[..4].to_owned(), date[5..7].to_owned());
        let folder = match folders.get(&(year.clone(), month.clone())) {
            Some(f) => f.clone(),
            None => {
                let root = client.ensure_folder(None, &c.folder).await?;
                let y = client.ensure_folder(Some(&root), &year).await?;
                let f = client.ensure_folder(Some(&y), &month).await?;
                folders.insert((year, month), f.clone());
                f
            }
        };
        let sender_name = m
            .from
            .as_ref()
            .map(|a| a.name.clone().unwrap_or_else(|| a.email.clone()))
            .unwrap_or_default();
        let pdfs: Vec<&(String, String, Option<String>, u64)> = m
            .attachments
            .iter()
            .filter(|(_, t, n, _)| tern_core::is_pdf(t, n.as_deref()))
            .collect();
        for (blob, _, name, _) in &pdfs {
            let file = tern_core::invoice_file_name(&date, name.as_deref(), &sender_name);
            client
                .create_file_unique(Some(&folder), &file, blob, "application/pdf")
                .await?;
        }
        if !c.forward_to.is_empty()
            && let Some(id) = &sender
        {
            let text = format!(
                "Invoice from {sender_name}, received {date}: {}\n\nForwarded by Tern.",
                m.subject
            );
            let msg = OutgoingMessage {
                from: Address {
                    name: Some(id.name.clone()).filter(|n| !n.is_empty()),
                    email: id.email.clone(),
                },
                to: vec![Address {
                    name: None,
                    email: c.forward_to.clone(),
                }],
                cc: vec![],
                bcc: vec![],
                reply_to: vec![],
                subject: m.subject.clone(),
                html: format!(
                    "<p>{}</p>",
                    text.replace('&', "&amp;")
                        .replace('<', "&lt;")
                        .replace('>', "&gt;")
                        .replace("\n\n", "</p><p>")
                ),
                text,
                inline: vec![],
                attachments: pdfs
                    .iter()
                    .map(|(blob, _, name, _)| OutgoingPart {
                        name: Some(name.clone().unwrap_or_else(|| "invoice.pdf".into())),
                        mime_type: "application/pdf".into(),
                        cid: None,
                        content: PartContent::Blob(blob.clone()),
                    })
                    .collect(),
                in_reply_to: vec![],
                references: vec![],
                request_receipt: false,
                follow_up_at: None,
            };
            client.send(&msg, &id.id, None, Hold::Now).await?;
        }
        client
            .apply_op(&EmailOp::SetKeyword {
                email_ids: vec![m.id.clone()],
                keyword: INVOICE_KEYWORD.into(),
                value: true,
            })
            .await?;
        filed += 1;
    }
    if last > since {
        let k = key.to_owned();
        with_db(svc.db(), move |s| {
            s.put_raw_setting(&since_key(&k), &last.to_string())
        })
        .await?;
    }
    if filed > 0 {
        svc.emit(AppEvent::InvoicesFiled {
            account: key.to_owned(),
            count: filed,
        });
        svc.kick(key).await;
    }
    Ok((filed, more))
}

/// "Also collect earlier invoices": look back `days` (then on as usual).
pub async fn collect_earlier(
    app: &AppHandle,
    account: &str,
    days: i64,
) -> Result<usize, CommandError> {
    let svc = app.state::<AccountService>();
    let key = svc.require(account).await?.key.as_str().to_owned();
    if svc.engine(&key).is_none() {
        return Err(CommandError::new(
            ErrorKind::NotConnected,
            "you're offline: connect to collect invoices",
        ));
    }
    let from = now() - days.clamp(1, 3 * 366) * 86_400;
    let k = key.clone();
    with_db(svc.db(), move |s| {
        s.put_raw_setting(&since_key(&k), &from.to_string())
    })
    .await?;
    let mut total = 0;
    // Batches until it has caught up (each one moves "since" on).
    for _ in 0..60 {
        let (n, more) = check_once(app, &key).await?;
        total += n;
        if !more {
            break;
        }
    }
    Ok(total)
}
