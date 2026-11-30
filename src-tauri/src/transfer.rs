//! Import and export of mail: the migration path from Thunderbird and others.
//!
//! Import: mbox files (`.mbox`, `.mbx`, or Thunderbird's extension-less
//! folder files), `.eml` files, or a whole folder tree (a Thunderbird profile's
//! `Mail/Local Folders`: `Foo` + `Foo.sbd/` = folder Foo and its subfolders;
//! Apple Mail's `Foo.mbox/mbox`). Files are read in a blocking thread and
//! streamed message by message ([`tern_core::mbox::MboxReader`]); each message
//! is uploaded (`message/rfc822`) and `Email/import`ed in batches into its
//! folder. Read / answered / flagged state comes from the status headers
//! (see [`MailFlags`]); messages without any are imported as read (old mail).
//! Thunderbird's deleted-but-not-compacted messages are skipped. The received
//! date is the mbox `From ` line's, else the `Date` header's.
//!
//! Export: a folder as mboxrd (each email's blob = the original message),
//! written to a temporary file next to the target and renamed at the end;
//! one message as `.eml`.
//!
//! Jobs run in the background, report `tern-transfer` events (progress, then
//! a summary) and can be cancelled. Failures of single messages are counted
//! and listed, they don't stop the job.

use std::collections::HashMap;
use std::io::{BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager};
use tauri_plugin_dialog::DialogExt;
use tern_core::mbox::{self, MailFlags, MboxReader};
use tern_core::{Mailbox, check_mailbox_name, numbered_name};
use tern_jmap::{ImportItem, Imported, JmapClient, JmapError, Upload};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

pub const EVENT: &str = "tern-transfer";

/// Messages per `Email/import` (also capped by the session's `maxObjectsInSet`).
const BATCH: usize = 100;
/// Bytes uploaded per batch before importing (Stalwart counts uploads
/// against a 50 MB quota of unused blobs).
const BATCH_BYTES: u64 = 20_000_000;
/// Wait this long when the server's upload limit is hit, then try again…
const THROTTLE_PAUSE: Duration = Duration::from_secs(60);
/// …for at most this long in a row.
const THROTTLE_MAX: Duration = Duration::from_secs(75 * 60);
/// Network failures retried per message before the job stops.
const RETRIES: u32 = 3;
/// Errors listed in the summary (the rest are counted).
const MAX_ERRORS: usize = 200;
/// Files and depth considered when importing a folder tree.
const MAX_FILES: usize = 10_000;
const MAX_DEPTH: usize = 20;

#[derive(Default)]
pub struct Transfers {
    next: AtomicU64,
    cancels: Mutex<HashMap<u64, Arc<AtomicBool>>>,
}

impl Transfers {
    fn start(&self) -> (u64, Arc<AtomicBool>) {
        let id = self.next.fetch_add(1, Ordering::Relaxed) + 1;
        let flag = Arc::new(AtomicBool::new(false));
        if let Ok(mut c) = self.cancels.lock() {
            c.insert(id, flag.clone());
        }
        (id, flag)
    }

    fn finish(&self, id: u64) {
        if let Ok(mut c) = self.cancels.lock() {
            c.remove(&id);
        }
    }

    pub fn cancel(&self, id: u64) {
        if let Some(flag) = self.cancels.lock().ok().and_then(|c| c.get(&id).cloned()) {
            flag.store(true, Ordering::Relaxed);
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Phase {
    /// Counting the messages in the chosen files.
    Counting,
    Running,
    /// The server's upload limit was reached; continuing when it frees up.
    Waiting,
    Done,
    Cancelled,
    Failed,
}

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Kind {
    Import,
    Export,
    /// A whole account: mail, contacts, calendars and files.
    Backup,
}

/// A `tern-transfer` event.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Progress {
    pub job: u64,
    pub account: String,
    pub kind: Kind,
    pub phase: Phase,
    /// Messages imported / exported.
    pub done: u64,
    /// Messages in total (import: after counting).
    pub total: u64,
    pub failed: u64,
    /// Skipped: deleted in Thunderbird but not yet compacted away.
    pub skipped: u64,
    /// Already on the server (not imported twice).
    pub existing: u64,
    /// The file being read (import) or written (export).
    pub file: Option<String>,
    /// Why it failed or is waiting.
    pub message: Option<String>,
    /// Per-message problems (in the final event only).
    pub errors: Vec<String>,
}

struct Reporter {
    app: AppHandle,
    p: Progress,
    errors: Vec<String>,
    last: Instant,
}

impl Reporter {
    fn new(app: AppHandle, job: u64, account: &str, kind: Kind) -> Self {
        Self {
            app,
            p: Progress {
                job,
                account: account.to_owned(),
                kind,
                phase: Phase::Counting,
                done: 0,
                total: 0,
                failed: 0,
                skipped: 0,
                existing: 0,
                file: None,
                message: None,
                errors: Vec::new(),
            },
            errors: Vec::new(),
            last: Instant::now() - Duration::from_secs(1),
        }
    }

    fn error(&mut self, what: String) {
        self.p.failed += 1;
        if self.errors.len() < MAX_ERRORS {
            self.errors.push(what);
        }
    }

    /// Send now (phase changes) or at most 4× a second (progress).
    fn send(&mut self, force: bool) {
        if !force && self.last.elapsed() < Duration::from_millis(250) {
            return;
        }
        self.last = Instant::now();
        let _ = self.app.emit(EVENT, &self.p);
    }

    fn phase(&mut self, phase: Phase, message: Option<String>) {
        self.p.phase = phase;
        self.p.message = message;
        if matches!(phase, Phase::Done | Phase::Cancelled | Phase::Failed) {
            self.p.errors = std::mem::take(&mut self.errors);
        }
        self.send(true);
    }
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "importing and exporting need a connection to your mail server",
    )
}

fn client(svc: &AccountService, account: &str) -> Result<Arc<JmapClient>, CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    if !engine.server().supports_mail() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "this account has no mail",
        ));
    }
    Ok(engine.server().clone())
}

fn file_label(path: &Path) -> String {
    path.file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default()
}

// --- Import -------------------------------------------------------------------

