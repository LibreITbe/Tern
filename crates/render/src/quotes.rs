//! Folding the quoted history under a reply.
//!
//! Runs over ammonia's serialized output (well-formed: every non-void element
//! is closed, attribute values quoted), so a small scanner builds enough of a
//! tree. The quote is wrapped in `<details class="tern-quote">` with a wordless
//! `•••` summary: the browser opens and closes it without any script, so the
//! reader's iframe stays script-free.
//!
//! What counts as the quoted history (the earliest of these wins):
//! - the last outermost `<blockquote>` with (almost) nothing after it: Gmail,
//!   Apple Mail, Thunderbird. A reply written *under* or between quotes
//!   (interleaved) has text after them and is left alone;
//! - an Outlook header block ("From: … Sent: … Subject: …", also Dutch,
//!   French, German and a few more) or an "-----Original Message-----" line.
//!
//! The fold runs from that element to the end of its parent, so whatever
//! follows it (older replies, footers of the quoted mail) folds too. Short
//! quotes (< [`MIN_QUOTED`] visible characters) stay open.

const VOID: &[&str] = &[
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track",
    "wbr",
];

/// Parents a `<details>` may be put into without the browser moving it.
const FLOW_PARENTS: &[&str] = &[
    "div",
    "td",
    "th",
    "section",
    "article",
    "center",
    "blockquote",
    "li",
    "font",
    "body",
    "main",
    "aside",
];

/// Fewer visible characters than this in the quote: not worth folding.
const MIN_QUOTED: usize = 120;
/// More visible characters than this after a blockquote: the reply continues
/// below it (bottom-posting or interleaved), so it isn't folded.
const MAX_AFTER: usize = 40;

const FROM_LABELS: &[&str] = &[
    "from:", "van:", "de:", "von:", "da:", "fra:", "från:", "od:", "de :",
];
const SENT_LABELS: &[&str] = &[
    "sent:",
    "date:",
    "verzonden:",
    "datum:",
    "envoyé :",
    "envoyé:",
    "gesendet:",
    "inviato:",
    "enviado:",
    "sendt:",
    "skickat:",
    "wysłano:",
];
const SUBJECT_LABELS: &[&str] = &[
    "subject:",
    "onderwerp:",
    "objet :",
    "objet:",
    "betreff:",
    "oggetto:",
    "asunto:",
    "assunto:",
    "emne:",
    "ämne:",
    "temat:",
];
const ORIGINAL_LINES: &[&str] = &[
    "original message",
    "oorspronkelijk bericht",
    "origineel bericht",
    "message d'origine",
    "ursprüngliche nachricht",
    "messaggio originale",
    "mensaje original",
];

pub(crate) const SUMMARY: &str = "<summary>\u{2022}\u{2022}\u{2022}</summary>";

#[derive(Debug)]
struct El {
    name: String,
    start: usize,
    /// Index just past the closing tag (== end of the start tag for void elements).
    end: usize,
    /// Index of the closing tag's `<` (== `end` for void elements).
    close: usize,
    parent: Option<usize>,
    /// Nothing (no element, no visible text) comes before it inside its parent.
    first: bool,
}

#[derive(Debug)]
struct Text {
    start: usize,
    /// Decoded, lower-cased text.
    lower: String,
    visible: usize,
    parent: Option<usize>,
}

fn decode(raw: &str) -> String {
    raw.replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
}

fn visible(s: &str) -> usize {
    s.chars().filter(|c| !c.is_whitespace()).count()
}

fn push_text(texts: &mut Vec<Text>, seen: &mut [bool], stack: &[usize], start: usize, raw: &str) {
    let lower = decode(raw).to_lowercase();
    let v = visible(&lower);
    if v == 0 {
        return;
    }
    if let Some(last) = seen.last_mut() {
        *last = true;
    }
    texts.push(Text {
        start,
        lower,
        visible: v,
        parent: stack.last().copied(),
    });
}

fn parse(html: &str) -> (Vec<El>, Vec<Text>) {
    let mut els: Vec<El> = Vec::new();
    let mut texts: Vec<Text> = Vec::new();
    let mut stack: Vec<usize> = Vec::new();
    // Per open element (and the root): has something come before the next child?
    let mut seen: Vec<bool> = vec![false];
    let mut i = 0;
    while i < html.len() {
        let Some(lt) = html[i..].find('<').map(|p| p + i) else {
            push_text(&mut texts, &mut seen, &stack, i, &html[i..]);
            break;
        };
        if lt > i {
            push_text(&mut texts, &mut seen, &stack, i, &html[i..lt]);
        }
        let end = crate::links::tag_end(html, lt);
        let tag = &html[lt..end];
        i = end;
        let name = crate::links::tag_name(tag);
        if name.is_empty() {
            continue;
        }
        if let Some(closing) = name.strip_prefix('/') {
            if let Some(pos) = stack.iter().rposition(|&e| els[e].name == closing) {
                while stack.len() > pos {
                    let e = stack.pop().expect("non-empty");
                    seen.pop();
                    els[e].close = lt;
                    els[e].end = end;
                }
            }
            continue;
        }
        let parent = stack.last().copied();
        let first = !*seen.last().unwrap_or(&true);
        if let Some(last) = seen.last_mut() {
            *last = true;
        }
        let idx = els.len();
        els.push(El {
            name: name.clone(),
            start: lt,
            end,
            close: end,
            parent,
            first,
        });
        if VOID.contains(&name.as_str()) || tag.ends_with("/>") {
            continue;
        }
        if matches!(name.as_str(), "style" | "script" | "textarea" | "title") {
            let close = format!("</{name}");
            let stop = html[i..]
                .to_ascii_lowercase()
                .find(&close)
                .map_or(html.len(), |p| p + i);
            els[idx].close = stop;
            els[idx].end = if stop < html.len() {
                crate::links::tag_end(html, stop)
            } else {
                html.len()
            };
            i = els[idx].end;
            continue;
        }
        stack.push(idx);
        seen.push(false);
    }
    // Unclosed at the end: they run to the end of the input.
    for e in stack {
        els[e].close = html.len();
        els[e].end = html.len();
    }
    (els, texts)
}

