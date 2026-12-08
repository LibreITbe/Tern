package dev.tern.core.render

import dev.tern.core.model.BodyPart
import java.util.Base64
import java.util.TreeSet

/*
 * Turns untrusted mail bodies into a self-contained, sanitized HTML document for Tern's
 * reader (port of the tern-render crate, lib.rs).
 *
 * Security model:
 * - Everything goes through the sanitizer (Sanitizer.kt, ammonia's rules on jsoup): no
 *   scripts, event handlers, forms, iframes, objects, meta refreshes, or relative URLs.
 * - No network access: remote images are removed (and counted, so the UI can say "N remote
 *   images blocked") unless the caller fetched them itself and passes them in, in which
 *   case they're embedded as `data:` URIs; `cid:` images likewise come from parts the caller
 *   downloaded; CSS `url(...)` is always stripped from inline styles.
 * - The output document carries its own CSP meta tag and is meant for a WebView without
 *   JavaScript (desktop: a sandboxed iframe without `allow-scripts`/`allow-same-origin`).
 * - Links keep only `http`, `https` and `mailto` and open in a new window, which the app
 *   intercepts and hands to the system browser.
 */

/** CSP for the rendered document (no scripts, images only as data:/cid:). */
const val MAIL_CSP = "default-src 'none'; img-src data: cid:; style-src 'unsafe-inline'"

/** At most this many remote images are considered per message. */
const val MAX_REMOTE_IMAGES = 50

/** One displayable piece of a message body, in order. */
sealed class BodyChunk {
    data class Html(val html: String) : BodyChunk()
    data class Text(val text: String) : BodyChunk()

    /** An inline image part that is part of the body sequence (not referenced by `cid:`). */
    data class Image(val cidKey: String) : BodyChunk()
}

/** The reader's chunk for a cached body part; image parts are keyed by their blob id. */
fun BodyPart.toChunk(): BodyChunk = when (this) {
    is BodyPart.Html -> BodyChunk.Html(html)
    is BodyPart.Text -> BodyChunk.Text(text)
    is BodyPart.Image -> BodyChunk.Image(blobId)
}

/**
 * An image the caller downloaded, keyed by Content-ID (without `<>`) or by an opaque key
 * for [BodyChunk.Image].
 */
class InlineImage(val mimeType: String, val data: ByteArray) {
    override fun equals(other: Any?) =
        other is InlineImage && other.mimeType == mimeType && other.data.contentEquals(data)

    override fun hashCode() = mimeType.hashCode() * 31 + data.contentHashCode()
    override fun toString() = "InlineImage($mimeType, ${data.size} bytes)"
}

data class Rendered(
    /** Complete HTML document for the WebView. */
    val document: String,
    /** Number of remote resources (images, CSS backgrounds) that were removed. */
    val remoteBlocked: Int,
    /** Content-IDs that the HTML referenced and that were embedded. */
    val usedCids: Set<String>,
    /**
     * The message sets colours or backgrounds of its own (designed mail): it is shown as
     * designed, on white. Without, a dark theme may restyle it.
     */
    val ownColors: Boolean,
    /**
     * Links marked as suspicious: their text names another site than the one they open, or
     * they go to a raw IP address or a lookalike (internationalized) name. Each has a marker
     * after it in the document.
     */
    val linkWarnings: Int,
    /** Domains of tracking pixels found (never loaded, also not with images allowed). */
    val trackers: List<String>,
)

/** Does a style value set a colour or background? */
private fun stylesColors(css: String): Boolean {
    val l = css.asciiLower()
    return l.contains("color") || l.contains("background")
}

private val BASE_TAGS = DEFAULT_TAGS + setOf("style", "font", "center", "big", "small", "u", "s", "strike")

private val BASE_GENERIC = DEFAULT_GENERIC_ATTRIBUTES + setOf(
    "style", "class", "align", "valign", "width", "height", "bgcolor", "border", "cellpadding",
    "cellspacing", "color", "dir", "face", "size", "colspan", "rowspan",
)

/** The reader's policy (Rust's `base_builder`). */
private fun basePolicy(filter: AttributeFilter): Policy = Policy(
    tags = BASE_TAGS,
    // <style> blocks are kept (newsletters need them; the CSP stops their fetches).
    // The document's <title> (often the subject) isn't part of what the mail shows.
    cleanContentTags = DEFAULT_CLEAN_CONTENT_TAGS - "style" + "title",
    genericAttributes = BASE_GENERIC,
    tagAttributes = DEFAULT_TAG_ATTRIBUTES,
    // Scheme check happens before the attribute filter, which narrows further.
    urlSchemes = setOf("http", "https", "mailto", "cid", "data"),
    denyRelative = true,
    linkRel = "noopener noreferrer",
    setTagAttributeValues = mapOf("a" to mapOf("target" to "_blank")),
    attributeFilter = filter,
)

