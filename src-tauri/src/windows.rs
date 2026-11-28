//! Extra windows: a conversation, a single message or a draft in a window of
//! its own. Every window (the main one too) is built by [`secure_window`], so
//! they all police navigation the same way; their capability is `core:default`
//! only (`capabilities/default.json` lists `main` and `view-*`).
//!
//! The UI reads what to show from the URL fragment (`index.html#window=…`).
//! A draft is edited in one window at a time: windows claim the drafts they
//! edit here, and opening a claimed draft focuses the window that has it.

use std::collections::HashMap;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

use serde::Deserialize;
use tauri::webview::NewWindowResponse;
use tauri::{
    AppHandle, Manager, Runtime, State, Url, WebviewUrl, WebviewWindow, WebviewWindowBuilder,
};

use crate::error::{CommandError, ErrorKind};
use crate::{is_app_url, open_external};

/// Labels of the extra windows (matched by the capability's `view-*`).
pub(crate) const PREFIX: &str = "view-";

/// A window with the app's navigation rules: only app pages load inside it;
/// links that ask for a new window go to the system opener, never a window.
pub(crate) fn secure_window<'a, R: Runtime, M: Manager<R>>(
    manager: &'a M,
    label: &str,
    url: WebviewUrl,
) -> WebviewWindowBuilder<'a, R, M> {
    WebviewWindowBuilder::new(manager, label, url)
        // Tern uses HTML drag and drop only (files into Files and the composer, mail onto
        // the side panel). Tauri's native handler sits in between: it kept the "not allowed"
        // cursor on Linux and blocks HTML drag and drop entirely on Windows.
        .disable_drag_drop_handler()
        .on_navigation(is_app_url)
        .on_new_window(|url, _features| {
            open_external(&url);
            NewWindowResponse::Deny
        })
}

/// The system frame on or off (desktop; Android windows have none).
#[cfg_attr(mobile, allow(unused_variables))]
pub(crate) fn decorated<'a, R: Runtime, M: Manager<R>>(
    builder: WebviewWindowBuilder<'a, R, M>,
    on: bool,
) -> WebviewWindowBuilder<'a, R, M> {
    #[cfg(desktop)]
    let builder = builder.decorations(on);
    builder
}

/// Which window holds which draft (by draft id), and the next label number.
#[derive(Default)]
pub struct OpenWindows {
    next: AtomicU64,
    drafts: Mutex<HashMap<String, String>>,
}

impl OpenWindows {
    /// A window closed: its drafts are free again.
    pub(crate) fn window_closed(&self, label: &str) {
        if let Ok(mut d) = self.drafts.lock() {
            d.retain(|_, holder| holder != label);
        }
    }

    /// The window holding `draft`, if it is still open and isn't `except`.
    fn holder<R: Runtime>(
        &self,
        app: &AppHandle<R>,
        draft: &str,
        except: &str,
    ) -> Option<WebviewWindow<R>> {
        let label = self.drafts.lock().ok()?.get(draft).cloned()?;
        if label == except {
            return None;
        }
        app.get_webview_window(&label)
    }
}

fn focus<R: Runtime>(w: &WebviewWindow<R>) {
    #[cfg(desktop)]
    let _ = w.unminimize();
    let _ = w.show();
    let _ = w.set_focus();
}

#[derive(Debug, Clone, Copy, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum WindowKind {
    Thread,
    Email,
    Compose,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WindowRequest {
    kind: WindowKind,
    account: String,
    #[serde(default)]
    thread_id: Option<String>,
    #[serde(default)]
    email_id: Option<String>,
    /// The folder the conversation is shown in (decides archive/delete rules).
    #[serde(default)]
    mailbox_id: Option<String>,
    /// Compose: an existing local draft…
    #[serde(default)]
    draft_id: Option<String>,
    /// …or a new reply / reply all / forward of `email_id`…
    #[serde(default)]
    compose: Option<String>,
    /// …or the local copy of the server draft `email_id` (edit draft).
    #[serde(default)]
    edit_server_draft: bool,
    #[serde(default)]
    title: Option<String>,
}