/// A file to import and the folder it goes into: a path of new folder names
/// below the chosen folder (empty = the chosen folder itself).
#[derive(Debug, Clone, PartialEq, Eq)]
struct Source {
    path: PathBuf,
    mbox: bool,
    folder: Vec<String>,
}

/// The first bytes of a file.
fn head(path: &Path) -> Vec<u8> {
    let mut buf = vec![0; 4096];
    let n = std::fs::File::open(path)
        .and_then(|mut f| f.read(&mut buf))
        .unwrap_or(0);
    buf.truncate(n);
    buf
}

fn extension(path: &Path) -> String {
    path.extension()
        .map(|e| e.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default()
}

/// A folder name from a file name: without `.mbox` / `.mbx` / `.sbd`.
fn folder_name(path: &Path) -> String {
    let name = file_label(path);
    match name.rsplit_once('.') {
        Some((stem, ext))
            if !stem.is_empty()
                && matches!(ext.to_ascii_lowercase().as_str(), "mbox" | "mbx" | "sbd") =>
        {
            stem.to_owned()
        }
        _ => name,
    }
}

/// Chosen files: mbox files (by content) each into a subfolder named after
/// the file when `subfolders`, everything else into the chosen folder.
fn plan_files(paths: Vec<PathBuf>, subfolders: bool) -> Vec<Source> {
    paths
        .into_iter()
        .map(|path| {
            // An .eml saved with an mbox `From ` line is read as mbox (one message).
            let eml = extension(&path) == "eml";
            let mbox = mbox::looks_like_mbox(&head(&path));
            let folder = if mbox && subfolders && !eml {
                vec![folder_name(&path)]
            } else {
                Vec::new()
            };
            Source { path, mbox, folder }
        })
        .collect()
}

/// A folder tree (Thunderbird `Local Folders`, a profile's `Mail` folder…)
/// below a new folder named after the chosen directory.
fn plan_directory(root: &Path) -> Vec<Source> {
    let mut out = Vec::new();
    walk(root, &[folder_name(root)], 0, &mut out);
    out
}

fn walk(dir: &Path, prefix: &[String], depth: usize, out: &mut Vec<Source>) {
    if depth > MAX_DEPTH {
        return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let mut entries: Vec<_> = entries.filter_map(Result::ok).collect();
    entries.sort_by_key(|e| e.file_name());
    // Apple Mail: `Name.mbox/mbox` holds the messages of folder Name.
    let apple = extension(dir) == "mbox";
    for entry in entries {
        if out.len() >= MAX_FILES {
            return;
        }
        let path = entry.path();
        let name = file_label(&path);
        if name.starts_with('.') {
            continue;
        }
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        if kind.is_dir() {
            let mut sub = prefix.to_vec();
            sub.push(folder_name(&path));
            walk(&path, &sub, depth + 1, out);
        } else if kind.is_file() {
            if extension(&path) == "eml" {
                let mbox = mbox::looks_like_mbox(&head(&path));
                out.push(Source {
                    path,
                    mbox,
                    folder: prefix.to_vec(),
                });
            } else if entry.metadata().is_ok_and(|m| m.len() > 0)
                && mbox::looks_like_mbox(&head(&path))
            {
                let mut folder = prefix.to_vec();
                if !(apple && name == "mbox") {
                    folder.push(folder_name(&path));
                }
                out.push(Source {
                    path,
                    mbox: true,
                    folder,
                });
            }
        }
    }
}

/// Messages in a file (0 for an unreadable one; 1 for a single message).
fn count(source: &Source) -> u64 {
    if !source.mbox {
        return 1;
    }
    let Ok(file) = std::fs::File::open(&source.path) else {
        return 0;
    };
    let mut reader = MboxReader::new(BufReader::with_capacity(1 << 16, file), 0);
    let mut n = 0;
    while let Ok(Some(_)) = reader.next_message() {
        n += 1;
    }
    n
}

/// One message read from a file, for the uploader.
struct Read1 {
    n: u64,
    data: Vec<u8>,
    from_date: Option<i64>,
    too_big: bool,
    size: u64,
}

/// Read a file in a blocking thread, message by message (at most two
/// waiting), into the channel.
fn read_source(source: Source, max: usize, tx: tokio::sync::mpsc::Sender<Result<Read1, String>>) {
    let send = |r| tx.blocking_send(r).is_ok();
    let file = match std::fs::File::open(&source.path) {
        Ok(f) => f,
        Err(e) => {
            send(Err(format!("could not read the file: {e}")));
            return;
        }
    };
    if !source.mbox {
        let mut data = Vec::new();
        let size = file.metadata().map(|m| m.len()).unwrap_or(0);
        let too_big = size > max as u64;
        if !too_big && let Err(e) = BufReader::new(file).read_to_end(&mut data) {
            send(Err(format!("could not read the file: {e}")));
            return;
        }
        send(Ok(Read1 {
            n: 1,
            data,
            from_date: None,
            too_big,
            size,
        }));
        return;
    }
    let mut reader = MboxReader::new(BufReader::with_capacity(1 << 16, file), max);
    let mut n = 0;
    loop {
        match reader.next_message() {
            Ok(Some(m)) => {
                n += 1;
                let item = Read1 {
                    n,
                    data: m.data,
                    from_date: m.from_date,
                    too_big: m.too_big,
                    size: m.size,
                };
                if !send(Ok(item)) {
                    return; // cancelled
                }
            }
            Ok(None) => return,
            Err(e) => {
                send(Err(format!("could not read the file: {e}")));
                return;
            }
        }
    }
}

/// Uploaded messages waiting for `Email/import`.
#[derive(Default)]
struct Batch {
    mailbox: String,
    items: Vec<ImportItem>,
    labels: Vec<String>,
    bytes: u64,
}

struct Importer {
    client: Arc<JmapClient>,
    cancel: Arc<AtomicBool>,
    r: Reporter,
    batch: Batch,
    batch_max: usize,
    /// Folder path (below the chosen folder) → mailbox id.
    folders: HashMap<Vec<String>, String>,
    /// Known folders (cache + created), for unique names.
    mailboxes: Vec<Mailbox>,
    base: Option<String>,
    inbox: Option<String>,
}

/// Why a job stopped early.
enum Stop {
    Cancelled,
    Failed(String),
}

impl From<JmapError> for Stop {
    fn from(e: JmapError) -> Self {
        Stop::Failed(e.to_string())
    }
}

impl Importer {
    fn cancelled(&self) -> bool {
        self.cancel.load(Ordering::Relaxed)
    }

    /// The mailbox for a folder path, creating folders as needed (new names
    /// never merge into existing folders: "Name (2)" instead).
    async fn folder(&mut self, path: &[String]) -> Result<String, Stop> {
        if path.is_empty() {
            return match (&self.base, &self.inbox) {
                (Some(b), _) | (None, Some(b)) => Ok(b.clone()),
                (None, None) => Err(Stop::Failed("the account has no Inbox".into())),
            };
        }
        if let Some(id) = self.folders.get(path) {
            return Ok(id.clone());
        }
        let parent = match &path[..path.len() - 1] {
            [] => self.base.clone(),
            up => Some(Box::pin(self.folder(up)).await?),
        };
        let wanted =
            check_mailbox_name(&path[path.len() - 1]).unwrap_or_else(|_| "Imported".into());
        let taken = |n: &str, all: &[Mailbox]| {
            all.iter()
                .any(|m| m.parent_id == parent && m.name.to_lowercase() == n.to_lowercase())
        };
        let mut last = None;
        for i in 1..=20 {
            let name = if i == 1 {
                wanted.clone()
            } else {
                numbered_name(&wanted, i)
            };
            if taken(&name, &self.mailboxes) {
                continue;
            }
            match self.client.create_mailbox(parent.as_deref(), &name).await {
                Ok(id) => {
                    self.mailboxes.push(Mailbox {
                        id: id.clone(),
                        name,
                        parent_id: parent.clone(),
                        role: None,
                        sort_order: 0,
                        total_emails: 0,
                        unread_emails: 0,
                        total_threads: 0,
                        unread_threads: 0,
                        rights: None,
                    });
                    self.folders.insert(path.to_vec(), id.clone());
                    return Ok(id);
                }
                // Taken after all (not cached yet): try the next number.
                Err(JmapError::Rejected(m)) => last = Some(m),
                Err(e) => return Err(e.into()),
            }
        }
        Err(Stop::Failed(format!(
            "could not create the folder: {}",
            last.unwrap_or(wanted)
        )))
    }

    /// Upload, waiting out the server's upload limit and retrying network
    /// failures. Ok(None): the server refused this message.
    async fn upload(&mut self, data: &[u8], label: &str) -> Result<Option<String>, Stop> {
        let mut throttled_since: Option<Instant> = None;
        let mut failures = 0;
        loop {
            if self.cancelled() {
                return Err(Stop::Cancelled);
            }
            match self.client.upload_message(data.to_vec()).await {
                Ok(Upload::Blob(b)) => {
                    if throttled_since.is_some() {
                        self.r.phase(Phase::Running, None);
                    }
                    return Ok(Some(b));
                }
                Ok(Upload::Throttled(why)) => {
                    // What's uploaded already counts: import it first.
                    self.flush().await?;
                    let since = *throttled_since.get_or_insert_with(Instant::now);
                    if since.elapsed() > THROTTLE_MAX {
                        return Err(Stop::Failed(format!(
                            "the server's upload limit didn't free up: {why}"
                        )));
                    }
                    self.r.phase(Phase::Waiting, Some(why));
                    self.pause(THROTTLE_PAUSE).await?;
                }
                Err(JmapError::Network(e)) => {
                    failures += 1;
                    if failures > RETRIES {
                        return Err(Stop::Failed(format!("the connection was lost: {e}")));
                    }
                    self.pause(Duration::from_secs(5 * u64::from(failures)))
                        .await?;
                }
                Err(e @ (JmapError::Unauthorized | JmapError::TwoFactorRequired)) => {
                    return Err(e.into());
                }
                Err(e) => {
                    self.r.error(format!("{label}: {e}"));
                    return Ok(None);
                }
            }
        }
    }

    async fn pause(&self, d: Duration) -> Result<(), Stop> {
        let until = Instant::now() + d;
        while Instant::now() < until {
            if self.cancelled() {
                return Err(Stop::Cancelled);
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
        Ok(())
    }

    /// Import what's uploaded.
    async fn flush(&mut self) -> Result<(), Stop> {
        if self.batch.items.is_empty() {
            return Ok(());
        }
        let batch = std::mem::take(&mut self.batch);
        let mut failures = 0;
        let outcomes = loop {
            match self
                .client
                .import_emails(&batch.mailbox, &batch.items)
                .await
            {
                Ok(o) => break o,
                Err(JmapError::Network(e)) => {
                    failures += 1;
                    if failures > RETRIES {
                        return Err(Stop::Failed(format!("the connection was lost: {e}")));
                    }
                    tokio::time::sleep(Duration::from_secs(5 * u64::from(failures))).await;
                }
                Err(e) => return Err(e.into()),
            }
        };
        for (outcome, label) in outcomes.into_iter().zip(batch.labels) {
            match outcome {
                Imported::Created(_) => self.r.p.done += 1,
                Imported::Exists => self.r.p.existing += 1,
                Imported::Failed(why) => self.r.error(format!("{label}: {why}")),
            }
        }
        self.r.send(false);
        Ok(())
    }

    async fn import_source(&mut self, source: Source) -> Result<(), Stop> {
        let file = file_label(&source.path);
        self.r.p.file = Some(file.clone());
        self.r.send(true);
        let mailbox = self.folder(&source.folder).await?;
        if self.batch.mailbox != mailbox {
            self.flush().await?;
            self.batch.mailbox = mailbox;
        }
        let max = self.client.max_upload_size().min(usize::MAX as u64) as usize;
        let (tx, mut rx) = tokio::sync::mpsc::channel(2);
        let src = source.clone();
        let reader = tokio::task::spawn_blocking(move || read_source(src, max, tx));
        while let Some(next) = rx.recv().await {
            if self.cancelled() {
                break;
            }
            let m = match next {
                Ok(m) => m,
                Err(e) => {
                    self.r.error(format!("{file}: {e}"));
                    break;
                }
            };
            let label = if source.mbox {
                format!("{file}, message {}", m.n)
            } else {
                file.clone()
            };
            if m.too_big {
                self.r.error(format!(
                    "{label}: larger than the server allows ({} MB, max {} MB)",
                    m.size.div_ceil(1_000_000),
                    max / 1_000_000
                ));
                continue;
            }
            if m.data.iter().all(u8::is_ascii_whitespace) {
                self.r.error(format!("{label}: empty message"));
                continue;
            }
            let flags = MailFlags::from_headers(&m.data);
            if flags.is_some_and(|f| f.deleted) {
                self.r.p.skipped += 1;
                continue;
            }
            let keywords = flags
                .map(|f| f.keywords())
                .unwrap_or_else(|| vec!["$seen"])
                .into_iter()
                .map(str::to_owned)
                .collect();
            let received_at = m
                .from_date
                .or_else(|| mbox::header(&m.data, "Date").and_then(|d| mbox::parse_mail_date(&d)));
            let Some(blob_id) = self.upload(&m.data, &label).await? else {
                continue;
            };
            self.batch.items.push(ImportItem {
                blob_id,
                keywords,
                received_at,
            });
            self.batch.labels.push(label);
            self.batch.bytes += m.data.len() as u64;
            if self.batch.items.len() >= self.batch_max || self.batch.bytes >= BATCH_BYTES {
                self.flush().await?;
            }
        }
        drop(rx); // stops the reader if we left early
        let _ = reader.await;
        if self.cancelled() {
            return Err(Stop::Cancelled);
        }
        Ok(())
    }
}

/// Ask for files (or a folder) to import into `mailbox_id` (None: new
/// top-level folders, single messages into the Inbox). Returns the job id,
/// None when the dialog was cancelled.
pub async fn import(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    mailbox_id: Option<String>,
    subfolders: bool,
    directory: bool,
) -> Result<Option<u64>, CommandError> {
    let client = client(svc, account)?;
    let key = svc.require(account).await?.key.as_str().to_owned();
    let k = key.clone();
    let mailboxes = with_db(svc.db(), move |s| s.mailboxes(&k)).await?;
    if let Some(id) = &mailbox_id
        && !mailboxes.iter().any(|m| &m.id == id)
    {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that folder no longer exists",
        ));
    }
    let dialog_app = app.clone();
    let sources = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file();
        dialog = crate::windows::parented(dialog, crate::windows::dialog_parent(&dialog_app));
        if directory {
            let dir = crate::windows::pick_folder(dialog)?;
            Some(plan_directory(&dir))
        } else {
            // No filter: Thunderbird's folder files have no extension, and
            // GTK can't express "no extension" in a filter.
            let picked = dialog.blocking_pick_files()?;
            let paths = picked
                .into_iter()
                .filter_map(|p| p.into_path().ok())
                .collect();
            Some(plan_files(paths, subfolders))
        }
    })
    .await?;
    let Some(sources) = sources else {
        return Ok(None);
    };
    if sources.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "no mail found there: choose mbox or .eml files",
        ));
    }
    let transfers = app.state::<Transfers>();
    let (job, cancel) = transfers.start();
    let inbox = mailboxes
        .iter()
        .find(|m| m.role.as_deref() == Some("inbox"))
        .map(|m| m.id.clone());
    let batch_max = BATCH.min(client.max_objects_in_set()).max(1);
    let mut importer = Importer {
        client,
        cancel,
        r: Reporter::new(app.clone(), job, account, Kind::Import),
        batch: Batch::default(),
        batch_max,
        folders: HashMap::new(),
        mailboxes,
        base: mailbox_id,
        inbox,
    };
    let account = account.to_owned();
    tauri::async_runtime::spawn(async move {
        importer.r.send(true);
        let list = sources.clone();
        let total = tokio::task::spawn_blocking(move || list.iter().map(count).sum::<u64>())
            .await
            .unwrap_or(0);
        importer.r.p.total = total;
        importer.r.phase(Phase::Running, None);
        let mut stop = None;
        for source in sources {
            if let Err(s) = importer.import_source(source).await {
                stop = Some(s);
                break;
            }
        }
        if stop.is_none()
            && let Err(s) = importer.flush().await
        {
            stop = Some(s);
        }
        match stop {
            None => importer.r.phase(Phase::Done, None),
            Some(Stop::Cancelled) => importer.r.phase(Phase::Cancelled, None),
            Some(Stop::Failed(m)) => importer.r.phase(Phase::Failed, Some(m)),
        }
        let app = importer.r.app.clone();
        app.state::<Transfers>().finish(job);
        app.state::<AccountService>().kick(&account).await;
    });
    Ok(Some(job))
}

