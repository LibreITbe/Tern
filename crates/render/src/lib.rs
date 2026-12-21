//! Turns untrusted mail bodies into a self-contained, sanitized HTML document
//! for Tern's reader.
//!
//! Security model:
//! - Everything goes through `ammonia`: no scripts, event handlers, forms,
//!   iframes, objects, meta refreshes, or relative URLs.
//! - No network access: remote images are removed (and counted, so the UI can
//!   say "N remote images blocked") unless the caller fetched them itself and
//!   passes them in, in which case they're embedded as `data:` URIs; `cid:`
//!   images likewise come from parts the caller downloaded; CSS `url(...)` is
//!   always stripped from inline styles.
//! - The output document carries its own CSP meta tag and is meant for a
//!   sandboxed iframe (no `allow-scripts`, no `allow-same-origin`).
//! - Links keep only `http`, `https` and `mailto` and open in a new window,
//!   which the app intercepts and hands to the system browser.

use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};

use base64::Engine as _;

mod attachments;
mod compose;
mod links;
mod privacy;
mod quotes;
pub use links::registrable_domain;
pub use privacy::{clean_link, tracker};
mod print;
pub use attachments::{RiskyAttachment, risky_attachment};
pub use compose::{
    InlinePart, MAX_INLINE_IMAGE, decode_data_image, extract_inline_images, html_to_text,
    quote_body, remote_image_urls, sanitize_compose, sanitize_compose_keeping, sanitize_paste,
    sanitize_signature,
};
pub use print::{PrintLabels, PrintMessage, print_document};

/// CSP for the rendered document (no scripts, images only as data:/cid:).
pub const MAIL_CSP: &str = "default-src 'none'; img-src data: cid:; style-src 'unsafe-inline'";

/// One displayable piece of a message body, in order.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BodyChunk {
    Html(String),
    Text(String),
    /// An inline image part that is part of the body sequence (not referenced by `cid:`).
    Image {
        cid_key: String,
    },
}

/// An image the caller downloaded, keyed by Content-ID (without `<>`) or by an
/// opaque key for [`BodyChunk::Image`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InlineImage {
    pub mime_type: String,
    pub data: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Rendered {
    /// Complete HTML document for the iframe's `srcdoc`.
    pub document: String,
    /// Number of remote resources (images, CSS backgrounds) that were removed.
    pub remote_blocked: u32,
    /// Content-IDs that the HTML referenced and that were embedded.
    pub used_cids: HashSet<String>,
    /// The message sets colours or backgrounds of its own (designed mail): it
    /// is shown as designed, on white. Without, a dark theme may restyle it.
    pub own_colors: bool,
    /// Links marked as suspicious: their text names another site than the
    /// one they open, or they go to a raw IP address or a lookalike
    /// (internationalized) name. Each has a marker after it in the document.
    pub link_warnings: u32,
    /// Domains of tracking pixels found (never loaded, also not with images allowed).
    pub trackers: Vec<String>,
    /// The quoted history under the reply was folded away (see [`render_folding`]).
    pub folded_quote: bool,
}

/// Does a style value set a colour or background?
fn styles_colors(css: &str) -> bool {
    let css = css.to_ascii_lowercase();
    css.contains("color") || css.contains("background")
}

/// Content-IDs referenced via `cid:` in `<img src>` across the HTML chunks, so the
/// caller knows which inline parts to download before rendering.
pub fn referenced_cids(chunks: &[BodyChunk]) -> HashSet<String> {
    let found = Arc::new(Mutex::new(HashSet::new()));
    for chunk in chunks {
        if let BodyChunk::Html(html) = chunk {
            let sink = found.clone();
            let mut builder = base_builder();
            builder.attribute_filter(move |element, attribute, value| {
                if element == "img"
                    && attribute == "src"
                    && let Some(cid) = strip_cid(value)
                {
                    sink.lock().unwrap().insert(cid);
                }
                Some(value.into())
            });
            let _ = builder.clean(html);
        }
    }
    Arc::try_unwrap(found).unwrap().into_inner().unwrap()
}

/// At most this many remote images are considered per message.
pub const MAX_REMOTE_IMAGES: usize = 50;

