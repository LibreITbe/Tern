//! Phishing hints for links in sanitized mail HTML.
//!
//! Runs over ammonia's serialized output (well-formed, attribute values
//! quoted, text escaped), so a small tag scanner is enough. A link is
//! suspicious when:
//! - its visible text looks like a URL or domain whose registrable domain
//!   differs from the one the `href` really goes to ("paypal.com" → evil.example);
//! - its `href` host is a raw IP address, or an IDN (punycode `xn--` or
//!   non-ASCII) name that can imitate another.
//!
//! Each suspicious link gets a small inline-styled marker after it naming the
//! real destination (no words, so it needs no translation).

/// Second-level suffixes under which names are registered one level deeper
/// (an approximation of the public suffix list: the common ones only).
#[rustfmt::skip]
const SECOND_LEVEL: &[&str] = &[
    "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk", "net.uk", "sch.uk",
    "com.au", "net.au", "org.au", "edu.au", "gov.au", "co.nz", "org.nz", "net.nz", "govt.nz",
    "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp", "co.kr", "or.kr", "com.br", "net.br",
    "org.br", "gov.br", "com.cn", "net.cn", "org.cn", "gov.cn", "com.tw", "com.hk", "com.sg",
    "com.my", "co.in", "net.in", "org.in", "gov.in", "co.za", "org.za", "gov.za", "com.mx",
    "com.ar", "com.tr", "gov.tr", "co.il", "org.il", "com.ua", "co.id", "co.th", "com.ph",
    "com.vn", "com.pk", "com.eg", "com.sa", "com.ng", "co.ke", "com.co", "com.pe", "gv.at",
    "co.at", "or.at",
];

/// Visible text ending like a file name, not a domain ("report.pdf").
#[rustfmt::skip]
const FILE_ENDINGS: &[&str] = &[
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt", "csv",
    "rtf", "jpg", "jpeg", "png", "gif", "webp", "svg", "html", "htm", "ics", "vcf", "eml",
    "msg", "mp3", "mp4", "wav", "avi", "zip", "rar", "gz", "tgz", "7z", "exe", "msi", "json",
    "xml",
];

/// Why a link is marked.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum LinkIssue {
    /// The text names another site than the one the link opens.
    Mismatch { shown: String, real: String },
    /// The link goes to a numeric address.
    IpAddress(String),
    /// The link goes to an internationalized name (possible lookalike).
    Lookalike(String),
}

impl LinkIssue {
    fn host(&self) -> &str {
        match self {
            LinkIssue::Mismatch { real, .. } => real,
            LinkIssue::IpAddress(h) | LinkIssue::Lookalike(h) => h,
        }
    }
}

/// Lowercased host of an http(s) URL (userinfo, port, path dropped;
/// percent-escapes decoded), or `None` for other schemes.
pub(crate) fn url_host(url: &str) -> Option<String> {
    let url = url.trim();
    let lower = url.to_ascii_lowercase();
    let rest = if lower.starts_with("https://") {
        &url[8..]
    } else if lower.starts_with("http://") {
        &url[7..]
    } else {
        return None;
    };
    // Browsers treat backslashes like slashes in http(s) URLs.
    let authority = rest.split(['/', '\\', '?', '#']).next().unwrap_or("");
    // "https://paypal.com@evil.example/": everything before the last @ is userinfo.
    let host_port = authority.rsplit('@').next().unwrap_or("");
    let host = if let Some(v6) = host_port.strip_prefix('[') {
        format!("[{}]", v6.split(']').next().unwrap_or(""))
    } else {
        host_port.split(':').next().unwrap_or("").to_owned()
    };
    let host = crate::percent_decode(&host)
        .to_lowercase()
        .trim_end_matches('.')
        .to_owned();
    (!host.is_empty()).then_some(host)
}

fn is_ip(host: &str) -> bool {
    if host.starts_with('[') {
        return true;
    }
    // Dotted quads, but also the decimal / hex forms browsers accept
    // ("http://3232235777/", "0xC0.0xA8.1.1").
    host.split('.').all(|part| {
        !part.is_empty()
            && (part.chars().all(|c| c.is_ascii_digit())
                || (part.starts_with("0x") && part[2..].chars().all(|c| c.is_ascii_hexdigit())))
    })
}

fn is_lookalike(host: &str) -> bool {
    !host.is_ascii() || host.split('.').any(|label| label.starts_with("xn--"))
}

/// The name a site registers ("mail.example.co.uk" → "example.co.uk").
pub(crate) fn registrable_domain(host: &str) -> String {
    let labels: Vec<&str> = host.split('.').filter(|l| !l.is_empty()).collect();
    if labels.len() <= 2 || is_ip(host) {
        return labels.join(".");
    }
    let last_two = labels[labels.len() - 2..].join(".");
    let keep = if SECOND_LEVEL.contains(&last_two.as_str()) {
        3
    } else {
        2
    };
    labels[labels.len().saturating_sub(keep)..].join(".")
}