// --- Export -------------------------------------------------------------------

fn save_dialog(
    app: &AppHandle,
    name: String,
    filter: (&str, &[&str]),
) -> Option<crate::picked::Picked> {
    let mut dialog = app
        .dialog()
        .file()
        .set_file_name(name)
        .add_filter(filter.0, filter.1);
    let path = app.path();
    if let Ok(dir) = path.download_dir().or_else(|_| path.home_dir()) {
        dialog = dialog.set_directory(dir);
    }
    dialog = crate::windows::parented(dialog, crate::windows::dialog_parent(app));
    crate::picked::Picked::from_dialog(dialog.blocking_save_file()?)
}

/// Download with a few retries on network failures.
async fn download(client: &JmapClient, blob_id: &str, size: u64) -> Result<Vec<u8>, JmapError> {
    let mut failures = 0;
    loop {
        match client.download_message(blob_id, size).await {
            Err(JmapError::Network(_)) if failures < RETRIES => {
                failures += 1;
                tokio::time::sleep(Duration::from_secs(3 * u64::from(failures))).await;
            }
            other => return other,
        }
    }
}

/// Ask where to save, then write the folder as mbox in the background.
/// Returns the job id (None: the dialog was cancelled).
pub async fn export(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    mailbox_id: String,
) -> Result<Option<u64>, CommandError> {
    let client = client(svc, account)?;
    let key = svc.require(account).await?.key.as_str().to_owned();
    let mailboxes = with_db(svc.db(), move |s| s.mailboxes(&key)).await?;
    let folder = mailboxes
        .iter()
        .find(|m| m.id == mailbox_id)
        .ok_or_else(|| {
            CommandError::new(ErrorKind::InvalidInput, "that folder no longer exists")
        })?;
    let name = format!("{}.mbox", crate::mail::safe_file_name(Some(&folder.name)));
    let dialog_app = app.clone();
    let Some(target) =
        tokio::task::spawn_blocking(move || save_dialog(&dialog_app, name, ("mbox", &["mbox"])))
            .await?
    else {
        return Ok(None);
    };
    // Written next to the target first (`.part`), so it needs a real path (desktop;
    // the phone layout doesn't offer mbox export).
    let target = target
        .path()
        .map(Path::to_path_buf)
        .ok_or_else(|| CommandError::new(ErrorKind::Storage, "can't write to that location"))?;
    let (job, cancel) = app.state::<Transfers>().start();
    let mut r = Reporter::new(app.clone(), job, account, Kind::Export);
    r.p.file = Some(file_label(&target));
    tauri::async_runtime::spawn(async move {
        r.phase(Phase::Counting, None);
        let result = write_mbox(&client, &mailbox_id, &target, &cancel, &mut r).await;
        match result {
            Ok(()) => r.phase(Phase::Done, None),
            Err(Stop::Cancelled) => r.phase(Phase::Cancelled, None),
            Err(Stop::Failed(m)) => r.phase(Phase::Failed, Some(m)),
        }
        r.app.state::<Transfers>().finish(job);
    });
    Ok(Some(job))
}

