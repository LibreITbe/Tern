//! HTML for writing mail: the composer's allowlist, the plain-text
//! alternative, quoting for replies, and turning inline `data:` images into
//! `cid:` parts for sending.

use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};

use base64::Engine as _;

use crate::{BodyChunk, is_safe_image_type, text_to_html};

/// Largest inline image accepted in a message (decoded).
pub const MAX_INLINE_IMAGE: usize = 5 * 1024 * 1024;

const TAGS: &[&str] = &[
    "a",
    "b",
    "blockquote",
    "br",
    "center",
    "code",
    "div",
    "em",
    "font",
    "h1",
    "h2",
    "h3",
    "h4",
    "hr",
    "i",
    "img",
    "li",
    "ol",
    "p",
    "pre",
    "s",
    "span",
    "strike",
    "strong",
    "sub",
    "sup",
    "table",
    "tbody",
    "td",
    "tfoot",
    "th",
    "thead",
    "tr",
    "u",
    "ul",
];

/// Inline styles kept in written mail (signatures are often designed cards).
/// None of these can fetch anything: values with `url(` are dropped below.
const STYLE_PROPERTIES: &[&str] = &[
    "background",
    "background-color",
    "border",
    "border-bottom",
    "border-collapse",
    "border-color",
    "border-left",
    "border-radius",
    "border-right",
    "border-spacing",
    "border-style",
    "border-top",
    "border-width",
    "color",
    "display",
    "font",
    "font-family",
    "font-size",
    "font-style",
    "font-variant",
    "font-weight",
    "height",
    "letter-spacing",
    "line-height",
    "margin",
    "margin-bottom",
    "margin-left",
    "margin-right",
    "margin-top",
    "max-width",
    "min-width",
    "padding",
    "padding-bottom",
    "padding-left",
    "padding-right",
    "padding-top",
    "text-align",
    "text-decoration",
    "text-transform",
    "vertical-align",
    "white-space",
    "width",
];

type SrcFilter = dyn Fn(&str) -> Option<String> + Send + Sync;

fn builder(src: Arc<SrcFilter>) -> ammonia::Builder<'static> {
    builder_with(src, true)
}

/// `styles: false` drops inline styles and font attributes (for pasted HTML).
fn builder_with(src: Arc<SrcFilter>, styles: bool) -> ammonia::Builder<'static> {
    let mut b = ammonia::Builder::empty();
    b.add_tags(TAGS.iter().copied())
        .add_generic_attributes(if styles {
            &["style", "align", "dir"][..]
        } else {
            &["dir"][..]
        })
        .add_tag_attributes("a", ["href"])
        .add_tag_attributes("img", ["src", "alt", "width", "height"])
        .add_tag_attributes("td", ["colspan", "rowspan", "width", "valign", "bgcolor"])
        .add_tag_attributes("th", ["colspan", "rowspan", "width", "valign", "bgcolor"])
        .add_tag_attributes(
            "table",
            ["border", "cellpadding", "cellspacing", "width", "bgcolor"],
        )
        .add_tag_attributes(
            "font",
            if styles {
                &["face", "color", "size"][..]
            } else {
                &[][..]
            },
        )
        .add_tag_attributes("ol", ["start"])
        // Whole documents (imported signature files): the head's text isn't content.
        .clean_content_tags(HashSet::from(["head", "title", "script", "style"]))
        // Marks the signature block so the composer can swap it when the sender changes.
        .add_allowed_classes("div", ["tern-signature"])
        .filter_style_properties(STYLE_PROPERTIES.iter().copied().collect())
        .url_schemes(HashSet::from([
            "http", "https", "mailto", "tel", "cid", "data",
        ]))
        .url_relative(ammonia::UrlRelative::Deny)
        .link_rel(Some("noopener noreferrer"))
        .strip_comments(true)
        .attribute_filter(move |element, attribute, value| {
            let lower = value.trim().to_ascii_lowercase();
            match (element, attribute) {
                ("img", "src") => src(value.trim()).map(Into::into),
                ("a", "href") => (lower.starts_with("http:")
                    || lower.starts_with("https:")
                    || lower.starts_with("mailto:")
                    || lower.starts_with("tel:"))
                .then(|| value.into()),
                // Style values were already reduced to the allowed properties;
                // drop anything that could still reference a URL.
                (_, "style") if lower.contains("url(") || lower.contains('\\') => None,
                // Colours only (e.g. #070B14 or a name), nothing that could load.
                (_, "bgcolor") if !lower.chars().all(|c| c.is_ascii_alphanumeric() || c == '#') => {
                    None
                }
                _ => Some(value.into()),
            }
        });
    b
}

