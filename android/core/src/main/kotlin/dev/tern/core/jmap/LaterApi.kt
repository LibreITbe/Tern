package dev.tern.core.jmap

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Port of `tern_jmap::later`: undo send, send later and snooze on the server.
 *
 * A held submission (`HOLDFOR` / `HOLDUNTIL`) can be cancelled until it leaves; the
 * message then goes back to Drafts. Messages sent later wait in the "scheduled"
 * mailbox, snoozed ones in "snoozed" with a `$snoozed-<time>` keyword;
 * [moveDueMail] (run by any Tern that is online) moves them on when their time
 * has come. Stalwart (verified): `undoStatus: canceled` stops a held message;
 * roles `scheduled` and `snoozed` are accepted and created on demand.
 */

private val LATER_USING = listOf(Cap.MAIL, Cap.SUBMISSION)

/** Prefix of the keyword on a snoozed message (`$snoozed-<unix seconds>`). */
const val SNOOZE_PREFIX = "\$snoozed-"

/** Prefix of the follow-up reminder keyword on a sent message (`$followup-<unix seconds>`). */
const val FOLLOW_UP_PREFIX = "\$followup-"

/** A sent message that came back because nobody replied ("Follow up" chip). */
const val FOLLOW_UP = "\$followup"

/** The wake-up time in a snooze keyword. */
fun snoozeUntil(keyword: String): Long? = keywordTime(keyword, SNOOZE_PREFIX)

/** The reminder time in a follow-up keyword. */
fun followUpDue(keyword: String): Long? = keywordTime(keyword, FOLLOW_UP_PREFIX)

private fun keywordTime(keyword: String, prefix: String): Long? {
    val k = keyword.lowercase()
    if (!k.startsWith(prefix)) return null
    val n = k.substring(prefix.length)
    if (n.isEmpty() || !n.all { it.isDigit() || it == '+' || it == '-' }) return null
    return n.toLongOrNull()
}

/**
 * How far ahead the server accepts a held message (seconds; 0 = not at all),
 * from the session document as the server sends it now.
 */
suspend fun JmapClient.maxDelayedSend(): Long {
    val s = connect()
    return s.raw.o("accounts")?.o(s.mailAccountId ?: "")?.o("accountCapabilities")
        ?.o(Cap.SUBMISSION)?.l("maxDelayedSend") ?: 0
}

/** Can a message be held until `at` (unix seconds)? */
suspend fun JmapClient.canHoldUntil(at: Long): Boolean =
    at - System.currentTimeMillis() / 1000 <= maxDelayedSend()

/** Pending (not yet sent) submissions of an email: `(id, sendAt)`. */
suspend fun JmapClient.pendingSubmissions(emailId: String): List<Pair<String, Long>> {
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, LATER_USING,
        "EmailSubmission/query" to jsonOf(
            "accountId" to account, "filter" to mapOf("emailIds" to listOf(emailId), "undoStatus" to "pending"),
        ),
        "EmailSubmission/get" to jsonOf(
            "accountId" to account, "properties" to listOf("id", "sendAt", "undoStatus"),
            "#ids" to resultOf("c0", "EmailSubmission/query", "/ids"),
        ),
    )
    return r[1].a("list").orEmpty().mapNotNull { it.obj() }
        .filter { it.s("undoStatus") == "pending" }
        .mapNotNull { s -> (s.s("id") ?: return@mapNotNull null) to JRaw.parseUtc(s.s("sendAt")) }
}

/**
 * Stop held messages (a mail merge's copies: email id, submission id) and delete
 * them. Returns how many were stopped; ones that already left are counted out.
 */
suspend fun JmapClient.cancelAndDestroy(sent: List<Pair<String, String>>): Int {
    if (sent.isEmpty()) return 0
    val account = JRaw.account(this)
    val update = sent.associate { (_, sub) -> sub to mapOf("undoStatus" to "canceled") }
    val r = JRaw.call(this, LATER_USING, "EmailSubmission/set", jsonOf("accountId" to account, "update" to update))
    val stopped = sent.filter { (_, sub) -> r.o("notUpdated")?.containsKey(sub) != true }.map { it.first }
    if (stopped.isNotEmpty()) {
        JRaw.call(this, LATER_USING, "Email/set", jsonOf("accountId" to account, "destroy" to stopped))
    }
    return stopped.size
}

/**
 * Stop a held message from going out and put it back in Drafts. `submission` is
 * known right after sending; otherwise it is looked up. Fails with Rejected when
 * it has already left.
 */