/// `http(s)` image URLs referenced by `<img src>`, in document order, without
/// duplicates and capped at [`MAX_REMOTE_IMAGES`]. Only for messages the user
/// allowed to load remote content.
pub fn referenced_remote_images(chunks: &[BodyChunk]) -> Vec<String> {
    let found = Arc::new(Mutex::new(Vec::<String>::new()));
    for chunk in chunks {
        if let BodyChunk::Html(html) = chunk {
            let sink = found.clone();
            let mut builder = base_builder();
            builder.attribute_filter(move |element, attribute, value| {
                let lower = value.trim().to_ascii_lowercase();
                if element == "img"
                    && attribute == "src"
                    && (lower.starts_with("http:") || lower.starts_with("https:"))
                    && tracker(value.trim()).is_none()
                {
                    let mut list = sink.lock().unwrap();
                    let url = value.trim().to_owned();
                    if list.len() < MAX_REMOTE_IMAGES && !list.contains(&url) {
                        list.push(url);
                    }
                }
                Some(value.into())
            });
            let _ = builder.clean(html);
        }
    }
    Arc::try_unwrap(found).unwrap().into_inner().unwrap()
}

/// Sanitize and assemble the body chunks into one document.
///
/// `images` maps Content-IDs (and [`BodyChunk::Image`] keys) to downloaded parts;
/// `remote` maps remote image URLs to images the caller fetched (empty unless
/// the user allowed remote content for this message).
pub fn render(
    chunks: &[BodyChunk],
    images: &HashMap<String, InlineImage>,
    remote: &HashMap<String, InlineImage>,
) -> Rendered {
    render_folding(chunks, images, remote, false)
}

/// [`render`], and with `fold_quotes` the quoted history under a reply is
/// folded into a closed `<details>` (opened by a click, no script needed).
pub fn render_folding(
    chunks: &[BodyChunk],
    images: &HashMap<String, InlineImage>,
    remote: &HashMap<String, InlineImage>,
    fold_quotes: bool,
) -> Rendered {
    let mut folded_quote = false;
    let blocked = Arc::new(AtomicU32::new(0));
    let trackers = Arc::new(Mutex::new(std::collections::BTreeSet::new()));
    let used = Arc::new(Mutex::new(HashSet::new()));
    // ammonia's filter must be 'static, so share the (small) image map via Arc.
    let data_uris: Arc<HashMap<String, String>> = Arc::new(
        images
            .iter()
            .filter(|(_, img)| is_safe_image_type(&img.mime_type))
            .map(|(k, img)| (k.clone(), data_uri(img)))
            .collect(),
    );

    let remote_uris: Arc<HashMap<String, String>> = Arc::new(
        remote
            .iter()
            .filter(|(_, img)| is_safe_image_type(&img.mime_type))
            .map(|(k, img)| (k.clone(), data_uri(img)))
            .collect(),
    );

    let own_colors = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let mut body = String::new();
    for chunk in chunks {
        match chunk {
            BodyChunk::Html(html) => {
                let mut builder = base_builder();
                let (blocked, trackers, used, data_uris, remote_uris, colors) = (
                    blocked.clone(),
                    trackers.clone(),
                    used.clone(),
                    data_uris.clone(),
                    remote_uris.clone(),
                    own_colors.clone(),
                );
                builder.attribute_filter(move |element, attribute, value| {
                    if matches!(attribute, "bgcolor" | "color" | "background" | "text")
                        || (attribute == "style" && styles_colors(value))
                    {
                        colors.store(true, Ordering::Relaxed);
                    }
                    let ctx = FilterCtx {
                        blocked: &blocked,
                        trackers: &trackers,
                        used: &used,
                        data_uris: &data_uris,
                        remote_uris: &remote_uris,
                    };
                    filter_attribute(element, attribute, value, &ctx)
                });
                let clean = builder.clean(html).to_string();
                // <style> blocks are kept: colours there count too.
                if clean
                    .split("<style")
                    .skip(1)
                    .any(|rest| styles_colors(rest.split("</style>").next().unwrap_or("")))
                {
                    own_colors.store(true, Ordering::Relaxed);
                }
                let clean = if fold_quotes {
                    let (html, folded) = quotes::fold_html(&clean);
                    folded_quote |= folded;
                    html
                } else {
                    clean
                };
                body.push_str("<div class=\"tern-part\">");
                body.push_str(&clean);
                body.push_str("</div>");
            }
            BodyChunk::Text(text) => {
                let split = if fold_quotes {
                    quotes::split_text(text)
                } else {
                    None
                };
                body.push_str("<pre class=\"tern-plain\">");
                match split {
                    Some((own, quoted)) => {
                        folded_quote = true;
                        body.push_str(&text_to_html(own));
                        body.push_str("</pre><details class=\"tern-quote\">");
                        body.push_str(quotes::SUMMARY);
                        body.push_str("<pre class=\"tern-plain\">");
                        body.push_str(&text_to_html(quoted));
                        body.push_str("</pre></details>");
                    }
                    None => {
                        body.push_str(&text_to_html(text));
                        body.push_str("</pre>");
                    }
                }
            }
            BodyChunk::Image { cid_key } => {
                if let Some(uri) = data_uris.get(cid_key) {
                    body.push_str("<p><img alt=\"\" src=\"");
                    body.push_str(uri);
                    body.push_str("\"></p>");
                }
            }
        }
    }

    let used_cids = used.lock().unwrap().clone();
    let (body, link_warnings) = links::mark_links(&body);
    Rendered {
        document: wrap_document(&body),
        link_warnings,
        trackers: trackers.lock().unwrap().iter().cloned().collect(),
        remote_blocked: blocked.load(Ordering::Relaxed),
        used_cids,
        own_colors: own_colors.load(Ordering::Relaxed),
        folded_quote,
    }
}