/// Parse a `data:image/...;base64,` URL into (mime type, bytes) if it's a safe raster image.
pub fn decode_data_image(url: &str) -> Option<(String, Vec<u8>)> {
    let rest = url.strip_prefix("data:")?;
    let (meta, data) = rest.split_once(',')?;
    let mime = meta.strip_suffix(";base64")?.to_ascii_lowercase();
    if !is_safe_image_type(&mime) {
        return None;
    }
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(data.trim())
        .ok()?;
    (bytes.len() <= MAX_INLINE_IMAGE).then_some((mime, bytes))
}

fn keep_safe_images(src: &str) -> Option<String> {
    let lower = src.to_ascii_lowercase();
    if lower.starts_with("cid:") {
        return Some(src.to_owned());
    }
    decode_data_image(src).map(|_| src.to_owned())
}

/// Sanitize HTML for the composer (pasted content, loaded drafts, quotes) and
/// before saving or sending. No scripts or handlers; links http/https/mailto/tel;
/// images only as safe `data:` rasters or `cid:` references (never remote).
pub fn sanitize_compose(html: &str) -> String {
    sanitize_compose_keeping(html, &[])
}

/// [`sanitize_compose`], but `https` images whose exact URL is in `own_images`
/// (the images of the user's own signatures, see [`remote_image_urls`]) are kept:
/// they go out as links, like other mail programs send designed signatures.
/// Any other remote image (e.g. in quoted mail) is still removed.
pub fn sanitize_compose_keeping(html: &str, own_images: &[String]) -> String {
    let own: HashSet<String> = own_images.iter().cloned().collect();
    let filter = move |src: &str| {
        keep_safe_images(src).or_else(|| own.contains(src).then(|| src.to_owned()))
    };
    drop_empty_images(builder(Arc::new(filter)).clean(html).to_string())
}

/// Sanitize a signature the user writes or imports: like [`sanitize_compose`],
/// but any `https` image is kept (a link to the user's own logo or photo).
pub fn sanitize_signature(html: &str) -> String {
    let filter =
        |src: &str| keep_safe_images(src).or_else(|| is_https_image(src).then(|| src.to_owned()));
    drop_empty_images(builder(Arc::new(filter)).clean(html).to_string())
}

fn is_https_image(src: &str) -> bool {
    src.len() <= 2048
        && src
            .get(..8)
            .is_some_and(|p| p.eq_ignore_ascii_case("https://"))
        && !src
            .chars()
            .any(|c| c.is_whitespace() || c == '"' || c == '\\')
}

/// The `https` image URLs in a signature (after [`sanitize_signature`]'s rules).
pub fn remote_image_urls(html: &str) -> Vec<String> {
    let found = Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let sink = found.clone();
    let filter = move |src: &str| {
        if is_https_image(src) {
            let mut list = sink.lock().unwrap_or_else(|e| e.into_inner());
            if !list.iter().any(|u| u == src) {
                list.push(src.to_owned());
            }
        }
        None
    };
    let _ = builder(Arc::new(filter)).clean(html).to_string();
    let list = found.lock().unwrap_or_else(|e| e.into_inner());
    list.clone()
}