async fn write_mbox(
    client: &JmapClient,
    mailbox_id: &str,
    target: &Path,
    cancel: &AtomicBool,
    r: &mut Reporter,
) -> Result<(), Stop> {
    let ids = client.mailbox_email_ids(mailbox_id).await?;
    // Added up: a backup writes several folders in one job.
    r.p.total += ids.len() as u64;
    r.phase(Phase::Running, None);
    let mut part = target.as_os_str().to_owned();
    part.push(".part");
    let part = PathBuf::from(part);
    let io = |e: std::io::Error| Stop::Failed(format!("could not write the file: {e}"));
    let mut out = BufWriter::with_capacity(1 << 20, std::fs::File::create(&part).map_err(io)?);
    let result: Result<(), Stop> = async {
        for chunk in ids.chunks(100) {
            let emails = client.export_info(chunk).await?;
            // Gone since listing: nothing to write.
            r.p.skipped += (chunk.len() - emails.len()) as u64;
            for e in emails {
                if cancel.load(Ordering::Relaxed) {
                    return Err(Stop::Cancelled);
                }
                match download(client, &e.blob_id, e.size).await {
                    Ok(data) => {
                        let flags = MailFlags::from_keywords(e.keywords.iter().map(String::as_str));
                        mbox::write_message(
                            &mut out,
                            e.sender.as_deref().unwrap_or(""),
                            e.received_at,
                            &data,
                            flags,
                        )
                        .map_err(io)?;
                        r.p.done += 1;
                    }
                    Err(JmapError::Network(m)) => {
                        return Err(Stop::Failed(format!("the connection was lost: {m}")));
                    }
                    Err(err) => {
                        let subject = if e.subject.is_empty() {
                            "(no subject)"
                        } else {
                            &e.subject
                        };
                        r.error(format!("{subject}: {err}"));
                    }
                }
                r.send(false);
            }
        }
        out.flush().map_err(io)?;
        Ok(())
    }
    .await;
    drop(out);
    match result {
        Ok(()) => std::fs::rename(&part, target).map_err(io),
        Err(e) => {
            let _ = std::fs::remove_file(&part);
            Err(e)
        }
    }
}