/// The fragment the UI parses (`window=…&account=…`), form-encoded.
fn fragment(req: &WindowRequest) -> Result<String, CommandError> {
    let invalid = |m: &str| CommandError::new(ErrorKind::InvalidInput, m.to_owned());
    let kind = match req.kind {
        WindowKind::Thread => "thread",
        WindowKind::Email => "email",
        WindowKind::Compose => "compose",
    };
    if req.kind != WindowKind::Compose && req.thread_id.is_none() {
        return Err(invalid("a conversation window needs a conversation"));
    }
    if req.kind == WindowKind::Email && req.email_id.is_none() {
        return Err(invalid("a message window needs a message"));
    }
    if let Some(c) = &req.compose
        && !matches!(c.as_str(), "reply" | "replyAll" | "forward")
    {
        return Err(invalid("unknown kind of message"));
    }
    let mut url = Url::parse("tauri://localhost/").expect("static URL");
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("window", kind)
            .append_pair("account", &req.account);
        let optional = [
            ("thread", &req.thread_id),
            ("email", &req.email_id),
            ("mailbox", &req.mailbox_id),
            ("draft", &req.draft_id),
            ("compose", &req.compose),
        ];
        for (name, value) in optional {
            if let Some(v) = value {
                q.append_pair(name, v);
            }
        }
        if req.edit_server_draft {
            q.append_pair("serverDraft", "1");
        }
    }
    Ok(url.query().unwrap_or_default().to_owned())
}

impl WindowRequest {
    /// A new, empty message (quick compose).
    #[cfg(desktop)]
    pub fn new_message(account: String) -> Self {
        Self {
            kind: WindowKind::Compose,
            account,
            thread_id: None,
            email_id: None,
            mailbox_id: None,
            draft_id: None,
            compose: None,
            edit_server_draft: false,
            title: None,
        }
    }
}

fn window_title(req: &WindowRequest) -> String {
    let subject: String = req
        .title
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(if req.kind == WindowKind::Compose {
            "New message"
        } else {
            "(no subject)"
        })
        .chars()
        .filter(|c| !c.is_control())
        .take(200)
        .collect();
    format!("{subject} – Tern")
}

/// Open a conversation, a message or a draft in a window of its own.
/// A draft that is already open somewhere gets that window focused instead.
#[tauri::command]
pub async fn open_window(
    app: AppHandle,
    windows: State<'_, OpenWindows>,
    request: WindowRequest,
) -> Result<(), CommandError> {
    if let Some(draft) = &request.draft_id
        && let Some(w) = windows.holder(&app, draft, "")
    {
        focus(&w);
        return Ok(());
    }
    let fragment = fragment(&request)?;
    let label = format!(
        "{PREFIX}{}",
        windows.next.fetch_add(1, Ordering::Relaxed) + 1
    );
    let (w, h) = if request.kind == WindowKind::Compose {
        (800.0, 700.0)
    } else {
        (900.0, 750.0)
    };
    let url = WebviewUrl::App(format!("index.html#{fragment}").into());
    let builder = secure_window(&app, &label, url).title(window_title(&request));
    let window = decorated(builder, !crate::titlebar::integrated(&app))
        .transparent(crate::titlebar::transparent_for(&app, &label))
        .inner_size(w, h)
        .min_inner_size(480.0, 400.0)
        .build()
        .map_err(|e| {
            CommandError::new(ErrorKind::Internal, format!("could not open a window: {e}"))
        })?;
    crate::webmenu::restrict(&window);
    crate::titlebar::apply_effects(&window);
    Ok(())
}

/// The calling window edits `id` from now on. False (and the other window is
/// focused) when another window already edits it.
#[tauri::command]
pub fn claim_draft(window: WebviewWindow, windows: State<'_, OpenWindows>, id: String) -> bool {
    if let Some(other) = windows.holder(window.app_handle(), &id, window.label()) {
        focus(&other);
        return false;
    }
    if let Ok(mut d) = windows.drafts.lock() {
        d.insert(id, window.label().to_owned());
    }
    true
}

