package dev.tern.core.render

/*
 * Phishing hints for links in sanitized mail HTML (port of tern-render's links.rs).
 *
 * Runs over the sanitizer's serialized output (well-formed, attribute values quoted, text
 * escaped), so a small tag scanner is enough. A link is suspicious when:
 * - its visible text looks like a URL or domain whose registrable domain differs from the
 *   one the `href` really goes to ("paypal.com" → evil.example);
 * - its `href` host is a raw IP address, or an IDN (punycode `xn--` or non-ASCII) name that
 *   can imitate another.
 *
 * Each suspicious link gets a small inline-styled marker after it naming the real
 * destination (no words, so it needs no translation).
 */

/** Second-level suffixes under which names are registered one level deeper. */
private val SECOND_LEVEL = setOf(
    "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk", "net.uk", "sch.uk",
    "com.au", "net.au", "org.au", "edu.au", "gov.au", "co.nz", "org.nz", "net.nz", "govt.nz",
    "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp", "co.kr", "or.kr", "com.br", "net.br",
    "org.br", "gov.br", "com.cn", "net.cn", "org.cn", "gov.cn", "com.tw", "com.hk", "com.sg",
    "com.my", "co.in", "net.in", "org.in", "gov.in", "co.za", "org.za", "gov.za", "com.mx",
    "com.ar", "com.tr", "gov.tr", "co.il", "org.il", "com.ua", "co.id", "co.th", "com.ph",
    "com.vn", "com.pk", "com.eg", "com.sa", "com.ng", "co.ke", "com.co", "com.pe", "gv.at",
    "co.at", "or.at",
)

/** Visible text ending like a file name, not a domain ("report.pdf"). */
private val FILE_ENDINGS = setOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt", "csv",
    "rtf", "jpg", "jpeg", "png", "gif", "webp", "svg", "html", "htm", "ics", "vcf", "eml",
    "msg", "mp3", "mp4", "wav", "avi", "zip", "rar", "gz", "tgz", "7z", "exe", "msi", "json",
    "xml",
)

/** Why a link is marked. */
internal sealed class LinkIssue {
    abstract val host: String

    /** The text names another site than the one the link opens. */
    data class Mismatch(val shown: String, val real: String) : LinkIssue() {
        override val host get() = real
    }

    /** The link goes to a numeric address. */
    data class IpAddress(override val host: String) : LinkIssue()

    /** The link goes to an internationalized name (possible lookalike). */
    data class Lookalike(override val host: String) : LinkIssue()
}

/**
 * Lowercased host of an http(s) URL (userinfo, port, path dropped; percent-escapes
 * decoded), or null for other schemes.
 */
internal fun urlHost(url: String): String? {
    val u = url.rTrim()
    val lower = u.asciiLower()
    val rest = when {
        lower.startsWith("https://") -> u.substring(8)
        lower.startsWith("http://") -> u.substring(7)
        else -> return null
    }
    // Browsers treat backslashes like slashes in http(s) URLs.
    val end = rest.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
    val authority = if (end < 0) rest else rest.substring(0, end)
    // "https://paypal.com@evil.example/": everything before the last @ is userinfo.
    val hostPort = authority.substringAfterLast('@')
    val host = if (hostPort.startsWith("[")) {
        "[" + hostPort.substring(1).substringBefore(']') + "]"
    } else {
        hostPort.substringBefore(':')
    }
    val decoded = percentDecode(host).lowercase().trimEnd('.')
    return decoded.ifEmpty { null }
}