// --- Backup ---------------------------------------------------------------------

const BACKUP_README: &str = "Backup made by Tern.

mail/        every mail folder as an mbox file (subfolders in folders of the same name)
contacts.vcf all contacts (vCard 4.0)
calendars/   every calendar as an iCalendar (.ics) file
files/       your Files, as they are on the server

To restore: in Tern, \"Import mail…\" (Settings > Accounts) takes the mbox files,
Contacts > \"Import contacts…\" the vCard file, and Calendar > \"Import events…\"
the .ics files. Other mail and calendar programs read these formats too.
";

/// A name usable as one path part (file or folder) on every system.
fn path_part(name: &str) -> String {
    let n = crate::mail::safe_file_name(Some(name));
    if n.is_empty() { "unnamed".into() } else { n }
}

/// `name`, or "name (2)" etc. when `used` has it.
fn unique(name: &str, used: &[String]) -> String {
    let mut candidate = name.to_owned();
    let mut n = 2;
    while used.iter().any(|u| u.eq_ignore_ascii_case(&candidate)) {
        candidate = numbered_name(name, n);
        n += 1;
    }
    candidate
}

/// A new folder `<parent>/<name>`, numbered when that exists.
fn new_dir(parent: &Path, name: &str) -> std::io::Result<PathBuf> {
    let mut n = 1;
    loop {
        let candidate = parent.join(if n == 1 {
            name.to_owned()
        } else {
            format!("{name} ({n})")
        });
        match std::fs::create_dir(&candidate) {
            Ok(()) => return Ok(candidate),
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists && n < 100 => n += 1,
            Err(e) => return Err(e),
        }
    }
}

/// Back up a whole account into a new folder in one the user picks: every
/// mail folder as mbox, contacts as vCard, calendars as .ics, and Files.
/// Returns the job id (None: the dialog was cancelled).
pub async fn backup(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
) -> Result<Option<u64>, CommandError> {
    let acc = svc.require(account).await?;
    let client = client(svc, account)?;
    let key = acc.key.as_str().to_owned();
    let label = path_part(&format!(
        "Tern backup {} {}",
        acc.username,
        &tern_calendar::utc_text(
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_or(0, |d| d.as_secs() as i64)
        )[..10]
    ));
    let dialog_app = app.clone();
    let Some(parent) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file();
        let path = dialog_app.path();
        if let Ok(dir) = path.document_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        dialog = crate::windows::parented(dialog, crate::windows::dialog_parent(&dialog_app));
        crate::windows::pick_folder(dialog)
    })
    .await?
    else {
        return Ok(None);
    };
    let root = new_dir(&parent, &label).map_err(|e| {
        CommandError::new(
            ErrorKind::Internal,
            format!("could not create the folder: {e}"),
        )
    })?;
    let k = key.clone();
    let (mailboxes, cards, calendars, events, files) = with_db(svc.db(), move |s| {
        Ok((
            s.mailboxes(&k)?,
            s.contact_cards(Some(&k))?,
            s.calendars(&k)?,
            s.events(&k)?,
            s.file_nodes(&k)?,
        ))
    })
    .await?;
    let vcard = if cards.is_empty() {
        None
    } else {
        Some(crate::contact_transfer::vcard_text(svc, cards).await)
    };
    let (job, cancel) = app.state::<Transfers>().start();
    let mut r = Reporter::new(app.clone(), job, account, Kind::Backup);
    r.p.file = Some(file_label(&root));
    tauri::async_runtime::spawn(async move {
        r.phase(Phase::Counting, None);
        let result = write_backup(
            &client, &root, &mailboxes, vcard, &calendars, &events, &files, &cancel, &mut r,
        )
        .await;
        match result {
            Ok(()) => r.phase(Phase::Done, None),
            Err(Stop::Cancelled) => r.phase(Phase::Cancelled, None),
            Err(Stop::Failed(m)) => r.phase(Phase::Failed, Some(m)),
        }
        r.app.state::<Transfers>().finish(job);
    });
    Ok(Some(job))
}

