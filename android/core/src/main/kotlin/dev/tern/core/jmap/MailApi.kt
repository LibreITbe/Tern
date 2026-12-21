package dev.tern.core.jmap

import dev.tern.core.model.*
import kotlinx.serialization.json.*

/** Read/write JMAP Mail calls used by the sync engine (port of tern_jmap `mail.rs` / `server.rs`). */

val MAIL_USING = listOf(Cap.MAIL)
val SUBMIT_USING = listOf(Cap.MAIL, Cap.SUBMISSION)

/** Bodies larger than this are cut by the server ([FullEmail.truncated]). */
const val MAX_BODY_VALUE_BYTES = 2 * 1024 * 1024

private val LIST_HEADERS = listOf(
    "header:List-Unsubscribe:asURLs",
    "header:List-Unsubscribe-Post:asText",
    "header:List-Id:asText",
    "header:Precedence:asText",
    "header:Auto-Submitted:asText",
    "header:X-Auto-Response-Suppress:asText",
    "header:Feedback-ID:asText",
)

val LIST_PROPERTIES: List<String> = listOf(
    "id", "threadId", "mailboxIds", "keywords", "from", "to", "subject", "preview", "receivedAt", "hasAttachment", "size",
) + LIST_HEADERS

val FULL_PROPERTIES: List<String> = listOf(
    "id", "threadId", "mailboxIds", "keywords", "from", "to", "cc", "bcc", "replyTo", "subject", "preview",
    "receivedAt", "sentAt", "messageId", "references", "inReplyTo", "textBody", "htmlBody", "attachments",
    "bodyValues", "blobId", "size",
    // Its root (asked without sub-parts, with `headers`) gives the header order: see trustedAuthResults.
    "bodyStructure",
    "header:Authentication-Results:asText:all",
    "header:X-Spam-Status:asText:all",
    "header:X-Spam-Score:asText:all",
    "header:X-Spam-Result:asText:all",
    "header:Disposition-Notification-To:asAddresses",
    "header:Autocrypt:asText",
) + LIST_HEADERS

/** Body part properties for full emails; `headers` for the root of `bodyStructure`. */
val FULL_BODY_PROPERTIES = listOf("partId", "blobId", "size", "name", "type", "charset", "disposition", "cid", "headers")

val MAILBOX_PROPERTIES = listOf(
    "id", "name", "parentId", "role", "sortOrder", "totalEmails", "unreadEmails", "totalThreads", "unreadThreads", "myRights",
)

// --- conversion ---

fun parseAddresses(e: JsonElement?): List<Address> = e.arr()?.mapNotNull { a ->
    val o = a.obj() ?: return@mapNotNull null
    val email = o.s("email") ?: return@mapNotNull null
    Address(o.s("name")?.takeIf { it.isNotBlank() }, email)
} ?: emptyList()

fun parseMailbox(o: JsonObject): Mailbox {
    val r = o.o("myRights")
    return Mailbox(
        id = o.s("id") ?: "",
        name = o.s("name") ?: "",
        parentId = o.s("parentId"),
        role = o.s("role")?.lowercase(),
        sortOrder = (o.l("sortOrder") ?: 0).toInt(),
        totalEmails = (o.l("totalEmails") ?: 0).toInt(),
        unreadEmails = (o.l("unreadEmails") ?: 0).toInt(),
        totalThreads = (o.l("totalThreads") ?: 0).toInt(),
        unreadThreads = (o.l("unreadThreads") ?: 0).toInt(),
        rights = r?.let {
            MailboxRights(
                maySetSeen = it.b("maySetSeen") ?: true,
                mayCreateChild = it.b("mayCreateChild") ?: true,
                mayRename = it.b("mayRename") ?: true,
                mayDelete = it.b("mayDelete") ?: true,
            )
        },
    )
}

fun keywordsOf(o: JsonObject): List<String> =
    o.o("keywords")?.filterValues { it.bool() == true }?.keys?.toList() ?: emptyList()