fn has_ancestor(els: &[El], mut at: Option<usize>, name: &str) -> bool {
    while let Some(p) = at {
        if els[p].name == name {
            return true;
        }
        at = els[p].parent;
    }
    false
}

fn text_between(texts: &[Text], from: usize, to: usize) -> usize {
    texts
        .iter()
        .filter(|t| t.start >= from && t.start < to)
        .map(|t| t.visible)
        .sum()
}

/// Where a fold starting at element `e` ends: its parent's closing tag, or the end.
fn fold_end(els: &[El], e: usize, len: usize) -> Option<usize> {
    match els[e].parent {
        None => Some(len),
        Some(p) if FLOW_PARENTS.contains(&els[p].name.as_str()) => Some(els[p].close),
        Some(_) => None,
    }
}

/// The last outermost blockquote with (almost) nothing after it.
fn blockquote_fold(html: &str, els: &[El], texts: &[Text]) -> Option<(usize, usize)> {
    let (e, _) = els
        .iter()
        .enumerate()
        .rfind(|(_, el)| el.name == "blockquote" && !has_ancestor(els, el.parent, "blockquote"))?;
    if text_between(texts, els[e].end, html.len()) > MAX_AFTER {
        return None;
    }
    Some((els[e].start, fold_end(els, e, html.len())?))
}

fn starts_with_any(s: &str, labels: &[&str]) -> bool {
    labels.iter().any(|l| s.starts_with(l))
}

/// An Outlook-style header block ("From: … Sent: … Subject: …") or an
/// "-----Original Message-----" line: the first one.
fn header_fold(html: &str, els: &[El], texts: &[Text]) -> Option<(usize, usize)> {
    for (n, t) in texts.iter().enumerate() {
        let s = t.lower.trim_start();
        let original = s.starts_with("---") && ORIGINAL_LINES.iter().any(|o| s.contains(o));
        if !original {
            if !starts_with_any(s, FROM_LABELS) {
                continue;
            }
            // The next few hundred characters hold the other header labels.
            let mut ahead = String::new();
            for next in &texts[n..] {
                ahead.push('\n');
                ahead.push_str(next.lower.trim());
                if ahead.len() > 800 {
                    break;
                }
            }
            let line_starts = |labels: &[&str]| {
                ahead
                    .split('\n')
                    .any(|piece| starts_with_any(piece.trim_start(), labels))
            };
            if !(line_starts(SENT_LABELS) && line_starts(SUBJECT_LABELS)) {
                continue;
            }
        }
        // The block holding the label, climbing out of wrappers it opens.
        let mut at = t.parent;
        while let Some(e) = at {
            if matches!(els[e].name.as_str(), "p" | "div" | "table") {
                break;
            }
            at = els[e].parent;
        }
        let mut e = at?;
        while els[e].first
            && let Some(p) = els[e].parent
            && els[p].name == "div"
            && els[p].parent.is_some()
        {
            e = p;
        }
        if let Some(end) = fold_end(els, e, html.len()) {
            return Some((els[e].start, end));
        }
    }
    None
}

/// Wrap the quoted history of one sanitized HTML part in a closed `<details>`.
/// Returns the HTML and whether anything was folded.
pub(crate) fn fold_html(html: &str) -> (String, bool) {
    let lower = html.to_ascii_lowercase();
    if !lower.contains("<blockquote") && !lower.contains(':') && !lower.contains("---") {
        return (html.to_owned(), false);
    }
    let (els, texts) = parse(html);
    let fold = [
        blockquote_fold(html, &els, &texts),
        header_fold(html, &els, &texts),
    ]
    .into_iter()
    .flatten()
    .min_by_key(|(start, _)| *start);
    let Some((start, end)) = fold else {
        return (html.to_owned(), false);
    };
    // Nothing of its own before the quote (a bare forward): keep it all open.
    if end <= start
        || text_between(&texts, 0, start) == 0
        || text_between(&texts, start, end) < MIN_QUOTED
    {
        return (html.to_owned(), false);
    }
    let mut out = String::with_capacity(html.len() + 96);
    out.push_str(&html[..start]);
    out.push_str("<details class=\"tern-quote\">");
    out.push_str(SUMMARY);
    out.push_str(&html[start..end]);
    out.push_str("</details>");
    out.push_str(&html[end..]);
    (out, true)
}

/// Plain text: the trailing run of `>` lines (blank lines allowed inside),
/// at least three of them. Returns (before, quoted) or `None`.
pub(crate) fn split_text(text: &str) -> Option<(&str, &str)> {
    let mut start = None;
    let mut quoted = 0;
    let mut offset = text.len();
    for line in text.split_inclusive('\n').rev() {
        offset -= line.len();
        let l = line.trim();
        if l.is_empty() {
            continue;
        }
        if l.starts_with('>') {
            start = Some(offset);
            quoted += 1;
        } else {
            break;
        }
    }
    let start = start?;
    if quoted < 3 || visible(&text[start..]) < MIN_QUOTED {
        return None;
    }
    Some((&text[..start], &text[start..]))
}