private fun isHttp(lower: String) = lower.startsWith("http:") || lower.startsWith("https:")

/**
 * Content-IDs referenced via `cid:` in `<img src>` across the HTML chunks, so the caller
 * knows which inline parts to download before rendering.
 */
fun referencedCids(chunks: List<BodyChunk>): Set<String> {
    val found = LinkedHashSet<String>()
    for (chunk in chunks) {
        if (chunk !is BodyChunk.Html) continue
        cleanTree(chunk.html, basePolicy { element, attribute, value ->
            if (element == "img" && attribute == "src") stripCid(value)?.let { found += it }
            value
        })
    }
    return found
}

/**
 * `http(s)` image URLs referenced by `<img src>`, in document order, without duplicates and
 * capped at [MAX_REMOTE_IMAGES]. Only for messages the user allowed to load remote content.
 */
fun referencedRemoteImages(chunks: List<BodyChunk>): List<String> {
    val found = mutableListOf<String>()
    for (chunk in chunks) {
        if (chunk !is BodyChunk.Html) continue
        cleanTree(chunk.html, basePolicy { element, attribute, value ->
            val url = value.rTrim()
            if (element == "img" && attribute == "src" && isHttp(url.asciiLower()) && tracker(url) == null &&
                found.size < MAX_REMOTE_IMAGES && url !in found
            ) {
                found += url
            }
            value
        })
    }
    return found
}

/**
 * Sanitize and assemble the body chunks into one document.
 *
 * [images] maps Content-IDs (and [BodyChunk.Image] keys) to downloaded parts; [remote] maps
 * remote image URLs to images the caller fetched (empty unless the user allowed remote
 * content for this message).
 */
fun render(
    chunks: List<BodyChunk>,
    images: Map<String, InlineImage> = emptyMap(),
    remote: Map<String, InlineImage> = emptyMap(),
): Rendered = render(chunks, { images[it] }, { remote[it] })

/**
 * [render] with lookup functions: [image] gives the downloaded part for a Content-ID (or a
 * [BodyChunk.Image] key), [remote] the image fetched for a remote URL (null = not fetched).
 * Only raster types are ever embedded.
 */
fun render(
    chunks: List<BodyChunk>,
    image: (String) -> InlineImage?,
    remote: (String) -> InlineImage?,
): Rendered {
    var blocked = 0
    val trackers = TreeSet<String>()
    val used = LinkedHashSet<String>()
    var ownColors = false
    val imageUris = HashMap<String, String?>()
    val remoteUris = HashMap<String, String?>()
    fun imageUri(key: String): String? = imageUris.getOrPut(key) {
        image(key)?.takeIf { isSafeImageType(it.mimeType) }?.let(::dataUri)
    }
    fun remoteUri(key: String): String? = remoteUris.getOrPut(key) {
        remote(key)?.takeIf { isSafeImageType(it.mimeType) }?.let(::dataUri)
    }

    val filter: AttributeFilter = filter@{ element, attribute, value ->
        if (attribute == "bgcolor" || attribute == "color" || attribute == "background" || attribute == "text" ||
            (attribute == "style" && stylesColors(value))
        ) {
            ownColors = true
        }
        val trimmed = value.rTrim()
        val lower = trimmed.asciiLower()
        when (attribute) {
            "src" -> {
                if (element != "img") return@filter null
                if (isHttp(lower)) {
                    // Tracking pixels: named, never loaded (also with images allowed).
                    tracker(trimmed)?.let {
                        trackers += it
                        return@filter null
                    }
                    remoteUri(trimmed)?.let { return@filter it }
                    blocked++
                    return@filter null
                }
                val cid = stripCid(value)
                if (cid != null) {
                    val uri = imageUri(cid) ?: return@filter null
                    used += cid
                    return@filter uri
                }
                if (lower.startsWith("data:image/") && !lower.startsWith("data:image/svg")) value else null
            }
            "href" -> when {
                isHttp(lower) -> cleanLink(trimmed)
                lower.startsWith("mailto:") -> value
                else -> null
            }
            "style" -> {
                val (clean, removedRemote) = sanitizeInlineStyle(value)
                if (removedRemote) blocked++
                clean.ifEmpty { null }
            }
            else -> value
        }
    }
    val policy = basePolicy(filter)

    val body = StringBuilder()
    for (chunk in chunks) {
        when (chunk) {
            is BodyChunk.Html -> {
                val tree = cleanTree(chunk.html, policy)
                // <style> blocks are kept: colours there count too.
                if (tree.descendants().any { el ->
                        el.name == "style" && stylesColors(el.children.filterIsInstance<HText>().joinToString("") { it.text })
                    }
                ) {
                    ownColors = true
                }
                body.append("<div class=\"tern-part\">").append(serialize(tree)).append("</div>")
            }
            is BodyChunk.Text -> body.append("<pre class=\"tern-plain\">").append(textToHtml(chunk.text)).append("</pre>")
            is BodyChunk.Image -> imageUri(chunk.cidKey)?.let { uri ->
                body.append("<p><img alt=\"\" src=\"").append(uri).append("\"></p>")
            }
        }
    }

    val (marked, linkWarnings) = markLinks(body.toString())
    return Rendered(
        document = wrapDocument(marked),
        remoteBlocked = blocked,
        usedCids = used,
        ownColors = ownColors,
        linkWarnings = linkWarnings,
        trackers = trackers.toList(),
    )
}

