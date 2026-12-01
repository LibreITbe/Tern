//! PDF attachments viewed in Tern (pdf.js, `ui/pdf.html` + `ui/src/pdfviewer.ts`).
//!
//! A PDF is untrusted content and pdf.js runs JavaScript, so the viewer lives in a
//! window of its own (labels `pdf-…`) whose page is **not an app page**: the page,
//! its scripts and the PDF all come from the `tern-pdf` URI scheme. Tauri checks
//! every command from a non-app origin against the capabilities, and none matches
//! these windows, so the viewer can call no command at all. (An app-origin page
//! would be allowed every app command: Tern has no app ACL manifest.) The page
//! and scripts are the built `pdf.html` (from the embedded frontend; in dev from
//! the Vite server); the PDF goes only to its own window, only while it is open.
//! The page gets a strict CSP (`'self'` only). Bytes stay in memory.
//!
//! Filling in and signing: the viewer fills form fields and adds typed text and
//! a drawn signature as standard PDF annotations (pdf.js writes them with
//! `saveDocument`). The result comes back as `POST /save/<n>?action=save|reply`,
//! accepted only from window `pdf-<n>` and only for a PDF: Rust then asks where
//! to save it, or starts a reply to the message it came from with the signed
//! copy attached (event `tern-open-draft` to the main window). Still no commands.

use std::collections::HashMap;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use tauri::http::{Request, Response, StatusCode, header};
use tauri::{AppHandle, Manager, Runtime, UriSchemeContext, Url, WebviewUrl};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

pub const SCHEME: &str = "tern-pdf";
const PREFIX: &str = "pdf-";
/// Larger PDFs are saved instead.
const MAX_PDF: u64 = 50 * 1024 * 1024;

/// PDFs of the open viewer windows, by window number.
#[derive(Default)]
pub struct PdfDocs {
    next: AtomicU64,
    docs: Mutex<HashMap<String, Vec<u8>>>,
    meta: Mutex<HashMap<String, DocMeta>>,
}

/// Where a viewed PDF came from (for saving and replying with a signed copy).
#[derive(Debug, Clone)]
struct DocMeta {
    account: String,
    name: String,
    /// "Fill in my details": the user's own name, address and company.
    me: Me,
    /// The message it's attached to (None: no reply possible).
    email: Option<(String, String)>,
}

/// `%PDF-` within the first bytes (some files start with a little junk).
pub fn looks_like_pdf(bytes: &[u8]) -> bool {
    bytes.len() > 8
        && bytes[..bytes.len().min(1024)]
            .windows(5)
            .any(|w| w == b"%PDF-")
}

/// The viewer's own CSP: nothing but its origin (no eval, no network).
const VIEWER_CSP: &str = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; \
     img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self'; worker-src 'self' blob:; \
     object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

/// The viewer page URL (custom schemes are `http://<scheme>.localhost` on Windows).
fn page_url(fragment: &str) -> Url {
    let s = if cfg!(windows) {
        format!("http://{SCHEME}.localhost/pdf.html#{fragment}")
    } else {
        format!("{SCHEME}://localhost/pdf.html#{fragment}")
    };
    Url::parse(&s).expect("valid viewer URL")
}

fn is_viewer_page(url: &Url) -> bool {
    let page = page_url("");
    url.scheme() == page.scheme() && url.host_str() == page.host_str() && url.path() == "/pdf.html"
}

fn respond(status: StatusCode, mime: &str, body: Vec<u8>, csp: bool) -> Response<Vec<u8>> {
    let mut b = Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, mime)
        .header("X-Content-Type-Options", "nosniff");
    if csp {
        b = b.header("Content-Security-Policy", VIEWER_CSP);
    }
    b.body(body).unwrap_or_else(|_| Response::new(Vec::new()))
}

