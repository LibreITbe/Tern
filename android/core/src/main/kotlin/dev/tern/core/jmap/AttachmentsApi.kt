package dev.tern.core.jmap

import dev.tern.core.model.Address
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::attachments` (with the parts of `tern_core::attachments` it
 * needs): the attachments view's server pages (emails with attachments, newest
 * first, no bodies), and the invoice collector's and Orders' candidates.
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

    companion object {
        fun parse(s: String): AttachmentKind? = entries.firstOrNull { it.key == s }
    }
}

/** Inline images below this size that carry a `cid` are taken for logos. */
const val LOGO_MAX_SIZE: Long = 20 * 1024

private fun extension(name: String?): String {
    val n = name ?: return ""
    val dot = n.lastIndexOf('.')
    return if (dot < 0) "" else n.substring(dot + 1).lowercase()
}

/**
 * The kind of a part from its MIME type, or its file name's extension when the
 * type says little (`application/octet-stream` is common).
 */
fun classifyAttachment(mediaType: String, name: String?): AttachmentKind {
    val mime = mediaType.substringBefore(';').trim().lowercase()
    val byMime = when {
        mime.startsWith("image/") -> AttachmentKind.IMAGE
        mime == "application/pdf" || mime == "application/x-pdf" -> AttachmentKind.PDF
        mime in setOf("text/csv", "text/tab-separated-values", "application/vnd.ms-excel") -> AttachmentKind.SPREADSHEET
        mime.contains("spreadsheet") || mime.contains("excel") -> AttachmentKind.SPREADSHEET
        mime in setOf(
            "application/msword", "application/rtf", "text/rtf", "text/plain", "text/markdown",
            "application/vnd.oasis.opendocument.text",
        ) -> AttachmentKind.DOCUMENT
        mime.contains("wordprocessing") || mime.contains("presentation") -> AttachmentKind.DOCUMENT
        mime.contains("powerpoint") || mime.startsWith("application/vnd.ms-word") -> AttachmentKind.DOCUMENT
        mime in setOf(
            "application/zip", "application/x-zip-compressed", "application/gzip", "application/x-gzip",
            "application/x-tar", "application/x-7z-compressed", "application/x-rar-compressed",
            "application/vnd.rar", "application/x-bzip2", "application/x-xz", "application/zstd",
        ) -> AttachmentKind.ARCHIVE
        else -> null
    }
    if (byMime != null) return byMime
    return when (extension(name)) {
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff", "svg", "avif" -> AttachmentKind.IMAGE
        "pdf" -> AttachmentKind.PDF
        "csv", "tsv", "xls", "xlsx", "xlsm", "ods", "numbers" -> AttachmentKind.SPREADSHEET
        "doc", "docx", "odt", "rtf", "txt", "md", "pages", "ppt", "pptx", "odp", "key", "epub" -> AttachmentKind.DOCUMENT
        "zip", "gz", "tgz", "tar", "7z", "rar", "bz2", "xz", "zst" -> AttachmentKind.ARCHIVE
        else -> AttachmentKind.OTHER
    }
}

/**
 * Is this part decoration rather than a file someone sent? Images with a `cid`
 * are referenced by the HTML (logos, signature pictures): skipped unless marked
 * as an attachment and big enough to be a photo. Report parts aren't files either.
 */
fun isInlineDecoration(mediaType: String, size: Long, cid: String?, disposition: String?): Boolean {
    val mime = mediaType.lowercase()
    if (mime.startsWith("message/disposition-notification") || mime.startsWith("message/delivery-status")) return true
    val image = mime.startsWith("image/")
    val hasCid = cid?.isNotBlank() == true
    if (!(image && hasCid)) return false
    val attachment = disposition?.equals("attachment", ignoreCase = true) == true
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

/** One page of the server's `hasAttachment` list. */
data class AttachmentPage(
    /** Every email of the page (id, received at), newest first. */
    val emails: List<Pair<String, Long>> = emptyList(),
    /** Their attachments, minus inline decoration. */
    val items: List<AttachmentItem> = emptyList(),
    /** The server's total, if it said. */
    val total: Int? = null,
)

private val ATTACH_USING = listOf(Cap.MAIL)

/**
 * Emails with attachments outside `exclude` (Trash, Junk), newest first:
 * `Email/query` + `Email/get` (back-reference) in one request. [from]: only mail from them.
 */
suspend fun JmapClient.attachmentPage(exclude: List<String>, position: Int, limit: Int, from: String? = null): AttachmentPage {
    val account = JRaw.account(this)
    val filter = linkedMapOf<String, Any?>("hasAttachment" to true)
    if (exclude.isNotEmpty()) filter["inMailboxOtherThan"] = exclude
    if (from != null) filter["from"] = from
    val r = JRaw.calls(
        this, ATTACH_USING,
        "Email/query" to jsonOf(
            "accountId" to account, "filter" to filter,
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)),
            "position" to position, "limit" to limit, "calculateTotal" to true,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("id", "threadId", "mailboxIds", "from", "subject", "receivedAt", "attachments"),
            "bodyProperties" to listOf("partId", "blobId", "size", "name", "type", "disposition", "cid"),
        ),
    )
    val (emails, items) = pageFromEmails(JRaw.strings(r[0]["ids"]), r[1].a("list").orEmpty().mapNotNull { it.obj() })
    return AttachmentPage(emails, items, r[0].l("total")?.toInt())
}

/** The page's emails in the query's order, and their attachments worth showing. */
internal fun pageFromEmails(ids: List<String>, list: List<JsonObject>): Pair<List<Pair<String, Long>>, List<AttachmentItem>> {
    val emails = mutableListOf<Pair<String, Long>>()
    val items = mutableListOf<AttachmentItem>()
    for (id in ids) {
        val e = list.firstOrNull { it.s("id") == id } ?: continue // destroyed between query and get
        val receivedAt = JRaw.parseUtc(e.s("receivedAt") ?: "")
        emails += id to receivedAt
        val from = JRaw.firstAddress(e["from"])
        val mailboxIds = JRaw.trueKeys(e["mailboxIds"])
        for ((i, part) in e.a("attachments").orEmpty().mapNotNull { it.obj() }.withIndex()) {
            val blobId = part.s("blobId") ?: continue
            val mediaType = part.s("type") ?: "application/octet-stream"
            val size = part.l("size")?.takeIf { it >= 0 } ?: 0
            if (isInlineDecoration(mediaType, size, part.s("cid"), part.s("disposition"))) continue
            val name = part.s("name")?.takeIf { it.isNotBlank() }
            items += AttachmentItem(
                emailId = id,
                threadId = e.s("threadId") ?: "",
                partId = part.s("partId") ?: "#$i",
                blobId = blobId,
                name = name,
                mediaType = mediaType,
                size = size,
                kind = classifyAttachment(mediaType, name),
                from = from,
                subject = e.s("subject") ?: "",
                receivedAt = receivedAt,
                mailboxIds = mailboxIds,
            )
        }
    }
    return emails to items
}

/** The keyword on mail the invoice collector handled (other devices skip it). */
const val INVOICE_KEYWORD = "\$tern-invoice"

/** A mail the invoice collector looks at. */
data class InvoiceMail(
    val id: String,
    val subject: String,
    val from: Address?,
    /** Unix seconds. */
    val receivedAt: Long,
    val done: Boolean,
    /** (blob id, media type, name, size) */
    val attachments: List<InvoiceAttachment>,
)

data class InvoiceAttachment(val blobId: String, val mediaType: String, val name: String?, val size: Long)

/** Mail with attachments received after `after` (unix seconds), outside `exclude`, oldest first. */
suspend fun JmapClient.invoiceCandidates(exclude: List<String>, after: Long, limit: Int): List<InvoiceMail> {
    val account = JRaw.account(this)
    val filter = linkedMapOf<String, Any?>("hasAttachment" to true, "after" to utcDate(after))
    if (exclude.isNotEmpty()) filter["inMailboxOtherThan"] = exclude
    val r = JRaw.calls(
        this, ATTACH_USING,
        "Email/query" to jsonOf(
            "accountId" to account, "filter" to filter,
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to true)), "limit" to limit,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("id", "from", "subject", "receivedAt", "keywords", "attachments"),
            "bodyProperties" to listOf("blobId", "size", "name", "type"),
        ),
    )
    val list = r[1].a("list").orEmpty().mapNotNull { it.obj() }
    return JRaw.strings(r[0]["ids"]).mapNotNull { id -> list.firstOrNull { it.s("id") == id } }.map { e ->
        InvoiceMail(
            id = e.s("id") ?: "",
            subject = e.s("subject") ?: "",
            from = JRaw.firstAddress(e["from"]),
            receivedAt = JRaw.parseUtc(e.s("receivedAt") ?: ""),
            done = e.o("keywords")?.b(INVOICE_KEYWORD) == true,
            attachments = e.a("attachments").orEmpty().mapNotNull { it.obj() }.mapNotNull { p ->
                InvoiceAttachment(
                    blobId = p.s("blobId") ?: return@mapNotNull null,
                    mediaType = p.s("type") ?: "application/octet-stream",
                    name = p.s("name"),
                    size = p.l("size")?.takeIf { it >= 0 } ?: 0,
                )
            },
        )
    }
}

/** A mail that may hold order, parcel or booking data (schema.org). */
data class OrderMail(
    val id: String,
    val threadId: String,
    val subject: String,
    val from: Address?,
    val receivedAt: Long,
    val mailboxIds: List<String>,
    /** The HTML body (first part, up to the server's cut). */
    val html: String,
)

/**
 * Subject words of orders, deliveries and bookings (Stalwart doesn't index the
 * JSON-LD itself, so the candidates are found by subject).
 */
val ORDER_WORDS = listOf(
    "order", "bestelling", "commande", "bestellung", "ordered", "besteld", "bestellt", "shipped",
    "verzonden", "versandt", "delivered", "bezorgd", "zugestellt", "onderweg", "delivery", "levering",
    "bezorging", "parcel", "pakket", "package", "tracking", "booking", "boeking", "reservation",
    "reservering", "confirmation", "bevestiging", "ticket", "flight", "vlucht", "itinerary", "check-in", "hotel",
)

/**
 * Mail received after `after` whose subject sounds like an order, delivery or
 * booking, outside `exclude`, oldest first, with its HTML.
 */
suspend fun JmapClient.orderCandidates(exclude: List<String>, after: Long, limit: Int): List<OrderMail> {
    val account = JRaw.account(this)
    val conds = mutableListOf<Any?>(
        mapOf("operator" to "OR", "conditions" to ORDER_WORDS.map { mapOf("subject" to it) }),
        mapOf("after" to utcDate(after)),
    )
    if (exclude.isNotEmpty()) conds += mapOf("inMailboxOtherThan" to exclude)
    val r = JRaw.calls(
        this, ATTACH_USING,
        "Email/query" to jsonOf(
            "accountId" to account, "filter" to mapOf("operator" to "AND", "conditions" to conds),
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to true)), "limit" to limit,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("id", "threadId", "from", "subject", "receivedAt", "mailboxIds", "htmlBody", "bodyValues"),
            "fetchHTMLBodyValues" to true, "maxBodyValueBytes" to 400_000,
        ),
    )
    val list = r[1].a("list").orEmpty().mapNotNull { it.obj() }
    return JRaw.strings(r[0]["ids"]).mapNotNull { id -> list.firstOrNull { it.s("id") == id } }.map { e ->
        val html = e.a("htmlBody").orEmpty().mapNotNull { it.obj() }
            .filter { it.s("type") == "text/html" }
            .mapNotNull { it.s("partId") }
            .mapNotNull { part -> e.o("bodyValues")?.o(part)?.s("value") }
            .joinToString("\n")
        OrderMail(
            id = e.s("id") ?: "",
            threadId = e.s("threadId") ?: "",
            subject = e.s("subject") ?: "",
            from = JRaw.firstAddress(e["from"]),
            receivedAt = JRaw.parseUtc(e.s("receivedAt") ?: ""),
            mailboxIds = JRaw.trueKeys(e["mailboxIds"]),
            html = html,
        )
    }
}
