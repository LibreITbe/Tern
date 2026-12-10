//! Print documents: one or more messages, each with a header block (subject,
//! from, to/cc, date) and its sanitized body, on a light page with readable
//! fonts whatever the app's theme. Same CSP as the reader; bodies are the
//! reader's rendered documents (see [`crate::render`]), so remote images are
//! in only when the user allowed them for that message.

use crate::{MAIL_CSP, escape_into};

/// Header block labels, in the UI's language.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PrintLabels {
    pub from: String,
    pub to: String,
    pub cc: String,
    pub date: String,
}

/// One message to print. Header values are plain text (escaped here).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PrintMessage {
    pub subject: String,
    pub from: String,
    pub to: String,
    pub cc: String,
    pub date: String,
    /// A document produced by [`crate::render`] (its body is taken).
    pub document: String,
}

/// The body of a document made by [`crate::render`] (already sanitized).
fn rendered_body(document: &str) -> &str {
    let start = document.find("<body>").map_or(0, |i| i + "<body>".len());
    let end = document.rfind("</body>").unwrap_or(document.len());
    document.get(start..end.max(start)).unwrap_or_default()
}

/// A complete print document. The first message's subject is the title; in
/// a conversation each message repeats its own subject only if it differs.
pub fn print_document(labels: &PrintLabels, messages: &[PrintMessage]) -> String {
    let title = messages.first().map(|m| m.subject.as_str()).unwrap_or("");
    let mut out = String::new();
    out.push_str("<!DOCTYPE html><html><head><meta charset=\"utf-8\">");
    out.push_str("<meta http-equiv=\"Content-Security-Policy\" content=\"");
    out.push_str(MAIL_CSP);
    out.push_str("\"><base target=\"_blank\"><title>");
    escape_into(&mut out, title);
    out.push_str("</title><style>");
    out.push_str(PRINT_CSS);
    out.push_str("</style></head><body>");
    out.push_str("<h1 id=\"tern-print-title\">");
    escape_into(&mut out, title);
    out.push_str("</h1>");
    for m in messages {
        out.push_str("<section class=\"tern-print-message\"><table id=\"tern-print-head\">");
        if m.subject != title {
            row(&mut out, "", &m.subject);
        }
        row(&mut out, &labels.from, &m.from);
        if !m.to.is_empty() {
            row(&mut out, &labels.to, &m.to);
        }
        if !m.cc.is_empty() {
            row(&mut out, &labels.cc, &m.cc);
        }
        row(&mut out, &labels.date, &m.date);
        out.push_str("</table><div class=\"tern-print-body\">");
        // Folded quotes print open (a closed <details> would hide them on paper).
        out.push_str(&rendered_body(&m.document).replace(
            "<details class=\"tern-quote\">",
            "<details class=\"tern-quote\" open>",
        ));
        out.push_str("</div></section>");
    }
    out.push_str("</body></html>");
    out
}

fn row(out: &mut String, label: &str, value: &str) {
    out.push_str("<tr><th>");
    escape_into(out, label);
    out.push_str("</th><td>");
    escape_into(out, value);
    out.push_str("</td></tr>");
}

/// Light page, dark text, system fonts; header styles are `!important` with
/// id selectors so a message's own `<style>` can't hide or restyle them.
const PRINT_CSS: &str = concat!(
    "details.tern-quote>summary{display:none}",
    "@page{margin:16mm 14mm}",
    "html{color-scheme:light;background:#fff}",
    "body{margin:16px;font-family:system-ui,-apple-system,'Segoe UI',Roboto,'Noto Sans',sans-serif;",
    "font-size:11pt;line-height:1.45;color:#111;background:#fff;overflow-wrap:anywhere}",
    "#tern-print-title{font-size:16pt!important;font-weight:600!important;margin:0 0 12px!important;",
    "color:#000!important;display:block!important;visibility:visible!important}",
    ".tern-print-message{break-inside:auto;margin:0 0 20px;padding-top:12px;border-top:1px solid #999}",
    "#tern-print-head{display:table!important;visibility:visible!important;border-collapse:collapse!important;",
    "margin:0 0 12px!important;font-size:10pt!important;color:#000!important;background:#fff!important;",
    "break-inside:avoid;break-after:avoid}",
    "#tern-print-head th{display:table-cell!important;text-align:left!important;font-weight:600!important;",
    "padding:1px 12px 1px 0!important;vertical-align:top!important;color:#444!important;white-space:nowrap}",
    "#tern-print-head td{display:table-cell!important;padding:1px 0!important;color:#000!important}",
    "img{max-width:100%;height:auto}",
    "pre.tern-plain{white-space:pre-wrap;font-family:inherit;margin:0}",
    "a{color:#0645ad}",
);

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    #[test]
    fn print_document_has_headers_bodies_and_the_csp() {
        let body = crate::render(
            &[crate::BodyChunk::Html(
                "<p onclick=\"x()\">Hi <img src=\"https://t.example/p.gif\"></p><script>alert(1)</script>".into(),
            )],
            &HashMap::new(),
            &HashMap::new(),
        );
        let labels = PrintLabels {
            from: "From".into(),
            to: "To".into(),
            cc: "Cc".into(),
            date: "Date".into(),
        };
        let msg = |subject: &str| PrintMessage {
            subject: subject.into(),
            from: "Alice <alice@example.org>".into(),
            to: "bob@example.org".into(),
            cc: String::new(),
            date: "26 November 2026 10:00".into(),
            document: body.document.clone(),
        };
        let doc = print_document(&labels, &[msg("Lunch <b>"), msg("Re: Lunch")]);
        assert!(doc.contains(MAIL_CSP));
        assert!(doc.contains("<title>Lunch &lt;b&gt;</title>"));
        assert!(doc.contains("Alice &lt;alice@example.org&gt;"));
        assert!(doc.contains("<th>Date</th><td>26 November 2026 10:00</td>"));
        assert!(!doc.contains("<th>Cc</th>"), "empty Cc is left out");
        assert!(
            doc.contains("<td>Re: Lunch</td>"),
            "a differing subject is shown"
        );
        assert_eq!(doc.matches("<p>Hi ").count(), 2);
        assert!(!doc.contains("script") && !doc.contains("onclick") && !doc.contains("t.example"));
        assert_eq!(doc.matches("<body>").count(), 1);
    }
}
