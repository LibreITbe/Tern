package dev.tern.core.jmap

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Port of `tern_jmap::calendars`: JMAP Calendars (draft, as Stalwart v1.2 implements
 * it). Events are JSCalendar JSON, read by `dev.tern.core.calendar`.
 */

private val CAL_USING = listOf(Cap.CALENDARS)
private const val EVENT_PAGE = 200

/** Events per `CalendarEvent/set` in imports (Stalwart: `maxObjectsInSet` 500). */
private const val SET_CHUNK = 100

/** What a batch of event changes did (per-item refusals don't fail the batch). */
data class EventBatch(
    val created: Int = 0,
    val updated: Int = 0,
    val destroyed: Int = 0,
    /** Creates refused because the UID is already in the account (indexes into `create`). */
    val uidTaken: List<Int> = emptyList(),
    /** Other refusals ("type: description"). */
    val errors: List<String> = emptyList(),
)

/** Changes since a state: changed events (fetched) and destroyed ids. */
data class EventChanges(val newState: String, val changed: List<JsonObject>, val destroyed: List<String>)

private fun setErrorText(e: JsonObject): String {
    val kind = e.s("type") ?: "error"
    return e.s("description")?.let { "$kind: $it" } ?: kind
}

private fun setError(e: JsonObject) = JmapException.Rejected(e.s("type") ?: "error", e.s("description"))

/** The account that holds calendars (the primary one, else the mail account). */
suspend fun JmapClient.calendarsAccount(): String {
    sharedAccount?.let { return it }
    val s = session ?: connect()
    return s.primary(Cap.CALENDARS) ?: s.mailAccountId ?: throw JmapException.Protocol("the session has no account")
}

/** Does the server offer calendars to this account? */
fun JmapClient.supportsCalendars(): Boolean {
    if (isShared) return sharedCalendars
    val s = session ?: return false
    return s.capabilities.containsKey(Cap.CALENDARS) &&
        (s.primary(Cap.CALENDARS) != null || s.has(Cap.CALENDARS))
}

/** Every calendar (`Calendar/get`) and the state. */
suspend fun JmapClient.calendarList(): Pair<List<JsonObject>, String> {
    val r = JRaw.call(this, CAL_USING, "Calendar/get", jsonOf("accountId" to calendarsAccount()))
    return (r.a("list")?.mapNotNull { it.obj() } ?: emptyList()) to (r.s("state") ?: "")
}

/** Every event (base events with their rules and overrides), paged; the state of the first page. */
suspend fun JmapClient.allEvents(): Pair<List<JsonObject>, String> {
    val account = calendarsAccount()
    val list = mutableListOf<JsonObject>()
    var state = ""
    while (true) {
        val (q, g) = JRaw.calls(
            this, CAL_USING,
            "CalendarEvent/query" to jsonOf("accountId" to account, "position" to list.size, "limit" to EVENT_PAGE),
            "CalendarEvent/get" to jsonOf("accountId" to account, "#ids" to resultOf("c0", "CalendarEvent/query", "/ids")),
        ).let { it[0] to it[1] }
        if (state.isEmpty()) state = g.s("state") ?: ""
        val n = q.a("ids")?.size ?: 0
        list += g.a("list")?.mapNotNull { it.obj() } ?: emptyList()
        if (n < EVENT_PAGE) break
    }
    return list to state
}

/** Events by id. */
suspend fun JmapClient.getEvents(ids: List<String>): List<JsonObject> {
    if (ids.isEmpty()) return emptyList()
    val account = calendarsAccount()
    val out = mutableListOf<JsonObject>()
    for (chunk in ids.chunked(EVENT_PAGE)) {
        val r = JRaw.call(this, CAL_USING, "CalendarEvent/get", jsonOf("accountId" to account, "ids" to chunk))
        out += r.a("list")?.mapNotNull { it.obj() } ?: emptyList()
    }
    return out
}