suspend fun JmapClient.cancelSend(emailId: String, submission: String?) {
    val submissions = submission?.let { listOf(it) } ?: pendingSubmissions(emailId).map { it.first }
    if (submissions.isEmpty()) throw JRaw.refused("alreadySent", "it has already been sent")
    val account = JRaw.account(this)
    val r = JRaw.call(
        this, LATER_USING, "EmailSubmission/set",
        jsonOf("accountId" to account, "update" to submissions.associateWith { mapOf("undoStatus" to "canceled") }),
    )
    if (r.o("notUpdated")?.isNotEmpty() == true) throw JRaw.refused("alreadySent", "it has already been sent")
    val drafts = JRaw.roleMailbox(this, "drafts", "Drafts")
    val back = JRaw.call(
        this, LATER_USING, "Email/set",
        jsonOf(
            "accountId" to account,
            "update" to mapOf(emailId to mapOf("mailboxIds" to mapOf(drafts to true), "keywords/\$draft" to true)),
        ),
    )
    back.o("notUpdated")?.values?.firstOrNull()?.obj()?.let { e ->
        throw JRaw.refused(e.s("type"), "it wasn't sent, but couldn't go back to Drafts: ${e.s("description") ?: "refused"}")
    }
}

/**
 * Move on what is due: sent "later" messages from Scheduled to Sent, and snoozed
 * ones whose time has come back to the Inbox (unread). Returns how many messages
 * moved.
 */
suspend fun JmapClient.moveDueMail(now: Long): Int {
    val boxes = JRaw.mailboxes(this)
    val find = { role: String -> boxes.firstOrNull { it.role == role }?.takeIf { it.totalEmails > 0 }?.id }
    val scheduled = find("scheduled")
    val snoozed = find("snoozed")
    val account = JRaw.account(this)
    val update = linkedMapOf<String, JsonElement>()

    if (scheduled != null) {
        val q = JRaw.call(
            this, LATER_USING, "Email/query",
            jsonOf("accountId" to account, "filter" to mapOf("inMailbox" to scheduled), "limit" to 500),
        )
        val emails = JRaw.strings(q["ids"])
        if (emails.isNotEmpty()) {
            val r = JRaw.calls(
                this, LATER_USING,
                "EmailSubmission/query" to jsonOf("accountId" to account, "filter" to mapOf("emailIds" to emails)),
                "EmailSubmission/get" to jsonOf(
                    "accountId" to account, "properties" to listOf("emailId", "undoStatus"),
                    "#ids" to resultOf("c0", "EmailSubmission/query", "/ids"),
                ),
            )
            val subs = r[1].a("list").orEmpty().mapNotNull { it.obj() }
            val status = { email: String, s: String -> subs.any { it.s("emailId") == email && it.s("undoStatus") == s } }
            var sent: String? = null
            var drafts: String? = null
            for (e in emails) {
                if (status(e, "pending")) continue
                if (status(e, "final")) {
                    val target = sent ?: JRaw.roleMailbox(this, "sent", "Sent").also { sent = it }
                    update[e] = jsonOf("mailboxIds" to mapOf(target to true))
                } else if (status(e, "canceled")) {
                    // Cancelled elsewhere without being put back.
                    val target = drafts ?: JRaw.roleMailbox(this, "drafts", "Drafts").also { drafts = it }
                    update[e] = jsonOf("mailboxIds" to mapOf(target to true), "keywords/\$draft" to true)
                }
                // No submission: someone filed it here by hand.
            }
        }
    }

    if (snoozed != null) {
        val r = JRaw.calls(
            this, LATER_USING,
            "Email/query" to jsonOf("accountId" to account, "filter" to mapOf("inMailbox" to snoozed), "limit" to 500),
            "Email/get" to jsonOf(
                "accountId" to account, "properties" to listOf("keywords"),
                "#ids" to resultOf("c0", "Email/query", "/ids"),
            ),
        )
        var inbox: String? = null
        for (e in r[1].a("list").orEmpty().mapNotNull { it.obj() }) {
            val id = e.s("id") ?: continue
            // Normally one; a message snoozed again after being moved out by hand
            // keeps the old one too: wake at the latest, clear them all.
            val marks = e.o("keywords")?.keys.orEmpty().mapNotNull { k -> snoozeUntil(k)?.let { k to it } }
            val until = marks.maxOfOrNull { it.second } ?: continue
            if (until > now) continue
            val target = inbox ?: JRaw.roleMailbox(this, "inbox", "Inbox").also { inbox = it }
            val patch = linkedMapOf<String, JsonElement>("mailboxIds" to jsonOf(target to true))
            for ((keyword, _) in marks) patch["keywords/$keyword"] = JsonNull
            patch["keywords/\$seen"] = JsonNull
            update[id] = JsonObject(patch)
        }
    }

    if (update.isEmpty()) return 0
    val r = JRaw.call(this, LATER_USING, "Email/set", jsonOf("accountId" to account, "update" to JsonObject(update)))
    return update.size - (r.o("notUpdated")?.size ?: 0)
}

/** Sender addresses (lower case) and `receivedAt` of every email in a thread. */
suspend fun JmapClient.threadSenders(threadId: String): List<Pair<List<String>, Long>> {
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, LATER_USING,
        "Thread/get" to jsonOf("accountId" to account, "ids" to listOf(threadId)),
        "Email/get" to jsonOf(
            "accountId" to account, "properties" to listOf("from", "receivedAt"),
            "#ids" to resultOf("c0", "Thread/get", "/list/*/emailIds"),
        ),
    )
    return r[1].a("list").orEmpty().mapNotNull { it.obj() }.map { e ->
        e.a("from").orEmpty().mapNotNull { it.obj()?.s("email")?.lowercase() } to JRaw.parseUtc(e.s("receivedAt"))
    }
}

