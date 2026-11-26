//! The webview's own right-click menu. The app shows its own menus (and
//! blocks the webview's elsewhere in JS), but the message body is a sandboxed
//! iframe without scripts, so there the platform menu still appears. Keep only
//! copying and editing in it: no Back/Forward/Reload, "open in new window",
//! downloads or (in release builds) the inspector.

/// Install the filter on a window's webview (main and secondary windows).
pub fn restrict(window: &tauri::WebviewWindow) {
    let _ = window.with_webview(install);
}

/// Kept on Linux (WebKitGTK stock actions).
#[cfg(target_os = "linux")]
fn keep(action: webkit2gtk::ContextMenuAction) -> bool {
    use webkit2gtk::ContextMenuAction as A;
    matches!(
        action,
        A::Copy
            | A::Cut
            | A::Paste
            | A::PasteAsPlainText
            | A::Delete
            | A::SelectAll
            | A::CopyLinkToClipboard
            | A::CopyImageToClipboard
            | A::CopyImageUrlToClipboard
            | A::SpellingGuess
            | A::NoGuessesFound
            | A::IgnoreSpelling
            | A::LearnSpelling
            | A::InsertEmoji
    ) || (cfg!(debug_assertions) && action == A::InspectElement)
}

#[cfg(target_os = "linux")]
fn install(webview: tauri::webview::PlatformWebview) {
    use webkit2gtk::{ContextMenuExt, ContextMenuItemExt, WebViewExt};
    webview.inner().connect_context_menu(|_, menu, _, _| {
        for item in menu.items() {
            if !item.is_separator() && !keep(item.stock_action()) {
                menu.remove(&item);
            }
        }
        // Tidy separators left at the edges or doubled.
        let mut previous_separator = true;
        for item in menu.items() {
            if item.is_separator() && previous_separator {
                menu.remove(&item);
            } else {
                previous_separator = item.is_separator();
            }
        }
        if let Some(last) = menu.items().last()
            && last.is_separator()
        {
            menu.remove(last);
        }
        // `true` = handled: nothing left to show.
        menu.n_items() == 0
    });
}

/// Kept on Windows (WebView2 item names).
#[cfg(windows)]
const KEEP: &[&str] = &[
    "copy",
    "cut",
    "paste",
    "pasteAndMatchStyle",
    "selectAll",
    "copyLinkLocation",
    "copyImage",
    "copyImageLocation",
    "emoji",
    "spellCheck",
];

// The one place Tern allows `unsafe`: WebView2 is a COM API and every call into it
// is `unsafe` in the bindings. SAFETY: all interfaces come from the live webview
// (controller → CoreWebView2 → ICoreWebView2_11 via `cast`), are used on the
// thread that delivered them, and out-parameters are valid locals.
#[cfg(windows)]
#[allow(unsafe_code)]
fn install(webview: tauri::webview::PlatformWebview) {
    use ::windows::core::{Interface, PWSTR};
    use webview2_com::ContextMenuRequestedEventHandler;
    use webview2_com::Microsoft::Web::WebView2::Win32::{
        COREWEBVIEW2_CONTEXT_MENU_ITEM_KIND, COREWEBVIEW2_CONTEXT_MENU_ITEM_KIND_SEPARATOR,
        ICoreWebView2_11,
    };

    let handler = ContextMenuRequestedEventHandler::create(Box::new(|_, args| {
        let Some(args) = args else { return Ok(()) };
        unsafe {
            let items = args.MenuItems()?;
            let mut count = 0u32;
            items.Count(&mut count)?;
            for i in (0..count).rev() {
                let item = items.GetValueAtIndex(i)?;
                let mut kind = COREWEBVIEW2_CONTEXT_MENU_ITEM_KIND::default();
                item.Kind(&mut kind)?;
                let mut name = PWSTR::null();
                item.Name(&mut name)?;
                let name = webview2_com::take_pwstr(name);
                let debug_inspect = cfg!(debug_assertions) && name == "inspectElement";
                if kind == COREWEBVIEW2_CONTEXT_MENU_ITEM_KIND_SEPARATOR
                    || !(KEEP.contains(&name.as_str()) || debug_inspect)
                {
                    items.RemoveValueAtIndex(i)?;
                }
            }
            items.Count(&mut count)?;
            if count == 0 {
                args.SetHandled(true)?;
            }
        }
        Ok(())
    }));
    unsafe {
        let Ok(core) = webview.controller().CoreWebView2() else {
            return;
        };
        let Ok(core) = core.cast::<ICoreWebView2_11>() else {
            return;
        };
        let mut token = 0i64;
        let _ = core.add_ContextMenuRequested(&handler, &mut token);
    }
}

#[cfg(not(any(target_os = "linux", windows)))]
fn install(_webview: tauri::webview::PlatformWebview) {}