fun listHeadersOf(o: JsonObject): ListHeaders {
    fun t(name: String) = o.s("header:$name:asText")
    return ListHeaders(
        listUnsubscribe = o["header:List-Unsubscribe:asURLs"].arr()?.mapNotNull { it.str() } ?: emptyList(),
        listUnsubscribePost = t("List-Unsubscribe-Post"),
        listId = t("List-Id"),
        precedence = t("Precedence"),
        autoSubmitted = t("Auto-Submitted"),
        xAutoResponseSuppress = t("X-Auto-Response-Suppress"),
        feedbackId = t("Feedback-ID"),
    )
}

/** A raw list row as cached (summary fields + list headers); the app derives category etc. */
data class RawSummary(val summary: EmailSummary, val headers: ListHeaders, val size: Long)

fun parseSummary(o: JsonObject, threadSize: Int = 1): RawSummary {
    val kw = keywordsOf(o)
    fun has(k: String) = kw.any { it.equals(k, ignoreCase = true) }
    val s = EmailSummary(
        id = o.s("id") ?: "",
        threadId = o.s("threadId") ?: "",
        mailboxIds = o.o("mailboxIds")?.filterValues { it.bool() == true }?.keys?.toList() ?: emptyList(),
        from = parseAddresses(o["from"]),
        to = parseAddresses(o["to"]),
        subject = o.s("subject") ?: "",
        preview = o.s("preview") ?: "",
        receivedAt = parseUtc(o.s("receivedAt")) ?: 0,
        seen = has("\$seen"),
        flagged = has("\$flagged"),
        answered = has("\$answered"),
        hasAttachment = o.b("hasAttachment") ?: false,
        threadSize = threadSize,
        keywords = kw,
    )
    return RawSummary(s, listHeadersOf(o), o.l("size") ?: 0)
}

private fun mime(p: JsonObject) = (p.s("type") ?: "application/octet-stream").lowercase()

private fun dateOffsetMinutes(sentAt: String?): Int? = sentAt?.let {
    runCatching { java.time.OffsetDateTime.parse(it).offset.totalSeconds / 60 }.getOrNull()
}

fun parseFull(o: JsonObject): FullEmail {
    val values = o.o("bodyValues") ?: JsonObject(emptyMap())
    val html = o.a("htmlBody")?.mapNotNull { it.obj() } ?: emptyList()
    val text = o.a("textBody")?.mapNotNull { it.obj() } ?: emptyList()
    val parts = if (html.any { mime(it) == "text/html" }) html else text
    var truncated = false
    val body = mutableListOf<BodyPart>()
    for (p in parts) {
        val ty = mime(p)
        if (ty.startsWith("text/")) {
            val v = p.s("partId")?.let { values.o(it) } ?: continue
            if (v.b("isTruncated") == true) truncated = true
            val value = v.s("value") ?: ""
            body += if (ty == "text/html") BodyPart.Html(value) else BodyPart.Text(value)
        } else if (ty.startsWith("image/")) {
            val blob = p.s("blobId") ?: continue
            body += BodyPart.Image(blob, ty, p.l("size") ?: 0)
        }
    }
    val attachments = o.a("attachments")?.mapNotNull { it.obj() }?.mapNotNull { p ->
        val blob = p.s("blobId") ?: return@mapNotNull null
        Attachment(
            blobId = blob,
            name = p.s("name"),
            mimeType = mime(p),
            size = p.l("size") ?: 0,
            cid = p.s("cid")?.trim()?.removePrefix("<")?.removeSuffix(">")?.takeIf { it.isNotEmpty() },
            disposition = p.s("disposition")?.lowercase(),
        )
    } ?: emptyList()
    fun all(name: String) = o["header:$name:asText:all"].arr()?.mapNotNull { it.str() } ?: emptyList()
    return FullEmail(
        id = o.s("id") ?: "",
        threadId = o.s("threadId") ?: "",
        mailboxIds = o.o("mailboxIds")?.filterValues { it.bool() == true }?.keys?.toList() ?: emptyList(),
        keywords = keywordsOf(o),
        messageId = o.a("messageId")?.mapNotNull { it.str() } ?: emptyList(),
        references = o.a("references")?.mapNotNull { it.str() } ?: emptyList(),
        inReplyTo = o.a("inReplyTo")?.mapNotNull { it.str() } ?: emptyList(),
        from = parseAddresses(o["from"]),
        to = parseAddresses(o["to"]),
        cc = parseAddresses(o["cc"]),
        bcc = parseAddresses(o["bcc"]),
        replyTo = parseAddresses(o["replyTo"]),
        subject = o.s("subject") ?: "",
        preview = o.s("preview") ?: "",
        receivedAt = parseUtc(o.s("receivedAt")) ?: 0,
        sentAt = parseUtc(o.s("sentAt")),
        sentOffsetMinutes = dateOffsetMinutes(o.s("sentAt")),
        body = body,
        attachments = attachments,
        truncated = truncated,
        authResults = dev.tern.core.mail.trustedAuthResults(
            all("Authentication-Results"),
            o.o("bodyStructure")?.get("headers").arr()?.mapNotNull { it.obj()?.s("name") } ?: emptyList(),
        ),
        spamStatus = all("X-Spam-Status").firstOrNull(),
        spamScore = all("X-Spam-Score").firstOrNull(),
        spamResult = all("X-Spam-Result").firstOrNull(),
        receiptTo = parseAddresses(o["header:Disposition-Notification-To:asAddresses"]),
        blobId = o.s("blobId"),
        autocrypt = o.s("header:Autocrypt:asText"),
        listHeaders = listHeadersOf(o),
        size = o.l("size") ?: 0,
    )
}

