package dev.tern.core.jmap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::cleanup`: who fills the Inbox (counted on the server,
 * newest first), their time zone (`sentAt`), and the biggest messages.
 */

/** One sender's mail in the Inbox. */
@Serializable
data class SenderStat(
    val email: String,
    val name: String?,
    val count: Int,
    val unread: Int,
    /** Newest message (unix seconds) and its id (for unsubscribing). */
    val newestAt: Long,
    val newestId: String,
    /** The newest message says how to unsubscribe (`List-Unsubscribe`). */
    val list: Boolean,
)

/** RFC 3339 UTC date → unix seconds (JMAP `UTCDate`, e.g. `2026-11-26T08:13:00Z`). */
internal fun utcSeconds(s: String): Long? {
    if (s.length < 19) return null
    val date = dev.tern.core.filters.parseDay(s.substring(0, 10)) ?: return null
    val n = { a: Int, b: Int -> s.substring(a, b).takeIf { p -> p.all { it.isDigit() || it == '+' || it == '-' } }?.toLongOrNull() }
    val h = n(11, 13) ?: return null
    val m = n(14, 16) ?: return null
    val sec = n(17, 19) ?: return null
    return date + h * 3600 + m * 60 + sec
}

/** Count `Email/get` results per sender (input newest first). */
fun tallySenders(emails: List<JsonObject>): List<SenderStat> {
    val out = mutableListOf<SenderStat>()
    for (e in emails) {
        val from = e.a("from")?.firstOrNull()?.obj() ?: continue
        val email = from.s("email")?.trim()?.lowercase() ?: continue
        if (email.isEmpty()) continue
        val unread = e.o("keywords")?.b("\$seen") != true
        val i = out.indexOfFirst { it.email == email }
        if (i >= 0) {
            val s = out[i]
            out[i] = s.copy(count = s.count + 1, unread = s.unread + if (unread) 1 else 0)
        } else {
            out += SenderStat(
                email = email,
                name = from.s("name")?.takeIf { it.isNotBlank() },
                count = 1,
                unread = if (unread) 1 else 0,
                newestAt = e.s("receivedAt")?.let(::utcSeconds) ?: 0,
                newestId = e.s("id") ?: "",
                list = e.a("header:List-Unsubscribe:asURLs")?.isNotEmpty() == true,
            )
        }
    }
    return out.sortedWith(compareByDescending<SenderStat> { it.count }.thenByDescending { it.newestAt })
}

/** Senders of the newest `max` messages in `inbox`, most mail first. */
suspend fun JmapClient.inboxSenders(inbox: String, max: Int): List<SenderStat> {
    val page = 500
    val account = JRaw.account(this)
    val emails = mutableListOf<JsonObject>()
    var position = 0
    while (emails.size < max) {
        val r = JRaw.calls(
            this, listOf(Cap.MAIL),
            "Email/query" to jsonOf(
                "accountId" to account, "filter" to mapOf("inMailbox" to inbox),
                "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)),
                "position" to position, "limit" to page,
            ),
            "Email/get" to jsonOf(
                "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
                "properties" to listOf("from", "receivedAt", "keywords", "header:List-Unsubscribe:asURLs"),
            ),
        )
        val found = r[0].a("ids")?.size ?: 0
        emails += r[1].a("list").orEmpty().mapNotNull { it.obj() }
        if (found < page) break
        position += page
    }
    return tallySenders(emails.take(max))
}

/** The `Date` header (JMAP `sentAt`, with the sender's UTC offset) of the newest message from `address`. */
suspend fun JmapClient.lastSentAt(address: String): String? {
    val a = address.trim().lowercase()
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, listOf(Cap.MAIL),
        "Email/query" to jsonOf(
            "accountId" to account, "filter" to mapOf("from" to a),
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)), "limit" to 5,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("from", "sentAt"),
        ),
    )
    return r[1].a("list").orEmpty().mapNotNull { it.obj() }
        .firstOrNull { e -> e.a("from").orEmpty().any { it.obj()?.s("email")?.trim()?.lowercase() == a } }
        ?.s("sentAt")
}

/** A big message, for freeing storage. */
@Serializable
data class BigEmail(
    val id: String,
    val threadId: String,
    val subject: String,
    val fromName: String?,
    val fromEmail: String,
    val receivedAt: Long,
    val size: Long,
    val mailboxIds: List<String>,
    /** Its attachments, biggest first. */
    val attachments: List<BigAttachment>,
)

@Serializable
data class BigAttachment(val name: String?, val mimeType: String, val size: Long)

/** `Email/get` results → big messages. */
fun bigEmails(list: List<JsonObject>): List<BigEmail> = list.mapNotNull { e ->
    val from = e.a("from")?.firstOrNull()?.obj()
    val attachments = e.a("attachments").orEmpty().mapNotNull { it.obj() }.map { a ->
        BigAttachment(
            name = a.s("name")?.takeIf { it.isNotBlank() },
            mimeType = a.s("type") ?: "application/octet-stream",
            size = a.l("size")?.takeIf { it >= 0 } ?: 0,
        )
    }.sortedByDescending { it.size }
    BigEmail(
        id = e.s("id") ?: return@mapNotNull null,
        threadId = e.s("threadId") ?: "",
        subject = e.s("subject") ?: "",
        fromName = from?.s("name")?.takeIf { it.isNotBlank() },
        fromEmail = from?.s("email") ?: "",
        receivedAt = e.s("receivedAt")?.let(::utcSeconds) ?: 0,
        size = e.l("size")?.takeIf { it >= 0 } ?: 0,
        mailboxIds = JRaw.trueKeys(e["mailboxIds"]),
        attachments = attachments,
    )
}

/** The `limit` biggest messages in every folder, biggest first. */
suspend fun JmapClient.largestEmails(limit: Int): List<BigEmail> {
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, listOf(Cap.MAIL),
        "Email/query" to jsonOf(
            "accountId" to account, "sort" to listOf(mapOf("property" to "size", "isAscending" to false)), "limit" to limit,
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("threadId", "subject", "from", "receivedAt", "size", "mailboxIds", "attachments"),
        ),
    )
    return bigEmails(r[1].a("list").orEmpty().mapNotNull { it.obj() }).sortedByDescending { it.size }
}
