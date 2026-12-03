package dev.tern.core.misc

import dev.tern.core.model.Address
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Port of `tern_core::attachments`. The attachments view: every file people
 * sent, across mail. Types for the cache and the UI, plus the two decisions
 * that need tests: which kind of file a part is (the type chips) and which
 * parts are inline decoration (signature logos, tracking images) rather than
 * files someone sent.
 */

/** The type chips of the attachments view. */
@Serializable
enum class AttachmentKind(val key: String) {
    @SerialName("image") IMAGE("image"),
    @SerialName("pdf") PDF("pdf"),
    @SerialName("document") DOCUMENT("document"),
    @SerialName("spreadsheet") SPREADSHEET("spreadsheet"),
    @SerialName("archive") ARCHIVE("archive"),
    @SerialName("other") OTHER("other");

    fun asStr(): String = key

    companion object {
        fun parse(s: String): AttachmentKind? = entries.firstOrNull { it.key == s }
    }
}

/** Inline images below this size that carry a `cid` are taken for logos. */
const val LOGO_MAX_SIZE: Long = 20 * 1024

private fun extension(name: String?): String {
    if (name == null) return ""
    val dot = name.lastIndexOf('.')
    return if (dot < 0) "" else txAsciiLower(name.substring(dot + 1))
}

/**
 * The kind of a part from its MIME type, or its file name's extension when
 * the type says little (`application/octet-stream` is common).
 */
fun classifyAttachment(mediaType: String, name: String?): AttachmentKind {
    val mime = txAsciiLower(mediaType.split(';').first().trim())
    val byMime: AttachmentKind? = when {
        mime.startsWith("image/") -> AttachmentKind.IMAGE
        mime == "application/pdf" || mime == "application/x-pdf" -> AttachmentKind.PDF
        mime == "text/csv" || mime == "text/tab-separated-values" || mime == "application/vnd.ms-excel" ->
            AttachmentKind.SPREADSHEET
        mime.contains("spreadsheet") || mime.contains("excel") -> AttachmentKind.SPREADSHEET
        mime in setOf(
            "application/msword",
            "application/rtf",
            "text/rtf",
            "text/plain",
            "text/markdown",
            "application/vnd.oasis.opendocument.text",
        ) -> AttachmentKind.DOCUMENT
        mime.contains("wordprocessing") || mime.contains("presentation") -> AttachmentKind.DOCUMENT
        mime.contains("powerpoint") || mime.startsWith("application/vnd.ms-word") -> AttachmentKind.DOCUMENT
        mime in setOf(
            "application/zip",
            "application/x-zip-compressed",
            "application/gzip",
            "application/x-gzip",
            "application/x-tar",
            "application/x-7z-compressed",
            "application/x-rar-compressed",
            "application/vnd.rar",
            "application/x-bzip2",
            "application/x-xz",
            "application/zstd",
        ) -> AttachmentKind.ARCHIVE
        else -> null
    }
    if (byMime != null) return byMime
    return when (extension(name)) {
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff", "svg", "avif" ->
            AttachmentKind.IMAGE
        "pdf" -> AttachmentKind.PDF
        "csv", "tsv", "xls", "xlsx", "xlsm", "ods", "numbers" -> AttachmentKind.SPREADSHEET
        "doc", "docx", "odt", "rtf", "txt", "md", "pages", "ppt", "pptx", "odp", "key", "epub" ->
            AttachmentKind.DOCUMENT
        "zip", "gz", "tgz", "tar", "7z", "rar", "bz2", "xz", "zst" -> AttachmentKind.ARCHIVE
        else -> AttachmentKind.OTHER
    }
}

/**
 * Is this part decoration rather than a file someone sent? Images with a
 * `cid` are referenced by the HTML (logos, signature pictures): skipped
 * unless explicitly marked as an attachment and big enough to be a photo.
 * Read receipts' report parts aren't files either.
 */
fun isInlineDecoration(mediaType: String, size: Long, cid: String?, disposition: String?): Boolean {
    val mime = txAsciiLower(mediaType)
    if (mime.startsWith("message/disposition-notification") || mime.startsWith("message/delivery-status")) {
        return true
    }
    val image = mime.startsWith("image/")
    val hasCid = cid != null && cid.isNotBlank()
    if (!(image && hasCid)) return false
    val attachment = disposition != null && disposition.equals("attachment", ignoreCase = true)
    return !attachment || size < LOGO_MAX_SIZE
}

