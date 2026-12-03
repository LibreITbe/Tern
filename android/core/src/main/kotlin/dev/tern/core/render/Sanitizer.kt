package dev.tern.core.render

import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/*
 * A small re-implementation of the parts of Rust's `ammonia` that Tern uses, on top of
 * jsoup's HTML5 parser. The rules (allowed tags and attributes, URL scheme checks, the
 * order in which the attribute filter, relative-URL check, style filter and class filter
 * run) follow ammonia 4.2 so that the Kotlin port sanitizes like the desktop app.
 *
 * Input is parsed as a fragment in a `<div>` context (as ammonia does), walked without
 * recursion into a fresh tree of [HElem]/[HText] nodes that holds only what the policy
 * allows, and serialized by our own serializer (attribute values always double-quoted,
 * `& " < > U+00A0` escaped in attributes, `& < > U+00A0` in text; only `<style>` keeps
 * raw text).
 */

internal sealed class HNode

internal class HText(val text: String) : HNode()

internal class HAttr(val name: String, var value: String)

internal class HElem(
    val name: String,
    val attrs: MutableList<HAttr> = mutableListOf(),
    val children: MutableList<HNode> = mutableListOf(),
) : HNode() {
    fun attr(name: String): String? = attrs.firstOrNull { it.name == name }?.value
}

/** `(element, attribute, value) -> new value`, or null to drop the attribute. */
internal typealias AttributeFilter = (element: String, attribute: String, value: String) -> String?

/** What ammonia's `Builder` holds, for the options Tern uses. */
internal class Policy(
    val tags: Set<String>,
    val cleanContentTags: Set<String>,
    val genericAttributes: Set<String>,
    val tagAttributes: Map<String, Set<String>>,
    val urlSchemes: Set<String>,
    /** `UrlRelative::Deny` (else PassThrough). */
    val denyRelative: Boolean,
    val linkRel: String? = "noopener noreferrer",
    val setTagAttributeValues: Map<String, Map<String, String>> = emptyMap(),
    val allowedClasses: Map<String, Set<String>> = emptyMap(),
    val styleProperties: Set<String>? = null,
    val attributeFilter: AttributeFilter? = null,
)

// ammonia's defaults (`Builder::default()`).
internal val DEFAULT_TAGS: Set<String> = setOf(
    "a", "abbr", "acronym", "area", "article", "aside", "b", "bdi",
    "bdo", "blockquote", "br", "caption", "center", "cite", "code",
    "col", "colgroup", "data", "dd", "del", "details", "dfn", "div",
    "dl", "dt", "em", "figcaption", "figure", "footer", "h1", "h2",
    "h3", "h4", "h5", "h6", "header", "hgroup", "hr", "i", "img",
    "ins", "kbd", "li", "map", "mark", "nav", "ol", "p", "pre",
    "q", "rp", "rt", "rtc", "ruby", "s", "samp", "small", "span",
    "strike", "strong", "sub", "summary", "sup", "table", "tbody",
    "td", "th", "thead", "time", "tr", "tt", "u", "ul", "var", "wbr",
)

internal val DEFAULT_CLEAN_CONTENT_TAGS: Set<String> = setOf("script", "style")

internal val DEFAULT_GENERIC_ATTRIBUTES: Set<String> = setOf("lang", "title")

internal val DEFAULT_TAG_ATTRIBUTES: Map<String, Set<String>> = mapOf(
    "a" to setOf("href", "hreflang"),
    "bdo" to setOf("dir"),
    "blockquote" to setOf("cite"),
    "col" to setOf("align", "char", "charoff", "span"),
    "colgroup" to setOf("align", "char", "charoff", "span"),
    "del" to setOf("cite", "datetime"),
    "hr" to setOf("align", "size", "width"),
    "img" to setOf("align", "alt", "height", "src", "width"),
    "ins" to setOf("cite", "datetime"),
    "ol" to setOf("start"),
    "q" to setOf("cite"),
    "table" to setOf("align", "char", "charoff", "summary"),
    "tbody" to setOf("align", "char", "charoff"),
    "td" to setOf("align", "char", "charoff", "colspan", "headers", "rowspan"),
    "tfoot" to setOf("align", "char", "charoff"),
    "th" to setOf("align", "char", "charoff", "colspan", "headers", "rowspan", "scope"),
    "thead" to setOf("align", "char", "charoff"),
    "tr" to setOf("align", "char", "charoff"),
)

internal val DEFAULT_URL_SCHEMES: Set<String> = setOf(
    "bitcoin", "ftp", "ftps", "geo", "http", "https", "im", "irc", "ircs", "magnet", "mailto",
    "mms", "mx", "news", "nntp", "openpgp4fpr", "sip", "sms", "smsto", "ssh", "tel", "url",
    "webcal", "wtai", "xmpp",
)

