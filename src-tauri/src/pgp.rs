//! OpenPGP in the app: own key pairs (secret halves only in the OS keyring),
//! correspondents' keys (SQLite, simple trust: one key per address,
//! "verified" set by the user), reading encrypted / signed mail, and
//! sending PGP/MIME.
//!
//! Security rules kept here:
//! - Secret keys live only in the keyring (`pgp:<account>:<fingerprint>`,
//!   split into parts of ≤ 1000 characters for Windows). Passphrases are
//!   cached in memory only: for the session when the user asks, else for a
//!   minute (one thread's worth of messages). Never persisted, never logged.
//! - Decrypted mail is kept only in memory ([`Memory::opened`], bounded),
//!   never in SQLite (body/blob/FTS): the body cache holds the encrypted
//!   message as the server has it. Decrypted parts get pseudo blob ids
//!   (`pgp:<email id>:<n>`) that never reach the server.
//! - Decrypted HTML goes through the same `tern-render` pipeline as any mail.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;
use tern_core::{
    AccountKey, Attachment, BodyPart, Draft, FullEmail, InlinePart, PgpProblem, PgpSignature,
    PgpView, Secret,
};
use tern_jmap::{Hold, OutgoingMessage, PartContent};
use tern_pgp::{KeyInfo, KeyKind, PublicKey, SecretKey, SigCheck, mime};
use tern_store::{KeyOffer, PgpKeyRow, PgpOwnKey, PgpPrefs};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

pub mod commands;

/// Characters per keyring entry (an RSA 4096 key needs ~7 entries).
const CHUNK: usize = 1000;
/// Decrypted messages kept in memory, and their total size.
const MAX_OPENED: usize = 64;
const MAX_OPENED_BYTES: usize = 200 * 1024 * 1024;
/// A passphrase not remembered for the session still opens the rest of the
/// conversation for this long.
const PASSPHRASE_BRIEFLY: Duration = Duration::from_secs(60);
/// WKD lookups.
const WKD_TIMEOUT: Duration = Duration::from_secs(10);
const WKD_MAX: usize = 512 * 1024;

pub(crate) fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

fn err(kind: ErrorKind, m: impl Into<String>) -> CommandError {
    CommandError::new(kind, m)
}

fn pgp_err(e: tern_pgp::PgpError) -> CommandError {
    match e {
        tern_pgp::PgpError::BadPassphrase => err(ErrorKind::InvalidInput, "wrong passphrase"),
        tern_pgp::PgpError::Internal(m) => err(ErrorKind::Internal, m),
        other => err(ErrorKind::InvalidInput, other.to_string()),
    }
}

/// A decrypted (or signature-checked) message, kept in memory (also S/MIME's).
pub(crate) struct Opened {
    pub email: FullEmail,
    pub view: PgpView,
    /// Pseudo blob id → (media type, bytes).
    pub blobs: HashMap<String, (String, Vec<u8>)>,
    pub size: usize,
}

#[derive(Default)]
struct Memory {
    /// Parsed secret keys (still passphrase-protected): (account, fingerprint).
    keys: HashMap<(String, String), SecretKey>,
    /// Fingerprint → passphrase, until (None: this session).
    passphrases: HashMap<String, (Secret, Option<Instant>)>,
    opened: HashMap<(String, String), Opened>,
    order: VecDeque<(String, String)>,
    /// PGP messages sent and still undoable: (account, email id) → the draft.
    sent: HashMap<(String, String), Draft>,
    /// Autocrypt headers already looked at this session.
    autocrypt_seen: HashSet<String>,
}

static MEMORY: LazyLock<Mutex<Memory>> = LazyLock::new(Default::default);

fn memory() -> std::sync::MutexGuard<'static, Memory> {
    MEMORY.lock().unwrap_or_else(|p| p.into_inner())
}

/// Forget decrypted messages and signature results (keys changed).
pub(crate) fn forget_opened() {
    let mut m = memory();
    m.opened.clear();
    m.order.clear();
}

pub(crate) fn remember_opened(account: &str, opened: Opened) {
    let mut m = memory();
    let k = (account.to_owned(), opened.email.id.clone());
    m.order.retain(|o| *o != k);
    m.order.push_back(k.clone());
    m.opened.insert(k, opened);
    while m.order.len() > MAX_OPENED
        || m.opened.values().map(|o| o.size).sum::<usize>() > MAX_OPENED_BYTES
    {
        let Some(old) = m.order.pop_front() else {
            break;
        };
        m.opened.remove(&old);
    }
}

/// An email opened before (decrypted or checked): what the reader showed.
pub(crate) fn opened(account: &str, email_id: &str) -> Option<(FullEmail, Option<PgpView>)> {
    let m = memory();
    let o = m.opened.get(&(account.to_owned(), email_id.to_owned()))?;
    let view = (o.view != PgpView::default()).then(|| o.view.clone());
    Some((o.email.clone(), view))
}

/// Keep the local draft of a message just sent signed/encrypted (for Undo).
pub(crate) fn remember_sent(account: &str, email_id: &str, draft: &Draft) {
    let mut m = memory();
    if m.sent.len() > 32 {
        m.sent.clear();
    }
    m.sent
        .insert((account.to_owned(), email_id.to_owned()), draft.clone());
}

/// The opened message was S/MIME (replies to it use S/MIME too).
pub(crate) fn was_smime(account: &str, email_id: &str) -> bool {
    memory()
        .opened
        .get(&(account.to_owned(), email_id.to_owned()))
        .is_some_and(|o| o.view.smime)
}

/// A decrypted part (pseudo blob id) from memory: (media type, bytes).
pub fn memory_blob(account: &str, blob_id: &str) -> Option<(String, Vec<u8>)> {
    if !is_pseudo(blob_id) {
        return None;
    }
    let m = memory();
    m.opened
        .iter()
        .filter(|((a, _), _)| a == account)
        .find_map(|(_, o)| o.blobs.get(blob_id).cloned())
}

/// Blob ids of decrypted parts: they exist only in memory.
pub fn is_pseudo(blob_id: &str) -> bool {
    blob_id.starts_with("pgp:")
}

/// The decrypted version of an email, if it was opened this session.
pub fn decrypted(account: &str, email_id: &str) -> Option<FullEmail> {
    let m = memory();
    m.opened
        .get(&(account.to_owned(), email_id.to_owned()))
        .filter(|o| o.view.decrypted)
        .map(|o| o.email.clone())
}

fn passphrase(fingerprint: &str) -> Option<Secret> {
    let mut m = memory();
    match m.passphrases.get(fingerprint) {
        Some((p, None)) => Some(p.clone()),
        Some((p, Some(until))) if *until > Instant::now() => Some(p.clone()),
        Some(_) => {
            m.passphrases.remove(fingerprint);
            None
        }
        None => None,
    }
}

