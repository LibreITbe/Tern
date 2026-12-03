package dev.tern.core.jmap

import dev.tern.core.filters.Filters
import dev.tern.core.filters.SCREENER_FOLDER
import dev.tern.core.filters.SCRIPT_NAME
import dev.tern.core.filters.Vacation
import dev.tern.core.filters.filtersFromScript
import dev.tern.core.filters.sieveScriptFitting
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Port of `tern_jmap::filters`: mail filters (JMAP Sieve, RFC 9661) and the
 * out-of-office reply (VacationResponse, RFC 8621 §8).
 *
 * Stalwart treats "out of office on" as "its own `managed` script is active", and
 * only one script can be active. So without filters the out-of-office reply uses
 * the standard VacationResponse (other clients see it); with filters Tern's script
 * "tern" is active and contains the out-of-office reply too. The "tern" script
 * also keeps disabled rules (in its JSON header) when it isn't needed; then it's
 * stored inactive.
 */

/** Filters as stored on the server, for the settings screen. */
@Serializable
data class FilterState(
    val filters: Filters,
    /** The server supports filters (Sieve). */
    val filtersSupported: Boolean,
    /** The server supports an out-of-office reply. */
    val vacationSupported: Boolean,
    /** Another app's active script, which saving Tern's filters replaces. */
    val otherActive: String?,
)

private data class SieveScriptInfo(val id: String, val name: String, val blobId: String, val isActive: Boolean)

private fun setFailureText(r: JsonObject): Pair<String, String?>? {
    val e = JRaw.firstSetError(r) ?: return null
    return (e.s("type") ?: "error") to e.s("description")
}

internal fun vacationFrom(v: JsonObject): Vacation {
    val day = { k: String -> v.s(k)?.let { if (it.length >= 10) it.substring(0, 10) else null } }
    return Vacation(
        enabled = v.b("isEnabled") ?: false,
        fromDate = day("fromDate"),
        toDate = day("toDate"),
        subject = v.s("subject") ?: "",
        text = v.s("textBody") ?: "",
    )
}

private fun JmapClient.has(cap: String): Boolean = session?.capabilities?.containsKey(cap) == true

private suspend fun JmapClient.scripts(): List<SieveScriptInfo> {
    val r = JRaw.call(this, listOf(Cap.SIEVE), "SieveScript/get", jsonOf("accountId" to JRaw.account(this)))
    return r.a("list").orEmpty().mapNotNull { it.obj() }.map {
        SieveScriptInfo(it.s("id") ?: "", it.s("name") ?: "", it.s("blobId") ?: "", it.b("isActive") ?: false)
    }
}

private suspend fun JmapClient.vacation(): Vacation {
    val r = JRaw.call(
        this, listOf(Cap.VACATION), "VacationResponse/get",
        jsonOf("accountId" to JRaw.account(this), "ids" to listOf("singleton")),
    )
    return r.a("list")?.firstOrNull()?.obj()?.let(::vacationFrom) ?: Vacation()
}

private suspend fun JmapClient.setVacation(v: Vacation) {
    val day = { d: String?, time: String -> d?.let { "${it}T${time}Z" } }
    val patch = jsonOf(
        "isEnabled" to v.enabled,
        "fromDate" to day(v.fromDate, "00:00:00"),
        "toDate" to day(v.toDate, "23:59:59"),
        "subject" to v.subject.trim().ifEmpty { null },
        "textBody" to v.text.trim().ifEmpty { null },
        "htmlBody" to null,
    )
    val r = JRaw.call(
        this, listOf(Cap.VACATION), "VacationResponse/set",
        jsonOf("accountId" to JRaw.account(this), "update" to mapOf("singleton" to patch)),
    )
    setFailureText(r)?.let { (type, d) -> throw JRaw.refused(type, d) }
}

suspend fun JmapClient.loadFilters(): FilterState {
    session ?: connect()
    val filtersSupported = has(Cap.SIEVE)
    val vacationSupported = has(Cap.VACATION)
    var filters = Filters()
    var oursActive = false
    var otherActive: String? = null
    if (filtersSupported) {
        val scripts = scripts()
        scripts.firstOrNull { it.name == SCRIPT_NAME }?.let { ours ->
            val bytes = download(ours.blobId, accountId = JRaw.account(this))
            filters = filtersFromScript(String(bytes, Charsets.UTF_8)) ?: Filters()
            oursActive = ours.isActive
        }
        otherActive = scripts.firstOrNull { it.isActive && it.name != SCRIPT_NAME && it.name != "managed" }?.name
    }
    // Our active script holds the out-of-office reply; otherwise the server's setting does.
    if (!oursActive && vacationSupported) filters = filters.copy(vacation = vacation())
    return FilterState(filters, filtersSupported, vacationSupported, otherActive)
}

/** Store the filters. `ownAddresses` limit the out-of-office reply to mail sent to this account. */
suspend fun JmapClient.saveFilters(filters: Filters, ownAddresses: List<String>) {
    saveFiltersWith(filters, ownAddresses, emptyList())
}

/**
 * The Screener folder: the stored id if it still exists, else a top-level folder
 * of that name, else a new one. Returns (id, name).
 */