/// Sanitize pasted or dropped HTML: like [`sanitize_compose`], but without
/// inline styles or font attributes. WebKitGTK re-serializes foreign clipboard
/// HTML with the *computed* styles baked in (e.g. the app's dark-theme text
/// colour), so styles in pasted HTML can't be trusted to be the author's.
/// Structure (bold, lists, links, quotes, tables, images) is kept.
pub fn sanitize_paste(html: &str) -> String {
    drop_empty_images(
        builder_with(Arc::new(keep_safe_images), false)
            .clean(html)
            .to_string(),
    )
}

/// ammonia keeps `<img>` elements whose `src` was refused; without a source
/// they're just noise (or a broken-image icon). Input is ammonia's normalised
/// output, where every attribute is ` name="value"` and `>` inside values is escaped.
fn drop_empty_images(html: String) -> String {
    let mut out = String::with_capacity(html.len());
    let mut rest = html.as_str();
    while let Some(start) = rest.find("<img") {
        out.push_str(&rest[..start]);
        let tag_end = rest[start..]
            .find('>')
            .map_or(rest.len(), |e| start + e + 1);
        let tag = &rest[start..tag_end];
        if tag.contains(" src=\"") {
            out.push_str(tag);
        }
        rest = &rest[tag_end..];
    }
    out.push_str(rest);
    out
}

/// An inline image to send as a `multipart/related` part.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InlinePart {
    /// Content-ID without `<>`.
    pub cid: String,
    pub mime_type: String,
    pub data: Vec<u8>,
}

/// Replace `data:` images by `cid:` references (identical images share one
/// part). `cid_domain` makes the Content-IDs unique per message.
pub fn extract_inline_images(html: &str, cid_domain: &str) -> (String, Vec<InlinePart>) {
    let parts: Arc<Mutex<Vec<InlinePart>>> = Arc::default();
    let by_url: Arc<Mutex<HashMap<String, String>>> = Arc::default();
    let domain = cid_domain.to_owned();
    let (p, seen) = (parts.clone(), by_url.clone());
    let filter = move |src: &str| -> Option<String> {
        // cid: stays; https links were already vetted by `sanitize_compose_keeping`
        // (the sender's own signature images) and go out as links.
        if src.to_ascii_lowercase().starts_with("cid:") || is_https_image(src) {
            return Some(src.to_owned());
        }
        let mut seen = seen.lock().unwrap();
        if let Some(cid) = seen.get(src) {
            return Some(format!("cid:{cid}"));
        }
        let (mime_type, data) = decode_data_image(src)?;
        let mut parts = p.lock().unwrap();
        let cid = format!("img{}.{}@tern", parts.len() + 1, domain);
        parts.push(InlinePart {
            cid: cid.clone(),
            mime_type,
            data,
        });
        seen.insert(src.to_owned(), cid.clone());
        Some(format!("cid:{cid}"))
    };
    let html = builder(Arc::new(filter)).clean(html).to_string();
    let parts = parts.lock().unwrap().clone();
    (html, parts)
}

/// The original message as composer-safe HTML, for quoting in a reply or
/// forward. `cid:` images of the original can't be carried over and are dropped.
pub fn quote_body(chunks: &[BodyChunk]) -> String {
    let drop_cid = |src: &str| {
        if src.to_ascii_lowercase().starts_with("cid:") {
            None
        } else {
            keep_safe_images(src)
        }
    };
    let mut out = String::new();
    for chunk in chunks {
        match chunk {
            BodyChunk::Html(h) => out.push_str(&drop_empty_images(
                builder(Arc::new(drop_cid)).clean(h).to_string(),
            )),
            BodyChunk::Text(t) => {
                out.push_str("<div style=\"white-space: pre-wrap\">");
                out.push_str(&text_to_html(t));
                out.push_str("</div>");
            }
            BodyChunk::Image { .. } => {}
        }
    }
    out
}

// --- HTML to plain text -----------------------------------------------------------