// --- keyring -------------------------------------------------------------

async fn store_secret(
    svc: &AccountService,
    account: &str,
    key: &SecretKey,
) -> Result<(), CommandError> {
    let stored = key.to_storage();
    let chunks: Vec<String> = stored
        .expose()
        .as_bytes()
        .chunks(CHUNK)
        .map(|c| String::from_utf8_lossy(c).into_owned())
        .collect();
    let (secrets, account, fp) = (svc.secrets().clone(), account.to_owned(), key.fingerprint());
    tokio::task::spawn_blocking(move || {
        let n = chunks.len();
        for (i, c) in chunks.into_iter().enumerate() {
            let value = if i == 0 {
                format!("tern-pgp1:{n}:{c}")
            } else {
                c
            };
            secrets.set(
                &AccountKey::pgp_secret(&account, &fp, i),
                &Secret::new(value),
            )?;
        }
        Ok::<_, tern_auth::AuthError>(())
    })
    .await??;
    Ok(())
}

async fn load_secret(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
) -> Result<Option<SecretKey>, CommandError> {
    let k = (account.to_owned(), fingerprint.to_owned());
    if let Some(key) = memory().keys.get(&k) {
        return Ok(Some(key.clone()));
    }
    let (secrets, a, fp) = (svc.secrets().clone(), k.0.clone(), k.1.clone());
    let stored = tokio::task::spawn_blocking(move || {
        let Some(first) = secrets.get(&AccountKey::pgp_secret(&a, &fp, 0))? else {
            return Ok(None);
        };
        let rest = first
            .expose()
            .strip_prefix("tern-pgp1:")
            .unwrap_or_default();
        let Some((n, chunk)) = rest.split_once(':') else {
            return Ok(None);
        };
        let n: usize = n.parse().unwrap_or(1);
        let mut all = chunk.to_owned();
        for i in 1..n {
            match secrets.get(&AccountKey::pgp_secret(&a, &fp, i))? {
                Some(part) => all.push_str(part.expose()),
                None => return Ok(None),
            }
        }
        Ok::<_, tern_auth::AuthError>(Some(Secret::new(all)))
    })
    .await??;
    let Some(stored) = stored else {
        return Ok(None);
    };
    let key = SecretKey::from_storage(&stored).map_err(pgp_err)?;
    memory().keys.insert(k, key.clone());
    Ok(Some(key))
}

async fn delete_secret(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
) -> Result<(), CommandError> {
    memory()
        .keys
        .remove(&(account.to_owned(), fingerprint.to_owned()));
    let (secrets, a, fp) = (
        svc.secrets().clone(),
        account.to_owned(),
        fingerprint.to_owned(),
    );
    tokio::task::spawn_blocking(move || {
        let first = secrets.get(&AccountKey::pgp_secret(&a, &fp, 0))?;
        let n = first
            .as_ref()
            .and_then(|f| f.expose().strip_prefix("tern-pgp1:")?.split_once(':'))
            .and_then(|(n, _)| n.parse::<usize>().ok())
            .unwrap_or(1);
        for i in (0..n).rev() {
            secrets.delete(&AccountKey::pgp_secret(&a, &fp, i))?;
        }
        Ok::<_, tern_auth::AuthError>(())
    })
    .await??;
    Ok(())
}

