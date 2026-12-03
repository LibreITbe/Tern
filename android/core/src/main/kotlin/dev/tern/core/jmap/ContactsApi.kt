package dev.tern.core.jmap

import dev.tern.core.contact.AddressBook
import dev.tern.core.contact.addressBookFromJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// Port of `tern_jmap::contacts`: JMAP for Contacts (RFC 9610), address books, cards
// (JSContact JSON, interpreted by `dev.tern.core.contact`) and their changes.

private val CONTACTS_USING = listOf(Cap.CONTACTS)
private val PARSE_USING = listOf(Cap.CONTACTS, Cap.CONTACTS_PARSE)

/** Cards per request (below Stalwart's maxObjectsInGet). */
private const val CARD_PAGE = 200

/** Contact changes to send in one `ContactCard/set`. */
data class CardSet(
    /** New cards by creation id. */
    val create: List<Pair<String, JsonObject>> = emptyList(),
    /** Patches by card id. */
    val update: List<Pair<String, JsonObject>> = emptyList(),
    val destroy: List<String> = emptyList(),
) {
    val isEmpty get() = create.isEmpty() && update.isEmpty() && destroy.isEmpty()
}

data class CardSetResult(
    /** Creation id → the full new card (what was sent, plus the server's id/uid…). */
    val created: Map<String, JsonObject> = emptyMap(),
    /** Creation id or card id → why the server refused. */
    val failed: Map<String, String> = emptyMap(),
)

/** Changed (created or updated) cards and destroyed ids since a state. */
data class CardChanges(val changed: List<JsonObject>, val destroyed: List<String>, val newState: String)

fun JmapClient.supportsContacts(): Boolean = !isShared && session?.has(Cap.CONTACTS, contactsAccount()) == true

fun JmapClient.supportsContactsParse(): Boolean =
    supportsContacts() && session?.has(Cap.CONTACTS_PARSE, contactsAccount()) == true

/** The account holding contacts (the primary one for contacts, else the mail account). */
fun JmapClient.contactsAccount(): String = session?.primary(Cap.CONTACTS) ?: accountId

suspend fun JmapClient.addressBooks(): List<AddressBook> {
    val r = call("AddressBook/get", jsonOf("accountId" to contactsAccount()), CONTACTS_USING)
    return r.a("list").orEmpty().map { addressBookFromJson(it) }
}

/** Every card (query + get by back-reference, paged) and the state of the first page. */
suspend fun JmapClient.allCards(): Pair<List<JsonObject>, String> {
    val account = contactsAccount()
    val list = mutableListOf<JsonObject>()
    var state = ""
    while (true) {
        lateinit var q: Call
        lateinit var g: Call
        val r = request(CONTACTS_USING) {
            q = call("ContactCard/query", jsonOf("accountId" to account, "position" to list.size, "limit" to CARD_PAGE))
            g = call("ContactCard/get", jsonOf("accountId" to account, "#ids" to q.ref("/ids")))
        }
        val n = r[q].a("ids")?.size ?: 0
        val got = r[g]
        // The state from the first page: later changes are replayed.
        if (state.isEmpty()) state = got.s("state") ?: ""
        list += got.a("list").orEmpty().mapNotNull { it.obj() }
        if (n < CARD_PAGE) break
    }
    return list to state
}

suspend fun JmapClient.getCards(ids: List<String>): List<JsonObject> {
    val out = mutableListOf<JsonObject>()
    for (chunk in ids.chunked(CARD_PAGE)) {
        val r = call("ContactCard/get", jsonOf("accountId" to contactsAccount(), "ids" to chunk), CONTACTS_USING)
        out += r.a("list").orEmpty().mapNotNull { it.obj() }
    }
    return out
}

/** Changes since [since], with the created/updated cards fetched. Throws [CannotCalculateChanges]. */
suspend fun JmapClient.cardChanges(since: String): CardChanges {
    val account = contactsAccount()
    var state = since
    val changed = LinkedHashSet<String>()
    val destroyed = LinkedHashSet<String>()
    while (true) {
        val r = try {
            call("ContactCard/changes", jsonOf("accountId" to account, "sinceState" to state, "maxChanges" to 500), CONTACTS_USING)
        } catch (e: JmapException.Rejected) {
            if (e.type == "cannotCalculateChanges") throw CannotCalculateChanges() else throw e
        }
        fun ids(k: String) = r.a(k).orEmpty().mapNotNull { it.str() }
        for (id in ids("created") + ids("updated")) { destroyed -= id; changed += id }
        for (id in ids("destroyed")) { changed -= id; destroyed += id }
        state = r.s("newState") ?: state
        if (r.b("hasMoreChanges") != true) break
    }
    return CardChanges(getCards(changed.toList()), destroyed.toList(), state)
}

/**
 * vCard text (one file, any number of cards, vCard 3.0 or 4.0) → the server's JSContact
 * cards (`ContactCard/parse` on an uploaded blob).
 */
suspend fun JmapClient.parseVcards(data: ByteArray): List<JsonObject> {
    val account = contactsAccount()
    val blob = upload(data, "text/vcard", account).blobId
    val r = call("ContactCard/parse", jsonOf("accountId" to account, "blobIds" to listOf(blob)), PARSE_USING)
    val cards = r.o("parsed")?.get(blob) as? JsonArray
        ?: throw JmapException.Rejected("the file holds no contacts Tern can read", null)
    return cards.mapNotNull { it.obj() }
}

private fun setError(e: JsonElement?): String {
    val kind = e.obj()?.s("type") ?: "error"
    val d = e.obj()?.s("description")
    return if (d != null) "$kind: $d" else kind
}

suspend fun JmapClient.setCards(set: CardSet): CardSetResult {
    val args = LinkedHashMap<String, Any?>()
    args["accountId"] = contactsAccount()
    if (set.create.isNotEmpty()) args["create"] = JsonObject(set.create.toMap())
    if (set.update.isNotEmpty()) args["update"] = JsonObject(set.update.toMap())
    if (set.destroy.isNotEmpty()) args["destroy"] = set.destroy
    val r = call("ContactCard/set", toJson(args) as JsonObject, CONTACTS_USING)
    val created = LinkedHashMap<String, JsonObject>()
    for ((key, card) in set.create) {
        val info = r.o("created")?.o(key) ?: continue
        created[key] = JsonObject(LinkedHashMap<String, JsonElement>(card).apply { putAll(info) })
    }
    val failed = LinkedHashMap<String, String>()
    for (field in listOf("notCreated", "notUpdated", "notDestroyed")) {
        for ((id, e) in r.o(field).orEmpty()) {
            // A card that's already gone counts as done.
            if (field == "notDestroyed" && e.obj()?.s("type") == "notFound") continue
            failed[id] = setError(e)
        }
    }
    return CardSetResult(created, failed)
}
