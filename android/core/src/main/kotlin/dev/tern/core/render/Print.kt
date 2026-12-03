package dev.tern.core.render

/*
 * Print documents (port of tern-render's print.rs): one or more messages, each with a header
 * block (subject, from, to/cc, date) and its sanitized body, on a light page with readable
 * fonts whatever the app's theme. Same CSP as the reader; bodies are the reader's rendered
 * documents (see [render]), so remote images are in only when the user allowed them.
 */

/** Header block labels, in the UI's language. */
data class PrintLabels(val from: String, val to: String, val cc: String, val date: String)

/** One message to print. Header values are plain text (escaped here). */
data class PrintMessage(
    val subject: String,
    val from: String,
    val to: String,
    val cc: String,
    val date: String,
    /** A document produced by [render] (its body is taken). */
    val document: String,
)

/** The body of a document made by [render] (already sanitized). */
private fun renderedBody(document: String): String {
    val b = document.indexOf("<body>")
    val start = if (b < 0) 0 else b + "<body>".length
    val e = document.lastIndexOf("</body>")
    val end = if (e < 0) document.length else e
    return if (end >= start) document.substring(start, end) else ""
}

/**
 * A complete print document. The first message's subject is the title; in a conversation
 * each message repeats its own subject only if it differs.
 */
fun printDocument(labels: PrintLabels, messages: List<PrintMessage>): String {
    val title = messages.firstOrNull()?.subject ?: ""
    val out = StringBuilder()
    out.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
    out.append("<meta http-equiv=\"Content-Security-Policy\" content=\"")
    out.append(MAIL_CSP)
    out.append("\"><base target=\"_blank\"><title>")
    escapeInto(out, title)
    out.append("</title><style>")
    out.append(PRINT_CSS)
    out.append("</style></head><body>")
    out.append("<h1 id=\"tern-print-title\">")
    escapeInto(out, title)
    out.append("</h1>")
    for (m in messages) {
        out.append("<section class=\"tern-print-message\"><table id=\"tern-print-head\">")
        if (m.subject != title) row(out, "", m.subject)
        row(out, labels.from, m.from)
        if (m.to.isNotEmpty()) row(out, labels.to, m.to)
        if (m.cc.isNotEmpty()) row(out, labels.cc, m.cc)
        row(out, labels.date, m.date)
        out.append("</table><div class=\"tern-print-body\">")
        out.append(renderedBody(m.document))
        out.append("</div></section>")
    }
    out.append("</body></html>")
    return out.toString()
}

private fun row(out: StringBuilder, label: String, value: String) {
    out.append("<tr><th>")
    escapeInto(out, label)
    out.append("</th><td>")
    escapeInto(out, value)
    out.append("</td></tr>")
}

/**
 * Light page, dark text, system fonts; header styles are `!important` with id selectors so
 * a message's own `<style>` can't hide or restyle them.
 */
private const val PRINT_CSS =
    "@page{margin:16mm 14mm}" +
        "html{color-scheme:light;background:#fff}" +
        "body{margin:16px;font-family:system-ui,-apple-system,'Segoe UI',Roboto,'Noto Sans',sans-serif;" +
        "font-size:11pt;line-height:1.45;color:#111;background:#fff;overflow-wrap:anywhere}" +
        "#tern-print-title{font-size:16pt!important;font-weight:600!important;margin:0 0 12px!important;" +
        "color:#000!important;display:block!important;visibility:visible!important}" +
        ".tern-print-message{break-inside:auto;margin:0 0 20px;padding-top:12px;border-top:1px solid #999}" +
        "#tern-print-head{display:table!important;visibility:visible!important;border-collapse:collapse!important;" +
        "margin:0 0 12px!important;font-size:10pt!important;color:#000!important;background:#fff!important;" +
        "break-inside:avoid;break-after:avoid}" +
        "#tern-print-head th{display:table-cell!important;text-align:left!important;font-weight:600!important;" +
        "padding:1px 12px 1px 0!important;vertical-align:top!important;color:#444!important;white-space:nowrap}" +
        "#tern-print-head td{display:table-cell!important;padding:1px 0!important;color:#000!important}" +
        "img{max-width:100%;height:auto}" +
        "pre.tern-plain{white-space:pre-wrap;font-family:inherit;margin:0}" +
        "a{color:#0645ad}"
