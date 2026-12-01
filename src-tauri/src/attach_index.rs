//! Searching inside attachments: their text is read on this device and kept in
//! the local search index (`Store::put_attachment_text`), so "that PDF with the
//! IBAN" is found offline too, and search results can say *where* they matched.
//!
//! - Background: attachments of cached bodies (mail kept offline, messages
//!   opened), newest first, after each offline run. Downloads only while "mail
//!   kept offline" may download (`offline::allowed`); otherwise only what is in
//!   the blob cache already. Attachment bytes are never stored for this.
//! - On demand (`hits`): the results of an online search; Stalwart finds mail by
//!   words in PDFs / Word / OpenDocument, Tern reads those attachments to quote
//!   the matching sentence.
//!
//! PDFs are read in a helper process (desktop: this program with
//! `--tern-pdf-text`), because PDF parsing can panic on broken files and release
//! builds abort on panic; the helper also gets a time limit. Android has no
//! helper: PDFs aren't read there (the server still finds them online).

use std::collections::HashSet;
use std::sync::Mutex;

use tauri::{AppHandle, Manager};
use tern_core::FullEmail;
use tern_extract::Kind;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;

/// Attachments per background run, and bytes downloaded per run.
const PER_RUN: usize = 80;
const BYTES_PER_RUN: u64 = 200 * 1024 * 1024;
/// A PDF that takes longer than this is given up.
#[cfg(not(target_os = "android"))]
const PDF_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);
/// The helper's arguments: read a PDF's text, or flatten a filled-in PDF.
#[cfg(not(target_os = "android"))]
pub const PDF_HELPER_ARG: &str = "--tern-pdf-text";
#[cfg(not(target_os = "android"))]
pub const PDF_FLATTEN_ARG: &str = "--tern-pdf-flatten";
/// Flattened PDFs up to this size (the viewer takes PDFs up to 50 MB).
#[cfg(not(target_os = "android"))]
const MAX_FLAT: u64 = 120 * 1024 * 1024;

#[derive(Default)]
pub struct IndexRun {
    busy: Mutex<HashSet<String>>,
}

/// The helper process (`arg` = what to do): PDF bytes on stdin, the result
/// (text, or the flattened PDF) on stdout.
#[cfg(not(target_os = "android"))]
pub fn pdf_helper(arg: &str) {
    use std::io::{Read, Write};
    let mut bytes = Vec::new();
    let limit = 60 * 1024 * 1024;
    if std::io::stdin()
        .take(limit + 1)
        .read_to_end(&mut bytes)
        .is_err()
        || bytes.len() as u64 > limit
    {
        std::process::exit(2);
    }
    let out = if arg == PDF_FLATTEN_ARG {
        match tern_extract::flatten_pdf(&bytes) {
            Some(pdf) => pdf,
            None => std::process::exit(3),
        }
    } else {
        tern_extract::pdf_text(&bytes)
            .unwrap_or_default()
            .into_bytes()
    };
    let _ = std::io::stdout().write_all(&out);
    std::process::exit(0);
}

/// Run the helper with `arg` on `bytes` (None: it failed, crashed or was too slow).
#[cfg(not(target_os = "android"))]
pub(crate) fn run_helper(arg: &str, bytes: Vec<u8>, max_out: u64) -> Option<Vec<u8>> {
    use std::io::{Read, Write};
    use std::process::{Command, Stdio};
    let exe = std::env::current_exe().ok()?;
    let mut cmd = Command::new(exe);
    cmd.arg(arg)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd.spawn().ok()?;
    let mut stdin = child.stdin.take()?;
    let writer = std::thread::spawn(move || {
        let _ = stdin.write_all(&bytes);
    });
    let mut stdout = child.stdout.take()?;
    let reader = std::thread::spawn(move || {
        let mut out = Vec::new();
        let _ = stdout.by_ref().take(max_out + 1).read_to_end(&mut out);
        out
    });
    let started = std::time::Instant::now();
    let ok = loop {
        match child.try_wait() {
            Ok(Some(status)) => break status.success(),
            Ok(None) if started.elapsed() > PDF_TIMEOUT => {
                let _ = child.kill();
                let _ = child.wait();
                break false;
            }
            Ok(None) => std::thread::sleep(std::time::Duration::from_millis(50)),
            Err(_) => break false,
        }
    };
    let _ = writer.join();
    let out = reader.join().ok()?;
    (ok && out.len() as u64 <= max_out).then_some(out)
}

