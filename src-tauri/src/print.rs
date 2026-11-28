//! Print / save as PDF: a message or a whole conversation is turned into one
//! print document (`tern_render::print_document`: header block + the
//! reader's sanitized bodies, remote images only where already allowed, the
//! mail CSP), shown in a window of its own and handed to the system print
//! dialog (GTK on Linux, with "Print to File" = PDF; on Windows "Microsoft
//! Print to PDF").
//!
//! The document is served by the `tern-print` URI scheme (with the CSP also
//! as an HTTP header), only to print windows (labels `print-…`) and only
//! while the window is open. Print windows match no capability, so they
//! can't call any command; navigation is limited to their own document and
//! links go to the system opener like everywhere else (`secure_window`).
//! On Linux the window closes once printing has finished or was cancelled
//! (WebKit's `PrintOperation` signals); elsewhere `print()` only opens the
//! dialog, so the window stays open as a preview for the user to close.

use std::collections::HashMap;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

use serde::Deserialize;
use tauri::http::{Request, Response, StatusCode, header};
use tauri::webview::PageLoadEvent;
use tauri::{AppHandle, Manager, Runtime, UriSchemeContext, Url, WebviewUrl, WebviewWindow};
use tern_core::Address;
use tern_render::{MAIL_CSP, PrintLabels, PrintMessage};

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

pub const SCHEME: &str = "tern-print";
const PREFIX: &str = "print-";

/// Documents of the open print windows, by window number.
#[derive(Default)]
pub struct PrintDocs {
    next: AtomicU64,
    docs: Mutex<HashMap<String, String>>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Labels {
    from: String,
    to: String,
    cc: String,
    date: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrintRequest {
    account: String,
    thread_id: String,
    /// Only these messages (in conversation order); None = all of them.
    #[serde(default)]
    email_ids: Option<Vec<String>>,
    labels: Labels,
    /// Each message's date as the UI shows it (its language and format).
    #[serde(default)]
    dates: HashMap<String, String>,
}

fn addresses(list: &[Address]) -> String {
    list.iter()
        .map(
            |a| match a.name.as_deref().map(str::trim).filter(|n| !n.is_empty()) {
                Some(name) => format!("{name} <{}>", a.email),
                None => a.email.clone(),
            },
        )
        .collect::<Vec<_>>()
        .join(", ")
}

/// The URL a print window loads (custom schemes are `http://<scheme>.localhost`
/// on Windows).
fn doc_url(n: &str) -> Url {
    let s = if cfg!(windows) {
        format!("http://{SCHEME}.localhost/{n}")
    } else {
        format!("{SCHEME}://localhost/{n}")
    };
    Url::parse(&s).expect("valid print URL")
}

fn is_print_url(url: &Url, n: &str) -> bool {
    let doc = doc_url(n);
    url.scheme() == doc.scheme() && url.host_str() == doc.host_str() && url.path() == doc.path()
}

/// Serves `tern-print://localhost/<n>` to the print window `print-<n>`.
pub fn protocol<R: Runtime>(
    ctx: UriSchemeContext<'_, R>,
    request: Request<Vec<u8>>,
) -> Response<Vec<u8>> {
    let n = request.uri().path().trim_start_matches('/');
    let label = ctx.webview_label();
    let doc = (label.strip_prefix(PREFIX) == Some(n))
        .then(|| {
            ctx.app_handle()
                .state::<PrintDocs>()
                .docs
                .lock()
                .ok()?
                .get(n)
                .cloned()
        })
        .flatten();
    match doc {
        Some(html) => Response::builder()
            .header(header::CONTENT_TYPE, "text/html; charset=utf-8")
            .header("Content-Security-Policy", MAIL_CSP)
            .header("X-Content-Type-Options", "nosniff")
            .body(html.into_bytes()),
        None => Response::builder()
            .status(StatusCode::NOT_FOUND)
            .body(Vec::new()),
    }
    .unwrap_or_else(|_| Response::new(Vec::new()))
}

/// Build the print document and open it in a print window, which brings up
/// the system print dialog once the page has loaded.
#[tauri::command]
pub async fn print_messages(
    app: AppHandle,
    svc: tauri::State<'_, AccountService>,
    request: PrintRequest,
) -> Result<(), CommandError> {
    let svc: &AccountService = &svc;
    let views = crate::mail::load_thread(svc, &request.account, &request.thread_id).await?;
    let wanted: Vec<_> = views
        .into_iter()
        .filter(|v| {
            request
                .email_ids
                .as_ref()
                .is_none_or(|ids| ids.contains(&v.id))
        })
        .collect();
    if wanted.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that message is no longer available",
        ));
    }
    let messages: Vec<PrintMessage> = wanted
        .iter()
        .map(|v| PrintMessage {
            subject: v.subject.clone(),
            from: addresses(&v.from),
            to: addresses(&v.to),
            cc: addresses(&v.cc),
            date: request
                .dates
                .get(&v.id)
                .cloned()
                .unwrap_or_else(|| tern_core::format_utc(v.sent_at.unwrap_or(v.received_at))),
            document: v.body_document.clone(),
        })
        .collect();
    let l = request.labels;
    let html = tern_render::print_document(
        &PrintLabels {
            from: l.from,
            to: l.to,
            cc: l.cc,
            date: l.date,
        },
        &messages,
    );
    let subject = wanted[0].subject.trim().to_owned();
    open_window(&app, html, &subject)
}

