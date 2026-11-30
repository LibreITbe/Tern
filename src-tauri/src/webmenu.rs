//! The webview's own right-click menu. The app shows its own menus (and
//! blocks the webview's elsewhere in JS), but the message body is a sandboxed
//! iframe without scripts, so there the platform menu still appears. Keep only
//! copying and editing in it: no Back/Forward/Reload, "open in new window",
//! downloads or (in release builds) the inspector.

/// Install the filter on a window's webview (main and secondary windows).
pub fn restrict(window: &tauri::WebviewWindow) {
    let _ = window.with_webview(install);
    #[cfg(target_os = "linux")]
    {
        let languages = LANGUAGES.lock().unwrap_or_else(|e| e.into_inner()).clone();
        let _ = window.with_webview(move |w| spell_check(w, &languages));
    }
}

/// Spell-checking languages (Linux): WebKitGTK checks spelling only when the
/// app switches it on (WebView2 on Windows always does). Whether a text field is
/// checked is the page's `spellcheck` attribute (the editor follows the setting).
#[cfg(target_os = "linux")]
static LANGUAGES: std::sync::Mutex<Vec<String>> = std::sync::Mutex::new(Vec::new());

/// Dictionaries to ask for, one per language (two of one language list every
/// suggestion twice): the computer's locale, Tern's language and English (people
/// write in more than one). Enchant falls back from "nl_BE" to "nl" when needed;
/// WebKitGTK skips languages without a dictionary.
#[cfg(target_os = "linux")]
pub fn spelling_languages(language: &str, locale: Option<&str>) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut add = |l: &str| {
        let base = |x: &str| x.split('_').next().unwrap_or(x).to_owned();
        if !l.is_empty() && !out.iter().any(|x| base(x) == base(l)) {
            out.push(l.to_owned());
        }
    };
    if let Some(locale) = locale {
        // "nl_BE.UTF-8" → "nl_BE"
        let l = locale.split(['.', '@']).next().unwrap_or("");
        if l != "C" && l != "POSIX" {
            add(l);
        }
    }
    match language {
        "nl" => add("nl_NL"),
        "en" => add("en_US"),
        _ => {}
    }
    add("en_US");
    out
}

/// Apply the languages to every open window (at start and when the language changes).
pub fn apply_spelling(app: &tauri::AppHandle, settings: &tern_core::Settings) {
    #[cfg(target_os = "linux")]
    {
        use tauri::Manager;
        let locale = std::env::var("LC_ALL")
            .ok()
            .filter(|v| !v.is_empty())
            .or_else(|| std::env::var("LC_MESSAGES").ok().filter(|v| !v.is_empty()))
            .or_else(|| std::env::var("LANG").ok());
        let languages = spelling_languages(&settings.language, locale.as_deref());
        *LANGUAGES.lock().unwrap_or_else(|e| e.into_inner()) = languages.clone();
        for window in app.webview_windows().values() {
            let languages = languages.clone();
            let _ = window.with_webview(move |w| spell_check(w, &languages));
        }
    }
    #[cfg(not(target_os = "linux"))]
    let _ = (app, settings);
}

#[cfg(target_os = "linux")]
fn spell_check(webview: tauri::webview::PlatformWebview, languages: &[String]) {
    use webkit2gtk::{WebContextExt, WebViewExt};
    if languages.is_empty() {
        return;
    }
    if let Some(context) = webview.inner().context() {
        let list: Vec<&str> = languages.iter().map(String::as_str).collect();
        context.set_spell_checking_languages(&list);
        context.set_spell_checking_enabled(true);
    }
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

#[cfg(all(test, target_os = "linux"))]
mod spelling_tests {
    use super::spelling_languages;

    #[test]
    fn locale_language_and_english() {
        assert_eq!(
            spelling_languages("system", Some("nl_BE.UTF-8")),
            ["nl_BE", "en_US"]
        );
        assert_eq!(
            spelling_languages("nl", Some("en_GB.UTF-8")),
            ["en_GB", "nl_NL"]
        );
        assert_eq!(spelling_languages("en", Some("C")), ["en_US"]);
        assert_eq!(spelling_languages("nl", None), ["nl_NL", "en_US"]);
    }
}
