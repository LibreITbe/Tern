package dev.tern.core.render

import java.util.Base64

/*
 * HTML for writing mail (port of tern-render's compose.rs): the composer's allowlist, the
 * plain-text alternative, quoting for replies, and turning inline `data:` images into
 * `cid:` parts for sending.
 */

/** Largest inline image accepted in a message (decoded). */
const val MAX_INLINE_IMAGE: Int = 5 * 1024 * 1024

private val COMPOSE_TAGS = setOf(
    "a", "b", "blockquote", "br", "center", "code", "div", "em", "font", "h1", "h2", "h3", "h4",
    "hr", "i", "img", "li", "ol", "p", "pre", "s", "span", "strike", "strong", "sub", "sup",
    "table", "tbody", "td", "tfoot", "th", "thead", "tr", "u", "ul",
)

/**
 * Inline styles kept in written mail (signatures are often designed cards). None of these
 * can fetch anything: values with `url(` are dropped by the attribute filter.
 */
private val STYLE_PROPERTIES = setOf(
    "background", "background-color", "border", "border-bottom", "border-collapse",
    "border-color", "border-left", "border-radius", "border-right", "border-spacing",
    "border-style", "border-top", "border-width", "color", "display", "font", "font-family",
    "font-size", "font-style", "font-variant", "font-weight", "height", "letter-spacing",
    "line-height", "margin", "margin-bottom", "margin-left", "margin-right", "margin-top",
    "max-width", "min-width", "padding", "padding-bottom", "padding-left", "padding-right",
    "padding-top", "text-align", "text-decoration", "text-transform", "vertical-align",
    "white-space", "width",
)

private fun composeTagAttributes(styles: Boolean) = tagAttributesWith(
    mapOf(
        "a" to setOf("href"),
        "img" to setOf("src", "alt", "width", "height"),
        "td" to setOf("colspan", "rowspan", "width", "valign", "bgcolor"),
        "th" to setOf("colspan", "rowspan", "width", "valign", "bgcolor"),
        "table" to setOf("border", "cellpadding", "cellspacing", "width", "bgcolor"),
        "font" to if (styles) setOf("face", "color", "size") else emptySet(),
        "ol" to setOf("start"),
    ),
)

/** The composer's policy; `styles = false` drops inline styles and font attributes (pastes). */
private fun composePolicy(src: (String) -> String?, styles: Boolean = true): Policy = Policy(
    tags = COMPOSE_TAGS,
    // Whole documents (imported signature files): the head's text isn't content.
    cleanContentTags = setOf("head", "title", "script", "style"),
    genericAttributes = DEFAULT_GENERIC_ATTRIBUTES + if (styles) setOf("style", "align", "dir") else setOf("dir"),
    tagAttributes = composeTagAttributes(styles),
    urlSchemes = setOf("http", "https", "mailto", "tel", "cid", "data"),
    denyRelative = true,
    linkRel = "noopener noreferrer",
    // Marks the signature block so the composer can swap it when the sender changes.
    allowedClasses = mapOf("div" to setOf("tern-signature")),
    styleProperties = STYLE_PROPERTIES,
    attributeFilter = { element, attribute, value ->
        val lower = value.rTrim().asciiLower()
        when {
            element == "img" && attribute == "src" -> src(value.rTrim())
            element == "a" && attribute == "href" ->
                if (lower.startsWith("http:") || lower.startsWith("https:") ||
                    lower.startsWith("mailto:") || lower.startsWith("tel:")
                ) value else null
            // Drop any style that could reference a URL (the property filter runs after).
            attribute == "style" && (lower.contains("url(") || lower.contains('\\')) -> null
            // Colours only (e.g. #070B14 or a name), nothing that could load.
            attribute == "bgcolor" && !lower.all { it in 'a'..'z' || it in '0'..'9' || it == '#' } -> null
            else -> value
        }
    },
)

private fun clean(html: String, policy: Policy, dropEmptyImages: Boolean): String {
    val tree = cleanTree(html, policy)
    // An <img> whose `src` was refused is just noise (or a broken-image icon).
    if (dropEmptyImages) tree.removeWhere { it.name == "img" && it.attr("src") == null }
    return serialize(tree)
}

/** A decoded `data:` image. */
class DecodedImage(val mimeType: String, val data: ByteArray)