/// A file of the built frontend (`pdf.html`, `assets/…`): embedded in release
/// builds; fetched from the Vite dev server while developing.
async fn static_file<R: Runtime>(
    app: &AppHandle<R>,
    path: &str,
    full: &str,
) -> Option<(Vec<u8>, String)> {
    // While developing, the Vite server has the current files (the embedded build
    // may be old, and it answers unknown paths with index.html).
    #[cfg(debug_assertions)]
    if let Some(dev) = app.config().build.dev_url.clone() {
        let url = dev.join(full.trim_start_matches('/')).ok()?;
        if let Ok(r) = reqwest::get(url).await
            && r.status().is_success()
        {
            let mime = r
                .headers()
                .get(header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .unwrap_or("application/octet-stream")
                .to_owned();
            return Some((r.bytes().await.ok()?.to_vec(), mime));
        }
    }
    #[cfg(not(debug_assertions))]
    let _ = full;
    // Only the viewer's own files (the resolver answers anything else with the app's
    // index.html, which has no business in this window).
    if path != "/pdf.html" && !path.starts_with("/assets/") {
        return None;
    }
    let asset = app.asset_resolver().get(path.to_owned())?;
    Some((asset.bytes().to_vec(), asset.mime_type().to_owned()))
}

/// Serves the viewer to `pdf-…` windows: `/pdf.html` and its scripts to any of
/// them, `/doc/<n>` (the PDF) only to `pdf-<n>`.
pub fn protocol<R: Runtime>(
    ctx: UriSchemeContext<'_, R>,
    request: Request<Vec<u8>>,
    responder: tauri::UriSchemeResponder,
) {
    let label = ctx.webview_label().to_owned();
    let app = ctx.app_handle().clone();
    let path = request.uri().path().to_owned();
    // Vite (dev) needs the query too (`?url`, `?v=…`); release files have none.
    let full = request
        .uri()
        .path_and_query()
        .map_or_else(|| path.clone(), |p| p.as_str().to_owned());
    tauri::async_runtime::spawn(async move {
        let not_found = || respond(StatusCode::NOT_FOUND, "text/plain", Vec::new(), false);
        let Some(own) = label.strip_prefix(PREFIX) else {
            return responder.respond(not_found());
        };
        if let Some(n) = path.strip_prefix("/save/") {
            let ok = n == own && request.method() == tauri::http::Method::POST;
            let query = request.uri().query().unwrap_or_default().to_owned();
            let reply = query.split('&').any(|p| p == "action=reply");
            let lock = query.split('&').any(|p| p == "lock=1");
            #[cfg_attr(mobile, allow(unused_mut))]
            let mut body = request.body().clone();
            let answer = |done: bool, locked: bool| {
                respond(
                    StatusCode::OK,
                    "application/json",
                    format!("{{\"ok\":{done},\"locked\":{locked}}}").into_bytes(),
                    false,
                )
            };
            if !ok || body.len() as u64 > MAX_PDF || !looks_like_pdf(&body) {
                return responder.respond(answer(false, false));
            }
            // Locking = flattening (fields and signatures become part of the
            // pages), in the helper process; if it can't, the copy stays editable.
            #[cfg_attr(mobile, allow(unused_mut))]
            let mut locked = false;
            #[cfg(desktop)]
            if lock {
                let input = body.clone();
                if let Ok(Some(flat)) = tokio::task::spawn_blocking(move || {
                    crate::attach_index::flatten_via_helper(input)
                })
                .await
                {
                    body = flat;
                    locked = true;
                }
            }
            #[cfg(mobile)]
            let _ = lock;
            let done = if reply {
                reply_with(&app, n, body).await
            } else {
                save_copy(&app, &label, n, body).await
            };
            responder.respond(answer(done, locked));
            // The reply opens in the main window: this window has done its job.
            if done
                && reply
                && let Some(window) = app.get_webview_window(&label)
            {
                let _ = window.close();
            }
            return;
        }
        if let Some(n) = path.strip_prefix("/me/") {
            let me = (n == own).then(|| meta_of(&app, n)).flatten().map(|m| m.me);
            return responder.respond(match me.and_then(|m| serde_json::to_vec(&m).ok()) {
                Some(json) => respond(StatusCode::OK, "application/json", json, false),
                None => not_found(),
            });
        }
        if let Some(n) = path.strip_prefix("/doc/") {
            let doc = (n == own)
                .then(|| app.state::<PdfDocs>().docs.lock().ok()?.get(n).cloned())
                .flatten();
            return responder.respond(match doc {
                Some(bytes) => respond(StatusCode::OK, "application/pdf", bytes, false),
                None => not_found(),
            });
        }
        let response = match static_file(&app, &path, &full).await {
            Some((bytes, mime)) => {
                let page = mime.starts_with("text/html");
                respond(StatusCode::OK, &mime, bytes, page)
            }
            None => not_found(),
        };
        responder.respond(response);
    });
}

fn meta_of<R: Runtime>(app: &AppHandle<R>, n: &str) -> Option<DocMeta> {
    app.state::<PdfDocs>().meta.lock().ok()?.get(n).cloned()
}

/// "contract.pdf" → "contract (signed).pdf".
fn signed_name(name: &str) -> String {
    let stem = name
        .strip_suffix(".pdf")
        .or_else(|| name.strip_suffix(".PDF"))
        .unwrap_or(name);
    format!("{stem} (signed).pdf")
}

/// Ask where to save the filled-in copy (parented to the viewer window).
async fn save_copy<R: Runtime>(app: &AppHandle<R>, label: &str, n: &str, bytes: Vec<u8>) -> bool {
    use tauri_plugin_dialog::DialogExt;
    let Some(meta) = meta_of(app, n) else {
        return false;
    };
    let file_name = crate::mail::safe_file_name(Some(&signed_name(&meta.name)));
    let dialog_app = app.clone();
    let parent = app.get_webview_window(label);
    let Ok(Some(target)) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file().set_file_name(file_name);
        let path = dialog_app.path();
        if let Ok(dir) = path.download_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        crate::windows::parented(dialog, parent).blocking_save_file()
    })
    .await
    else {
        return false;
    };
    let Some(path) = crate::picked::Picked::from_dialog(target) else {
        return false;
    };
    tokio::task::spawn_blocking(move || path.write(bytes))
        .await
        .is_ok_and(|r| r.is_ok())
}