fun parseIdentity(o: JsonObject) = Identity(
    id = o.s("id") ?: "",
    name = o.s("name") ?: "",
    email = o.s("email") ?: "",
    replyTo = parseAddresses(o["replyTo"]),
    bcc = parseAddresses(o["bcc"]),
    textSignature = o.s("textSignature") ?: "",
    htmlSignature = o.s("htmlSignature") ?: "",
    mayDelete = o.b("mayDelete") ?: true,
)

// --- calls ---

data class Changes<T>(val created: List<T>, val updated: List<T>, val destroyed: List<String>, val newState: String, val hasMore: Boolean)

class CannotCalculateChanges : Exception("cannotCalculateChanges")

private fun rethrowChanges(e: JmapException.Rejected): Nothing =
    if (e.type == "cannotCalculateChanges") throw CannotCalculateChanges() else throw e

suspend fun JmapClient.mailboxes(accountId: String = this.accountId): Pair<List<Mailbox>, String> {
    val r = call("Mailbox/get", jsonOf("accountId" to accountId, "ids" to null, "properties" to MAILBOX_PROPERTIES), MAIL_USING)
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseMailbox) } to (r.s("state") ?: "")
}

suspend fun JmapClient.mailboxChanges(since: String, accountId: String = this.accountId): Changes<Mailbox> {
    lateinit var ch: Call; lateinit var c: Call; lateinit var u: Call
    val r = request(MAIL_USING) {
        ch = call("Mailbox/changes", jsonOf("accountId" to accountId, "sinceState" to since, "maxChanges" to 500))
        c = call("Mailbox/get", jsonOf("accountId" to accountId, "#ids" to ch.ref("/created"), "properties" to MAILBOX_PROPERTIES))
        u = call("Mailbox/get", jsonOf("accountId" to accountId, "#ids" to ch.ref("/updated"), "properties" to MAILBOX_PROPERTIES))
    }
    val changes = try { r[ch] } catch (e: JmapException.Rejected) { rethrowChanges(e) }
    return Changes(
        r[c].a("list").orEmpty().mapNotNull { it.obj()?.let(::parseMailbox) },
        r[u].a("list").orEmpty().mapNotNull { it.obj()?.let(::parseMailbox) },
        changes.a("destroyed").orEmpty().mapNotNull { it.str() },
        changes.s("newState") ?: since,
        changes.b("hasMoreChanges") ?: false,
    )
}

/** One page of a thread-collapsed list, with every email of its threads. */
data class QueryPage(
    val ids: List<String>,
    val total: Int?,
    val position: Int,
    val queryState: String,
    /** The newest email per thread (the rows), in order. */
    val rows: List<RawSummary>,
    /** Every email of those threads. */
    val threadEmails: List<RawSummary>,
    val threads: Map<String, List<String>>,
    val emailState: String,
)

sealed class PageStart {
    data class Position(val position: Int) : PageStart()
    data class After(val emailId: String) : PageStart()
}

