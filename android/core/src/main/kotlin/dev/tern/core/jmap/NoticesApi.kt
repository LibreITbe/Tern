package dev.tern.core.jmap

import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::notices`: what others did with this account's things —
 * sharing changes (`ShareNotification`, RFC 9670) and events others created,
 * changed or removed in calendars this user has (`CalendarEventNotification`).
 * Stalwart v1.2 (verified): both are listed per account. A share notification's
 * `name` may be empty, and for mail folders `changedBy` is always the server's
 * "Recovery admin account": the owner is `objectAccountId`, whose name the
 * session's account list has.
 */

/** Who did it. */
data class Actor(val name: String = "", val email: String = "", val principalId: String = "")

/** Someone shared (or stopped sharing) something with this user. */
data class ShareNotice(
    val id: String,
    val created: String,
    val by: Actor,
    /** "Mailbox", "Calendar", "AddressBook", "FileNode", … */
    val objectType: String,
    /** The object's name, when the server gives one. */
    val name: String,
    /** The account the object lives in (= its owner's principal on Stalwart). */
    val ownerAccount: String,
    /** Could read before / can read now. */
    val couldRead: Boolean,
    val canRead: Boolean,
)

enum class EventChange { CREATED, UPDATED, DESTROYED }

/** Someone created, changed or removed an event in a calendar this user has. */
data class EventNotice(
    val id: String,
    val created: String,
    val by: Actor,
    val change: EventChange,
    val title: String,
    /** The event's start as stored (local date-time, no zone), if known. */
    val start: String?,
)

private fun actor(v: JsonObject?): Actor {
    val s = { k: String -> v?.s(k)?.trim() ?: "" }
    return Actor(s("name"), s("email"), s("principalId"))
}

/** Any "read" right (mail: mayReadItems; calendars: also mayReadFreeBusy; address books: mayRead). */
private fun readable(rights: JsonObject?): Boolean =
    listOf("mayReadItems", "mayRead", "mayReadFreeBusy").any { rights?.b(it) == true }

internal fun parseShareNotice(v: JsonObject): ShareNotice? = ShareNotice(
    id = v.s("id") ?: return null,
    created = v.s("created") ?: "",
    by = actor(v.o("changedBy")),
    objectType = v.s("objectType") ?: "",
    name = v.s("name")?.trim() ?: "",
    ownerAccount = v.s("objectAccountId") ?: "",
    couldRead = readable(v.o("oldRights")),
    canRead = readable(v.o("newRights")),
)

internal fun parseEventNotice(v: JsonObject): EventNotice? {
    val change = when (v.s("type") ?: return null) {
        "created" -> EventChange.CREATED
        "updated" -> EventChange.UPDATED
        "destroyed" -> EventChange.DESTROYED
        else -> return null
    }
    val event = v.o("event")
    return EventNotice(
        id = v.s("id") ?: return null,
        created = v.s("created") ?: "",
        by = actor(v.o("changedBy")),
        change = change,
        title = event?.s("title")?.trim() ?: "",
        start = event?.s("start"),
    )
}

/** Share notifications of this account (empty when the server lacks the capability). */
suspend fun JmapClient.shareNotices(): List<ShareNotice> {
    val s = session ?: connect()
    if (!s.capabilities.containsKey(Cap.PRINCIPALS)) return emptyList()
    val r = JRaw.call(this, listOf(Cap.PRINCIPALS), "ShareNotification/get", jsonOf("accountId" to JRaw.account(this)))
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseShareNotice) }
}

/** Calendar event notifications of this account. */
suspend fun JmapClient.eventNotices(): List<EventNotice> {
    val s = session ?: connect()
    if (!s.capabilities.containsKey(Cap.CALENDARS)) return emptyList()
    val principal = s.primary(Cap.CALENDARS) ?: JRaw.account(this)
    val r = JRaw.call(
        this, listOf(Cap.CALENDARS), "CalendarEventNotification/get",
        jsonOf("accountId" to principal, "properties" to listOf("id", "created", "changedBy", "type", "event")),
    )
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseEventNotice) }
}