/** Changes since `since`; throws [CannotCalculateChanges] when the server lost track. */
suspend fun JmapClient.eventChanges(since: String): EventChanges {
    val account = calendarsAccount()
    var state = since
    val changed = LinkedHashSet<String>()
    val destroyed = LinkedHashSet<String>()
    while (true) {
        val r = try {
            JRaw.call(this, CAL_USING, "CalendarEvent/changes", jsonOf("accountId" to account, "sinceState" to state, "maxChanges" to 500))
        } catch (e: JmapException.Rejected) {
            if (e.type == "cannotCalculateChanges") throw CannotCalculateChanges() else throw e
        }
        for (id in JRaw.strings(r["created"]) + JRaw.strings(r["updated"])) { destroyed -= id; changed += id }
        for (id in JRaw.strings(r["destroyed"])) { changed -= id; destroyed += id }
        state = r.s("newState") ?: state
        if (r.b("hasMoreChanges") != true) break
    }
    return EventChanges(state, getEvents(changed.toList()), destroyed.toList())
}

private suspend fun JmapClient.eventSet(args: Map<String, Any?>, scheduling: Boolean): JsonObject {
    val r = JRaw.call(
        this, CAL_USING, "CalendarEvent/set",
        toJson(mapOf("accountId" to calendarsAccount(), "sendSchedulingMessages" to scheduling) + args) as JsonObject,
    )
    JRaw.firstSetError(r)?.let { throw setError(it) }
    return r
}

/** Create an event; `scheduling` sends invitations to its participants. Returns its id. */
suspend fun JmapClient.createEvent(event: JsonObject, scheduling: Boolean): String {
    val r = eventSet(mapOf("create" to mapOf("e" to event)), scheduling)
    return r.o("created")?.o("e")?.s("id") ?: ""
}

/** Patch an event; `scheduling` tells participants (or the organizer, for a reply). */
suspend fun JmapClient.updateEvent(id: String, patch: JsonObject, scheduling: Boolean) {
    eventSet(mapOf("update" to mapOf(id to patch)), scheduling)
}

/** Delete an event; `scheduling` cancels it for participants. */
suspend fun JmapClient.destroyEvent(id: String, scheduling: Boolean) {
    eventSet(mapOf("destroy" to listOf(id)), scheduling)
}

/** Events in an iCalendar blob (an invitation attached to a mail), with their iTIP `method`. */
suspend fun JmapClient.parseEvents(blobId: String, accountId: String? = null): List<JsonObject> {
    val r = JRaw.call(
        this, listOf(Cap.CALENDARS, Cap.CALENDARS_PARSE), "CalendarEvent/parse",
        jsonOf("accountId" to (accountId ?: calendarsAccount()), "blobIds" to listOf(blobId)),
    )
    return r.o("parsed")?.a(blobId)?.mapNotNull { it.obj() } ?: emptyList()
}

/** Upload iCalendar data and let the server read it. */
suspend fun JmapClient.parseIcs(data: ByteArray): List<JsonObject> {
    val blob = upload(data, "text/calendar", calendarsAccount())
    return parseEvents(blob.blobId)
}

/** Create a calendar; returns its id. */
suspend fun JmapClient.createCalendar(name: String, color: String?, description: String?): String {
    val cal = LinkedHashMap<String, Any?>()
    cal["name"] = name
    cal["isSubscribed"] = true
    cal["isVisible"] = true
    if (color != null) cal["color"] = color
    if (description != null) cal["description"] = description
    val r = JRaw.call(this, CAL_USING, "Calendar/set", jsonOf("accountId" to calendarsAccount(), "create" to mapOf("k" to cal)))
    r.o("notCreated")?.o("k")?.let { throw setError(it) }
    return r.o("created")?.o("k")?.s("id") ?: throw JmapException.Protocol("the calendar wasn't created")
}

/** Change a calendar (name, colour…). */
suspend fun JmapClient.updateCalendar(id: String, patch: JsonObject) {
    val r = JRaw.call(this, CAL_USING, "Calendar/set", jsonOf("accountId" to calendarsAccount(), "update" to mapOf(id to patch)))
    r.o("notUpdated")?.o(id)?.let { throw setError(it) }
}