// --- keys as the UI sees them ---------------------------------------------

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OwnKeyView {
    pub fingerprint: String,
    pub email: String,
    pub protected: bool,
    /// The passphrase is cached (or not needed).
    pub unlocked: bool,
    /// The secret half is missing from the keyring.
    pub missing: bool,
    pub info: Option<KeyInfo>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ContactKeyView {
    #[serde(flatten)]
    pub row: PgpKeyRow,
    pub info: Option<KeyInfo>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Overview {
    pub own_keys: Vec<OwnKeyView>,
    pub prefs: PgpPrefs,
}

fn own_view(row: &PgpOwnKey) -> OwnKeyView {
    let info = PublicKey::from_bytes(&row.public_key)
        .ok()
        .map(|k| k.info());
    OwnKeyView {
        fingerprint: row.fingerprint.clone(),
        email: row.email.clone(),
        protected: row.protected,
        unlocked: !row.protected || passphrase(&row.fingerprint).is_some(),
        missing: false,
        info,
    }
}

async fn key_of(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    Ok(svc.require(account).await?.key.as_str().to_owned())
}

async fn own_rows(svc: &AccountService, account: &str) -> Result<Vec<PgpOwnKey>, CommandError> {
    let k = key_of(svc, account).await?;
    Ok(with_db(svc.db(), move |s| s.pgp_own_keys(&k)).await?)
}

pub async fn overview(svc: &AccountService, account: &str) -> Result<Overview, CommandError> {
    let rows = own_rows(svc, account).await?;
    let mut own_keys = Vec::with_capacity(rows.len());
    for row in &rows {
        let mut view = own_view(row);
        view.missing = load_secret(svc, account, &row.fingerprint)
            .await
            .ok()
            .flatten()
            .is_none();
        own_keys.push(view);
    }
    let prefs = with_db(svc.db(), |s| s.pgp_prefs()).await?;
    Ok(Overview { own_keys, prefs })
}

async fn add_own(
    svc: &AccountService,
    account: &str,
    email: &str,
    key: &SecretKey,
) -> Result<OwnKeyView, CommandError> {
    store_secret(svc, account, key).await?;
    let row = PgpOwnKey {
        fingerprint: key.fingerprint(),
        email: email.trim().to_lowercase(),
        public_key: key.public().to_bytes(),
        protected: key.is_protected(),
        created_at: key.info().created,
    };
    let (k, stored) = (key_of(svc, account).await?, row.clone());
    with_db(svc.db(), move |s| s.put_pgp_own_key(&k, &stored)).await?;
    forget_opened();
    Ok(own_view(&row))
}

pub async fn generate(
    svc: &AccountService,
    account: &str,
    name: &str,
    email: &str,
    kind: KeyKind,
    passphrase: Option<Secret>,
) -> Result<OwnKeyView, CommandError> {
    if !tern_core::is_valid_email(email.trim()) {
        return Err(err(ErrorKind::InvalidInput, "choose a sending address"));
    }
    let (n, e) = (name.to_owned(), email.to_owned());
    let key =
        tokio::task::spawn_blocking(move || SecretKey::generate(&n, &e, kind, passphrase.as_ref()))
            .await?
            .map_err(pgp_err)?;
    add_own(svc, account, email, &key).await
}

pub async fn import_secret(
    svc: &AccountService,
    account: &str,
    email: Option<String>,
    armored: &str,
    passphrase: Option<Secret>,
) -> Result<OwnKeyView, CommandError> {
    let data = armored.as_bytes().to_vec();
    let pass = passphrase.clone();
    let key = tokio::task::spawn_blocking(move || SecretKey::parse(&data, pass.as_ref()))
        .await?
        .map_err(pgp_err)?;
    if key.is_protected() && passphrase.is_none() {
        return Err(err(
            ErrorKind::InvalidInput,
            "this key is protected: enter its passphrase",
        ));
    }
    let info = key.info();
    let email = email
        .map(|e| e.trim().to_lowercase())
        .filter(|e| !e.is_empty())
        .or_else(|| info.emails.first().cloned())
        .ok_or_else(|| err(ErrorKind::InvalidInput, "the key has no email address"))?;
    add_own(svc, account, &email, &key).await
}

pub async fn delete_own(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
) -> Result<(), CommandError> {
    delete_secret(svc, account, fingerprint).await?;
    let (k, fp) = (key_of(svc, account).await?, fingerprint.to_owned());
    with_db(svc.db(), move |s| s.delete_pgp_own_key(&k, &fp)).await?;
    memory().passphrases.remove(fingerprint);
    forget_opened();
    Ok(())
}

/// Check a passphrase and keep it in memory (for the session if `remember`).
pub async fn unlock(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
    pass: Secret,
    remember: bool,
) -> Result<(), CommandError> {
    let key = load_secret(svc, account, fingerprint)
        .await?
        .ok_or_else(|| {
            err(
                ErrorKind::InvalidInput,
                "this key is no longer on this computer",
            )
        })?;
    let p = pass.clone();
    tokio::task::spawn_blocking(move || key.check_passphrase(&p))
        .await?
        .map_err(pgp_err)?;
    let until = (!remember).then(|| Instant::now() + PASSPHRASE_BRIEFLY);
    memory()
        .passphrases
        .insert(fingerprint.to_owned(), (pass, until));
    Ok(())
}

/// Forget every cached passphrase and decrypted message.
pub fn lock_all() {
    let mut m = memory();
    m.passphrases.clear();
    m.opened.clear();
    m.order.clear();
}

pub async fn export_public(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
) -> Result<String, CommandError> {
    let row = own_rows(svc, account)
        .await?
        .into_iter()
        .find(|r| r.fingerprint == fingerprint)
        .ok_or_else(|| err(ErrorKind::InvalidInput, "unknown key"))?;
    Ok(PublicKey::from_bytes(&row.public_key)
        .map_err(pgp_err)?
        .armored())
}

/// The armored private key (still passphrase-protected if it is), for a backup.
pub async fn export_secret(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
) -> Result<Secret, CommandError> {
    let key = load_secret(svc, account, fingerprint)
        .await?
        .ok_or_else(|| {
            err(
                ErrorKind::InvalidInput,
                "this key is no longer on this computer",
            )
        })?;
    Ok(key.armored())
}

pub async fn contact_keys(svc: &AccountService) -> Result<Vec<ContactKeyView>, CommandError> {
    let rows = with_db(svc.db(), |s| s.pgp_keys()).await?;
    Ok(rows
        .into_iter()
        .map(|row| ContactKeyView {
            info: PublicKey::from_bytes(&row.key).ok().map(|k| k.info()),
            row,
        })
        .collect())
}

/// Import public keys (one block or several); each goes to every address in
/// its user ids. Returns the addresses that got a key.
pub async fn import_public(
    svc: &AccountService,
    armored: &str,
) -> Result<Vec<String>, CommandError> {
    let data = armored.as_bytes().to_vec();
    let keys = tokio::task::spawn_blocking(move || tern_pgp::parse_public_keys(&data))
        .await?
        .map_err(pgp_err)?;
    let mut done = Vec::new();
    for key in keys {
        let info = key.info();
        if info.emails.is_empty() {
            continue;
        }
        let (bytes, fp, emails) = (key.to_bytes(), key.fingerprint(), info.emails.clone());
        with_db(svc.db(), move |s| {
            for e in &emails {
                s.offer_pgp_key(e, &fp, &bytes, "import", now(), true)?;
            }
            Ok(())
        })
        .await?;
        done.extend(info.emails);
    }
    if done.is_empty() {
        return Err(err(ErrorKind::InvalidInput, "the key has no email address"));
    }
    forget_opened();
    Ok(done)
}

pub async fn set_verified(
    svc: &AccountService,
    email: &str,
    fingerprint: &str,
    verified: bool,
) -> Result<(), CommandError> {
    let (e, fp) = (email.to_owned(), fingerprint.to_owned());
    with_db(svc.db(), move |s| s.set_pgp_key_verified(&e, &fp, verified)).await?;
    forget_opened();
    Ok(())
}

pub async fn delete_key(svc: &AccountService, email: &str) -> Result<(), CommandError> {
    let e = email.to_owned();
    with_db(svc.db(), move |s| s.delete_pgp_key(&e)).await?;
    forget_opened();
    Ok(())
}

pub async fn key_change(
    svc: &AccountService,
    email: &str,
    accept: bool,
) -> Result<(), CommandError> {
    let e = email.to_owned();
    with_db(svc.db(), move |s| {
        if accept {
            s.accept_pending_pgp_key(&e, now())?;
        } else {
            s.dismiss_pgp_key_change(&e)?;
        }
        Ok(())
    })
    .await?;
    forget_opened();
    Ok(())
}

pub async fn set_prefs(svc: &AccountService, prefs: PgpPrefs) -> Result<(), CommandError> {
    with_db(svc.db(), move |s| s.set_pgp_prefs(&prefs)).await?;
    Ok(())
}

/// Look up a key in the address's Web Key Directory (advanced method, then
/// direct), only when the user asks. No cookies or referer, 10 s, 512 KB.
pub async fn lookup_wkd(svc: &AccountService, email: &str) -> Result<ContactKeyView, CommandError> {
    let email = email.trim().to_lowercase();
    let urls = tern_pgp::wkd::urls(&email)
        .ok_or_else(|| err(ErrorKind::InvalidInput, "not an address to look up"))?;
    let http = reqwest::Client::builder()
        .timeout(WKD_TIMEOUT)
        .redirect(reqwest::redirect::Policy::limited(3))
        .user_agent("Tern")
        .build()
        .map_err(|e| err(ErrorKind::Internal, e.to_string()))?;
    let mut found = None;
    for url in urls {
        let Ok(response) = http.get(&url).send().await else {
            continue;
        };
        if !response.status().is_success() {
            continue;
        }
        if response
            .content_length()
            .is_some_and(|l| l as usize > WKD_MAX)
        {
            continue;
        }
        let Ok(bytes) = response.bytes().await else {
            continue;
        };
        if bytes.len() > WKD_MAX {
            continue;
        }
        if let Ok(keys) = tern_pgp::parse_public_keys(&bytes)
            && let Some(key) = keys.into_iter().find(|k| k.info().emails.contains(&email))
        {
            found = Some(key);
            break;
        }
    }
    let key = found.ok_or_else(|| {
        err(
            ErrorKind::Rejected,
            format!("no key published for this address: {email}"),
        )
    })?;
    let (e, fp, bytes) = (email.clone(), key.fingerprint(), key.to_bytes());
    with_db(svc.db(), move |s| {
        s.offer_pgp_key(&e, &fp, &bytes, "wkd", now(), false)
    })
    .await?;
    forget_opened();
    let e = email.clone();
    let row = with_db(svc.db(), move |s| s.pgp_key(&e))
        .await?
        .ok_or_else(|| err(ErrorKind::Internal, "the key wasn't stored"))?;
    Ok(ContactKeyView {
        info: PublicKey::from_bytes(&row.key).ok().map(|k| k.info()),
        row,
    })
}

// --- composing -------------------------------------------------------------

/// What the composer's Sign / Encrypt toggles need.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RecipientStatus {
    /// The sender has a key pair (signing and encrypting possible).
    pub own_key: Option<String>,
    /// Its passphrase must be entered before sending.
    pub locked: bool,
    /// Recipients without a usable key (encrypting needs every one).
    pub missing: Vec<String>,
    /// Recipients whose key changed recently (unverified replacement).
    pub changed: Vec<String>,
    pub sign_by_default: bool,
}

async fn own_key_for(
    svc: &AccountService,
    account: &str,
    email: &str,
) -> Result<Option<PgpOwnKey>, CommandError> {
    let email = email.to_lowercase();
    Ok(own_rows(svc, account)
        .await?
        .into_iter()
        .find(|r| r.email == email))
}

pub async fn recipient_status(
    svc: &AccountService,
    account: &str,
    from: &str,
    recipients: &[String],
) -> Result<RecipientStatus, CommandError> {
    let own = own_key_for(svc, account, from).await?;
    let wanted: Vec<String> = recipients.iter().map(|r| r.trim().to_lowercase()).collect();
    let (rows, prefs) = with_db(svc.db(), |s| Ok((s.pgp_keys()?, s.pgp_prefs()?))).await?;
    let mut missing = Vec::new();
    let mut changed = Vec::new();
    for r in &wanted {
        match rows.iter().find(|k| k.email == *r) {
            Some(k) if PublicKey::from_bytes(&k.key).is_ok_and(|p| p.usable_for_encryption()) => {
                if k.previous_fingerprint.is_some() {
                    changed.push(r.clone());
                }
            }
            _ => missing.push(r.clone()),
        }
    }
    Ok(RecipientStatus {
        locked: own
            .as_ref()
            .is_some_and(|o| o.protected && passphrase(&o.fingerprint).is_none()),
        own_key: own.map(|o| o.fingerprint),
        missing,
        changed,
        sign_by_default: prefs.sign_by_default,
    })
}

/// Before an ordinary send: our Autocrypt header for this sender (if the
/// sender has a key and the preference is on) plus `extra` (a poll's times).
pub async fn prepare_plain_send(
    svc: &AccountService,
    account: &str,
    from: &str,
    extra: Vec<(String, String)>,
) {
    let mut headers = match autocrypt_header(svc, account, from).await {
        Some(h) => vec![("Autocrypt".to_owned(), h)],
        None => Vec::new(),
    };
    headers.extend(extra);
    tern_jmap::set_send_headers(from, headers);
}

async fn autocrypt_header(svc: &AccountService, account: &str, from: &str) -> Option<String> {
    if !with_db(svc.db(), |s| s.pgp_prefs()).await.ok()?.autocrypt {
        return None;
    }
    let own = own_key_for(svc, account, from).await.ok()??;
    let key = PublicKey::from_bytes(&own.public_key).ok()?;
    Some(tern_pgp::autocrypt::header(from, &key, false))
}

/// Send a draft signed and/or encrypted (PGP/MIME, built here, sent with
/// `Email/import` + `EmailSubmission/set`).
pub async fn send(
    svc: &AccountService,
    account: &str,
    draft: &Draft,
    hold: Hold,
) -> Result<tern_jmap::Submitted, CommandError> {
    let engine = svc.engine_or_offline(account)?;
    let k = key_of(svc, account).await?;
    let identities = with_db(svc.db(), move |s| s.identities(&k)).await?;
    let identity = identities
        .iter()
        .find(|i| Some(&i.id) == draft.identity_id.as_ref())
        .or_else(|| identities.first())
        .ok_or_else(|| err(ErrorKind::Rejected, "no sending identity"))?;
    let own = own_key_for(svc, account, &identity.email)
        .await?
        .ok_or_else(|| {
            err(
                ErrorKind::InvalidInput,
                format!("no OpenPGP key for this address: {}", identity.email),
            )
        })?;
    let secret = load_secret(svc, account, &own.fingerprint)
        .await?
        .ok_or_else(|| {
            err(
                ErrorKind::InvalidInput,
                "your key is no longer on this computer",
            )
        })?;
    let pass = if secret.is_protected() {
        Some(passphrase(&own.fingerprint).ok_or_else(|| {
            err(
                ErrorKind::PgpLocked,
                format!("your key needs its passphrase: {}", own.fingerprint),
            )
        })?)
    } else {
        None
    };
    let mut recipients: Vec<PublicKey> = Vec::new();
    if draft.pgp_encrypt {
        let rows = with_db(svc.db(), |s| s.pgp_keys()).await?;
        let mut missing = Vec::new();
        for a in draft.to.iter().chain(&draft.cc).chain(&draft.bcc) {
            let e = a.email.trim().to_lowercase();
            match rows
                .iter()
                .find(|k| k.email == e)
                .and_then(|k| PublicKey::from_bytes(&k.key).ok())
                .filter(PublicKey::usable_for_encryption)
            {
                Some(key) => recipients.push(key),
                None => missing.push(e),
            }
        }
        if !missing.is_empty() {
            return Err(err(
                ErrorKind::InvalidInput,
                format!("no key to encrypt to: {}", missing.join(", ")),
            ));
        }
        recipients.push(secret.public()); // our own copy in Sent
    }
    let autocrypt = autocrypt_header(svc, account, &identity.email).await;
    let encrypt = draft.pgp_encrypt;
    let sent = engine
        .send_draft_built(&draft.id, hold, move |_draft, identity, msg| {
            build_message(
                msg,
                identity,
                &secret,
                pass.as_ref(),
                encrypt,
                &recipients,
                autocrypt,
            )
        })
        .await?;
    // Undo send puts the message back as a draft: from here, not from the
    // (encrypted) server copy.
    let mut m = memory();
    if m.sent.len() > 32 {
        m.sent.clear();
    }
    m.sent
        .insert((account.to_owned(), sent.email_id.clone()), draft.clone());
    Ok(sent)
}

/// The local draft of a PGP message that was just sent (for Undo).
pub fn take_sent_draft(account: &str, email_id: &str) -> Option<Draft> {
    memory()
        .sent
        .remove(&(account.to_owned(), email_id.to_owned()))
}

pub(crate) fn leaves(parts: &[tern_jmap::OutgoingPart]) -> Vec<mime::Leaf> {
    parts
        .iter()
        .filter_map(|p| match &p.content {
            PartContent::Bytes(data) => Some(mime::Leaf {
                mime_type: p.mime_type.clone(),
                name: p.name.clone(),
                cid: p.cid.clone(),
                data: data.clone(),
            }),
            PartContent::Blob(_) => None,
        })
        .collect()
}

fn build_message(
    msg: &OutgoingMessage,
    identity: &tern_core::Identity,
    secret: &SecretKey,
    pass: Option<&Secret>,
    encrypt: bool,
    recipients: &[PublicKey],
    autocrypt: Option<String>,
) -> Result<Vec<u8>, String> {
    let domain = identity
        .email
        .rsplit_once('@')
        .map(|(_, d)| d)
        .unwrap_or("tern.invalid");
    let message_id = format!("{:016x}{:016x}@{domain}", rand_u64(), now() as u64);
    let mut extra = Vec::new();
    if let Some(h) = autocrypt {
        extra.push(("Autocrypt".to_owned(), h));
    }
    if msg.request_receipt {
        extra.push((
            "Disposition-Notification-To".to_owned(),
            mime::format_address(&msg.from),
        ));
    }
    if !msg.reply_to.is_empty() {
        let list: Vec<String> = msg.reply_to.iter().map(mime::format_address).collect();
        extra.push(("Reply-To".to_owned(), list.join(", ")));
    }
    let env = mime::Envelope {
        from: Some(msg.from.clone()),
        to: msg.to.clone(),
        cc: msg.cc.clone(),
        subject: msg.subject.clone(),
        message_id,
        in_reply_to: msg.in_reply_to.clone(),
        references: msg.references.clone(),
        date: now(),
        extra,
    };
    let inline = leaves(&msg.inline);
    let attachments = leaves(&msg.attachments);
    if inline.len() != msg.inline.len() || attachments.len() != msg.attachments.len() {
        return Err("an attachment isn't available".into());
    }
    let entity = mime::content_entity(
        &msg.text,
        &msg.html,
        &inline,
        &attachments,
        encrypt.then_some(&env),
    );
    let body = if encrypt {
        let to: Vec<&PublicKey> = recipients.iter().collect();
        let armored =
            tern_pgp::encrypt(&entity, &to, Some((secret, pass))).map_err(|e| e.to_string())?;
        mime::encrypted_entity(&armored)
    } else {
        let sig = tern_pgp::sign_detached(secret, pass, &entity).map_err(|e| e.to_string())?;
        mime::signed_entity(&entity, &sig)
    };
    Ok(mime::message(&env, &body))
}

pub(crate) fn rand_u64() -> u64 {
    use std::hash::{BuildHasher, Hasher};
    let mut h = std::collections::hash_map::RandomState::new().build_hasher();
    h.write_i64(now());
    h.finish()
}

// --- reading ---------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    Encrypted,
    Signed,
    Inline,
}