#[allow(clippy::too_many_arguments)]
async fn write_backup(
    client: &JmapClient,
    root: &Path,
    mailboxes: &[Mailbox],
    vcard: Option<String>,
    calendars: &[serde_json::Value],
    events: &[serde_json::Value],
    files: &[tern_core::FileNode],
    cancel: &AtomicBool,
    r: &mut Reporter,
) -> Result<(), Stop> {
    let io = |e: std::io::Error| Stop::Failed(format!("could not write the file: {e}"));
    std::fs::write(root.join("README.txt"), BACKUP_README).map_err(io)?;
    // Contacts and calendars come from the cache: quick, also complete offline.
    if let Some(text) = vcard {
        std::fs::write(root.join("contacts.vcf"), text).map_err(io)?;
    }
    if !calendars.is_empty() {
        let dir = root.join("calendars");
        std::fs::create_dir_all(&dir).map_err(io)?;
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64);
        let mut used = Vec::new();
        for cal in calendars {
            let id = cal["id"].as_str().unwrap_or_default();
            let name = cal["name"].as_str().unwrap_or("Calendar");
            let mine: Vec<serde_json::Value> = events
                .iter()
                .filter(|e| e["calendarIds"][id] == true)
                .cloned()
                .collect();
            let ics = tern_calendar::export_calendar(name, &mine, now);
            let file = unique(&format!("{}.ics", path_part(name)), &used);
            std::fs::write(dir.join(&file), ics).map_err(io)?;
            used.push(file);
        }
    }
    // Files: the cached tree, contents downloaded.
    if !files.is_empty() {
        let dir = root.join("files");
        std::fs::create_dir_all(&dir).map_err(io)?;
        write_file_tree(client, files, None, &dir, cancel, r).await?;
    }
    // Mail: every folder, in the folder tree.
    let mail = root.join("mail");
    std::fs::create_dir_all(&mail).map_err(io)?;
    let path_of = |m: &Mailbox| -> PathBuf {
        let mut parts = vec![path_part(&m.name)];
        let mut parent = m.parent_id.clone();
        let mut depth = 0;
        while let Some(p) = parent.filter(|_| depth < MAX_DEPTH) {
            match mailboxes.iter().find(|x| x.id == p) {
                Some(x) => {
                    parts.push(path_part(&x.name));
                    parent = x.parent_id.clone();
                }
                None => break,
            }
            depth += 1;
        }
        parts.reverse();
        let mut path = mail.clone();
        for p in &parts[..parts.len() - 1] {
            path.push(p);
        }
        path.push(format!("{}.mbox", parts[parts.len() - 1]));
        path
    };
    for m in mailboxes {
        if cancel.load(Ordering::Relaxed) {
            return Err(Stop::Cancelled);
        }
        let target = path_of(m);
        if let Some(dir) = target.parent() {
            std::fs::create_dir_all(dir).map_err(io)?;
        }
        r.p.file = Some(format!("mail/{}", m.name));
        write_mbox(client, &m.id, &target, cancel, r).await?;
    }
    r.p.file = Some(file_label(root));
    Ok(())
}

/// The files below `parent` into `dir` (folders as folders).
fn write_file_tree<'a>(
    client: &'a JmapClient,
    all: &'a [tern_core::FileNode],
    parent: Option<&'a str>,
    dir: &'a Path,
    cancel: &'a AtomicBool,
    r: &'a mut Reporter,
) -> std::pin::Pin<Box<dyn std::future::Future<Output = Result<(), Stop>> + Send + 'a>> {
    Box::pin(async move {
        let io = |e: std::io::Error| Stop::Failed(format!("could not write the file: {e}"));
        let mut used = Vec::new();
        for node in all.iter().filter(|n| n.parent_id.as_deref() == parent) {
            if cancel.load(Ordering::Relaxed) {
                return Err(Stop::Cancelled);
            }
            let name = path_part(&node.name);
            if node.is_folder {
                let sub = dir.join(&name);
                std::fs::create_dir_all(&sub).map_err(io)?;
                write_file_tree(client, all, Some(&node.id), &sub, cancel, r).await?;
                continue;
            }
            let Some(blob) = &node.blob_id else { continue };
            let file = unique(&name, &used);
            r.p.file = Some(format!("files/{}", node.name));
            r.send(false);
            match download(client, blob, node.size).await {
                Ok(bytes) => std::fs::write(dir.join(&file), bytes).map_err(io)?,
                Err(JmapError::Network(m)) => {
                    return Err(Stop::Failed(format!("the connection was lost: {m}")));
                }
                Err(e) => r.error(format!("{}: {e}", node.name)),
            }
            used.push(file);
        }
        Ok(())
    })
}