suspend fun JmapClient.queryPage(filter: JsonObject?, start: PageStart, limit: Int, collapse: Boolean = true, accountId: String = this.accountId): QueryPage {
    lateinit var q: Call; lateinit var g: Call; lateinit var t: Call; lateinit var m: Call
    val r = request(MAIL_USING) {
        val args = mutableMapOf<String, Any?>(
            "accountId" to accountId,
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)),
            "limit" to limit,
            "calculateTotal" to true,
            "collapseThreads" to collapse,
        )
        if (filter != null) args["filter"] = filter
        when (start) {
            is PageStart.Position -> args["position"] = start.position
            is PageStart.After -> { args["anchor"] = start.emailId; args["anchorOffset"] = 1 }
        }
        q = call("Email/query", toJson(args).jsonObject)
        g = call("Email/get", jsonOf("accountId" to accountId, "#ids" to q.ref("/ids"), "properties" to LIST_PROPERTIES))
        t = call("Thread/get", jsonOf("accountId" to accountId, "#ids" to g.ref("/list/*/threadId")))
        m = call("Email/get", jsonOf("accountId" to accountId, "#ids" to t.ref("/list/*/emailIds"), "properties" to LIST_PROPERTIES))
    }
    // The query's own error first (anchorNotFound): the others only say invalidResultReference.
    val query = r[q]
    val threads = r[t].a("list").orEmpty().mapNotNull { it.obj() }
        .associate { (it.s("id") ?: "") to (it.a("emailIds")?.mapNotNull { e -> e.str() } ?: emptyList()) }
    val got = r[g]
    val members = r[m]
    val rows = got.a("list").orEmpty().mapNotNull { it.obj() }.map { o ->
        val raw = parseSummary(o)
        raw.copy(summary = raw.summary.copy(threadSize = threads[raw.summary.threadId]?.size ?: 1))
    }
    val byId = rows.associateBy { it.summary.id }
    return QueryPage(
        ids = query.a("ids").orEmpty().mapNotNull { it.str() },
        total = query.l("total")?.toInt(),
        position = (query.l("position") ?: 0).toInt(),
        queryState = query.s("queryState") ?: "",
        rows = query.a("ids").orEmpty().mapNotNull { byId[it.str()] },
        threadEmails = members.a("list").orEmpty().mapNotNull { it.obj() }.map { o ->
            val raw = parseSummary(o)
            raw.copy(summary = raw.summary.copy(threadSize = threads[raw.summary.threadId]?.size ?: 1))
        },
        threads = threads,
        emailState = got.s("state") ?: "",
    )
}

suspend fun JmapClient.emailChanges(since: String, accountId: String = this.accountId): Changes<RawSummary> {
    lateinit var ch: Call; lateinit var c: Call; lateinit var u: Call
    val r = request(MAIL_USING) {
        ch = call("Email/changes", jsonOf("accountId" to accountId, "sinceState" to since, "maxChanges" to 500))
        c = call("Email/get", jsonOf("accountId" to accountId, "#ids" to ch.ref("/created"), "properties" to LIST_PROPERTIES))
        u = call("Email/get", jsonOf("accountId" to accountId, "#ids" to ch.ref("/updated"), "properties" to LIST_PROPERTIES))
    }
    val changes = try { r[ch] } catch (e: JmapException.Rejected) { rethrowChanges(e) }
    return Changes(
        r[c].a("list").orEmpty().mapNotNull { it.obj()?.let { o -> parseSummary(o) } },
        r[u].a("list").orEmpty().mapNotNull { it.obj()?.let { o -> parseSummary(o) } },
        changes.a("destroyed").orEmpty().mapNotNull { it.str() },
        changes.s("newState") ?: since,
        changes.b("hasMoreChanges") ?: false,
    )
}

/** Threads by id (their email ids, oldest first). */
suspend fun JmapClient.threads(ids: List<String>, accountId: String = this.accountId): Map<String, List<String>> {
    if (ids.isEmpty()) return emptyMap()
    val r = call("Thread/get", jsonOf("accountId" to accountId, "ids" to ids), MAIL_USING)
    return r.a("list").orEmpty().mapNotNull { it.obj() }
        .associate { (it.s("id") ?: "") to (it.a("emailIds")?.mapNotNull { e -> e.str() } ?: emptyList()) }
}