fn classify(e: &FullEmail) -> Option<Kind> {
    let has = |m: &str| e.attachments.iter().any(|(a, _)| a.mime_type == m);
    if has("application/pgp-encrypted") {
        Some(Kind::Encrypted)
    } else if has("application/pgp-signature") {
        Some(Kind::Signed)
    } else if e.body.iter().any(|p| {
        matches!(p, BodyPart::Text(t) if t.contains("-----BEGIN PGP MESSAGE-----")
            || t.contains("-----BEGIN PGP SIGNED MESSAGE-----"))
    }) {
        Some(Kind::Inline)
    } else {
        None
    }
}

/// Public keys to check signatures with, and who they belong to.
struct Signers(Vec<(PublicKey, String, bool)>);

impl Signers {
    async fn load(svc: &AccountService) -> Self {
        let rows = with_db(svc.db(), |s| {
            let mut own = Vec::new();
            for a in s.accounts()? {
                own.extend(s.pgp_own_keys(a.key.as_str())?);
            }
            Ok((s.pgp_keys()?, own))
        })
        .await
        .unwrap_or_default();
        let mut out = Vec::new();
        for k in rows.0 {
            if let Ok(p) = PublicKey::from_bytes(&k.key) {
                out.push((p, k.email, k.verified));
            }
        }
        for k in rows.1 {
            if let Ok(p) = PublicKey::from_bytes(&k.public_key) {
                out.push((p, k.email, true));
            }
        }
        Self(out)
    }