/** Delete a calendar with its events (Stalwart refuses a non-empty one without `onDestroyRemoveEvents`). */
suspend fun JmapClient.destroyCalendar(id: String) {
    val r = JRaw.call(
        this, CAL_USING, "Calendar/set",
        jsonOf("accountId" to calendarsAccount(), "destroy" to listOf(id), "onDestroyRemoveEvents" to true),
    )
    val e = r.o("notDestroyed")?.o(id)
    if (e != null && e.s("type") != "notFound") throw setError(e)
}

/** Create, change and delete events in chunks, without scheduling messages. Refusals are reported, not fatal. */
suspend fun JmapClient.applyEvents(
    create: List<JsonObject>,
    update: List<Pair<String, JsonObject>>,
    destroy: List<String>,
): EventBatch {
    val account = calendarsAccount()
    var created = 0
    var updated = 0
    var destroyedN = 0
    val taken = mutableListOf<Int>()
    val errors = mutableListOf<String>()
    create.chunked(SET_CHUNK).forEachIndexed { n, chunk ->
        val map = chunk.mapIndexed { i, v -> "i${n * SET_CHUNK + i}" to v }.toMap()
        val r = JRaw.call(this, CAL_USING, "CalendarEvent/set", jsonOf("accountId" to account, "create" to map, "sendSchedulingMessages" to false))
        created += r.o("created")?.size ?: 0
        r.o("notCreated")?.forEach { (k, v) ->
            val e = v.obj() ?: return@forEach
            val isTaken = e.s("type") == "invalidProperties" && e.s("description")?.contains("already exists") == true
            if (isTaken) taken += k.drop(1).toIntOrNull() ?: 0 else errors += setErrorText(e)
        }
    }
    for (chunk in update.chunked(SET_CHUNK)) {
        val r = JRaw.call(this, CAL_USING, "CalendarEvent/set", jsonOf("accountId" to account, "update" to chunk.toMap(), "sendSchedulingMessages" to false))
        updated += r.o("updated")?.size ?: 0
        r.o("notUpdated")?.values?.forEach { v -> v.obj()?.let { errors += setErrorText(it) } }
    }
    for (chunk in destroy.chunked(SET_CHUNK)) {
        val r = JRaw.call(this, CAL_USING, "CalendarEvent/set", jsonOf("accountId" to account, "destroy" to chunk, "sendSchedulingMessages" to false))
        destroyedN += (r["destroyed"] as? JsonArray)?.size ?: 0
        r.o("notDestroyed")?.values?.forEach { v -> v.obj()?.takeIf { it.s("type") != "notFound" }?.let { errors += setErrorText(it) } }
    }
    return EventBatch(created, updated, destroyedN, taken, errors)
}

/** The account's events with these UIDs (straight from the server). */
suspend fun JmapClient.eventsByUid(uids: List<String>): List<JsonObject> {
    val account = calendarsAccount()
    val out = mutableListOf<JsonObject>()
    // A query + get pair per UID, 8 pairs per request.
    for (chunk in uids.chunked(8)) {
        val pairs = chunk.flatMapIndexed { i, uid ->
            listOf(
                "CalendarEvent/query" to jsonOf("accountId" to account, "filter" to mapOf("uid" to uid)),
                "CalendarEvent/get" to jsonOf("accountId" to account, "#ids" to resultOf("c${2 * i}", "CalendarEvent/query", "/ids")),
            )
        }
        val r = JRaw.calls(this, CAL_USING, *pairs.toTypedArray())
        for (i in 1 until r.size step 2) out += r[i].a("list")?.mapNotNull { it.obj() } ?: emptyList()
    }
    return out
}

/** `JsonPrimitive(true)` map for `calendarIds`. */
fun calendarIdsJson(id: String): JsonObject = JsonObject(mapOf(id to JsonPrimitive(true)))