private fun isIp(host: String): Boolean {
    if (host.startsWith("[")) return true
    // Dotted quads, but also the decimal / hex forms browsers accept
    // ("http://3232235777/", "0xC0.0xA8.1.1").
    return host.split('.').all { part ->
        part.isNotEmpty() && (
            part.all { it in '0'..'9' } ||
                (part.startsWith("0x") && part.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
            )
    }
}

private fun isLookalike(host: String): Boolean =
    host.any { it.code >= 0x80 } || host.split('.').any { it.startsWith("xn--") }

/** The name a site registers ("mail.example.co.uk" → "example.co.uk"). */
internal fun registrableDomain(host: String): String {
    val labels = host.split('.').filter { it.isNotEmpty() }
    if (labels.size <= 2 || isIp(host)) return labels.joinToString(".")
    val lastTwo = labels.subList(labels.size - 2, labels.size).joinToString(".")
    val keep = if (lastTwo in SECOND_LEVEL) 3 else 2
    return labels.subList(maxOf(0, labels.size - keep), labels.size).joinToString(".")
}

/**
 * The host a link's visible text names, if the text looks like a URL or a bare domain
 * ("https://bank.example", "paypal.com/login", "www.x.org").
 */
internal fun textHost(text: String): String? {
    val t = text.rTrim().trimEnd('.', ',', ';', ':', '!', '?', ')')
    if (t.isEmpty() || t.any(::isRustWhitespace)) return null
    val lower = t.lowercase()
    if (lower.startsWith("http://") || lower.startsWith("https://")) return urlHost(t)
    if ('@' in t) return null // an address, not a site
    val hasPath = '/' in t
    val first = lower.split('/', '?', '#').first()
    val host = first.split(':').first().trimEnd('.')
    val labels = host.split('.')
    if (labels.size < 2 || labels.any { l -> l.isEmpty() || !l.all { it.isLetterOrDigit() || it == '-' } }) {
        return null
    }
    val tld = labels.last()
    if (tld.codePointCount(0, tld.length) < 2 || !tld.all { it.isLetter() }) return null
    // "report.pdf" is a file, unless written like an address.
    if (!hasPath && !lower.startsWith("www.") && tld in FILE_ENDINGS) return null
    return host
}

/** What's wrong with a link (`href` as written, `text` its visible text). */
internal fun checkLink(href: String, text: String): LinkIssue? {
    val real = urlHost(href) ?: return null
    if (isIp(real)) return LinkIssue.IpAddress(real)
    if (isLookalike(real)) return LinkIssue.Lookalike(real)
    val shown = textHost(text) ?: return null
    return if (registrableDomain(shown) != registrableDomain(real)) LinkIssue.Mismatch(shown, real) else null
}

private fun decodeEntities(s: String): String =
    s.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")

/** The value of [name] in a serialized start tag (`<a href="…" …>`). */
private fun attribute(tag: String, name: String): String? {
    var rest = tag
    while (true) {
        val i = rest.indexOf('=')
        if (i < 0) return null
        val before = rest.substring(0, i).rTrimEnd()
        val key = before.substring(before.indexOfLast(::isRustWhitespace) + 1)
        val after = rest.substring(i + 1).trimStart(::isRustWhitespace)
        val value: String
        val tail: String
        val q = after.firstOrNull()
        if (q == '"' || q == '\'') {
            val e = after.indexOf(q, 1)
            val end = if (e < 0) after.length else e
            value = after.substring(1, maxOf(1, end))
            tail = if (end + 1 <= after.length) after.substring(end + 1) else ""
        } else {
            val e = after.indexOfFirst { isRustWhitespace(it) || it == '>' }
            val end = if (e < 0) after.length else e
            value = after.substring(0, end)
            tail = after.substring(end)
        }
        if (key.equals(name, ignoreCase = true) && key.all { it.code < 0x80 }) return decodeEntities(value)
        rest = tail
    }
}

/** End of the tag starting at [start] (index just past `>`), skipping quoted values. */
private fun tagEnd(html: String, start: Int): Int {
    var quote: Char? = null
    var i = start + 1
    while (i < html.length) {
        val b = html[i]
        if (quote != null) {
            if (b == quote) quote = null
        } else if (b == '"' || b == '\'') {
            quote = b
        } else if (b == '>') {
            return i + 1
        }
        i++
    }
    return html.length
}

private fun tagName(tag: String): String =
    tag.trimStart('<').takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '/' }.asciiLower()

private fun marker(issue: LinkIssue): String {
    val host = escapeHtml(issue.host)
    return "<span class=\"tern-link-warning\" style=\"display:inline-block;margin:0 0 0 4px;" +
        "padding:0 5px;border-radius:4px;border:1px solid #e0a030;background:#fff4dc;" +
        "color:#7a4100;font:600 11px/1.6 system-ui,sans-serif;white-space:nowrap;" +
        "text-decoration:none;vertical-align:baseline\">⚠︎ → $host</span>"
}

/** Whether sanitized HTML has a link whose text names another place than it goes to. */
fun hasMisleadingLinks(html: String): Boolean = markLinks(html).second > 0

/** Mark suspicious links in sanitized HTML. Returns the new HTML and the number marked. */
internal fun markLinks(html: String): Pair<String, Int> {
    if (!html.contains("<a ")) return html to 0
    val out = StringBuilder(html.length + 256)
    val lowerHtml by lazy { html.asciiLower() }
    var count = 0
    var i = 0
    // The open link: its href and the visible text so far.
    var linkHref: String? = null
    var linkText: StringBuilder? = null
    while (i < html.length) {
        val lt = html.indexOf('<', i)
        if (lt < 0) {
            linkText?.append(html, i, html.length)
            out.append(html, i, html.length)
            break
        }
        linkText?.append(html, i, lt)
        out.append(html, i, lt)
        val end = tagEnd(html, lt)
        val tag = html.substring(lt, end)
        out.append(tag)
        i = end
        when (val name = tagName(tag)) {
            // Raw text: copy through to its end tag.
            "style", "script", "textarea", "title" -> {
                val p = lowerHtml.indexOf("</$name", i)
                val stop = if (p < 0) html.length else p
                out.append(html, i, stop)
                i = stop
            }
            "a" -> {
                val href = attribute(tag, "href")
                linkHref = href
                linkText = if (href != null) StringBuilder() else null
            }
            "/a" -> {
                val href = linkHref
                val text = linkText
                linkHref = null
                linkText = null
                if (href != null && text != null) {
                    val issue = checkLink(href, decodeEntities(text.toString()))
                    if (issue != null) {
                        count++
                        out.append(marker(issue))
                    }
                }
            }
            // Alt text of linked images doesn't count as visible text.
            else -> Unit
        }
    }
    return out.toString() to count
}