    fn keys(&self) -> Vec<&PublicKey> {
        self.0.iter().map(|(k, _, _)| k).collect()
    }

    fn view(&self, check: &SigCheck, from: &str) -> PgpSignature {
        let (state, fp) = match check {
            SigCheck::Good { fingerprint } => ("good", Some(fingerprint.clone())),
            SigCheck::Bad { fingerprint } => {
                ("bad", Some(fingerprint.clone()).filter(|f| !f.is_empty()))
            }
            SigCheck::UnknownKey { issuer } => ("unknownKey", issuer.clone()),
        };
        let found = fp.as_ref().and_then(|fp| {
            self.0
                .iter()
                .filter(|(k, _, _)| k.has_fingerprint(fp))
                .max_by_key(|(k, e, v)| (*v, e == from, k.fingerprint() == *fp))
        });
        let matches_sender =
            found.is_some_and(|(k, e, _)| e == from || k.info().emails.iter().any(|x| x == from));
        PgpSignature {
            state: state.into(),
            fingerprint: found.map(|(k, _, _)| k.fingerprint()).or(fp),
            signer: found.map(|(_, e, _)| e.clone()),
            verified: found.is_some_and(|(_, _, v)| *v) && state == "good",
            matches_sender,
            issuer: None,
            trust: None,
        }
    }
}