/// A reply to the message the PDF came from, with the signed copy attached;
/// the main window opens it.
async fn reply_with<R: Runtime>(app: &AppHandle<R>, n: &str, bytes: Vec<u8>) -> bool {
    use tauri::Emitter;
    let Some(meta) = meta_of(app, n) else {
        return false;
    };
    let Some((email_id, thread_id)) = meta.email.clone() else {
        return false;
    };
    let svc = app.state::<AccountService>();
    let Ok(mut nd) = crate::compose::new_draft(
        &svc,
        &meta.account,
        Some(tern_core::ComposeKind::Reply),
        Some(email_id),
        Some(thread_id),
    )
    .await
    else {
        return false;
    };
    let Ok(attachment) = crate::compose::add_attachment_bytes(
        &svc,
        &nd.account,
        &nd.draft.id,
        &signed_name(&meta.name),
        bytes,
    )
    .await
    else {
        return false;
    };
    nd.draft.attachments.push(attachment);
    if let Some(main) = app.get_webview_window("main") {
        let _ = main.show();
        let _ = main.set_focus();
    }
    app.emit_to("main", "tern-open-draft", &nd).is_ok()
}

/// The user, for filling in forms: the account's sending identity, completed
/// from their own contact card (any account) when there is one.
#[derive(Debug, Clone, Default, serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct Me {
    given: String,
    surname: String,
    full: String,
    email: String,
    phone: String,
    company: String,
    title: String,
}

async fn me(svc: &AccountService, account: &str) -> Me {
    let Ok(acc) = svc.require(account).await else {
        return Me::default();
    };
    let key = acc.key.as_str().to_owned();
    let login = acc.username.clone();
    let (identities, contacts) = with_db(svc.db(), move |s| {
        let ids = s.identities(&key)?;
        let mut addresses: Vec<String> = ids.iter().map(|i| i.email.to_lowercase()).collect();
        addresses.push(login.to_lowercase());
        Ok((ids, s.contacts_by_address(&addresses)?))
    })
    .await
    .unwrap_or_default();
    let identity = identities
        .iter()
        .find(|i| i.email.eq_ignore_ascii_case(&acc.username))
        .or(identities.first());
    let mut me = Me {
        email: identity.map_or_else(|| acc.username.clone(), |i| i.email.clone()),
        // A sending name that is just the address is no name.
        full: identity
            .map(|i| i.name.trim().to_owned())
            .filter(|n| !n.contains('@'))
            .unwrap_or_default(),
        ..Default::default()
    };
    if let Some((_, c)) = contacts.first() {
        me.given = c.given.trim().to_owned();
        me.surname = c.surname.trim().to_owned();
        if me.full.is_empty() {
            me.full = c.display_name.trim().to_owned();
        }
        if me.full.is_empty() {
            me.full = format!("{} {}", me.given, me.surname).trim().to_owned();
        }
        me.phone = c
            .phones
            .first()
            .map(|p| p.value.trim().to_owned())
            .unwrap_or_default();
        me.company = c.organization.trim().to_owned();
        me.title = c.title.trim().to_owned();
    }
    // Without a contact card: "Matija Terzic" → given "Matija", surname "Terzic".
    if me.given.is_empty()
        && let Some((g, s)) = me.full.split_once(' ')
    {
        me.given = g.trim().to_owned();
        me.surname = s.trim().to_owned();
    }
    me
}

async fn bytes(svc: &AccountService, account: &str, blob_id: &str) -> Option<Vec<u8>> {
    if crate::pgp::is_pseudo(blob_id) {
        return crate::pgp::memory_blob(account, blob_id).map(|(_, data)| data);
    }
    let key = svc.require(account).await.ok()?.key.as_str().to_owned();
    let b = blob_id.to_owned();
    if let Ok(Some((_, data))) = with_db(svc.db(), move |s| s.blob(&key, &b)).await {
        return Some(data);
    }
    svc.engine(account)?.server().download(blob_id).await.ok()
}

