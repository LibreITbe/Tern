//! S/MIME in the app: own certificates (private keys only in the OS keyring),
//! correspondents' certificates (SQLite, collected from their signed mail or
//! imported), reading signed / encrypted mail, and sending signed and/or
//! encrypted mail. The same rules as OpenPGP (see `pgp.rs`): decrypted mail
//! only in memory (shared with OpenPGP's), pseudo blob ids for its parts, never
//! in SQLite; nothing secret logged.
//!
//! Trust: a signer's certificate is "trusted" when it chains to one of the
//! computer's root certificates (Linux/Windows: the system store; Android:
//! /system/etc/security/cacerts) for email protection, and is valid now.

use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};

use serde::Serialize;
use tauri::State;
use tern_core::{AccountKey, Draft, FullEmail, PgpProblem, PgpSignature, PgpView, Secret};
use tern_jmap::{Hold, OutgoingMessage};
use tern_pgp::mime;
use tern_smime::{Certificate, Identity, SmimeError, Trust};
use tern_store::{SmimeCertRow, SmimeOwnRow};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};
use crate::pgp::{Opened, now};

/// Characters per keyring entry (Windows' Credential Manager holds ~2.5 KB).
const CHUNK: usize = 1000;
const PREFIX: &str = "tern-smime1:";
/// A .p12 file larger than this isn't a personal certificate.
const MAX_P12: usize = 256 * 1024;

type CmdResult<T> = Result<T, CommandError>;

fn err(kind: ErrorKind, m: impl Into<String>) -> CommandError {
    CommandError::new(kind, m.into())
}

fn smime_err(e: SmimeError) -> CommandError {
    match e {
        SmimeError::BadPassword => err(ErrorKind::InvalidInput, "wrong password"),
        other => err(ErrorKind::InvalidInput, other.to_string()),
    }
}

/// Parsed own identities: (account, fingerprint).
static IDENTITIES: LazyLock<Mutex<HashMap<(String, String), Identity>>> =
    LazyLock::new(Default::default);

fn identities() -> std::sync::MutexGuard<'static, HashMap<(String, String), Identity>> {
    IDENTITIES.lock().unwrap_or_else(|p| p.into_inner())
}

async fn key_of(svc: &AccountService, account: &str) -> CmdResult<String> {
    Ok(svc.require(account).await?.key.as_str().to_owned())
}

// --- trust anchors -------------------------------------------------------

/// The computer's root certificates (DER), read once.
static ROOTS: LazyLock<Vec<Vec<u8>>> = LazyLock::new(load_roots);

#[cfg(not(target_os = "android"))]
fn load_roots() -> Vec<Vec<u8>> {
    rustls_native_certs::load_native_certs()
        .certs
        .into_iter()
        .map(|c| c.as_ref().to_vec())
        .collect()
}

#[cfg(target_os = "android")]
fn load_roots() -> Vec<Vec<u8>> {
    // The system store: one PEM file per root.
    let mut out = Vec::new();
    if let Ok(dir) = std::fs::read_dir("/system/etc/security/cacerts") {
        for entry in dir.flatten() {
            if let Ok(data) = std::fs::read(entry.path())
                && let Ok(certs) = tern_smime::parse_certificates(&data)
            {
                out.extend(certs.into_iter().map(|c| c.der().to_vec()));
            }
        }
    }
    out
}

fn trust_of(signer: &Certificate, others: &[Certificate]) -> Trust {
    tern_smime::check_chain(signer, others, &ROOTS, now())
}

fn trust_word(t: &Trust) -> &'static str {
    match t {
        Trust::Trusted => "trusted",
        Trust::Expired => "expired",
        Trust::Unknown(_) => "unknown",
    }
}

// --- keyring ---------------------------------------------------------------