/**
 * Settle a due follow-up reminder. Re-reads the keywords first: another device may
 * have done it already. Returns whether anything was done.
 */
suspend fun JmapClient.finishFollowUp(emailId: String, now: Long, backToInbox: Boolean): Boolean {
    val account = JRaw.account(this)
    val r = JRaw.call(
        this, LATER_USING, "Email/get",
        jsonOf("accountId" to account, "ids" to listOf(emailId), "properties" to listOf("keywords")),
    )
    val marks = r.a("list")?.firstOrNull()?.obj()?.o("keywords")?.keys.orEmpty()
        .mapNotNull { k -> followUpDue(k)?.let { k to it } }
    if (marks.none { it.second <= now }) return false
    val patch = linkedMapOf<String, JsonElement>()
    for ((keyword, _) in marks) patch["keywords/$keyword"] = JsonNull
    if (backToInbox) {
        val inbox = JRaw.roleMailbox(this, "inbox", "Inbox")
        patch["mailboxIds/$inbox"] = JsonPrimitive(true)
        patch["keywords/\$seen"] = JsonNull
        patch["keywords/$FOLLOW_UP"] = JsonPrimitive(true)
    }
    val set = JRaw.call(
        this, LATER_USING, "Email/set",
        jsonOf("accountId" to account, "update" to mapOf(emailId to JsonObject(patch))),
    )
    set.o("notUpdated")?.values?.firstOrNull()?.obj()?.let { e ->
        throw JRaw.refused(e.s("type"), "the follow-up reminder couldn't be handled: ${e.s("description") ?: "refused"}")
    }
    return true
}

/** A message that comes back or goes out between two times (Today's "Back today"). */
data class ComingBack(
    val emailId: String,
    val threadId: String,
    val subject: String,
    val from: List<dev.tern.core.model.Address>,
    val to: List<dev.tern.core.model.Address>,
    /** When it wakes up (snoozed) or is sent (scheduled), unix seconds. */
    val at: Long,
    /** "snoozed" or "scheduled". */
    val kind: String,
)

/**
 * Snoozed mail waking up and mail scheduled to be sent in `[from, until)`, soonest
 * first (port of `JmapClient::coming_back`). Undo-send holds (seconds away) aren't "scheduled".
 */
suspend fun JmapClient.comingBack(from: Long, until: Long): List<ComingBack> {
    val boxes = JRaw.mailboxes(this)
    val find = { role: String -> boxes.firstOrNull { it.role == role }?.takeIf { it.totalEmails > 0 }?.id }
    val account = JRaw.account(this)
    val props = listOf("threadId", "subject", "from", "to", "keywords")
    val out = ArrayList<ComingBack>()
    fun item(e: JsonObject, at: Long, kind: String) = ComingBack(
        e.s("id").orEmpty(), e.s("threadId").orEmpty(), e.s("subject").orEmpty(),
        parseAddresses(e["from"]), parseAddresses(e["to"]), at, kind,
    )

    find("snoozed")?.let { snoozed ->
        val r = JRaw.calls(
            this, LATER_USING,
            "Email/query" to jsonOf("accountId" to account, "filter" to mapOf("inMailbox" to snoozed), "limit" to 500),
            "Email/get" to jsonOf("accountId" to account, "properties" to props, "#ids" to resultOf("c0", "Email/query", "/ids")),
        )
        for (e in r[1].a("list").orEmpty().mapNotNull { it.obj() }) {
            val at = e.o("keywords")?.keys.orEmpty().mapNotNull { snoozeUntil(it) }.maxOrNull() ?: continue
            if (at in from until until) out += item(e, at, "snoozed")
        }
    }

    if (find("scheduled") != null) {
        val r = JRaw.calls(
            this, LATER_USING,
            "EmailSubmission/query" to jsonOf(
                "accountId" to account,
                "filter" to mapOf("undoStatus" to "pending", "after" to utcDate(maxOf(0, from)), "before" to utcDate(until)),
            ),
            "EmailSubmission/get" to jsonOf(
                "accountId" to account, "properties" to listOf("emailId", "sendAt"),
                "#ids" to resultOf("c0", "EmailSubmission/query", "/ids"),
            ),
            "Email/get" to jsonOf(
                "accountId" to account, "properties" to props,
                "#ids" to resultOf("c1", "EmailSubmission/get", "/list/*/emailId"),
            ),
        )
        val emails = r[2].a("list").orEmpty().mapNotNull { it.obj() }
        for (s in r[1].a("list").orEmpty().mapNotNull { it.obj() }) {
            val at = parseUtc(s.s("sendAt")) ?: continue
            // A held "undo send" leaves within seconds: not something to plan around.
            if (at < from + 60 || at >= until) continue
            val e = emails.firstOrNull { it.s("id") == s.s("emailId") } ?: continue
            out += item(e, at, "scheduled")
        }
    }
    return out.sortedBy { it.at }
}