/// What the reader asks to view.
#[derive(Debug, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PdfRequest {
    account: String,
    blob_id: String,
    name: Option<String>,
    size: u64,
    /// The viewer follows the app's theme and language (it can't ask: no commands).
    dark: bool,
    lang: Option<String>,
    /// The message the PDF is attached to: "Reply with signed copy".
    #[serde(default)]
    email_id: Option<String>,
    #[serde(default)]
    thread_id: Option<String>,
}

/// Open a PDF attachment in a viewer window.
#[tauri::command]
pub async fn view_pdf(
    app: AppHandle,
    svc: tauri::State<'_, AccountService>,
    request: PdfRequest,
) -> Result<(), CommandError> {
    let PdfRequest {
        account,
        blob_id,
        name,
        size,
        dark,
        lang,
        email_id,
        thread_id,
    } = request;
    if size > MAX_PDF {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "this PDF is too large to view here: save it instead",
        ));
    }
    let data = bytes(&svc, &account, &blob_id).await.ok_or_else(|| {
        CommandError::new(
            ErrorKind::NotConnected,
            "the PDF couldn't be loaded: connect to your mail server and try again",
        )
    })?;
    if data.len() as u64 > MAX_PDF || !looks_like_pdf(&data) {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "this attachment isn't a PDF that Tern can show: save it instead",
        ));
    }
    let docs = app.state::<PdfDocs>();
    let n = (docs.next.fetch_add(1, Ordering::Relaxed) + 1).to_string();
    if let Ok(mut d) = docs.docs.lock() {
        d.insert(n.clone(), data);
    }
    let email = email_id.zip(thread_id);
    let can_reply = email.is_some();
    let name: String = name
        .unwrap_or_else(|| "PDF".into())
        .chars()
        .filter(|c| !c.is_control())
        .take(200)
        .collect();
    let mut encoder = Url::parse("tauri://localhost/").expect("static URL");
    encoder
        .query_pairs_mut()
        .append_pair("n", &n)
        .append_pair("name", &name)
        .append_pair("dark", if dark { "1" } else { "0" })
        .append_pair("reply", if can_reply { "1" } else { "0" })
        // Android's webview doesn't hand POST bodies to custom schemes: no saving there.
        .append_pair("edit", if cfg!(desktop) { "1" } else { "0" })
        .append_pair(
            "lang",
            if lang.as_deref() == Some("nl") {
                "nl"
            } else {
                "en"
            },
        );
    let me = me(&svc, &account).await;
    if let Ok(mut m) = docs.meta.lock() {
        m.insert(
            n.clone(),
            DocMeta {
                account: account.clone(),
                name: name.clone(),
                me,
                email,
            },
        );
    }
    let fragment = encoder.query().unwrap_or_default().to_owned();
    let page = page_url(&fragment);
    let label = format!("{PREFIX}{n}");
    let window = crate::windows::secure_window(&app, &label, WebviewUrl::CustomProtocol(page))
        // Only the viewer page; links in the PDF go to the system opener.
        .on_navigation(is_viewer_page)
        .title(format!("{name} – Tern"))
        .inner_size(1040.0, 1000.0)
        .min_inner_size(400.0, 300.0)
        .build()
        .map_err(|e| {
            if let Ok(mut d) = app.state::<PdfDocs>().docs.lock() {
                d.remove(&n);
            }
            CommandError::new(ErrorKind::Internal, format!("could not open a window: {e}"))
        })?;
    crate::webmenu::restrict(&window);
    let handle = app.clone();
    window.on_window_event(move |event| {
        if let tauri::WindowEvent::Destroyed = event
            && let Ok(mut d) = handle.state::<PdfDocs>().docs.lock()
        {
            d.remove(&n);
            if let Ok(mut m) = handle.state::<PdfDocs>().meta.lock() {
                m.remove(&n);
            }
        }
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_viewer_is_not_an_app_page() {
        // App pages may call every app command; this one must not be one.
        let page = page_url("n=1&name=a.pdf");
        assert!(!crate::is_app_url(&page), "{page}");
        assert!(is_viewer_page(&page));
        assert!(!is_viewer_page(
            &Url::parse("tauri://localhost/pdf.html").unwrap()
        ));
        assert!(!is_viewer_page(
            &Url::parse("https://evil.example/pdf.html").unwrap()
        ));
    }

    #[test]
    fn signed_copy_names() {
        assert_eq!(signed_name("contract.pdf"), "contract (signed).pdf");
        assert_eq!(signed_name("Form.PDF"), "Form (signed).pdf");
        assert_eq!(signed_name("scan"), "scan (signed).pdf");
    }

    #[test]
    fn recognises_pdfs() {
        assert!(looks_like_pdf(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n1 0 obj"));
        assert!(looks_like_pdf(b"\xef\xbb\xbf  %PDF-1.4 rest of the file"));
        assert!(!looks_like_pdf(b"<html><body>not a pdf</body></html>"));
        assert!(!looks_like_pdf(b"%PDF"));
    }
}