fn open_window(app: &AppHandle, html: String, subject: &str) -> Result<(), CommandError> {
    let docs = app.state::<PrintDocs>();
    let n = (docs.next.fetch_add(1, Ordering::Relaxed) + 1).to_string();
    if let Ok(mut d) = docs.docs.lock() {
        d.insert(n.clone(), html);
    }
    let title: String = subject
        .chars()
        .filter(|c| !c.is_control())
        .take(200)
        .collect();
    let label = format!("{PREFIX}{n}");
    let printed = AtomicBool::new(false);
    let nav = n.clone();
    let window =
        crate::windows::secure_window(app, &label, WebviewUrl::CustomProtocol(doc_url(&n)))
            // Only its own document; links still go to the system opener.
            .on_navigation(move |url| is_print_url(url, &nav))
            .on_page_load(move |w, payload| {
                if payload.event() == PageLoadEvent::Finished
                    && !printed.swap(true, Ordering::SeqCst)
                {
                    print_then_close(w);
                }
            })
            .title(if title.is_empty() {
                "Tern".to_owned()
            } else {
                format!("{title} – Tern")
            })
            .inner_size(820.0, 900.0)
            .min_inner_size(400.0, 300.0)
            .build()
            .map_err(|e| {
                if let Ok(mut d) = app.state::<PrintDocs>().docs.lock() {
                    d.remove(&n);
                }
                CommandError::new(ErrorKind::Internal, format!("could not open a window: {e}"))
            })?;
    crate::webmenu::restrict(&window);
    let handle = app.clone();
    window.on_window_event(move |event| {
        if let tauri::WindowEvent::Destroyed = event
            && let Ok(mut d) = handle.state::<PrintDocs>().docs.lock()
        {
            d.remove(&n);
        }
    });
    Ok(())
}

/// Linux: WebKit's print operation, so the window can close when printing
/// is done (or the dialog was cancelled).
#[cfg(target_os = "linux")]
fn print_then_close<R: Runtime>(window: WebviewWindow<R>) {
    let w = window.clone();
    let result = window.with_webview(move |webview| {
        use std::cell::RefCell;
        use std::rc::Rc;
        use webkit2gtk::{PrintOperationExt, PrintOperationResponse};

        let op = webkit2gtk::PrintOperation::new(&webview.inner());
        // Keep the operation alive until it reports back.
        let keep = Rc::new(RefCell::new(Some(op.clone())));
        let (k1, w1) = (keep.clone(), w.clone());
        op.connect_finished(move |_| {
            k1.borrow_mut().take();
            let _ = w1.close();
        });
        let (k2, w2) = (keep.clone(), w.clone());
        op.connect_failed(move |_, _| {
            k2.borrow_mut().take();
            let _ = w2.close();
        });
        let response = match w.gtk_window() {
            Ok(parent) => op.run_dialog(Some(&parent)),
            Err(_) => {
                let _ = w.print();
                return;
            }
        };
        if response == PrintOperationResponse::Cancel {
            keep.borrow_mut().take();
            let _ = w.close();
        }
    });
    if result.is_err() {
        let _ = window.print();
    }
}

/// Elsewhere `print()` opens the dialog without telling when it's done: the
/// window stays as a preview.
#[cfg(all(desktop, not(target_os = "linux")))]
fn print_then_close<R: Runtime>(window: WebviewWindow<R>) {
    let _ = window.print();
}

/// Android: the webview can't print (the UI doesn't offer it there).
#[cfg(mobile)]
fn print_then_close<R: Runtime>(window: WebviewWindow<R>) {
    let _ = window.close();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_own_document_may_load() {
        let own = doc_url("3");
        assert!(is_print_url(&own, "3"));
        assert!(!is_print_url(&doc_url("4"), "3"));
        assert!(!is_print_url(
            &Url::parse("https://example.org/3").unwrap(),
            "3"
        ));
        assert!(!crate::is_app_url(&own), "not an app page: no IPC");
    }

    #[test]
    fn addresses_are_listed() {
        let list = [
            Address {
                name: Some("Alice".into()),
                email: "alice@example.org".into(),
            },
            Address {
                name: Some(" ".into()),
                email: "bob@example.org".into(),
            },
        ];
        assert_eq!(
            addresses(&list),
            "Alice <alice@example.org>, bob@example.org"
        );
    }
}