/// The `text/plain` alternative of an HTML message: paragraphs and line
/// breaks kept, lists bulleted/numbered, quotes prefixed with `> `, links as
/// `text <url>`.
pub fn html_to_text(html: &str) -> String {
    // ammonia's output is normalised (lowercase tags, double-quoted attributes,
    // escaped text), which makes the small parser below reliable.
    let normalized = ammonia::Builder::default().clean(html).to_string();
    let tree = parse(&normalized);
    tidy(&render_all(&tree, false))
}

#[derive(Debug)]
enum Node {
    Text(String),
    Elem {
        name: String,
        attrs: Vec<(String, String)>,
        children: Vec<Node>,
    },
}

const VOID: &[&str] = &["br", "hr", "img", "wbr", "col", "area"];

fn unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(i) = rest.find('&') {
        out.push_str(&rest[..i]);
        rest = &rest[i..];
        let Some(end) = rest.find(';').filter(|&e| e <= 10) else {
            out.push('&');
            rest = &rest[1..];
            continue;
        };
        let entity = &rest[1..end];
        let decoded = match entity {
            "amp" => Some('&'),
            "lt" => Some('<'),
            "gt" => Some('>'),
            "quot" => Some('"'),
            "apos" => Some('\''),
            "nbsp" => Some(' '),
            e if e.starts_with("#x") || e.starts_with("#X") => u32::from_str_radix(&e[2..], 16)
                .ok()
                .and_then(char::from_u32),
            e if e.starts_with('#') => e[1..].parse().ok().and_then(char::from_u32),
            _ => None,
        };
        match decoded {
            Some(c) => {
                out.push(c);
                rest = &rest[end + 1..];
            }
            None => {
                out.push('&');
                rest = &rest[1..];
            }
        }
    }
    out.push_str(rest);
    out
}

fn parse_attrs(s: &str) -> Vec<(String, String)> {
    let mut attrs = Vec::new();
    let mut rest = s.trim();
    while !rest.is_empty() {
        let Some(eq) = rest.find('=') else { break };
        let key = rest[..eq].trim().to_owned();
        let after = &rest[eq + 1..];
        let Some(after) = after.strip_prefix('"') else {
            break;
        };
        let Some(close) = after.find('"') else { break };
        attrs.push((key, unescape(&after[..close])));
        rest = after[close + 1..].trim_start();
    }
    attrs
}

/// An element still being parsed: (name, attributes, children so far).
type OpenElement = (String, Vec<(String, String)>, Vec<Node>);

fn parse(html: &str) -> Vec<Node> {
    // Stack of open elements: (name, attrs, children).
    let mut stack: Vec<OpenElement> = vec![(String::new(), Vec::new(), Vec::new())];
    let mut rest = html;
    while !rest.is_empty() {
        if let Some(tag) = rest.strip_prefix('<') {
            let Some(end) = tag.find('>') else { break };
            let inner = &tag[..end];
            rest = &tag[end + 1..];
            if let Some(name) = inner.strip_prefix('/') {
                let name = name.trim();
                if stack.iter().skip(1).any(|(n, _, _)| n == name) {
                    loop {
                        let (n, attrs, children) = stack.pop().unwrap();
                        let done = n == name;
                        stack.last_mut().unwrap().2.push(Node::Elem {
                            name: n,
                            attrs,
                            children,
                        });
                        if done {
                            break;
                        }
                    }
                }
            } else {
                let inner = inner.trim_end_matches('/');
                let (name, attrs) = match inner.find(char::is_whitespace) {
                    Some(i) => (&inner[..i], parse_attrs(&inner[i..])),
                    None => (inner, Vec::new()),
                };
                let name = name.to_ascii_lowercase();
                if VOID.contains(&name.as_str()) {
                    stack.last_mut().unwrap().2.push(Node::Elem {
                        name,
                        attrs,
                        children: Vec::new(),
                    });
                } else {
                    stack.push((name, attrs, Vec::new()));
                }
            }
        } else {
            let end = rest.find('<').unwrap_or(rest.len());
            stack
                .last_mut()
                .unwrap()
                .2
                .push(Node::Text(unescape(&rest[..end])));
            rest = &rest[end..];
        }
    }
    while stack.len() > 1 {
        let (name, attrs, children) = stack.pop().unwrap();
        stack.last_mut().unwrap().2.push(Node::Elem {
            name,
            attrs,
            children,
        });
    }
    stack.pop().unwrap().2
}