/// Store the key from an Autocrypt header (unverified), unless the sender
/// failed its checks (likely forged) or it's our own address.
async fn autocrypt_seen(svc: &AccountService, key: &str, email: &FullEmail) {
    let Some(header) = &email.autocrypt else {
        return;
    };
    if email
        .sender_check
        .as_ref()
        .is_some_and(|c| c.verdict == tern_core::SenderVerdict::Failed)
    {
        return;
    }
    let Some(from) = email.from.first().map(|a| a.email.to_lowercase()) else {
        return;
    };
    let seen = format!("{from}\n{header}");
    if !memory().autocrypt_seen.insert(seen) {
        return;
    }
    let h = header.clone();
    let Ok(Some(ac)) = tokio::task::spawn_blocking(move || tern_pgp::autocrypt::parse(&h)).await
    else {
        return;
    };
    if ac.addr != from {
        return;
    }
    let (k, f) = (key.to_owned(), from.clone());
    let mine = with_db(svc.db(), move |s| {
        let ids = s.identities(&k)?;
        let keys = s.pgp_own_keys(&k)?;
        Ok(ids.iter().any(|i| i.email.eq_ignore_ascii_case(&f))
            || keys.iter().any(|o| o.email == f))
    })
    .await
    .unwrap_or(true);
    if mine {
        return;
    }
    let (fp, bytes) = (ac.key.fingerprint(), ac.key.to_bytes());
    let offered = with_db(svc.db(), move |s| {
        s.offer_pgp_key(&from, &fp, &bytes, "autocrypt", now(), false)
    })
    .await;
    if matches!(
        offered,
        Ok(KeyOffer::Added | KeyOffer::Replaced | KeyOffer::Pending)
    ) {
        forget_opened();
    }
}

/// Decrypt / check an email for the reader. Returns the email to render
/// (the decrypted one, with pseudo blob ids for its parts) and the badge.
pub async fn open(
    svc: &AccountService,
    account: &str,
    key: &str,
    email: FullEmail,
) -> (FullEmail, Option<PgpView>) {
    autocrypt_seen(svc, key, &email).await;
    let Some(kind) = classify(&email) else {
        return (email, None);
    };
    if let Some(o) = memory().opened.get(&(account.to_owned(), email.id.clone())) {
        let view = (o.view != PgpView::default()).then(|| o.view.clone());
        return (o.email.clone(), view);
    }
    let from = email
        .from
        .first()
        .map(|a| a.email.to_lowercase())
        .unwrap_or_default();
    let signers = Signers::load(svc).await;
    let opened = match kind {
        Kind::Encrypted => open_encrypted(svc, account, key, email.clone(), &signers, &from).await,
        Kind::Signed => check_signed(svc, account, key, email.clone(), &signers, &from).await,
        Kind::Inline => open_inline(svc, account, email.clone(), &signers, &from).await,
    };
    let locked = matches!(opened.view.problem, Some(PgpProblem::Locked { .. }));
    // Nothing found (e.g. a stray signature.asc): no badge.
    let view = (opened.view != PgpView::default()).then(|| opened.view.clone());
    let result = (opened.email.clone(), view);
    if !locked {
        remember_opened(account, opened);
    }
    result
}

fn not_pgp_parts(email: &mut FullEmail) {
    email.attachments.retain(|(a, _)| {
        a.mime_type != "application/pgp-encrypted"
            && a.mime_type != "application/pgp-signature"
            && !(a.mime_type == "application/octet-stream"
                && a.name.as_deref() == Some("encrypted.asc"))
    });
}

/// The secret keys that may open a message, with passphrases; or the problem.
async fn keys_for(
    svc: &AccountService,
    account: &str,
    message: &[u8],
) -> Result<Vec<(SecretKey, Option<Secret>)>, PgpProblem> {
    let recipients = tern_pgp::recipients(message);
    let rows = own_rows(svc, account).await.unwrap_or_default();
    let anonymous = recipients.is_empty() || recipients.iter().any(|r| r.chars().all(|c| c == '0'));
    let mut usable = Vec::new();
    let mut locked = None;
    for row in rows {
        let Ok(Some(key)) = load_secret(svc, account, &row.fingerprint).await else {
            continue;
        };
        if !anonymous && !tern_pgp::is_recipient(&key, &recipients) {
            continue;
        }
        if key.is_protected() {
            match passphrase(&row.fingerprint) {
                Some(p) => usable.push((key, Some(p))),
                None => {
                    if locked.is_none() {
                        locked = Some(PgpProblem::Locked {
                            fingerprint: row.fingerprint.clone(),
                            user_id: key.info().user_ids.first().cloned().unwrap_or_default(),
                        });
                    }
                }
            }
        } else {
            usable.push((key, None));
        }
    }
    if usable.is_empty() {
        return Err(locked.unwrap_or(PgpProblem::NoKey));
    }
    Ok(usable)
}

fn pseudo_id(email_id: &str, n: usize) -> String {
    format!("pgp:{email_id}:{n}")
}

/// Build the email to render from decrypted (or signed) content.
pub(crate) fn from_content(
    mut email: FullEmail,
    content: &mime::Content,
    blobs: &mut HashMap<String, (String, Vec<u8>)>,
) -> FullEmail {
    let id = email.id.clone();
    let part_id = |i: usize| pseudo_id(&id, i);
    email.body = content
        .body
        .iter()
        .map(|p| match p {
            mime::Piece::Html(h) => BodyPart::Html(h.clone()),
            mime::Piece::Text(t) => BodyPart::Text(t.clone()),
            mime::Piece::Image(i) => BodyPart::Image {
                blob_id: part_id(*i),
                mime_type: content.parts[*i].mime_type.clone(),
                size: content.parts[*i].data.len() as u64,
            },
        })
        .collect();
    email.inline_parts = Vec::new();
    email.attachments = Vec::new();
    for (i, p) in content.parts.iter().enumerate() {
        if p.mime_type == "application/pgp-signature"
            || tern_smime::mime::kind(&p.mime_type, None, p.name.as_deref())
                == Some(tern_smime::mime::Kind::Signature)
        {
            continue;
        }
        let blob_id = part_id(i);
        blobs.insert(blob_id.clone(), (p.mime_type.clone(), p.data.clone()));
        if let Some(cid) = &p.cid {
            email.inline_parts.push(InlinePart {
                cid: cid.clone(),
                blob_id: blob_id.clone(),
                mime_type: p.mime_type.clone(),
                size: p.data.len() as u64,
            });
        }
        email.attachments.push((
            Attachment {
                blob_id,
                name: p.name.clone(),
                mime_type: p.mime_type.clone(),
                size: p.data.len() as u64,
            },
            p.cid.clone(),
        ));
    }
    if let Some(s) = &content.subject {
        email.subject = s.clone();
    }
    // Neither the outer message's blob nor its receipt data fits the inner content.
    email.blob_id = None;
    email.autocrypt = None;
    email.receipt_report = None;
    email.truncated = false;
    email
}