/** Parse a `data:image/...;base64,` URL into type and bytes if it's a safe raster image. */
fun decodeDataImage(url: String): DecodedImage? {
    if (!url.startsWith("data:")) return null
    val rest = url.substring(5)
    val comma = rest.indexOf(',')
    if (comma < 0) return null
    val meta = rest.substring(0, comma)
    if (!meta.endsWith(";base64")) return null
    val mime = meta.removeSuffix(";base64").asciiLower()
    if (!isSafeImageType(mime)) return null
    val data = rest.substring(comma + 1).rTrim()
    // Padded standard base64 only (like Rust's STANDARD engine); no oversized decode.
    if (data.length % 4 != 0 || data.length / 4 * 3 > MAX_INLINE_IMAGE + 2) return null
    val bytes = try {
        Base64.getDecoder().decode(data)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return if (bytes.size <= MAX_INLINE_IMAGE) DecodedImage(mime, bytes) else null
}

private fun keepSafeImages(src: String): String? {
    if (src.asciiLower().startsWith("cid:")) return src
    return if (decodeDataImage(src) != null) src else null
}

/**
 * Sanitize HTML for the composer (pasted content, loaded drafts, quotes) and before saving
 * or sending. No scripts or handlers; links http/https/mailto/tel; images only as safe
 * `data:` rasters or `cid:` references (never remote).
 */
fun sanitizeCompose(html: String): String = sanitizeComposeKeeping(html, emptyList())

/**
 * [sanitizeCompose], but `https` images whose exact URL is in [ownImages] (the images of
 * the user's own signatures, see [remoteImageUrls]) are kept: they go out as links, like
 * other mail programs send designed signatures. Any other remote image is still removed.
 */
fun sanitizeComposeKeeping(html: String, ownImages: Collection<String>): String {
    val own = ownImages.toHashSet()
    return clean(html, composePolicy({ src -> keepSafeImages(src) ?: src.takeIf { it in own } }), true)
}

/**
 * Sanitize a signature the user writes or imports: like [sanitizeCompose], but any `https`
 * image is kept (a link to the user's own logo or photo).
 */
fun sanitizeSignature(html: String): String =
    clean(html, composePolicy({ src -> keepSafeImages(src) ?: src.takeIf(::isHttpsImage) }), true)

/**
 * What the desktop's `clean_html` command does before HTML enters the editor: the
 * signature editor allows any `https` image, everything else keeps only [ownImages].
 */
fun cleanHtml(html: String, ownImages: Collection<String>, signature: Boolean = false): String =
    if (signature) sanitizeSignature(html) else sanitizeComposeKeeping(html, ownImages)

private fun isHttpsImage(src: String): Boolean =
    src.utf8Length() <= 2048 &&
        src.length >= 8 && src.substring(0, 8).asciiLower() == "https://" &&
        src.none { isRustWhitespace(it) || it == '"' || it == '\\' }

/** The `https` image URLs in a signature (after [sanitizeSignature]'s rules). */
fun remoteImageUrls(html: String): List<String> {
    val found = mutableListOf<String>()
    cleanTree(html, composePolicy({ src ->
        if (isHttpsImage(src) && src !in found) found += src
        null
    }))
    return found
}

/**
 * Sanitize pasted or dropped HTML: like [sanitizeCompose], but without inline styles or
 * font attributes (the clipboard's HTML may carry *computed* styles, e.g. the app's
 * dark-theme text colour). Structure (bold, lists, links, quotes, tables, images) is kept.
 */
fun sanitizePaste(html: String): String = clean(html, composePolicy(::keepSafeImages, styles = false), true)

/** An inline image to send as a `multipart/related` part. */
class InlinePart(
    /** Content-ID without `<>`. */
    val cid: String,
    val mimeType: String,
    val data: ByteArray,
) {
    override fun equals(other: Any?) =
        other is InlinePart && other.cid == cid && other.mimeType == mimeType && other.data.contentEquals(data)

    override fun hashCode() = (cid.hashCode() * 31 + mimeType.hashCode()) * 31 + data.contentHashCode()
    override fun toString() = "InlinePart($cid, $mimeType, ${data.size} bytes)"
}

/**
 * Replace `data:` images by `cid:` references (identical images share one part).
 * [cidDomain] makes the Content-IDs unique per message.
 */
fun extractInlineImages(html: String, cidDomain: String): Pair<String, List<InlinePart>> {
    val parts = mutableListOf<InlinePart>()
    val byUrl = HashMap<String, String>()
    val out = clean(html, composePolicy({ src ->
        // cid: stays; https links were already vetted by `sanitizeComposeKeeping` (the
        // sender's own signature images) and go out as links.
        if (src.asciiLower().startsWith("cid:") || isHttpsImage(src)) return@composePolicy src
        byUrl[src]?.let { return@composePolicy "cid:$it" }
        val img = decodeDataImage(src) ?: return@composePolicy null
        val cid = "img${parts.size + 1}.$cidDomain@tern"
        parts += InlinePart(cid, img.mimeType, img.data)
        byUrl[src] = cid
        "cid:$cid"
    }), false)
    return out to parts
}

/**
 * The original message as composer-safe HTML, for quoting in a reply or forward. `cid:`
 * images of the original can't be carried over and are dropped.
 */
fun quoteBody(chunks: List<BodyChunk>): String {
    val policy = composePolicy({ src -> if (src.asciiLower().startsWith("cid:")) null else keepSafeImages(src) })
    val out = StringBuilder()
    for (chunk in chunks) {
        when (chunk) {
            is BodyChunk.Html -> out.append(clean(chunk.html, policy, true))
            is BodyChunk.Text -> out.append("<div style=\"white-space: pre-wrap\">").append(textToHtml(chunk.text)).append("</div>")
            is BodyChunk.Image -> Unit
        }
    }
    return out.toString()
}

// --- HTML to plain text ---------------------------------------------------------------

/**
 * The `text/plain` alternative of an HTML message: paragraphs and line breaks kept, lists
 * bulleted/numbered, quotes prefixed with `> `, links as `text <url>`.
 */
fun htmlToText(html: String): String = tidy(renderAll(cleanTree(html, defaultPolicy()).children, false))

private fun renderAll(nodes: List<HNode>, pre: Boolean): String = nodes.joinToString("") { renderNode(it, pre) }

// The desktop renders from ammonia's serialized output, where U+00A0 is written `&nbsp;`
// and read back as a plain space.
private fun nbsp(s: String) = s.replace(' ', ' ')

private fun collapse(text: String): String {
    val out = StringBuilder(text.length)
    var space = false
    for (c in text) {
        if (isRustWhitespace(c) && c != ' ') {
            if (!space) out.append(' ')
            space = true
        } else {
            out.append(c)
            space = false
        }
    }
    return out.toString()
}

private fun renderNode(node: HNode, pre: Boolean): String {
    if (node is HText) return if (pre) nbsp(node.text) else collapse(nbsp(node.text))
    val el = node as HElem
    val children = el.children
    return when (el.name) {
        "br" -> "\n"
        "hr" -> "\n----\n"
        "img" -> nbsp(el.attr("alt") ?: "")
        "pre" -> "\n${renderAll(children, true)}\n"
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "table", "tr", "center" -> "\n${renderAll(children, pre)}\n"
        "td", "th" -> "${renderAll(children, pre)} "
        "ul", "ol" -> {
            val ordered = el.name == "ol"
            var n: Long = el.attr("start")?.let { nbsp(it).toLongOrNull()?.takeIf { v -> v in 0..0xFFFF_FFFFL } } ?: 1
            val out = StringBuilder("\n")
            for (child in children) {
                if (child is HElem && child.name == "li") {
                    val bullet = if (ordered) "${n++}. " else "- "
                    val item = tidy(renderAll(child.children, pre)).replace("\n", "\n   ")
                    out.append(bullet).append(item).append('\n')
                }
            }
            out.toString()
        }
        "blockquote" -> {
            val inner = tidy(renderAll(children, pre))
            "\n" + inner.rLines().joinToString("\n") { if (it.isEmpty()) ">" else "> $it" } + "\n"
        }
        "a" -> {
            val text = renderAll(children, pre)
            val href = el.attr("href")?.let(::nbsp)
            if (href != null && !href.startsWith("mailto:") && href.rTrim() != text.rTrim() && text.rTrim().isNotEmpty()) {
                "$text <$href>"
            } else {
                text
            }
        }
        else -> renderAll(children, pre)
    }
}

/**
 * Trim line ends, drop spaces at line starts (from collapsed markup), and allow at most one
 * blank line in a row.
 */
private fun tidy(raw: String): String {
    val out = StringBuilder()
    var blank = 0
    for (l in raw.rLines()) {
        var line = l.rTrimEnd()
        // A single leading space is left over from collapsed markup; keep real indentation.
        if (line.startsWith(' ') && !line.startsWith("  ")) line = line.substring(1)
        if (line.isEmpty()) {
            blank++
            if (blank > 1 || out.isEmpty()) continue
        } else {
            blank = 0
        }
        out.append(line).append('\n')
    }
    return out.toString().rTrimEnd()
}