/** `tag_attributes` with extra attributes added per tag (ammonia's `add_tag_attributes`). */
internal fun tagAttributesWith(extra: Map<String, Set<String>>): Map<String, Set<String>> {
    val out = DEFAULT_TAG_ATTRIBUTES.toMutableMap()
    for ((tag, attrs) in extra) out[tag] = (out[tag] ?: emptySet()) + attrs
    return out
}

/** The default `Builder` (used for the plain-text alternative). */
internal fun defaultPolicy(): Policy = Policy(
    tags = DEFAULT_TAGS,
    cleanContentTags = DEFAULT_CLEAN_CONTENT_TAGS,
    genericAttributes = DEFAULT_GENERIC_ATTRIBUTES,
    tagAttributes = DEFAULT_TAG_ATTRIBUTES,
    urlSchemes = DEFAULT_URL_SCHEMES,
    denyRelative = false,
)

/**
 * Elements whose content never reaches the output. html5ever keeps a `<template>`'s
 * content outside the tree (so ammonia never sees it); jsoup makes it children.
 */
private val ALWAYS_DROPPED = setOf("template")

/** Elements serialized as raw text (their text isn't escaped). */
private val RAW_TEXT = setOf("style", "script", "xmp", "iframe", "noembed", "noframes", "plaintext")

private val VOID = setOf(
    "area", "base", "basefont", "bgsound", "br", "col", "embed", "frame", "hr", "img", "input",
    "keygen", "link", "meta", "param", "source", "track", "wbr",
)

/** Sanitize [html] by [policy] into a tree (the root's children are the fragment). */
internal fun cleanTree(html: String, policy: Policy): HElem {
    val root = HElem("#root")
    val nodes = Parser.parseFragment(html, Element("div"), "")
    val stack = ArrayDeque<Pair<Node, HElem>>()
    for (n in nodes.asReversed()) stack.addLast(n to root)
    while (stack.isNotEmpty()) {
        val (node, parent) = stack.removeLast()
        when (node) {
            // CDataNode is a TextNode too: its text is escaped like any other.
            is TextNode -> parent.children += HText(node.wholeText)
            // Raw text of elements such as <style> or <iframe>.
            is DataNode -> parent.children += HText(node.wholeData)
            is Element -> {
                val name = node.normalName()
                val ns = node.tag().namespace()
                val target: HElem
                if (ns != Parser.NamespaceHtml) {
                    // Foreign content (SVG, MathML): no SVG or MathML tag is ever allowed. As in
                    // ammonia's namespace check, `<svg>`/`<math>` themselves are unwrapped (their
                    // text stays) and every other foreign element goes with its content.
                    val unwrap = (ns == Parser.NamespaceSvg && name == "svg") ||
                        (ns == Parser.NamespaceMathml && name == "math")
                    if (!unwrap) continue
                    target = parent
                } else if (name in policy.cleanContentTags || name in ALWAYS_DROPPED) {
                    continue
                } else if (name in policy.tags) {
                    if (name in RAW_TEXT && !safeRawText(node, name)) continue
                    val el = HElem(name, cleanAttributes(node, name, policy))
                    parent.children += el
                    target = el
                } else {
                    target = parent
                }
                val kids = node.childNodes()
                for (i in kids.indices.reversed()) stack.addLast(kids[i] to target)
            }
            else -> Unit // comments, doctypes, declarations
        }
    }
    return root
}

/** A raw-text element must hold only text that can't end it early once serialized. */
private fun safeRawText(el: Element, name: String): Boolean {
    val close = "</$name"
    return el.childNodes().all { n ->
        when (n) {
            is DataNode -> !n.wholeData.containsAsciiIgnoreCase(close)
            is TextNode -> !n.wholeText.containsAsciiIgnoreCase(close)
            else -> false
        }
    }
}