fn failed_view(encrypted: bool, problem: PgpProblem) -> PgpView {
    PgpView {
        encrypted,
        decrypted: false,
        problem: Some(problem),
        signature: None,
        at_rest: false,
        smime: false,
    }
}

fn shown_undecrypted(mut email: FullEmail, view: PgpView) -> Opened {
    not_pgp_parts(&mut email);
    Opened {
        email,
        view,
        blobs: HashMap::new(),
        size: 0,
    }
}

async fn open_encrypted(
    svc: &AccountService,
    account: &str,
    key: &str,
    email: FullEmail,
    signers: &Signers,
    from: &str,
) -> Opened {
    // The whole message (to recognise Stalwart's encryption at rest), else the part.
    let mut at_rest = false;
    let mut payload = None;
    if let Some(blob) = &email.blob_id
        && let Some(raw) = crate::mail::cached_blob(svc, account, key, blob, "message/rfc822").await
    {
        let top = mime::Entity::parse(&raw);
        at_rest = String::from_utf8_lossy(&top.body[..top.body.len().min(400)])
            .contains("Automatically encrypted by Stalwart");
        payload = mime::encrypted_payload(&top);
    }
    if payload.is_none()
        && let Some((part, _)) = email
            .attachments
            .iter()
            .find(|(a, _)| a.mime_type == "application/octet-stream")
    {
        payload = crate::mail::cached_blob(svc, account, key, &part.blob_id, &part.mime_type).await;
    }
    let Some(payload) = payload else {
        let view = failed_view(
            true,
            PgpProblem::Failed {
                message: "the encrypted part isn't available offline".into(),
            },
        );
        return shown_undecrypted(email, view);
    };
    let mut view = PgpView {
        encrypted: true,
        at_rest,
        ..Default::default()
    };
    let mut data = payload;
    // Up to two layers: encryption at rest around a message that was already encrypted.
    for _ in 0..2 {
        let keys = match keys_for(svc, account, &data).await {
            Ok(k) => k,
            Err(problem) => {
                view.problem = Some(problem);
                return shown_undecrypted(email, view);
            }
        };
        let verify: Vec<PublicKey> = signers.keys().into_iter().cloned().collect();
        let input = data.clone();
        let result = tokio::task::spawn_blocking(move || {
            let k: Vec<(&SecretKey, Option<&Secret>)> =
                keys.iter().map(|(k, p)| (k, p.as_ref())).collect();
            let v: Vec<&PublicKey> = verify.iter().collect();
            tern_pgp::decrypt(&input, &k, &v)
        })
        .await;
        let decrypted = match result {
            Ok(Ok(d)) => d,
            Ok(Err(tern_pgp::PgpError::NoKey)) => {
                view.problem = Some(PgpProblem::NoKey);
                return shown_undecrypted(email, view);
            }
            Ok(Err(e)) => {
                view.problem = Some(PgpProblem::Failed {
                    message: e.to_string(),
                });
                return shown_undecrypted(email, view);
            }
            Err(e) => {
                view.problem = Some(PgpProblem::Failed {
                    message: e.to_string(),
                });
                return shown_undecrypted(email, view);
            }
        };
        if let Some(check) = &decrypted.signature {
            view.signature = Some(signers.view(check, from));
        }
        let content = mime::read_content(&decrypted.data);
        if content.body.is_empty()
            && let Some(inner) = &content.nested_encrypted
        {
            data = inner.clone();
            continue;
        }
        if view.signature.is_none()
            && let Some((signed, sig)) = &content.signed
        {
            let check = tern_pgp::verify_detached(sig, signed, &signers.keys());
            view.signature = Some(signers.view(&check, from));
        }
        view.decrypted = true;
        let mut blobs = HashMap::new();
        let opened_email = from_content(email, &content, &mut blobs);
        let size = blobs.values().map(|(_, d)| d.len()).sum::<usize>() + decrypted.data.len();
        return Opened {
            email: opened_email,
            view,
            blobs,
            size,
        };
    }
    view.problem = Some(PgpProblem::Failed {
        message: "too many layers of encryption".into(),
    });
    shown_undecrypted(email, view)
}

async fn check_signed(
    svc: &AccountService,
    account: &str,
    key: &str,
    mut email: FullEmail,
    signers: &Signers,
    from: &str,
) -> Opened {
    let mut view = PgpView::default();
    let raw = match &email.blob_id {
        Some(blob) => crate::mail::cached_blob(svc, account, key, blob, "message/rfc822").await,
        None => None,
    };
    let parts = raw
        .as_deref()
        .and_then(|r| mime::signed_parts(&mime::Entity::parse(r)));
    match parts {
        Some((signed, sig)) => {
            let keys = signers.keys();
            let check = tern_pgp::verify_detached(&sig, &signed, &keys);
            view.signature = Some(signers.view(&check, from));
            not_pgp_parts(&mut email);
        }
        None if raw.is_none() => {
            view.problem = Some(PgpProblem::Failed {
                message: "the signature can't be checked offline".into(),
            });
        }
        // A signature.asc that isn't a PGP/MIME signature: leave the message as it is.
        None => {}
    }
    Opened {
        email,
        view,
        blobs: HashMap::new(),
        size: 0,
    }
}

/// `(start, end)` of the armored block starting with `begin`.
fn block(text: &str, begin: &str, end: &str) -> Option<(usize, usize)> {
    let start = text.find(begin)?;
    let stop = text[start..].find(end)? + start + end.len();
    Some((start, stop))
}