/// The calling window stopped editing `id`.
#[tauri::command]
pub fn release_draft(window: WebviewWindow, windows: State<'_, OpenWindows>, id: String) {
    if let Ok(mut d) = windows.drafts.lock()
        && d.get(&id).is_some_and(|holder| holder == window.label())
    {
        d.remove(&id);
    }
}

/// Close the calling window (extra windows only; the main one stays).
#[tauri::command]
pub fn close_window(window: WebviewWindow) {
    if window.label().starts_with(PREFIX) {
        let _ = window.close();
    }
}

/// Set the calling window's title (e.g. a draft's subject as it's typed).
#[tauri::command]
pub fn set_window_title(window: WebviewWindow, title: String) {
    if window.label().starts_with(PREFIX) {
        let clean: String = title
            .chars()
            .filter(|c| !c.is_control())
            .take(200)
            .collect();
        let _ = window.set_title(&clean);
    }
}

/// Parent for file dialogs: the window in front, else the main one.
pub(crate) fn dialog_parent<R: Runtime>(app: &AppHandle<R>) -> Option<WebviewWindow<R>> {
    app.webview_windows()
        .into_values()
        .find(|w| w.is_focused().unwrap_or(false))
        .or_else(|| app.get_webview_window("main"))
}

/// Attaches a file dialog to `window` (desktop). Android's pickers have no parent window.
#[cfg_attr(mobile, allow(unused_variables))]
pub(crate) fn parented<R: Runtime>(
    dialog: tauri_plugin_dialog::FileDialogBuilder<R>,
    window: Option<WebviewWindow<R>>,
) -> tauri_plugin_dialog::FileDialogBuilder<R> {
    #[cfg(desktop)]
    if let Some(window) = window {
        return dialog.set_parent(&window);
    }
    dialog
}

/// Lets the user choose a folder. Android's dialog has no folder picker: there it
/// returns `None`, like a cancelled dialog (the UI hides those actions on Android).
pub(crate) fn pick_folder<R: Runtime>(
    dialog: tauri_plugin_dialog::FileDialogBuilder<R>,
) -> Option<std::path::PathBuf> {
    #[cfg(desktop)]
    return dialog.blocking_pick_folder()?.into_path().ok();
    #[cfg(mobile)]
    {
        drop(dialog);
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn req(kind: WindowKind) -> WindowRequest {
        WindowRequest {
            kind,
            account: "alice@tern.test".into(),
            thread_id: Some("T 1&x=y".into()),
            email_id: None,
            mailbox_id: None,
            draft_id: None,
            compose: None,
            edit_server_draft: false,
            title: None,
        }
    }

    #[test]
    fn fragment_is_form_encoded() {
        let f = fragment(&req(WindowKind::Thread)).unwrap();
        assert_eq!(
            f,
            "window=thread&account=alice%40tern.test&thread=T+1%26x%3Dy"
        );
        // The URL it ends up in is still an app URL.
        let url = Url::parse(&format!("tauri://localhost/index.html#{f}")).unwrap();
        assert!(is_app_url(&url));
        let dev = Url::parse(&format!("http://localhost:5173/index.html#{f}")).unwrap();
        assert!(is_app_url(&dev));
    }

    #[test]
    fn requests_are_checked() {
        let mut r = req(WindowKind::Email);
        assert!(fragment(&r).is_err(), "message window without a message");
        r.email_id = Some("E1".into());
        assert!(fragment(&r).is_ok());
        let mut c = req(WindowKind::Compose);
        c.compose = Some("evil".into());
        assert!(fragment(&c).is_err());
        c.compose = Some("replyAll".into());
        assert!(fragment(&c).unwrap().contains("compose=replyAll"));
    }

    #[test]
    fn titles_are_cleaned() {
        let mut r = req(WindowKind::Compose);
        assert_eq!(window_title(&r), "New message – Tern");
        r.title = Some("Hi\nthere".into());
        assert_eq!(window_title(&r), "Hithere – Tern");
    }
}