private fun cleanAttributes(el: Element, name: String, p: Policy): MutableList<HAttr> {
    val out = mutableListOf<HAttr>()
    for (a in el.attributes()) {
        val key = a.key.asciiLower()
        if (out.any { it.name == key }) continue
        val value = a.value
        val whitelisted = key in p.genericAttributes ||
            p.tagAttributes[name]?.contains(key) == true
        val allowed = if (!whitelisted) {
            key == "class" && name in p.allowedClasses
        } else if (isUrlAttr(name, key)) {
            when (val u = classifyUrl(value)) {
                is UrlKind.Absolute -> u.scheme in p.urlSchemes
                UrlKind.Relative -> !p.denyRelative
                UrlKind.Invalid -> false
            }
        } else {
            true
        }
        if (allowed) out += HAttr(key, value)
    }
    p.setTagAttributeValues[name]?.forEach { (k, v) ->
        val existing = out.firstOrNull { it.name == k }
        if (existing != null) existing.value = v else out += HAttr(k, v)
    }
    if (p.linkRel != null && name == "a") out += HAttr("rel", p.linkRel)
    p.attributeFilter?.let { filter ->
        val it = out.iterator()
        while (it.hasNext()) {
            val attr = it.next()
            val new = filter(name, attr.name, attr.value)
            if (new == null) it.remove() else attr.value = new
        }
    }
    if (p.denyRelative) {
        out.removeAll { isUrlAttr(name, it.name) && classifyUrl(it.value) == UrlKind.Relative }
    }
    p.styleProperties?.let { props ->
        out.filter { it.name == "style" }.forEach { it.value = filterStyleAttribute(it.value, props) }
    }
    p.allowedClasses[name]?.let { allowed ->
        out.filter { it.name == "class" }.forEach { attr ->
            attr.value = attr.value.split(' ', '\t', '\n', '\u000C', '\r')
                .filter { it.isNotEmpty() && it in allowed }
                .joinToString(" ")
        }
    }
    return out
}

/** Which attributes carry URLs (ammonia's `is_url_attr`). */
internal fun isUrlAttr(element: String, attr: String): Boolean =
    attr == "href" || attr == "xlink:href" || attr == "src" ||
        (element == "form" && attr == "action") ||
        (element == "object" && attr == "data") ||
        ((element == "button" || element == "input") && attr == "formaction") ||
        (element == "a" && attr == "ping") ||
        (element == "video" && attr == "poster")

internal sealed class UrlKind {
    data class Absolute(val scheme: String) : UrlKind()
    /** No scheme: `RelativeUrlWithoutBase`. */
    data object Relative : UrlKind()
    /** Has a scheme but doesn't parse (e.g. `http://` without a host). */
    data object Invalid : UrlKind()
}

private val SPECIAL_SCHEMES = setOf("http", "https", "ws", "wss", "ftp")

/**
 * What the WHATWG URL parser (Rust's `url` crate) would make of an attribute value, as far
 * as ammonia's checks need it: the scheme, "relative", or "invalid". Leading/trailing C0
 * controls and spaces are ignored and tabs/newlines removed, as the URL parser does.
 */
internal fun classifyUrl(raw: String): UrlKind {
    val s = raw.trim { it <= ' ' }.filter { it != '\t' && it != '\n' && it != '\r' }
    if (s.isEmpty() || !s[0].isAsciiLetter()) return UrlKind.Relative
    var i = 1
    while (i < s.length && (s[i].isAsciiLetter() || s[i] in '0'..'9' || s[i] == '+' || s[i] == '-' || s[i] == '.')) i++
    if (i >= s.length || s[i] != ':') return UrlKind.Relative
    val scheme = s.substring(0, i).asciiLower()
    if (scheme !in SPECIAL_SCHEMES) return UrlKind.Absolute(scheme)
    // Special schemes need a valid host.
    val rest = s.substring(i + 1).trimStart('/', '\\')
    val end = rest.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
    val authority = if (end < 0) rest else rest.substring(0, end)
    val hostPort = authority.substringAfterLast('@')
    val host: String
    val port: String
    if (hostPort.startsWith("[")) {
        val close = hostPort.indexOf(']')
        if (close < 0) return UrlKind.Invalid
        host = hostPort.substring(0, close + 1)
        val after = hostPort.substring(close + 1)
        if (after.isNotEmpty() && !after.startsWith(":")) return UrlKind.Invalid
        port = after.removePrefix(":")
        if (host.length <= 2 || host.substring(1, host.length - 1).any { !(it.isAsciiHexDigit() || it == ':' || it == '.') }) {
            return UrlKind.Invalid
        }
    } else {
        host = hostPort.substringBefore(':')
        port = if (':' in hostPort) hostPort.substringAfter(':') else ""
        if (host.isEmpty()) return UrlKind.Invalid
        if (host.any { it <= ' ' || it in "#/<>?@[\\]^|" || it == '\u007F' }) return UrlKind.Invalid
    }
    if (port.isNotEmpty() && (port.any { it !in '0'..'9' } || port.length > 5 || port.toInt() > 65535)) {
        return UrlKind.Invalid
    }
    return UrlKind.Absolute(scheme)
}

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
private fun Char.isAsciiHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** Serialize the root's children. */
internal fun serialize(root: HElem): String {
    val sb = StringBuilder()
    val stack = ArrayDeque<Any>()
    for (c in root.children.asReversed()) stack.addLast(c)
    while (stack.isNotEmpty()) {
        when (val x = stack.removeLast()) {
            is String -> sb.append(x)
            is HText -> escapeText(sb, x.text)
            is HElem -> {
                sb.append('<').append(x.name)
                for (a in x.attrs) {
                    sb.append(' ').append(a.name).append("=\"")
                    escapeAttribute(sb, a.value)
                    sb.append('"')
                }
                sb.append('>')
                when (x.name) {
                    in VOID -> Unit
                    in RAW_TEXT -> {
                        for (c in x.children) if (c is HText) sb.append(c.text)
                        sb.append("</").append(x.name).append('>')
                    }
                    else -> {
                        stack.addLast("</${x.name}>")
                        for (c in x.children.asReversed()) stack.addLast(c)
                    }
                }
            }
        }
    }
    return sb.toString()
}