async fn store_key(svc: &AccountService, account: &str, id: &Identity) -> CmdResult<()> {
    let pkcs8 = id.key_pkcs8().map_err(smime_err)?;
    let b64 = Secret::new(tern_smime::to_base64(&pkcs8));
    let chunks: Vec<String> = b64
        .expose()
        .as_bytes()
        .chunks(CHUNK)
        .map(|c| String::from_utf8_lossy(c).into_owned())
        .collect();
    let (secrets, account, fp) = (
        svc.secrets().clone(),
        account.to_owned(),
        id.certificate.fingerprint(),
    );
    tokio::task::spawn_blocking(move || {
        let n = chunks.len();
        for (i, c) in chunks.into_iter().enumerate() {
            let value = if i == 0 {
                format!("{PREFIX}{n}:{c}")
            } else {
                c
            };
            secrets.set(
                &AccountKey::smime_secret(&account, &fp, i),
                &Secret::new(value),
            )?;
        }
        Ok::<_, tern_auth::AuthError>(())
    })
    .await??;
    Ok(())
}

async fn load_key(
    svc: &AccountService,
    account: &str,
    row: &SmimeOwnRow,
) -> CmdResult<Option<Identity>> {
    let k = (account.to_owned(), row.fingerprint.clone());
    if let Some(id) = identities().get(&k) {
        return Ok(Some(id.clone()));
    }
    let (secrets, a, fp) = (svc.secrets().clone(), k.0.clone(), k.1.clone());
    let stored = tokio::task::spawn_blocking(move || {
        let Some(first) = secrets.get(&AccountKey::smime_secret(&a, &fp, 0))? else {
            return Ok(None);
        };
        let Some((n, chunk)) = first
            .expose()
            .strip_prefix(PREFIX)
            .and_then(|r| r.split_once(':'))
        else {
            return Ok(None);
        };
        let n: usize = n.parse().unwrap_or(1);
        let mut all = chunk.to_owned();
        for i in 1..n {
            match secrets.get(&AccountKey::smime_secret(&a, &fp, i))? {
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
    let pkcs8 = tern_smime::from_base64(stored.expose())
        .map_err(|e| err(ErrorKind::Keyring, e.to_string()))?;
    let id = Identity::from_parts(&row.cert, &row.chain, &pkcs8).map_err(smime_err)?;
    identities().insert(k, id.clone());
    Ok(Some(id))
}

async fn delete_key(svc: &AccountService, account: &str, fingerprint: &str) -> CmdResult<()> {
    identities().remove(&(account.to_owned(), fingerprint.to_owned()));
    let (secrets, a, fp) = (
        svc.secrets().clone(),
        account.to_owned(),
        fingerprint.to_owned(),
    );
    tokio::task::spawn_blocking(move || {
        let first = secrets.get(&AccountKey::smime_secret(&a, &fp, 0))?;
        let n = first
            .as_ref()
            .and_then(|f| f.expose().strip_prefix(PREFIX)?.split_once(':'))
            .and_then(|(n, _)| n.parse::<usize>().ok())
            .unwrap_or(1);
        for i in (0..n).rev() {
            secrets.delete(&AccountKey::smime_secret(&a, &fp, i))?;
        }
        Ok::<_, tern_auth::AuthError>(())
    })
    .await??;
    Ok(())
}

// --- views ------------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CertView {
    pub fingerprint: String,
    pub emails: Vec<String>,
    pub subject: String,
    pub issuer: String,
    /// Unix seconds.
    pub not_after: i64,
    /// "trusted", "expired" or "unknown".
    pub trust: String,
    /// Correspondents' certificates: "mail" or "import".
    pub source: Option<String>,
}

fn view_of(cert: &Certificate, chain: &[Certificate], source: Option<String>) -> CertView {
    CertView {
        fingerprint: cert.fingerprint(),
        emails: cert.emails(),
        subject: cert.subject_name(),
        issuer: cert.issuer_name(),
        not_after: cert.validity().1,
        trust: trust_word(&trust_of(cert, chain)).into(),
        source,
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Overview {
    pub own: Vec<CertView>,
    pub contacts: Vec<CertView>,
}

async fn own_rows(svc: &AccountService, account: &str) -> CmdResult<Vec<SmimeOwnRow>> {
    let k = key_of(svc, account).await?;
    Ok(with_db(svc.db(), move |s| s.smime_own(&k)).await?)
}

fn chain_of(row: &SmimeOwnRow) -> Vec<Certificate> {
    row.chain
        .iter()
        .filter_map(|c| Certificate::from_der(c).ok())
        .collect()
}

/// The account's certificate for sending as `email` (valid now), if any.
async fn own_for(
    svc: &AccountService,
    account: &str,
    email: &str,
) -> CmdResult<Option<SmimeOwnRow>> {
    let email = email.to_lowercase();
    let now = now();
    Ok(own_rows(svc, account)
        .await?
        .into_iter()
        .filter(|r| r.emails.contains(&email) && r.not_after > now)
        .max_by_key(|r| r.not_after))
}

/// Certificates to encrypt to, by address: correspondents' (valid now) and our
/// own (any account: writing to yourself, or between your accounts).
async fn encryption_certs(svc: &AccountService) -> CmdResult<HashMap<String, Certificate>> {
    let now = now();
    let (people, own) = with_db(svc.db(), |s| {
        let mut own = Vec::new();
        for a in s.accounts()? {
            own.extend(s.smime_own(a.key.as_str())?);
        }
        Ok((s.smime_certs()?, own))
    })
    .await?;
    let mut out = HashMap::new();
    for r in people.iter().filter(|r| r.not_after > now) {
        if let Ok(c) = Certificate::from_der(&r.cert) {
            out.insert(r.email.clone(), c);
        }
    }
    for r in own.iter().filter(|r| r.not_after > now) {
        if let Ok(c) = Certificate::from_der(&r.cert) {
            for e in &r.emails {
                out.insert(e.clone(), c.clone());
            }
        }
    }
    Ok(out)
}

// --- commands ----------------------------------------------------------------

#[tauri::command]
pub async fn smime_overview(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Overview> {
    let own = own_rows(&svc, &account).await?;
    let contacts = with_db(svc.db(), |s| s.smime_certs()).await?;
    Ok(Overview {
        own: own
            .iter()
            .filter_map(|r| {
                let c = Certificate::from_der(&r.cert).ok()?;
                Some(view_of(&c, &chain_of(r), None))
            })
            .collect(),
        contacts: contacts
            .iter()
            .filter_map(|r: &SmimeCertRow| {
                let c = Certificate::from_der(&r.cert).ok()?;
                let mut v = view_of(&c, &[], Some(r.source.clone()));
                v.emails = vec![r.email.clone()];
                Some(v)
            })
            .collect(),
    })
}

/// Import an own certificate with its key from a .p12 / .pfx file.
#[tauri::command]
pub async fn smime_import_identity(
    svc: State<'_, AccountService>,
    account: String,
    data: Vec<u8>,
    password: String,
) -> CmdResult<CertView> {
    let view = import_identity(&svc, &account, data, Secret::new(password)).await?;
    // Messages that couldn't be opened before may open now.
    crate::pgp::forget_opened();
    Ok(view)
}

async fn import_identity(
    svc: &AccountService,
    account: &str,
    data: Vec<u8>,
    password: Secret,
) -> CmdResult<CertView> {
    if data.len() > MAX_P12 {
        return Err(err(ErrorKind::InvalidInput, "not a certificate file"));
    }
    let id = tokio::task::spawn_blocking(move || tern_smime::import_p12(&data, password.expose()))
        .await
        .map_err(|e| err(ErrorKind::Internal, e.to_string()))?
        .map_err(smime_err)?;
    let cert = &id.certificate;
    if cert.emails().is_empty() {
        return Err(err(
            ErrorKind::InvalidInput,
            "this certificate isn't for an email address",
        ));
    }
    if !cert.for_email() {
        return Err(err(
            ErrorKind::InvalidInput,
            "this certificate isn't meant for email",
        ));
    }
    store_key(svc, account, &id).await?;
    let row = SmimeOwnRow {
        fingerprint: cert.fingerprint(),
        emails: cert.emails(),
        cert: cert.der().to_vec(),
        chain: id.chain.iter().map(|c| c.der().to_vec()).collect(),
        not_after: cert.validity().1,
        created_at: now(),
    };
    let k = key_of(svc, account).await?;
    let r = row.clone();
    with_db(svc.db(), move |s| s.put_smime_own(&k, &r)).await?;
    identities().insert((account.to_owned(), row.fingerprint.clone()), id.clone());
    Ok(view_of(cert, &id.chain, None))
}

#[tauri::command]
pub async fn smime_delete_own(
    svc: State<'_, AccountService>,
    account: String,
    fingerprint: String,
) -> CmdResult<()> {
    delete_key(&svc, &account, &fingerprint).await?;
    let k = key_of(&svc, &account).await?;
    with_db(svc.db(), move |s| s.delete_smime_own(&k, &fingerprint)).await?;
    crate::pgp::forget_opened();
    Ok(())
}

/// Import someone's certificate (.cer / .crt / .pem): kept for each address in it.
#[tauri::command]
pub async fn smime_import_cert(
    svc: State<'_, AccountService>,
    data: Vec<u8>,
) -> CmdResult<Vec<CertView>> {
    let certs = tern_smime::parse_certificates(&data).map_err(smime_err)?;
    let mut out = Vec::new();
    for c in certs
        .iter()
        .filter(|c| !c.is_ca() && !c.emails().is_empty())
    {
        for email in c.emails() {
            let (fp, der, until, now) = (c.fingerprint(), c.der().to_vec(), c.validity().1, now());
            with_db(svc.db(), move |s| {
                s.offer_smime_cert(&email, &fp, &der, until, "import", now)
            })
            .await?;
        }
        out.push(view_of(c, &certs, Some("import".into())));
    }
    if out.is_empty() {
        return Err(err(
            ErrorKind::InvalidInput,
            "no email certificate in this file",
        ));
    }
    Ok(out)
}

#[tauri::command]
pub async fn smime_delete_cert(svc: State<'_, AccountService>, email: String) -> CmdResult<()> {
    with_db(svc.db(), move |s| s.delete_smime_cert(&email)).await?;
    Ok(())
}

/// What the composer's S/MIME choice needs.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    /// The sender has a valid certificate (signing possible).
    pub own: Option<String>,
    /// Recipients without a valid certificate (encrypting needs every one).
    pub missing: Vec<String>,
}

#[tauri::command]
pub async fn smime_status(
    svc: State<'_, AccountService>,
    account: String,
    from: String,
    recipients: Vec<String>,
) -> CmdResult<Status> {
    status(&svc, &account, &from, &recipients).await
}

async fn status(
    svc: &AccountService,
    account: &str,
    from: &str,
    recipients: &[String],
) -> CmdResult<Status> {
    let own = own_for(svc, account, from).await?;
    let certs = encryption_certs(svc).await?;
    let missing = recipients
        .iter()
        .map(|r| r.trim().to_lowercase())
        .filter(|r| !certs.contains_key(r))
        .collect();
    Ok(Status {
        own: own.map(|o| o.fingerprint),
        missing,
    })
}

// --- reading -----------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq)]
enum Kind {
    Signed,
    Enveloped,
}

fn classify(e: &FullEmail) -> Option<Kind> {
    let mut kind = None;
    for (a, _) in &e.attachments {
        match tern_smime::mime::kind(&a.mime_type, None, a.name.as_deref()) {
            Some(tern_smime::mime::Kind::Signature) => kind = kind.or(Some(Kind::Signed)),
            Some(_) => return Some(Kind::Enveloped),
            None => {}
        }
    }
    kind
}

/// The signer of a checked signature, as the reader shows it; also keeps the
/// sender's certificate (good signature, their address, sender check not failed).
async fn signature_view(
    svc: &AccountService,
    email: &FullEmail,
    v: &tern_smime::Verified,
    from: &str,
) -> PgpSignature {
    let Some(signer) = &v.signer else {
        return PgpSignature {
            state: "unknownKey".into(),
            fingerprint: None,
            signer: None,
            verified: false,
            matches_sender: false,
            issuer: None,
            trust: None,
        };
    };
    let emails = signer.emails();
    let matches_sender = emails.iter().any(|e| e == from);
    let trust = trust_of(signer, &v.certificates);
    let forged = email
        .sender_check
        .as_ref()
        .is_some_and(|c| c.verdict == tern_core::SenderVerdict::Failed);
    if v.good && matches_sender && !forged && signer.for_email() && signer.usage().1 {
        let (f, fp, der, until, now) = (
            from.to_owned(),
            signer.fingerprint(),
            signer.der().to_vec(),
            signer.validity().1,
            now(),
        );
        let _ = with_db(svc.db(), move |s| {
            s.offer_smime_cert(&f, &fp, &der, until, "mail", now)
        })
        .await;
    }
    PgpSignature {
        state: if v.good { "good" } else { "bad" }.into(),
        fingerprint: Some(signer.fingerprint()),
        signer: emails
            .first()
            .cloned()
            .or_else(|| Some(signer.subject_name())),
        verified: v.good && matches_sender && trust == Trust::Trusted,
        matches_sender,
        issuer: Some(signer.issuer_name()).filter(|s| !s.is_empty()),
        trust: Some(trust_word(&trust).into()),
    }
}

/// Unwrap what a decrypted (or opaque signed) entity holds: signatures inside
/// are checked; returns the entity to show.
async fn unwrap_signed(
    svc: &AccountService,
    email: &FullEmail,
    data: Vec<u8>,
    from: &str,
    view: &mut PgpView,
) -> Vec<u8> {
    let mut data = data;
    for _ in 0..3 {
        let top = mime::Entity::parse(&data);
        let ct = top.content_type();
        let kind = tern_smime::mime::kind(&ct.value, ct.param("smime-type"), ct.param("name"));
        if ct.value == "multipart/signed" {
            let children = top.children();
            if let [signed, sig, ..] = children.as_slice()
                && tern_smime::mime::kind(
                    &sig.content_type().value,
                    None,
                    sig.file_name().as_deref(),
                ) == Some(tern_smime::mime::Kind::Signature)
            {
                let (content, signature) = (mime::crlf(signed.raw), sig.decoded());
                if let Ok(v) = tern_smime::verify(&signature, Some(&content)) {
                    view.signature = Some(signature_view(svc, email, &v, from).await);
                }
                return signed.raw.to_vec();
            }
            return data;
        }
        if kind == Some(tern_smime::mime::Kind::OpaqueSigned) {
            match tern_smime::verify(&top.decoded(), None) {
                Ok(v) => {
                    view.signature = Some(signature_view(svc, email, &v, from).await);
                    match v.content {
                        Some(c) => data = c,
                        None => return data,
                    }
                }
                Err(_) => return data,
            }
            continue;
        }
        return data;
    }
    data
}

fn without_smime_parts(email: &mut FullEmail) {
    email
        .attachments
        .retain(|(a, _)| tern_smime::mime::kind(&a.mime_type, None, a.name.as_deref()).is_none());
}

fn shown(email: FullEmail, view: PgpView, data: Option<&[u8]>) -> Opened {
    let mut blobs = HashMap::new();
    let (email, size) = match data {
        Some(d) => {
            let content = mime::read_content(d);
            let e = crate::pgp::from_content(email, &content, &mut blobs);
            let size = blobs.values().map(|(_, b)| b.len()).sum::<usize>() + d.len();
            (e, size)
        }
        None => {
            let mut e = email;
            without_smime_parts(&mut e);
            (e, 0)
        }
    };
    Opened {
        email,
        view,
        blobs,
        size,
    }
}

/// The email is S/MIME signed or encrypted.
pub fn applies(email: &FullEmail) -> bool {
    classify(email).is_some()
}

/// Check / decrypt an S/MIME email for the reader (see [`applies`]).
pub async fn open(
    svc: &AccountService,
    account: &str,
    key: &str,
    email: FullEmail,
) -> (FullEmail, Option<PgpView>) {
    let Some(kind) = classify(&email) else {
        return (email, None);
    };
    if let Some(cached) = crate::pgp::opened(account, &email.id) {
        return cached;
    }
    let from = email
        .from
        .first()
        .map(|a| a.email.to_lowercase())
        .unwrap_or_default();
    let raw = match &email.blob_id {
        Some(blob) => crate::mail::cached_blob(svc, account, key, blob, "message/rfc822").await,
        None => None,
    };
    let mut view = PgpView {
        smime: true,
        encrypted: kind == Kind::Enveloped,
        ..Default::default()
    };
    let Some(raw) = raw else {
        view.problem = Some(PgpProblem::Failed {
            message: "the message can't be checked offline".into(),
        });
        let opened = shown(email, view, None);
        return (opened.email, Some(opened.view));
    };
    let opened = match kind {
        Kind::Signed => {
            // Checks the signature; the server's parts already show the message
            // (only the signature part is left out).
            unwrap_signed(svc, &email, raw.clone(), &from, &mut view).await;
            shown(email, view, None)
        }
        Kind::Enveloped => open_enveloped(svc, account, email, &raw, &from, view).await,
    };
    let result = (opened.email.clone(), Some(opened.view.clone()));
    crate::pgp::remember_opened(account, opened);
    result
}

async fn open_enveloped(
    svc: &AccountService,
    account: &str,
    email: FullEmail,
    raw: &[u8],
    from: &str,
    mut view: PgpView,
) -> Opened {
    // The enveloped data: the whole message's body, else its .p7m part.
    let top = mime::Entity::parse(raw);
    let ct = top.content_type();
    let mut payload = None;
    if tern_smime::mime::kind(&ct.value, ct.param("smime-type"), ct.param("name")).is_some() {
        payload = Some(top.decoded());
    } else {
        for c in top.children() {
            let cct = c.content_type();
            if tern_smime::mime::kind(
                &cct.value,
                cct.param("smime-type"),
                c.file_name().as_deref(),
            ) == Some(tern_smime::mime::Kind::Enveloped)
            {
                payload = Some(c.decoded());
                break;
            }
        }
    }
    let Some(payload) = payload else {
        view.problem = Some(PgpProblem::Failed {
            message: "the encrypted part is missing".into(),
        });
        return shown(email, view, None);
    };
    // Opaque signed (not encrypted) messages come here too.
    let top_kind = tern_smime::mime::kind(&ct.value, ct.param("smime-type"), ct.param("name"));
    if top_kind == Some(tern_smime::mime::Kind::OpaqueSigned) {
        view.encrypted = false;
        let data = unwrap_signed(svc, &email, raw.to_vec(), from, &mut view).await;
        return shown(email, view, Some(&data));
    }
    let rows = match own_rows(svc, account).await {
        Ok(r) => r,
        Err(e) => {
            view.problem = Some(PgpProblem::Failed { message: e.message });
            return shown(email, view, None);
        }
    };
    let mut ids = Vec::new();
    for r in &rows {
        if let Ok(Some(id)) = load_key(svc, account, r).await {
            ids.push(id);
        }
    }
    let result = tokio::task::spawn_blocking(move || {
        let mut last = SmimeError::NoKey;
        for id in &ids {
            match tern_smime::decrypt(&payload, id) {
                Ok(d) => return Ok(d),
                Err(SmimeError::NoKey) => {}
                Err(e) => last = e,
            }
        }
        Err(last)
    })
    .await;
    let decrypted = match result {
        Ok(Ok(d)) => d,
        Ok(Err(SmimeError::NoKey)) => {
            view.problem = Some(PgpProblem::NoKey);
            return shown(email, view, None);
        }
        Ok(Err(e)) => {
            view.problem = Some(PgpProblem::Failed {
                message: e.to_string(),
            });
            return shown(email, view, None);
        }
        Err(e) => {
            view.problem = Some(PgpProblem::Failed {
                message: e.to_string(),
            });
            return shown(email, view, None);
        }
    };
    view.decrypted = true;
    let data = unwrap_signed(svc, &email, decrypted, from, &mut view).await;
    shown(email, view, Some(&data))
}

// --- sending -------------------------------------------------------------------

/// Send a draft signed and/or encrypted with S/MIME (built here, sent with
/// `Email/import` + `EmailSubmission/set`).
pub async fn send(
    svc: &AccountService,
    account: &str,
    draft: &Draft,
    hold: Hold,
) -> Result<tern_jmap::Submitted, CommandError> {
    let engine = svc.engine_or_offline(account)?;
    let k = key_of(svc, account).await?;
    let ids = with_db(svc.db(), move |s| s.identities(&k)).await?;
    let identity = ids
        .iter()
        .find(|i| Some(&i.id) == draft.identity_id.as_ref())
        .or_else(|| ids.first())
        .ok_or_else(|| err(ErrorKind::Rejected, "no sending identity"))?;
    let row = own_for(svc, account, &identity.email)
        .await?
        .ok_or_else(|| {
            err(
                ErrorKind::InvalidInput,
                format!("no S/MIME certificate for this address: {}", identity.email),
            )
        })?;
    let own = load_key(svc, account, &row).await?.ok_or_else(|| {
        err(
            ErrorKind::InvalidInput,
            "your certificate's key is no longer on this computer",
        )
    })?;
    let mut recipients: Vec<Certificate> = Vec::new();
    if draft.pgp_encrypt {
        let certs = encryption_certs(svc).await?;
        let mut missing = Vec::new();
        for a in draft.to.iter().chain(&draft.cc).chain(&draft.bcc) {
            let e = a.email.trim().to_lowercase();
            match certs.get(&e) {
                Some(c) if !recipients.contains(c) => recipients.push(c.clone()),
                Some(_) => {}
                None => missing.push(e),
            }
        }
        if !missing.is_empty() {
            return Err(err(
                ErrorKind::InvalidInput,
                format!("no certificate to encrypt to: {}", missing.join(", ")),
            ));
        }
        if !recipients.contains(&own.certificate) {
            recipients.push(own.certificate.clone()); // our own copy in Sent
        }
    }
    let (sign, encrypt) = (draft.pgp_sign, draft.pgp_encrypt);
    let sent = engine
        .send_draft_built(&draft.id, hold, move |_draft, identity, msg| {
            build_message(msg, identity, &own, sign, encrypt, &recipients)
        })
        .await?;
    crate::pgp::remember_sent(account, &sent.email_id, draft);
    Ok(sent)
}

fn build_message(
    msg: &OutgoingMessage,
    identity: &tern_core::Identity,
    own: &Identity,
    sign: bool,
    encrypt: bool,
    recipients: &[Certificate],
) -> Result<Vec<u8>, String> {
    let domain = identity
        .email
        .rsplit_once('@')
        .map(|(_, d)| d)
        .unwrap_or("tern.invalid");
    let message_id = format!(
        "{:016x}{:016x}@{domain}",
        crate::pgp::rand_u64(),
        now() as u64
    );
    let mut extra = Vec::new();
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
    let inline = crate::pgp::leaves(&msg.inline);
    let attachments = crate::pgp::leaves(&msg.attachments);
    if inline.len() != msg.inline.len() || attachments.len() != msg.attachments.len() {
        return Err("an attachment isn't available".into());
    }
    let mut entity = mime::content_entity(&msg.text, &msg.html, &inline, &attachments, None);
    if sign || encrypt {
        // Encrypted mail is always signed too (the reader sees who sent it).
        let sig = tern_smime::sign(&entity, own).map_err(|e| e.to_string())?;
        entity = tern_smime::mime::signed_entity(&entity, &sig);
    }
    if encrypt {
        let to: Vec<&Certificate> = recipients.iter().collect();
        let enveloped = tern_smime::encrypt(&entity, &to).map_err(|e| e.to_string())?;
        entity = tern_smime::mime::encrypted_entity(&enveloped);
    }
    Ok(mime::message(&env, &entity))
}

#[cfg(test)]
mod flow_tests;
