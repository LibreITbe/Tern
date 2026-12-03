package dev.tern.core.jmap

import dev.tern.core.model.Mailbox
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Helpers for the raw-call ports (`raw_call` in the desktop app): several calls in
 * one request, set-error reading, the mailbox list and role folders.
 */
internal object JRaw {
    /** The mail account id, connecting first when needed. */
    suspend fun account(client: JmapClient): String =
        client.sharedAccount ?: (client.session ?: client.connect()).mailAccountId ?: throw JmapException.Protocol("the session has no mail account")

    /**
     * Method calls (name, arguments) in one request; each call's own response in
     * order (ids `c0`, `c1`… for back-references). A method `error` throws
     * [JmapException.Rejected] with the server's type and description.
     */
    suspend fun calls(client: JmapClient, using: Collection<String>, vararg calls: Pair<String, JsonObject>): List<JsonObject> {
        val made = mutableListOf<Call>()
        val r = client.request(using) { for ((name, args) in calls) made += call(name, args) }
        return made.map { r[it] }
    }

    suspend fun call(client: JmapClient, using: Collection<String>, name: String, args: JsonObject): JsonObject =
        calls(client, using, name to args)[0]

    /** A refusal with the server's reason (`type` defaults to "refused"). */
    fun refused(type: String?, description: String?): JmapException.Rejected =
        JmapException.Rejected(type ?: "refused", description)

    /** The first SetError in `notCreated` / `notUpdated` / `notDestroyed` (or the given fields). */
    fun firstSetError(
        r: JsonObject,
        vararg fields: String = arrayOf("notCreated", "notUpdated", "notDestroyed"),
    ): JsonObject? {
        for (f in fields) {
            r.o(f)?.values?.firstOrNull()?.let { return it.obj() ?: JsonObject(emptyMap()) }
        }
        return null
    }

    /** `id` is in a `/set` response's `created`/`updated` map or `destroyed` list. */
    fun done(r: JsonObject, field: String, id: String): Boolean = when (val v = r[field]) {
        is JsonArray -> v.any { it.str() == id }
        is JsonObject -> v.containsKey(id)
        else -> false
    }

    fun strings(v: JsonElement?): List<String> = v.arr()?.mapNotNull { it.str() } ?: emptyList()

    /** Keys whose value is `true` (`mailboxIds`, `keywords`). */
    fun trueKeys(v: JsonElement?): List<String> = v.obj()?.filter { it.value.bool() == true }?.keys?.toList() ?: emptyList()

    /**
     * A JMAP UTCDate (`2026-11-26T08:13:00Z`) as Unix seconds, leniently, 0 when
     * unreadable (`tern_core::parse_utc`).
     */
    fun parseUtc(s: String?): Long {
        if (s == null) return 0
        val t = s.indexOf('T')
        val date = if (t >= 0) s.substring(0, t) else s
        val time = if (t >= 0) s.substring(t + 1) else "00:00:00Z"
        val day = dev.tern.core.filters.parseDay(date) ?: return 0
        val parts = time.trimEnd('Z').split(':').iterator()
        val next = { if (parts.hasNext()) parts.next().let { p -> if (p.length >= 2) p.substring(0, 2).toLongOrNull() else null } ?: 0L else 0L }
        val h = next()
        val m = next()
        val sec = next()
        return day + h * 3600 + m * 60 + sec
    }

    /** The first address of a JMAP address list (`from`), names blank → null. */
    fun firstAddress(v: JsonElement?): dev.tern.core.model.Address? =
        v.arr()?.firstOrNull()?.obj()?.let { a ->
            dev.tern.core.model.Address(name = a.s("name")?.takeIf { it.isNotBlank() }, email = a.s("email") ?: "")
        }

    /** The account's folders (`Mailbox/get`, the properties Tern needs here). */
    suspend fun mailboxes(client: JmapClient): List<Mailbox> {
        val account = account(client)
        val r = call(
            client, listOf(Cap.MAIL), "Mailbox/get",
            jsonOf(
                "accountId" to account, "ids" to null,
                "properties" to listOf("id", "name", "parentId", "role", "sortOrder", "totalEmails", "unreadEmails"),
            ),
        )
        return r.a("list").orEmpty().mapNotNull { it.obj() }.mapNotNull { m ->
            Mailbox(
                id = m.s("id") ?: return@mapNotNull null,
                name = m.s("name") ?: "",
                parentId = m.s("parentId"),
                role = m.s("role")?.lowercase(),
                sortOrder = (m.l("sortOrder") ?: 0).toInt(),
                totalEmails = (m.l("totalEmails") ?: 0).toInt(),
                unreadEmails = (m.l("unreadEmails") ?: 0).toInt(),
            )
        }
    }

    /**
     * The folder with `role`, created (top level, named `name`) when the account
     * has none (`resolve_target` of the desktop app).
     */
    suspend fun roleMailbox(client: JmapClient, role: String, name: String): String {
        mailboxes(client).firstOrNull { it.role == role }?.let { return it.id }
        val r = call(
            client, listOf(Cap.MAIL), "Mailbox/set",
            jsonOf("accountId" to account(client), "create" to mapOf("new" to mapOf("name" to name, "role" to role))),
        )
        r.o("created")?.o("new")?.s("id")?.let { return it }
        val e = firstSetError(r, "notCreated")
        throw refused(e?.s("type"), "could not create a folder: $name: ${e?.s("description") ?: "refused"}")
    }
}