fn base_builder() -> ammonia::Builder<'static> {
    let mut b = ammonia::Builder::default();
    b.add_tags([
        "style", "font", "center", "big", "small", "u", "s", "strike",
    ])
    .rm_clean_content_tags(["style"])
    // The document's <title> (often the subject) isn't part of what the mail shows.
    .add_clean_content_tags(["title"])
    .add_generic_attributes([
        "style",
        "class",
        "align",
        "valign",
        "width",
        "height",
        "bgcolor",
        "border",
        "cellpadding",
        "cellspacing",
        "color",
        "dir",
        "face",
        "size",
        "colspan",
        "rowspan",
    ])
    // Scheme check happens before the attribute filter, which narrows further.
    .url_schemes(HashSet::from(["http", "https", "mailto", "cid", "data"]))
    .url_relative(ammonia::UrlRelative::Deny)
    .link_rel(Some("noopener noreferrer"))
    .set_tag_attribute_value("a", "target", "_blank")
    .strip_comments(true);
    b
}

struct FilterCtx<'a> {
    blocked: &'a AtomicU32,
    trackers: &'a Mutex<std::collections::BTreeSet<String>>,
    used: &'a Mutex<HashSet<String>>,
    data_uris: &'a HashMap<String, String>,
    remote_uris: &'a HashMap<String, String>,
}

fn filter_attribute<'u>(
    element: &str,
    attribute: &str,
    value: &'u str,
    ctx: &FilterCtx<'_>,
) -> Option<Cow<'u, str>> {
    let FilterCtx {
        blocked,
        trackers,
        used,
        data_uris,
        remote_uris,
    } = ctx;
    let lower = value.trim().to_ascii_lowercase();
    match attribute {
        "src" => {
            if element != "img" {
                return None;
            }
            if lower.starts_with("http:") || lower.starts_with("https:") {
                // Tracking pixels: named, never loaded (also with images allowed).
                if let Some(domain) = tracker(value.trim()) {
                    trackers.lock().unwrap().insert(domain);
                    return None;
                }
                if let Some(uri) = remote_uris.get(value.trim()) {
                    return Some(Cow::Owned(uri.clone()));
                }
                blocked.fetch_add(1, Ordering::Relaxed);
                return None;
            }
            if let Some(cid) = strip_cid(value) {
                let uri = data_uris.get(&cid)?;
                used.lock().unwrap().insert(cid);
                return Some(Cow::Owned(uri.clone()));
            }
            if lower.starts_with("data:image/") && !lower.starts_with("data:image/svg") {
                return Some(value.into());
            }
            None
        }
        "href" => {
            if lower.starts_with("http:") || lower.starts_with("https:") {
                Some(Cow::Owned(clean_link(value.trim())))
            } else if lower.starts_with("mailto:") {
                Some(value.into())
            } else {
                None
            }
        }
        "style" => {
            let (clean, removed_remote) = sanitize_inline_style(value);
            if removed_remote {
                blocked.fetch_add(1, Ordering::Relaxed);
            }
            if clean.is_empty() { None } else { Some(clean) }
        }
        _ => Some(value.into()),
    }
}

/// Drop CSS declarations that could fetch something or hide such a fetch
/// behind escapes. Defense in depth: the CSP blocks the requests anyway.
/// Returns the cleaned style and whether a remote reference was removed.
fn sanitize_inline_style(style: &str) -> (Cow<'_, str>, bool) {
    const BAD: [&str; 6] = [
        "url(",
        "image-set(",
        "\\",
        "expression(",
        "@import",
        "behavior",
    ];
    let lower = style.to_ascii_lowercase();
    if !BAD.iter().any(|b| lower.contains(b)) {
        return (Cow::Borrowed(style), false);
    }
    let mut removed_remote = false;
    let kept: Vec<&str> = style
        .split(';')
        .filter(|decl| {
            let d = decl.to_ascii_lowercase();
            let bad = BAD.iter().any(|b| d.contains(b));
            if bad && (d.contains("http") || d.contains("//")) {
                removed_remote = true;
            }
            !bad
        })
        .collect();
    (Cow::Owned(kept.join(";").trim().to_owned()), removed_remote)
}