async fn open_inline(
    svc: &AccountService,
    account: &str,
    mut email: FullEmail,
    signers: &Signers,
    from: &str,
) -> Opened {
    let mut view = PgpView::default();
    let mut size = 0;
    let mut body = Vec::with_capacity(email.body.len());
    for part in std::mem::take(&mut email.body) {
        let BodyPart::Text(mut text) = part else {
            body.push(part);
            continue;
        };
        if let Some((s, e)) = block(
            &text,
            "-----BEGIN PGP MESSAGE-----",
            "-----END PGP MESSAGE-----",
        ) {
            view.encrypted = true;
            let armored = text.as_bytes()[s..e].to_vec();
            match keys_for(svc, account, &armored).await {
                Err(problem) => view.problem = Some(problem),
                Ok(keys) => {
                    let verify: Vec<PublicKey> = signers.keys().into_iter().cloned().collect();
                    let result = tokio::task::spawn_blocking(move || {
                        let k: Vec<(&SecretKey, Option<&Secret>)> =
                            keys.iter().map(|(k, p)| (k, p.as_ref())).collect();
                        let v: Vec<&PublicKey> = verify.iter().collect();
                        tern_pgp::decrypt(&armored, &k, &v)
                    })
                    .await;
                    match result {
                        Ok(Ok(d)) => {
                            if let Some(check) = &d.signature {
                                view.signature = Some(signers.view(check, from));
                            }
                            size += d.data.len();
                            let plain = String::from_utf8_lossy(&d.data).replace("\r\n", "\n");
                            text = format!("{}{}{}", &text[..s], plain, &text[e..]);
                            view.decrypted = true;
                        }
                        Ok(Err(tern_pgp::PgpError::NoKey)) => {
                            view.problem = Some(PgpProblem::NoKey)
                        }
                        Ok(Err(e)) => {
                            view.problem = Some(PgpProblem::Failed {
                                message: e.to_string(),
                            })
                        }
                        Err(e) => {
                            view.problem = Some(PgpProblem::Failed {
                                message: e.to_string(),
                            })
                        }
                    }
                }
            }
        } else if let Some((s, e)) = block(
            &text,
            "-----BEGIN PGP SIGNED MESSAGE-----",
            "-----END PGP SIGNATURE-----",
        ) {
            let armored = text[s..e].to_owned();
            if let Some((signed, check)) = tern_pgp::verify_cleartext(&armored, &signers.keys()) {
                view.signature = Some(signers.view(&check, from));
                let shown = signed.replace("\r\n", "\n");
                text = format!("{}{}{}", &text[..s], shown, &text[e..]);
            }
        }
        body.push(BodyPart::Text(text));
    }
    email.body = body;
    Opened {
        email,
        view,
        blobs: HashMap::new(),
        size,
    }
}

// --- Stalwart encryption at rest --------------------------------------------

pub async fn at_rest(
    svc: &AccountService,
    account: &str,
) -> Result<Option<tern_jmap::AtRest>, CommandError> {
    let engine = svc.engine_or_offline(account)?;
    Ok(engine.server().at_rest().await?)
}

pub async fn enable_at_rest(
    svc: &AccountService,
    account: &str,
    fingerprint: &str,
) -> Result<(), CommandError> {
    let armored = export_public(svc, account, fingerprint).await?;
    let engine = svc.engine_or_offline(account)?;
    engine.server().enable_at_rest(&armored).await?;
    Ok(())
}

pub async fn disable_at_rest(svc: &AccountService, account: &str) -> Result<(), CommandError> {
    let engine = svc.engine_or_offline(account)?;
    engine.server().disable_at_rest().await?;
    Ok(())
}

#[cfg(test)]
mod flow_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use tern_core::Address;

    fn email(body: Vec<BodyPart>, attachments: &[(&str, &str)]) -> FullEmail {
        FullEmail {
            id: "e1".into(),
            thread_id: "t1".into(),
            message_id: vec![],
            references: vec![],
            bcc: vec![],
            from: vec![Address {
                name: None,
                email: "a@x.org".into(),
            }],
            to: vec![],
            cc: vec![],
            reply_to: vec![],
            subject: "s".into(),
            preview: String::new(),
            received_at: 0,
            sent_at: None,
            seen: true,
            flagged: false,
            body,
            inline_parts: vec![],
            attachments: attachments
                .iter()
                .map(|(m, n)| {
                    (
                        Attachment {
                            blob_id: format!("b-{n}"),
                            name: Some((*n).into()),
                            mime_type: (*m).into(),
                            size: 1,
                        },
                        None,
                    )
                })
                .collect(),
            truncated: false,
            sender_check: None,
            spam: None,
            receipt_to: vec![],
            mdn_sent: false,
            receipt_report: None,
            blob_id: None,
            autocrypt: None,
            poll: None,
            trusted_check: false,
        }
    }

    #[test]
    fn kinds_of_protected_mail() {
        let enc = email(
            vec![],
            &[
                ("application/pgp-encrypted", "x"),
                ("application/octet-stream", "encrypted.asc"),
            ],
        );
        assert_eq!(classify(&enc), Some(Kind::Encrypted));
        let signed = email(
            vec![BodyPart::Text("hi".into())],
            &[("application/pgp-signature", "signature.asc")],
        );
        assert_eq!(classify(&signed), Some(Kind::Signed));
        let inline = email(
            vec![BodyPart::Text(
                "x\n-----BEGIN PGP MESSAGE-----\n\nabc\n-----END PGP MESSAGE-----\n".into(),
            )],
            &[],
        );
        assert_eq!(classify(&inline), Some(Kind::Inline));
        assert_eq!(
            classify(&email(vec![BodyPart::Text("plain".into())], &[])),
            None
        );

        let mut e = enc.clone();
        not_pgp_parts(&mut e);
        assert!(e.attachments.is_empty());
    }

    #[test]
    fn decrypted_content_gets_pseudo_blob_ids() {
        let content = mime::read_content(
            b"Content-Type: multipart/mixed; boundary=b\r\nSubject: Secret subject\r\n\r\n--b\r\nContent-Type: text/html\r\n\r\n<p>hi <img src=\"cid:c1\"></p>\r\n--b\r\nContent-Type: image/png\r\nContent-ID: <c1>\r\n\r\nPNG\r\n--b\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"a.pdf\"\r\n\r\nPDF\r\n--b--\r\n",
        );
        let mut blobs = HashMap::new();
        let e = from_content(email(vec![], &[]), &content, &mut blobs);
        assert_eq!(e.subject, "Secret subject");
        assert!(e.attachments.iter().all(|(a, _)| is_pseudo(&a.blob_id)));
        assert_eq!(e.inline_parts[0].cid, "c1");
        assert_eq!(blobs.len(), 2);
        assert_eq!(blobs[&e.inline_parts[0].blob_id].1, b"PNG");
        assert!(e.blob_id.is_none());
    }

    #[test]
    fn armored_blocks_are_found() {
        let t = "before\n-----BEGIN PGP MESSAGE-----\nabc\n-----END PGP MESSAGE-----\nafter";
        let (s, e) = block(
            t,
            "-----BEGIN PGP MESSAGE-----",
            "-----END PGP MESSAGE-----",
        )
        .unwrap();
        assert_eq!(&t[..s], "before\n");
        assert_eq!(&t[e..], "\nafter");
    }
}