private val BAD_STYLE = listOf("url(", "image-set(", "\\", "expression(", "@import", "behavior")

/**
 * Drop CSS declarations that could fetch something or hide such a fetch behind escapes.
 * Defense in depth: the CSP blocks the requests anyway. Returns the cleaned style and
 * whether a remote reference was removed.
 */
internal fun sanitizeInlineStyle(style: String): Pair<String, Boolean> {
    val lower = style.asciiLower()
    if (BAD_STYLE.none { lower.contains(it) }) return style to false
    var removedRemote = false
    val kept = style.split(';').filter { decl ->
        val d = decl.asciiLower()
        val bad = BAD_STYLE.any { d.contains(it) }
        if (bad && (d.contains("http") || d.contains("//"))) removedRemote = true
        !bad
    }
    return kept.joinToString(";").rTrim() to removedRemote
}

private fun stripCid(value: String): String? {
    val v = value.rTrim()
    if (v.length > 4 && v.regionMatches(0, "cid:", 0, 4, ignoreCase = true) && v.substring(0, 4).all { it.code < 0x80 }) {
        val id = v.substring(4).rTrim().trimStart('<').trimEnd('>')
        // Content-IDs in URLs may be percent-encoded (RFC 2392).
        return percentDecode(id)
    }
    return null
}

/** Raster formats only: SVG can carry scripts and external references. */
fun isSafeImageType(mime: String): Boolean = when (mime.asciiLower()) {
    "image/png", "image/jpeg", "image/jpg", "image/gif", "image/webp", "image/bmp" -> true
    else -> false
}

/** `data:` URL for bytes of the given type. */
fun dataUrl(mimeType: String, data: ByteArray): String =
    "data:${mimeType.asciiLower()};base64,${Base64.getEncoder().encodeToString(data)}"

private fun dataUri(img: InlineImage) = dataUrl(img.mimeType, img.data)

/** Escape plain text and turn bare http(s) URLs into links. */
fun textToHtml(text: String): String {
    val out = StringBuilder(text.length + text.length / 8)
    var rest = text
    while (true) {
        val start = findUrlStart(rest) ?: break
        escapeInto(out, rest.substring(0, start))
        val tail = rest.substring(start)
        var end = tail.indexOfFirst { isRustWhitespace(it) || it == '<' || it == '>' || it == '"' || it == '\'' }
        if (end < 0) end = tail.length
        // Trailing punctuation is almost always sentence punctuation.
        while (end > 0 && tail[end - 1] in ".,;:!?)]") end--
        val url = tail.substring(0, end)
        if (url.utf8Length() <= "https://".length) {
            val step = maxOf(end, 1)
            escapeInto(out, tail.substring(0, step))
            rest = tail.substring(step)
            continue
        }
        out.append("<a href=\"")
        escapeInto(out, url)
        out.append("\" target=\"_blank\" rel=\"noopener noreferrer\">")
        escapeInto(out, url)
        out.append("</a>")
        rest = tail.substring(end)
    }
    escapeInto(out, rest)
    return out.toString()
}

private fun findUrlStart(s: String): Int? {
    val a = s.indexOf("https://")
    val b = s.indexOf("http://")
    return when {
        a >= 0 && b >= 0 -> minOf(a, b)
        a >= 0 -> a
        b >= 0 -> b
        else -> null
    }
}

private fun wrapDocument(body: String): String =
    "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta http-equiv=\"Content-Security-Policy\" content=\"$MAIL_CSP\">" +
        "<base target=\"_blank\">" +
        "<style>" +
        "html{color-scheme:light}" +
        "body{margin:16px;font-family:system-ui,-apple-system,'Segoe UI',Roboto,sans-serif;" +
        "font-size:14px;line-height:1.45;color:#1b1f23;background:#fff;overflow-wrap:anywhere}" +
        "img{max-width:100%;height:auto}" +
        "pre.tern-plain{white-space:pre-wrap;font-family:inherit;margin:0}" +
        "</style></head><body>" + body + "</body></html>"