/// Save one message as `.eml` (the original message). Returns the file name
/// (None: the dialog was cancelled).
pub async fn save_eml(
    app: AppHandle,
    svc: &AccountService,
    account: &str,
    email_id: &str,
) -> Result<Option<String>, CommandError> {
    let client = client(svc, account)?;
    let info = client
        .export_info(&[email_id.to_owned()])
        .await?
        .pop()
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "that message is gone"))?;
    let subject = info.subject.trim();
    let name = format!(
        "{}.eml",
        crate::mail::safe_file_name(Some(if subject.is_empty() {
            "message"
        } else {
            subject
        }))
    );
    let dialog_app = app.clone();
    let Some(target) =
        tokio::task::spawn_blocking(move || save_dialog(&dialog_app, name, ("eml", &["eml"])))
            .await?
    else {
        return Ok(None);
    };
    let data = match download(&client, &info.blob_id, info.size).await {
        Ok(data) => data,
        Err(e) => {
            target.discard();
            return Err(e.into());
        }
    };
    let written = target.clone();
    tokio::task::spawn_blocking(move || written.write(data))
        .await?
        .map_err(|e| {
            CommandError::new(ErrorKind::Storage, format!("could not save the file: {e}"))
        })?;
    Ok(Some(target.name()))
}

/// The original message as text ("Show original"): headers and the raw body,
/// at most [`MAX_SOURCE`] bytes. Shown as plain text in the app, never as HTML.
#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EmailSource {
    pub headers: String,
    pub text: String,
    pub size: u64,
    pub truncated: bool,
}

const MAX_SOURCE: usize = 2 * 1024 * 1024;

pub fn split_source(data: &[u8], size: u64) -> EmailSource {
    let truncated = data.len() > MAX_SOURCE;
    let shown = &data[..data.len().min(MAX_SOURCE)];
    let text = String::from_utf8_lossy(shown).into_owned();
    // Headers end at the first empty line (CRLF or LF).
    let end = text
        .find("\r\n\r\n")
        .or_else(|| text.find("\n\n"))
        .unwrap_or(text.len());
    EmailSource {
        headers: text[..end].to_owned(),
        text,
        size,
        truncated,
    }
}

pub async fn source(
    svc: &AccountService,
    account: &str,
    email_id: &str,
) -> Result<EmailSource, CommandError> {
    let client = client(svc, account)?;
    let info = client
        .export_info(&[email_id.to_owned()])
        .await?
        .pop()
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "that message is gone"))?;
    let data = download(&client, &info.blob_id, info.size).await?;
    Ok(split_source(&data, info.size))
}

// --- Commands -----------------------------------------------------------------

/// The original message (headers and raw text) of one email.
#[tauri::command]
pub async fn email_source(
    svc: tauri::State<'_, AccountService>,
    account: String,
    email_id: String,
) -> Result<EmailSource, CommandError> {
    source(&svc, &account, &email_id).await
}

/// Import mail into a folder (`mailbox_id`; None = new top-level folders,
/// single messages into the Inbox). `directory`: pick a folder tree instead
/// of files. `subfolders`: each mbox file into a new subfolder named after it.
#[tauri::command]
pub async fn import_mail(
    app: AppHandle,
    svc: tauri::State<'_, AccountService>,
    account: String,
    mailbox_id: Option<String>,
    subfolders: bool,
    directory: bool,
) -> Result<Option<u64>, CommandError> {
    import(app, &svc, &account, mailbox_id, subfolders, directory).await
}

/// Export a folder as an mbox file (save dialog, then in the background).
#[tauri::command]
pub async fn export_mailbox(
    app: AppHandle,
    svc: tauri::State<'_, AccountService>,
    account: String,
    mailbox_id: String,
) -> Result<Option<u64>, CommandError> {
    export(app, &svc, &account, mailbox_id).await
}

/// Back up a whole account (folder dialog, then in the background).
#[tauri::command]
pub async fn backup_account(
    app: AppHandle,
    svc: tauri::State<'_, AccountService>,
    account: String,
) -> Result<Option<u64>, CommandError> {
    backup(app, &svc, &account).await
}

/// Save one message as an `.eml` file.
#[tauri::command]
pub async fn save_email_eml(
    app: AppHandle,
    svc: tauri::State<'_, AccountService>,
    account: String,
    email_id: String,
) -> Result<Option<String>, CommandError> {
    save_eml(app, &svc, &account, &email_id).await
}

