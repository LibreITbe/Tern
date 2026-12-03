package dev.tern.core.jmap

import dev.tern.core.filters.SenderEntry
import dev.tern.core.filters.senderEntry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::sender_lists`: Stalwart's own sender lists
 * (`urn:stalwart:jmap`, the account's own objects; v1.2 verified):
 *
 * - `x:BlockedSender` (`address`): mail from it goes to Junk with `$junk`, even when
 *   a user Sieve script would file it elsewhere; `X-Spam-Status` still says No.
 * - `x:SafeSender` (`address`): never moved to Junk.
 *
 * An address, or a domain written `@example.org` (subdomains included); stored
 * lower-cased; anything else is `invalidProperties`. No `/changes`.
 */

@Serializable
enum class SenderList(val objectName: String) {
    @SerialName("blocked") BLOCKED("x:BlockedSender"),
    @SerialName("safe") SAFE("x:SafeSender"),
}

@Serializable
data class ListedSender(
    val id: String,
    /** "ann@example.org" or "@example.org". */
    val address: String,
)

/** Stalwart's form of a sender entry: an address, or `@domain`. */
fun stalwartAddress(entry: String): String? = when (val e = senderEntry(entry)) {
    is SenderEntry.Address -> e.value
    is SenderEntry.Domain -> "@${e.value}"
    null -> null
}

private fun parseListedSender(v: JsonObject): ListedSender? =
    ListedSender(v.s("id") ?: return null, v.s("address") ?: return null)

private val STALWART_USING = listOf(Cap.STALWART)

suspend fun JmapClient.senderList(list: SenderList): List<ListedSender> {
    val r = JRaw.call(this, STALWART_USING, "${list.objectName}/get", jsonOf("accountId" to JRaw.account(this)))
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseListedSender) }.sortedBy { it.address }
}

/**
 * Add entries (already on the list = fine). Returns the server's refusals
 * ("entry: reason") for the ones it didn't take.
 */
suspend fun JmapClient.addSenders(list: SenderList, entries: List<String>): List<String> {
    val present = senderList(list).map { it.address }
    val create = linkedMapOf<String, Any?>()
    val refused = mutableListOf<String>()
    for ((i, entry) in entries.withIndex()) {
        val a = stalwartAddress(entry)
        when {
            a == null -> refused += "$entry: not an address or domain"
            a in present -> {}
            else -> create["s$i"] = mapOf("address" to a)
        }
    }
    if (create.isEmpty()) return refused
    val r = JRaw.call(
        this, STALWART_USING, "${list.objectName}/set",
        jsonOf("accountId" to JRaw.account(this), "create" to create),
    )
    r.o("notCreated")?.forEach { (k, e) ->
        val i = k.removePrefix("s").toIntOrNull() ?: 0
        refused += "${entries.getOrNull(i) ?: ""}: ${e.obj()?.s("description") ?: "refused"}"
    }
    return refused
}

suspend fun JmapClient.removeSender(list: SenderList, id: String) {
    val r = JRaw.call(
        this, STALWART_USING, "${list.objectName}/set",
        jsonOf("accountId" to JRaw.account(this), "destroy" to listOf(id)),
    )
    val not = r.o("notDestroyed")?.o(id)
    if (JRaw.done(r, "destroyed", id) || not?.s("type") == "notFound") return
    throw JRaw.refused(not?.s("type"), not?.s("description") ?: "the server didn't remove it")
}
