package dev.tern.core.jmap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::archived`: recovering deleted items (Stalwart Enterprise:
 * `x:ArchivedItem`). From Stalwart v1.2's own schema, **not tested against an
 * Enterprise server** (Community answers `forbidden` "…Enterprise edition").
 * Items exist only when the admin sets `archiveDeletedItemsFor` and restarts the
 * server. Restoring = `status: requestRestore` (the server restores it later).
 */

/** At most this many items are listed (newest deletions first). */
private const val MAX_ARCHIVED = 500

@Serializable
data class ArchivedItem(
    val id: String,
    /** "Email", "FileNode", "CalendarEvent", "ContactCard", "SieveScript". */
    val kind: String,
    /** Subject / name / title, as the server gives it. */
    val title: String,
    val from: String?,
    /** Received (mail) or start (event). */
    val date: String?,
    val size: Long?,
    val archivedAt: String?,
    val archivedUntil: String?,
    /** A restore was asked for and hasn't happened yet. */
    val restoring: Boolean,
)

/** What the account's server offers. */
sealed class Archive {
    /** The server has no recovery for this user (not Enterprise, or no right). */
    data object Unavailable : Archive()
    data class Items(val items: List<ArchivedItem>) : Archive()
}

private fun firstText(v: JsonObject, vararg keys: String): String? =
    keys.firstNotNullOfOrNull { k -> v.s(k)?.trim()?.ifEmpty { null } }

internal fun parseArchived(v: JsonObject): ArchivedItem? = ArchivedItem(
    id = v.s("id") ?: return null,
    kind = firstText(v, "@type") ?: "Email",
    title = firstText(v, "subject", "title", "name", "fullName") ?: "",
    from = firstText(v, "from"),
    date = firstText(v, "receivedAt", "startTime", "createdAt"),
    size = v.l("size")?.takeIf { it >= 0 },
    archivedAt = firstText(v, "archivedAt"),
    archivedUntil = firstText(v, "archivedUntil"),
    restoring = v.s("status") == "requestRestore",
)

/** "forbidden … Enterprise …" / unknown object = no recovery here. */
internal fun archiveUnavailable(e: Throwable): Boolean =
    e is JmapException.Rejected &&
        (e.type == "forbidden" || e.type == "unknownMethod" || e.description?.contains("Enterprise") == true)

private val ARCHIVE_USING = listOf(Cap.STALWART)

/** The account's archived (deleted) items, newest deletion first. */
suspend fun JmapClient.archivedItems(): Archive {
    val account = JRaw.account(this)
    val r = try {
        JRaw.calls(
            this, ARCHIVE_USING,
            "x:ArchivedItem/query" to jsonOf("accountId" to account),
            "x:ArchivedItem/get" to jsonOf("accountId" to account, "#ids" to resultOf("c0", "x:ArchivedItem/query", "/ids")),
        )
    } catch (e: JmapException.Rejected) {
        if (archiveUnavailable(e)) return Archive.Unavailable
        throw e
    }
    val items = r[1].a("list").orEmpty().mapNotNull { it.obj()?.let(::parseArchived) }
        .sortedWith(compareByDescending(nullsFirst()) { it.archivedAt })
        .take(MAX_ARCHIVED)
    return Archive.Items(items)
}

/** Ask the server to put an item back. */
suspend fun JmapClient.restoreArchived(id: String) {
    val r = JRaw.call(
        this, ARCHIVE_USING, "x:ArchivedItem/set",
        jsonOf("accountId" to JRaw.account(this), "update" to mapOf(id to mapOf("status" to "requestRestore"))),
    )
    if (r.o("updated")?.containsKey(id) == true) return
    val e = r.o("notUpdated")?.o(id)
    throw JmapException.Rejected(e?.s("type") ?: "error", e?.s("description") ?: "the server didn't restore it")
}