#[tauri::command]
pub fn cancel_transfer(transfers: tauri::State<'_, Transfers>, job: u64) {
    transfers.cancel(job);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("tern-transfer-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    const MBOX: &[u8] = b"From - Thu Nov 26 10:00:00 2026\nSubject: a\n\nA\n\n";

    #[test]
    fn source_splits_headers() {
        let s = split_source(b"From: a@b\r\nSubject: x\r\n\r\nbody\r\n", 30);
        assert_eq!(s.headers, "From: a@b\r\nSubject: x");
        assert!(s.text.ends_with("body\r\n"));
        assert!(!s.truncated);
    }

    #[test]
    fn thunderbird_trees_become_folders() {
        let root = temp_dir("tree").join("Local Folders");
        std::fs::create_dir_all(root.join("Archive.sbd/2025.sbd")).unwrap();
        std::fs::create_dir_all(root.join("Old.mbox")).unwrap();
        std::fs::write(root.join("Inbox"), MBOX).unwrap();
        std::fs::write(
            root.join("Inbox.msf"),
            b"// <!-- <mdb:mork:z v=\"1.4\"/> -->",
        )
        .unwrap();
        std::fs::write(root.join("Trash"), b"").unwrap();
        std::fs::write(root.join("Archive"), MBOX).unwrap();
        std::fs::write(root.join("Archive.sbd/2025"), MBOX).unwrap();
        std::fs::write(root.join("Archive.sbd/2025.sbd/Q1.mbox"), MBOX).unwrap();
        std::fs::write(root.join("Old.mbox/mbox"), MBOX).unwrap();
        std::fs::write(root.join("note.eml"), b"Subject: n\n\nn\n").unwrap();
        std::fs::write(root.join(".hidden"), MBOX).unwrap();
        let plan = plan_directory(&root);
        let folders: Vec<(String, Vec<&str>, bool)> = plan
            .iter()
            .map(|s| {
                (
                    file_label(&s.path),
                    s.folder.iter().map(String::as_str).collect(),
                    s.mbox,
                )
            })
            .collect();
        let lf = "Local Folders";
        assert_eq!(
            folders,
            [
                ("Archive".into(), vec![lf, "Archive"], true),
                ("2025".into(), vec![lf, "Archive", "2025"], true),
                ("Q1.mbox".into(), vec![lf, "Archive", "2025", "Q1"], true),
                ("Inbox".into(), vec![lf, "Inbox"], true),
                ("mbox".into(), vec![lf, "Old"], true),
                ("note.eml".into(), vec![lf], false),
            ]
        );
        assert_eq!(plan.iter().map(count).sum::<u64>(), 6);
        let _ = std::fs::remove_dir_all(root.parent().unwrap());
    }

    #[test]
    fn chosen_files_go_into_subfolders_when_asked() {
        let dir = temp_dir("files");
        std::fs::write(dir.join("Work.mbox"), MBOX).unwrap();
        std::fs::write(dir.join("one.eml"), b"Subject: n\n\nn\n").unwrap();
        let paths = vec![dir.join("Work.mbox"), dir.join("one.eml")];
        let plan = plan_files(paths.clone(), true);
        assert_eq!(plan[0].folder, ["Work"]);
        assert!(plan[0].mbox);
        assert!(plan[1].folder.is_empty() && !plan[1].mbox);
        assert!(plan_files(paths, false)[0].folder.is_empty());
        let _ = std::fs::remove_dir_all(dir);
    }
}

/// A document for the handover pack: an attachment by blob.
#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HandoverDocument {
    pub account: String,
    pub blob_id: String,
    pub name: String,
    pub size: u64,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HandoverResult {
    /// The folder's name (in the place the user picked).
    pub folder: String,
    pub written: u32,
    /// Messages or documents that couldn't be downloaded (offline, gone).
    pub failed: u32,
}

/// A space's handover pack in a new folder the user picks: the summary the UI
/// wrote (Markdown), the space's contacts as vCard, its conversations as .eml
/// and the newest version of each document. None: the dialog was cancelled.
pub async fn space_handover(
    app: AppHandle,
    svc: &AccountService,
    space: tern_core::Space,
    summary: String,
    emails: Vec<(String, String)>,
    documents: Vec<HandoverDocument>,
) -> Result<Option<HandoverResult>, CommandError> {
    let space = space
        .normalized()
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "this space is empty"))?;
    let today = &tern_calendar::utc_text(
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64),
    )[..10];
    let label = path_part(&format!("{} handover {today}", space.name));
    let dialog_app = app.clone();
    let Some(parent) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file();
        let path = dialog_app.path();
        if let Ok(dir) = path.document_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        dialog = crate::windows::parented(dialog, crate::windows::dialog_parent(&dialog_app));
        crate::windows::pick_folder(dialog)
    })
    .await?
    else {
        return Ok(None);
    };
    let io = |e: std::io::Error| {
        CommandError::new(
            ErrorKind::Storage,
            format!("could not write the files: {e}"),
        )
    };
    let root = new_dir(&parent, &label).map_err(io)?;
    let mut written = 0u32;
    let mut failed = 0u32;
    std::fs::write(root.join("Summary.md"), summary.as_bytes()).map_err(io)?;
    written += 1;

    // Contacts with an address in the space (own accounts).
    let own: Vec<String> = with_db(svc.db(), |s| {
        Ok(s.accounts()?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .map(|a| a.key.as_str().to_owned())
            .collect::<Vec<_>>())
    })
    .await?;
    let cards = with_db(svc.db(), |s| s.contact_cards(None)).await?;
    let cards: Vec<(String, serde_json::Value)> = cards
        .into_iter()
        .filter(|(acc, card)| {
            own.contains(acc)
                && card["emails"].as_object().is_some_and(|m| {
                    m.values()
                        .any(|e| e["address"].as_str().is_some_and(|a| space.matches(a)))
                })
        })
        .collect();
    if !cards.is_empty() {
        let text = crate::contact_transfer::vcard_text(svc, cards).await;
        std::fs::write(root.join("Contacts.vcf"), text.as_bytes()).map_err(io)?;
        written += 1;
    }

    // Conversations (online: the messages are downloaded).
    if !emails.is_empty() {
        let dir = root.join("Conversations");
        std::fs::create_dir_all(&dir).map_err(io)?;
        let mut by_account: std::collections::BTreeMap<String, Vec<String>> = Default::default();
        for (acc, id) in emails.into_iter().take(200) {
            by_account.entry(acc).or_default().push(id);
        }
        for (acc, ids) in by_account {
            let Ok(client) = client(svc, &acc) else {
                failed += ids.len() as u32;
                continue;
            };
            for chunk in ids.chunks(50) {
                let infos = match client.export_info(chunk).await {
                    Ok(i) => i,
                    Err(_) => {
                        failed += chunk.len() as u32;
                        continue;
                    }
                };
                failed += (chunk.len() - infos.len()) as u32;
                for info in infos {
                    let date = &tern_calendar::utc_text(info.received_at)[..10];
                    let subject = info.subject.trim();
                    let name = path_part(&format!(
                        "{date} {}",
                        if subject.is_empty() {
                            "message"
                        } else {
                            subject
                        }
                    ));
                    match download(&client, &info.blob_id, info.size).await {
                        Ok(data) => {
                            let target = dir.join(unique_name(&dir, &format!("{name}.eml")));
                            std::fs::write(target, data).map_err(io)?;
                            written += 1;
                        }
                        Err(_) => failed += 1,
                    }
                }
            }
        }
    }

    // Documents.
    if !documents.is_empty() {
        let dir = root.join("Documents");
        std::fs::create_dir_all(&dir).map_err(io)?;
        for d in documents.into_iter().take(100) {
            let data = match client(svc, &d.account) {
                Ok(c) => download(&c, &d.blob_id, d.size).await.ok(),
                Err(_) => None,
            };
            match data {
                Some(data) => {
                    let target = dir.join(unique_name(&dir, &path_part(&d.name)));
                    std::fs::write(target, data).map_err(io)?;
                    written += 1;
                }
                None => failed += 1,
            }
        }
    }
    Ok(Some(HandoverResult {
        folder: file_label(&root),
        written,
        failed,
    }))
}

/// `name` in `dir`, numbered ("x (2).pdf") when taken.
fn unique_name(dir: &Path, name: &str) -> String {
    let mut candidate = name.to_owned();
    let mut n = 2;
    while dir.join(&candidate).exists() && n < 1000 {
        candidate = numbered_name(name, n);
        n += 1;
    }
    candidate
}