fn strip_cid(value: &str) -> Option<String> {
    let v = value.trim();
    // Compare bytes: slicing the str at 4 panics when a multi-byte character spans that
    // position (e.g. `src="ciaé…"`), which one crafted mail could use to crash the reader.
    if v.len() > 4 && v.as_bytes()[..4].eq_ignore_ascii_case(b"cid:") {
        let id = v[4..].trim().trim_start_matches('<').trim_end_matches('>');
        // Content-IDs in URLs may be percent-encoded (RFC 2392).
        Some(percent_decode(id))
    } else {
        None
    }
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && let (Some(h), Some(l)) = (hex(bytes[i + 1]), hex(bytes[i + 2]))
        {
            out.push(h * 16 + l);
            i += 3;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Raster formats only: SVG can carry scripts and external references.
pub fn is_safe_image_type(mime: &str) -> bool {
    matches!(
        mime.to_ascii_lowercase().as_str(),
        "image/png" | "image/jpeg" | "image/jpg" | "image/gif" | "image/webp" | "image/bmp"
    )
}

/// `data:` URL for bytes of the given type.
pub fn data_url(mime_type: &str, data: &[u8]) -> String {
    format!(
        "data:{};base64,{}",
        mime_type.to_ascii_lowercase(),
        base64::engine::general_purpose::STANDARD.encode(data)
    )
}

fn data_uri(img: &InlineImage) -> String {
    format!(
        "data:{};base64,{}",
        img.mime_type.to_ascii_lowercase(),
        base64::engine::general_purpose::STANDARD.encode(&img.data)
    )
}

/// Escape plain text and turn bare http(s) URLs into links.
pub fn text_to_html(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + text.len() / 8);
    let mut rest = text;
    while let Some(start) = find_url_start(rest) {
        escape_into(&mut out, &rest[..start]);
        let tail = &rest[start..];
        let mut end = tail
            .find(|c: char| c.is_whitespace() || matches!(c, '<' | '>' | '"' | '\''))
            .unwrap_or(tail.len());
        // Trailing punctuation is almost always sentence punctuation.
        while end > 0 && tail[..end].ends_with(['.', ',', ';', ':', '!', '?', ')', ']']) {
            end -= 1;
        }
        let url = &tail[..end];
        if url.len() <= "https://".len() {
            escape_into(&mut out, &tail[..end.max(1)]);
            rest = &tail[end.max(1)..];
            continue;
        }
        out.push_str("<a href=\"");
        escape_into(&mut out, url);
        out.push_str("\" target=\"_blank\" rel=\"noopener noreferrer\">");
        escape_into(&mut out, url);
        out.push_str("</a>");
        rest = &tail[end..];
    }
    escape_into(&mut out, rest);
    out
}

fn find_url_start(s: &str) -> Option<usize> {
    let a = s.find("https://");
    let b = s.find("http://");
    match (a, b) {
        (Some(a), Some(b)) => Some(a.min(b)),
        (a, b) => a.or(b),
    }
}

pub(crate) fn escape_into(out: &mut String, s: &str) {
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(c),
        }
    }
}

fn wrap_document(body: &str) -> String {
    format!(
        concat!(
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">",
            "<meta http-equiv=\"Content-Security-Policy\" content=\"{csp}\">",
            "<base target=\"_blank\">",
            "<style>",
            "html{{color-scheme:light}}",
            "body{{margin:16px;font-family:system-ui,-apple-system,'Segoe UI',Roboto,sans-serif;",
            "font-size:14px;line-height:1.45;color:#1b1f23;background:#fff;overflow-wrap:anywhere}}",
            "img{{max-width:100%;height:auto}}",
            "pre.tern-plain{{white-space:pre-wrap;font-family:inherit;margin:0}}",
            "details.tern-quote>summary{{list-style:none;display:inline-block;cursor:pointer;",
            "margin:6px 0;padding:0 9px;border:1px solid rgba(128,128,128,.5);border-radius:9px;",
            "font:700 11px/15px system-ui,sans-serif;letter-spacing:2px;color:inherit;opacity:.75}}",
            "details.tern-quote>summary::-webkit-details-marker{{display:none}}",
            "details.tern-quote>summary:hover{{opacity:1;background:rgba(128,128,128,.15)}}",
            "</style></head><body>{body}</body></html>"
        ),
        csp = MAIL_CSP,
        body = body
    )
}

#[cfg(test)]
mod tests;