/** One attachment of one email, as cached and shown. */
@Serializable
data class AttachmentItem(
    val emailId: String,
    val threadId: String,
    /** The part's id within the email (unique per email). */
    val partId: String,
    val blobId: String,
    val name: String?,
    val mediaType: String,
    val size: Long,
    val kind: AttachmentKind,
    val from: Address?,
    val subject: String,
    /** Unix seconds. */
    val receivedAt: Long,
    val mailboxIds: List<String>,
)

/** What the attachments view asks the cache for. */
data class AttachmentFilter(
    /** Only these accounts (empty = all). */
    val accounts: List<String> = emptyList(),
    /** All must occur (case-insensitively) in file name, sender or subject. */
    val text: List<String> = emptyList(),
    /** All must occur in the sender's name or address. */
    val from: List<String> = emptyList(),
    /** All must occur in the subject. */
    val subject: List<String> = emptyList(),
    val kind: AttachmentKind? = null,
    /** Unix seconds: received before / at-or-after. */
    val before: Long? = null,
    val after: Long? = null,
) {
    companion object {
        /**
         * From the search box (`parse_search` syntax; operators the view can't
         * apply, like `is:unread`, are ignored, `to:` is kept as text).
         */
        fun fromSearch(input: String): AttachmentFilter {
            val q = parseSearchStandIn(input)
            val text = q.text.map { it.lowercase() } + q.to.map { it.lowercase() }
            return AttachmentFilter(
                text = text,
                from = q.from.map { it.lowercase() },
                subject = q.subject.map { it.lowercase() },
                before = q.before,
                after = q.after,
            )
        }
    }
}

// ---- Stand-in for `tern_core::parse_search` (ported to dev.tern.core.mail by another
// port); only the parts the attachments view uses. Replace with the real one when merged.

private class SearchStandIn {
    val text = ArrayList<String>()
    val from = ArrayList<String>()
    val to = ArrayList<String>()
    val subject = ArrayList<String>()
    var before: Long? = null
    var after: Long? = null
}

private fun searchTokens(input: String): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var quoted = false
    var i = 0
    while (i < input.length) {
        val cp = input.codePointAt(i)
        when {
            cp == '"'.code -> quoted = !quoted
            txIsWhitespace(cp) && !quoted -> if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
            else -> cur.appendCodePoint(cp)
        }
        i += Character.charCount(cp)
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out
}

private fun searchDate(s: String): Long? {
    val parts = s.split('-', limit = 3)
    if (parts.size != 3) return null
    val y = parts[0].toLongOrNull() ?: return null
    val m = parts[1].toLongOrNull() ?: return null
    val d = parts[2].toLongOrNull() ?: return null
    if (m !in 1..12 || d !in 1..31 || y !in 1970..9999) return null
    // Howard Hinnant's days_from_civil (accepts e.g. Feb 31 like the Rust code).
    val yy = if (m <= 2) y - 1 else y
    val era = (if (yy >= 0) yy else yy - 399) / 400
    val yoe = yy - era * 400
    val mp = (m + 9) % 12
    val doy = (153 * mp + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return (era * 146_097 + doe - 719_468) * 86_400
}

private fun parseSearchStandIn(input: String): SearchStandIn {
    val q = SearchStandIn()
    for (token in searchTokens(input)) {
        val colon = token.indexOf(':')
        if (colon < 0 || colon == token.length - 1) {
            q.text.add(token)
            continue
        }
        val key = txAsciiLower(token.substring(0, colon))
        val value = token.substring(colon + 1)
        val lower = txAsciiLower(value)
        when {
            key == "from" -> q.from.add(value)
            key == "to" -> q.to.add(value)
            key == "subject" -> q.subject.add(value)
            key == "has" && (lower == "attachment" || lower == "attachments") -> {}
            key == "is" && lower in setOf("unread", "read", "flagged", "starred", "vip") -> {}
            key == "label" || key == "tag" || key == "space" -> {}
            key == "before" && searchDate(value) != null -> q.before = searchDate(value)
            key == "after" && searchDate(value) != null -> q.after = searchDate(value)
            else -> q.text.add(token)
        }
    }
    return q
}