/// The host a link's visible text names, if the text looks like a URL or a
/// bare domain ("https://bank.example", "paypal.com/login", "www.x.org").
pub(crate) fn text_host(text: &str) -> Option<String> {
    let text = text
        .trim()
        .trim_end_matches(['.', ',', ';', ':', '!', '?', ')']);
    if text.is_empty() || text.chars().any(char::is_whitespace) {
        return None;
    }
    let lower = text.to_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return url_host(text);
    }
    if text.contains('@') {
        return None; // an address, not a site
    }
    let has_path = text.contains('/');
    let host = lower.split(['/', '?', '#']).next()?;
    let host = host.split(':').next()?.trim_end_matches('.');
    let labels: Vec<&str> = host.split('.').collect();
    if labels.len() < 2
        || labels
            .iter()
            .any(|l| l.is_empty() || !l.chars().all(|c| c.is_alphanumeric() || c == '-'))
    {
        return None;
    }
    let tld = labels[labels.len() - 1];
    if tld.chars().count() < 2 || !tld.chars().all(char::is_alphabetic) {
        return None;
    }
    // "report.pdf" is a file, unless written like an address.
    if !has_path && !lower.starts_with("www.") && FILE_ENDINGS.contains(&tld) {
        return None;
    }
    Some(host.to_owned())
}

/// What's wrong with a link (`href` as written, `text` its visible text).
pub(crate) fn check_link(href: &str, text: &str) -> Option<LinkIssue> {
    let real = url_host(href)?;
    if is_ip(&real) {
        return Some(LinkIssue::IpAddress(real));
    }
    if is_lookalike(&real) {
        return Some(LinkIssue::Lookalike(real));
    }
    let shown = text_host(text)?;
    (registrable_domain(&shown) != registrable_domain(&real))
        .then_some(LinkIssue::Mismatch { shown, real })
}

fn decode_entities(s: &str) -> String {
    s.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", "\u{a0}")
        .replace("&amp;", "&")
}

/// The value of `name` in a serialized start tag (`<a href="…" …>`).
fn attribute(tag: &str, name: &str) -> Option<String> {
    let mut rest = tag;
    while let Some(i) = rest.find('=') {
        let before = rest[..i].trim_end();
        let key = before
            .rsplit(|c: char| c.is_whitespace())
            .next()
            .unwrap_or("");
        let after = rest[i + 1..].trim_start();
        let (value, tail) = match after.chars().next() {
            Some(q @ ('"' | '\'')) => {
                let end = after[1..].find(q).map_or(after.len(), |e| e + 1);
                (&after[1..end], after.get(end + 1..).unwrap_or(""))
            }
            _ => {
                let end = after
                    .find(|c: char| c.is_whitespace() || c == '>')
                    .unwrap_or(after.len());
                (&after[..end], &after[end..])
            }
        };
        if key.eq_ignore_ascii_case(name) {
            return Some(decode_entities(value));
        }
        rest = tail;
    }
    None
}

/// End of the tag starting at `start` (index just past `>`), skipping quoted
/// attribute values.
pub(crate) fn tag_end(html: &str, start: usize) -> usize {
    let bytes = html.as_bytes();
    let mut quote = None;
    let mut i = start + 1;
    while i < bytes.len() {
        let b = bytes[i];
        match quote {
            Some(q) if b == q => quote = None,
            Some(_) => {}
            None if b == b'"' || b == b'\'' => quote = Some(b),
            None if b == b'>' => return i + 1,
            None => {}
        }
        i += 1;
    }
    bytes.len()
}

pub(crate) fn tag_name(tag: &str) -> String {
    tag.trim_start_matches('<')
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric() || *c == '/')
        .collect::<String>()
        .to_ascii_lowercase()
}

fn marker(issue: &LinkIssue) -> String {
    let mut host = String::new();
    crate::escape_into(&mut host, issue.host());
    format!(
        concat!(
            "<span class=\"tern-link-warning\" style=\"display:inline-block;margin:0 0 0 4px;",
            "padding:0 5px;border-radius:4px;border:1px solid #e0a030;background:#fff4dc;",
            "color:#7a4100;font:600 11px/1.6 system-ui,sans-serif;white-space:nowrap;",
            "text-decoration:none;vertical-align:baseline\">\u{26a0}\u{fe0e} \u{2192} {}</span>"
        ),
        host
    )
}

/// Mark suspicious links in sanitized HTML. Returns the new HTML and the
/// number of links marked.
pub(crate) fn mark_links(html: &str) -> (String, u32) {
    if !html.contains("<a ") {
        return (html.to_owned(), 0);
    }
    let mut out = String::with_capacity(html.len() + 256);
    let mut count = 0;
    let mut i = 0;
    // The open link: its href and the visible text so far.
    let mut link: Option<(String, String)> = None;
    while i < html.len() {
        let Some(lt) = html[i..].find('<').map(|p| p + i) else {
            if let Some((_, text)) = &mut link {
                text.push_str(&html[i..]);
            }
            out.push_str(&html[i..]);
            break;
        };
        if let Some((_, text)) = &mut link {
            text.push_str(&html[i..lt]);
        }
        out.push_str(&html[i..lt]);
        let end = tag_end(html, lt);
        let tag = &html[lt..end];
        out.push_str(tag);
        i = end;
        match tag_name(tag).as_str() {
            // Raw text: copy through to its end tag.
            name @ ("style" | "script" | "textarea" | "title") => {
                let close = format!("</{name}");
                let stop = html[i..]
                    .to_ascii_lowercase()
                    .find(&close)
                    .map_or(html.len(), |p| p + i);
                out.push_str(&html[i..stop]);
                i = stop;
            }
            "a" => link = attribute(tag, "href").map(|href| (href, String::new())),
            "/a" => {
                if let Some((href, text)) = link.take()
                    && let Some(issue) = check_link(&href, &decode_entities(&text))
                {
                    count += 1;
                    out.push_str(&marker(&issue));
                }
            }
            // Alt text of linked images doesn't count as visible text.
            _ => {}
        }
    }
    (out, count)
}