suspend fun JmapClient.listEmails(ids: List<String>, accountId: String = this.accountId): List<RawSummary> {
    if (ids.isEmpty()) return emptyList()
    return ids.chunked(200).flatMap { chunk ->
        call("Email/get", jsonOf("accountId" to accountId, "ids" to chunk, "properties" to LIST_PROPERTIES), MAIL_USING)
            .a("list").orEmpty().mapNotNull { it.obj()?.let { o -> parseSummary(o) } }
    }
}

/** Every email of a thread with bodies. */
suspend fun JmapClient.threadEmails(threadId: String, accountId: String = this.accountId): List<FullEmail> {
    lateinit var t: Call; lateinit var g: Call
    val r = request(MAIL_USING) {
        t = call("Thread/get", jsonOf("accountId" to accountId, "ids" to listOf(threadId)))
        g = call("Email/get", jsonOf(
            "accountId" to accountId, "#ids" to t.ref("/list/*/emailIds"), "properties" to FULL_PROPERTIES,
            "fetchHTMLBodyValues" to true, "fetchTextBodyValues" to true, "maxBodyValueBytes" to MAX_BODY_VALUE_BYTES,
            "bodyProperties" to FULL_BODY_PROPERTIES,
        ))
    }
    r[t]
    return r[g].a("list").orEmpty().mapNotNull { it.obj()?.let(::parseFull) }
}

suspend fun JmapClient.emailsFull(ids: List<String>, accountId: String = this.accountId): List<FullEmail> {
    if (ids.isEmpty()) return emptyList()
    return ids.chunked(20).flatMap { chunk ->
        call("Email/get", jsonOf(
            "accountId" to accountId, "ids" to chunk, "properties" to FULL_PROPERTIES,
            "fetchHTMLBodyValues" to true, "fetchTextBodyValues" to true, "maxBodyValueBytes" to MAX_BODY_VALUE_BYTES,
            "bodyProperties" to FULL_BODY_PROPERTIES,
        ), MAIL_USING).a("list").orEmpty().mapNotNull { it.obj()?.let(::parseFull) }
    }
}

suspend fun JmapClient.fetchIdentities(accountId: String = this.accountId): List<Identity> =
    call("Identity/get", jsonOf("accountId" to accountId, "ids" to null), SUBMIT_USING)
        .a("list").orEmpty().mapNotNull { it.obj()?.let(::parseIdentity) }

/** Result of an `Email/set`: ids not changed with their error type. */
data class SetResult(val created: Map<String, JsonObject>, val notDone: Map<String, String>, val newState: String?)

fun parseSet(o: JsonObject): SetResult {
    val not = mutableMapOf<String, String>()
    for (k in listOf("notCreated", "notUpdated", "notDestroyed")) {
        o.o(k)?.forEach { (id, err) -> not[id] = err.obj()?.s("type") ?: "error" }
    }
    return SetResult(
        o.o("created")?.mapValues { it.value.obj() ?: JsonObject(emptyMap()) } ?: emptyMap(),
        not,
        o.s("newState"),
    )
}

/** Patches emails (`Email/set update`): each value is a JMAP patch object. */
suspend fun JmapClient.updateEmails(patches: Map<String, JsonObject>, accountId: String = this.accountId): SetResult =
    parseSet(call("Email/set", jsonOf("accountId" to accountId, "update" to patches), MAIL_USING))

suspend fun JmapClient.destroyEmails(ids: List<String>, accountId: String = this.accountId): SetResult =
    parseSet(call("Email/set", jsonOf("accountId" to accountId, "destroy" to ids), MAIL_USING))

/** Creates a mailbox with a role (Archive, Snoozed, …) and returns its id. */
suspend fun JmapClient.createRoleMailbox(role: String, name: String, accountId: String = this.accountId): String {
    val r = parseSet(call("Mailbox/set", jsonOf("accountId" to accountId, "create" to mapOf("m" to mapOf("name" to name, "role" to role))), MAIL_USING))
    return r.created["m"]?.s("id") ?: throw JmapException.Rejected(r.notDone["m"] ?: "notCreated", "could not create the $name folder")
}