/// A PDF's text through the helper process (None: no text, broken, too slow).
#[cfg(not(target_os = "android"))]
fn pdf_via_helper(bytes: Vec<u8>) -> Option<String> {
    let out = run_helper(PDF_HELPER_ARG, bytes, (tern_extract::MAX_TEXT * 4) as u64)?;
    let text = tern_extract::tidy(&String::from_utf8_lossy(&out));
    (!text.is_empty()).then_some(text)
}

/// A filled-in PDF flattened in the helper process (None: it couldn't be).
#[cfg(not(target_os = "android"))]
pub(crate) fn flatten_via_helper(bytes: Vec<u8>) -> Option<Vec<u8>> {
    let out = run_helper(PDF_FLATTEN_ARG, bytes, MAX_FLAT)?;
    crate::pdf::looks_like_pdf(&out).then_some(out)
}

/// The text of one attachment (blocking; run it off the async runtime).
fn read_text(kind: Kind, bytes: Vec<u8>) -> Option<String> {
    match kind {
        #[cfg(not(target_os = "android"))]
        Kind::Pdf => pdf_via_helper(bytes),
        #[cfg(target_os = "android")]
        Kind::Pdf => None,
        other => tern_extract::extract(other, &bytes),
    }
}

/// The attachment's bytes: from the blob cache, else downloaded when allowed.
async fn bytes_of(
    svc: &AccountService,
    account: &str,
    key: &str,
    blob_id: &str,
    download: bool,
) -> Option<Vec<u8>> {
    let (k, b) = (key.to_owned(), blob_id.to_owned());
    if let Ok(Some((_, data))) = with_db(svc.db(), move |s| s.blob(&k, &b)).await {
        return Some(data);
    }
    if !download {
        return None;
    }
    svc.engine(account)?.server().download(blob_id).await.ok()
}

/// Read one attachment and record it. `Err(())`: its bytes aren't available
/// now (offline, not allowed to download): leave it for later.
async fn index_one(
    svc: &AccountService,
    key: &str,
    a: &tern_store::AttachmentToRead,
    download: bool,
) -> Result<u64, ()> {
    let (email_id, blob_id, name, mime, size) = (
        a.email_id.as_str(),
        a.blob_id.as_str(),
        a.name.as_deref(),
        a.mime_type.as_str(),
        a.size,
    );
    let kind = tern_extract::kind_of(name, mime);
    // Android can't read PDFs (no helper process): recorded as without text.
    let readable = kind.filter(|k| !(cfg!(target_os = "android") && *k == Kind::Pdf));
    let (text, status, fetched) = match readable {
        Some(kind) if size <= tern_extract::MAX_BYTES => {
            let Some(bytes) = bytes_of(svc, key, key, blob_id, download).await else {
                return Err(());
            };
            let fetched = bytes.len() as u64;
            let text = tauri::async_runtime::spawn_blocking(move || read_text(kind, bytes))
                .await
                .ok()
                .flatten();
            let status = if text.is_some() { "ok" } else { "none" };
            (text, status, fetched)
        }
        _ => (None, "none", 0),
    };
    let (k, e, b, n) = (
        key.to_owned(),
        email_id.to_owned(),
        blob_id.to_owned(),
        name.map(str::to_owned),
    );
    let _ = with_db(svc.db(), move |s| {
        s.put_attachment_text(&k, &e, &b, n.as_deref(), text.as_deref(), status)
    })
    .await;
    Ok(fetched)
}