private fun escapeText(sb: StringBuilder, s: String) {
    for (c in s) {
        when (c) {
            '&' -> sb.append("&amp;")
            ' ' -> sb.append("&nbsp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            else -> sb.append(c)
        }
    }
}

private fun escapeAttribute(sb: StringBuilder, s: String) {
    for (c in s) {
        when (c) {
            '&' -> sb.append("&amp;")
            ' ' -> sb.append("&nbsp;")
            '"' -> sb.append("&quot;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            else -> sb.append(c)
        }
    }
}

/** Every element of the tree, in document order (no recursion). */
internal fun HElem.descendants(): Sequence<HElem> = sequence {
    val stack = ArrayDeque<HElem>()
    stack.addLast(this@descendants)
    while (stack.isNotEmpty()) {
        val e = stack.removeLast()
        if (e !== this@descendants) yield(e)
        for (c in e.children.asReversed()) if (c is HElem) stack.addLast(c)
    }
}

/** Remove matching elements (with their content) anywhere in the tree. */
internal fun HElem.removeWhere(pred: (HElem) -> Boolean) {
    val stack = ArrayDeque<HElem>()
    stack.addLast(this)
    while (stack.isNotEmpty()) {
        val e = stack.removeLast()
        e.children.removeAll { it is HElem && pred(it) }
        for (c in e.children) if (c is HElem) stack.addLast(c)
    }
}

// --- Rust string semantics ------------------------------------------------------------

/** Rust's `char::is_whitespace` (Unicode White_Space). */
internal fun isRustWhitespace(c: Char): Boolean = when (c) {
    '\t', '\n', '\u000B', '\u000C', '\r', ' ', '\u0085', ' ', ' ',
    ' ', ' ', ' ', ' ', '　' -> true
    in ' '..' ' -> true
    else -> false
}

internal fun String.rTrim(): String = trim(::isRustWhitespace)
internal fun String.rTrimEnd(): String = trimEnd(::isRustWhitespace)

/** Rust's `to_ascii_lowercase`. */
internal fun String.asciiLower(): String {
    if (none { it in 'A'..'Z' }) return this
    val sb = StringBuilder(length)
    for (c in this) sb.append(if (c in 'A'..'Z') c + 32 else c)
    return sb.toString()
}

internal fun String.containsAsciiIgnoreCase(needle: String): Boolean = asciiLower().contains(needle.asciiLower())

/** Rust's `str::lines`: split at `\n`, a trailing `\r` dropped, no empty last line. */
internal fun String.rLines(): List<String> {
    if (isEmpty()) return emptyList()
    val parts = split('\n').toMutableList()
    if (endsWith('\n')) parts.removeAt(parts.size - 1)
    return parts.map { it.removeSuffix("\r") }
}

/** UTF-8 length in bytes (Rust's `str::len`). */
internal fun String.utf8Length(): Int = toByteArray(Charsets.UTF_8).size

/** HTML-escape `& < > " '` (text and attribute values). */
internal fun escapeInto(out: StringBuilder, s: String) {
    for (c in s) {
        when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '"' -> out.append("&quot;")
            '\'' -> out.append("&#39;")
            else -> out.append(c)
        }
    }
}

internal fun escapeHtml(s: String): String = StringBuilder(s.length).also { escapeInto(it, s) }.toString()

/** Decode `%XX` escapes (bytes, then UTF-8 with replacement characters). */
internal fun percentDecode(s: String): String {
    val bytes = s.toByteArray(Charsets.UTF_8)
    val out = java.io.ByteArrayOutputStream(bytes.size)
    var i = 0
    while (i < bytes.size) {
        if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) {
            val h = hexValue(bytes[i + 1])
            val l = hexValue(bytes[i + 2])
            if (h != null && l != null) {
                out.write(h * 16 + l)
                i += 3
                continue
            }
        }
        out.write(bytes[i].toInt())
        i++
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

private fun hexValue(b: Byte): Int? = when (val c = b.toInt().toChar()) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> null
}