fn attr<'a>(attrs: &'a [(String, String)], key: &str) -> Option<&'a str> {
    attrs
        .iter()
        .find(|(k, _)| k == key)
        .map(|(_, v)| v.as_str())
}

fn render_all(nodes: &[Node], pre: bool) -> String {
    nodes.iter().map(|n| render(n, pre)).collect()
}

fn collapse(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut space = false;
    for c in text.chars() {
        if c.is_whitespace() && c != '\u{a0}' {
            if !space {
                out.push(' ');
            }
            space = true;
        } else {
            out.push(c);
            space = false;
        }
    }
    out
}

fn render(node: &Node, pre: bool) -> String {
    let (name, attrs, children) = match node {
        Node::Text(t) => return if pre { t.clone() } else { collapse(t) },
        Node::Elem {
            name,
            attrs,
            children,
        } => (name.as_str(), attrs.as_slice(), children.as_slice()),
    };
    match name {
        "br" => "\n".into(),
        "hr" => "\n----\n".into(),
        "img" => attr(attrs, "alt").unwrap_or_default().to_owned(),
        "pre" => format!("\n{}\n", render_all(children, true)),
        "p" | "div" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "table" | "tr" | "center" => {
            format!("\n{}\n", render_all(children, pre))
        }
        "td" | "th" => format!("{} ", render_all(children, pre)),
        "ul" | "ol" => {
            let ordered = name == "ol";
            let mut n: u32 = attr(attrs, "start")
                .and_then(|s| s.parse().ok())
                .unwrap_or(1);
            let mut out = String::from("\n");
            for child in children {
                if let Node::Elem { name, children, .. } = child
                    && name == "li"
                {
                    let bullet = if ordered {
                        n += 1;
                        format!("{}. ", n - 1)
                    } else {
                        "- ".to_owned()
                    };
                    let item = tidy(&render_all(children, pre)).replace('\n', "\n   ");
                    out.push_str(&format!("{bullet}{item}\n"));
                }
            }
            out
        }
        "blockquote" => {
            let inner = tidy(&render_all(children, pre));
            let quoted: Vec<String> = inner
                .lines()
                .map(|l| {
                    if l.is_empty() {
                        ">".into()
                    } else {
                        format!("> {l}")
                    }
                })
                .collect();
            format!("\n{}\n", quoted.join("\n"))
        }
        "a" => {
            let text = render_all(children, pre);
            match attr(attrs, "href") {
                Some(href)
                    if !href.starts_with("mailto:")
                        && href.trim() != text.trim()
                        && !text.trim().is_empty() =>
                {
                    format!("{text} <{href}>")
                }
                _ => text,
            }
        }
        _ => render_all(children, pre),
    }
}

/// Trim line ends, drop spaces at line starts (from collapsed markup), and
/// allow at most one blank line in a row.
fn tidy(raw: &str) -> String {
    let mut out = String::new();
    let mut blank = 0;
    for line in raw.lines() {
        let line = line.trim_end();
        // A single leading space is left over from collapsed markup; keep real indentation.
        let line = match line.strip_prefix(' ') {
            Some(rest) if !rest.starts_with(' ') => rest,
            _ => line,
        };
        if line.is_empty() {
            blank += 1;
            if blank > 1 || out.is_empty() {
                continue;
            }
        } else {
            blank = 0;
        }
        out.push_str(line);
        out.push('\n');
    }
    out.trim_end().to_owned()
}

#[cfg(test)]
mod tests;