/// Read what's waiting for `key` (in the background; returns at once).
pub fn start(app: &AppHandle, key: &str, download: bool) {
    let app = app.clone();
    let key = key.to_owned();
    tauri::async_runtime::spawn(async move {
        {
            let run = app.state::<IndexRun>();
            let mut busy = run.busy.lock().unwrap_or_else(|e| e.into_inner());
            if !busy.insert(key.clone()) {
                return;
            }
        }
        let svc = app.state::<AccountService>();
        let read = run(&svc, &key, download).await;
        app.state::<IndexRun>()
            .busy
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&key);
        if read > 0 {
            eprintln!("attachments: read {read} attachments of {key} for search");
        }
    });
}

async fn run(svc: &AccountService, key: &str, download: bool) -> usize {
    let k = key.to_owned();
    let _ = with_db(svc.db(), move |s| s.prune_attachment_text(&k)).await;
    let mut done = 0;
    let mut bytes = 0u64;
    let mut skipped: HashSet<(String, String)> = HashSet::new();
    while done < PER_RUN && bytes < BYTES_PER_RUN {
        let (k, extra) = (key.to_owned(), skipped.len() as u32);
        let Ok(todo) = with_db(svc.db(), move |s| s.attachments_to_read(&k, 20 + extra)).await
        else {
            break;
        };
        let todo: Vec<_> = todo
            .into_iter()
            .filter(|a| !skipped.contains(&(a.email_id.clone(), a.blob_id.clone())))
            .take(20)
            .collect();
        if todo.is_empty() {
            break;
        }
        for a in todo {
            match index_one(svc, key, &a, download).await {
                Ok(n) => {
                    bytes += n;
                    done += 1;
                }
                Err(()) => {
                    skipped.insert((a.email_id, a.blob_id));
                }
            }
        }
    }
    done
}

/// Where the words of `query` occur in attachments of these emails (search
/// results). Emails whose attachments weren't read yet are fetched and read
/// first (online; at most `ON_DEMAND` of them).
pub async fn hits(
    svc: &AccountService,
    account: &str,
    email_ids: Vec<String>,
    query: &str,
) -> Result<Vec<tern_store::AttachmentHit>, CommandError> {
    const ON_DEMAND: usize = 12;
    let acc = svc.require(account).await?;
    let key = acc.key.as_str().to_owned();
    let q = tern_core::parse_search(query);
    let (k, ids) = (key.clone(), email_ids.clone());
    let unread = with_db(svc.db(), move |s| s.attachments_unread(&k, &ids)).await?;
    let fetch: Vec<String> = unread.into_iter().take(ON_DEMAND).collect();
    fetch_and_read(svc, account, &key, &fetch).await;
    let k = key.clone();
    Ok(with_db(svc.db(), move |s| s.attachment_hits(&k, &email_ids, &q)).await?)
}

/// Fetch these emails (online), keep their bodies and read their attachments.
pub async fn fetch_and_read(svc: &AccountService, account: &str, key: &str, ids: &[String]) {
    if ids.is_empty() {
        return;
    }
    let Some(engine) = svc.engine(account) else {
        return;
    };
    let Ok(emails) = engine.server().emails_full(ids).await else {
        return;
    };
    keep_bodies(svc, key, &emails).await;
    for e in &emails {
        for (a, cid) in &e.attachments {
            if cid.is_some() && a.mime_type.starts_with("image/") {
                continue;
            }
            let item = tern_store::AttachmentToRead {
                email_id: e.id.clone(),
                blob_id: a.blob_id.clone(),
                name: a.name.clone(),
                mime_type: a.mime_type.clone(),
                size: a.size,
            };
            let _ = index_one(svc, key, &item, true).await;
        }
    }
}

/// Bodies fetched for reading their attachments are kept like opened ones.
async fn keep_bodies(svc: &AccountService, key: &str, emails: &[FullEmail]) {
    let (k, list) = (key.to_owned(), emails.to_vec());
    let _ = with_db(svc.db(), move |s| {
        for e in &list {
            s.put_body(&k, e)?;
            s.set_body_text(&k, &e.id, &crate::search::body_text(e))?;
        }
        Ok(())
    })
    .await;
}