private suspend fun JmapClient.screenerMailbox(id: String): Pair<String, String> {
    val boxes = JRaw.mailboxes(this)
    val found = boxes.firstOrNull { id.isNotEmpty() && it.id == id }
        ?: boxes.firstOrNull { it.parentId == null && it.role == null && it.name.equals(SCREENER_FOLDER, ignoreCase = true) }
    if (found != null) return found.id to found.name
    val r = JRaw.call(
        this, listOf(Cap.MAIL), "Mailbox/set",
        jsonOf("accountId" to JRaw.account(this), "create" to mapOf("scr" to mapOf("name" to SCREENER_FOLDER, "parentId" to null))),
    )
    // Created meanwhile by another device?
    val created = r.o("created")?.o("scr")?.s("id") ?: r.o("notCreated")?.o("scr")?.s("existingId")
    if (created != null) return created to SCREENER_FOLDER
    val (type, d) = setFailureText(r) ?: ("refused" to "the Screener folder couldn't be created")
    throw JRaw.refused(type, d)
}

/** The server's script size limit (`maxSizeScript`; Stalwart: 512 KiB, verified). */
private suspend fun JmapClient.maxScriptSize(): Int {
    val fallback = 64 * 1024
    return runCatching {
        val s = connect()
        s.accounts[s.mailAccountId]?.capabilities?.get(Cap.SIEVE)?.l("maxSizeScript")?.toInt()
    }.getOrNull() ?: fallback
}

/**
 * [saveFilters] with the screener's known people (contacts, people written to;
 * most relevant first, trimmed to fit the server's size limit). Creates the
 * Screener folder when the screener is on. Returns the filters as saved (with
 * the folder filled in).
 */
suspend fun JmapClient.saveFiltersWith(filters: Filters, ownAddresses: List<String>, known: List<String>): Filters {
    session ?: connect()
    var f = filters
    if (f.screener.enabled && has(Cap.SIEVE)) {
        val (id, name) = screenerMailbox(f.screener.mailboxId)
        f = f.copy(screener = f.screener.copy(mailboxId = id, mailboxName = name))
    }
    if (!has(Cap.SIEVE)) {
        if (f.needsScript()) throw JRaw.refused("refused", "this server doesn't support filters")
        setVacation(f.vacation)
        return f
    }
    val scripts = scripts()
    val ours = scripts.firstOrNull { it.name == SCRIPT_NAME }
    val active = f.needsScript()
    val max = maxScriptSize()
    val (text, _) = sieveScriptFitting(f, ownAddresses, known, max)
    val account = JRaw.account(this)
    val blob = upload(text.toByteArray(Charsets.UTF_8), "application/sieve", account).blobId
    val args = linkedMapOf<String, JsonElement>("accountId" to JsonPrimitive(account))
    if (ours != null) {
        args["update"] = jsonOf(ours.id to mapOf("blobId" to blob))
    } else {
        args["create"] = jsonOf("t" to mapOf("name" to SCRIPT_NAME, "blobId" to blob))
    }
    if (active) {
        args["onSuccessActivateScript"] = JsonPrimitive(ours?.id ?: "#t")
    } else if (ours?.isActive == true) {
        args["onSuccessDeactivateScript"] = JsonPrimitive(true)
    }
    val r = JRaw.call(this, listOf(Cap.SIEVE), "SieveScript/set", JsonObject(args))
    setFailureText(r)?.let { (type, d) -> throw JRaw.refused(type, d) }
    if (!active && has(Cap.VACATION)) {
        // No filters: the server's own out-of-office setting (which on Stalwart
        // activates its script when switched on).
        setVacation(f.vacation)
    }
    return f
}

/**
 * Ids of the emails from exactly `address` (the From address, not a display name
 * or a longer address containing it), optionally only in `mailbox` and / or only
 * unread. For "also apply to existing mail" when a rule is made from a message;
 * at most 2000 emails.
 */
suspend fun JmapClient.emailsFrom(address: String, mailbox: String?, unreadOnly: Boolean): List<String> {
    val page = 250
    val max = 2000
    val a = address.trim().lowercase()
    val filter = linkedMapOf<String, Any?>("from" to a)
    if (mailbox != null) filter["inMailbox"] = mailbox
    if (unreadOnly) filter["notKeyword"] = "\$seen"
    val account = JRaw.account(this)
    val out = mutableListOf<String>()
    var position = 0
    while (true) {
        val r = JRaw.calls(
            this, listOf(Cap.MAIL),
            "Email/query" to jsonOf(
                "accountId" to account, "filter" to filter,
                "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)),
                "position" to position, "limit" to page,
            ),
            "Email/get" to jsonOf(
                "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"), "properties" to listOf("from"),
            ),
        )
        val found = r[0].a("ids")?.size ?: 0
        for (e in r[1].a("list").orEmpty().mapNotNull { it.obj() }) {
            // The query matches text in the header: keep exact senders only.
            val exact = e.a("from").orEmpty().any { it.obj()?.s("email")?.trim()?.equals(a, ignoreCase = true) == true }
            if (exact) e.s("id")?.let { out += it }
        }
        position += found
        if (found < page || position >= max) return out
    }
}
