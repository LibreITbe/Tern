package dev.tern.beta.contacts

import androidx.room.withTransaction
import dev.tern.beta.store.ObjectRow
import dev.tern.beta.store.StateRow
import dev.tern.beta.store.TernDb
import dev.tern.core.contact.AddressBook
import dev.tern.core.contact.Contact
import dev.tern.core.contact.contactFromCard
import dev.tern.core.contact.newUid
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.Address
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// Port of `tern_store` db/contacts.rs over the generic `object` table:
// kind "contact" (data = server card JSON, pending = local edit as Contact JSON,
// deleted) and kind "addressbook" (data = AddressBook JSON).

const val KIND_CONTACT = "contact"
const val KIND_BOOK = "addressbook"
const val STATE_CARDS = "ContactCard"

/** A contact edit waiting for the server. */
data class PendingContact(val id: String, val card: JsonObject?, val edit: Contact?, val deleted: Boolean, val editJson: String?)

/** A cached contact (or group) with its account. */
data class ContactItem(val account: String, val contact: Contact, val card: JsonObject?) {
    val key get() = "$account/${contact.id}"
}

object ContactStore {
    fun encode(c: Contact): String = TernJson.encodeToString(Contact.serializer(), c)
    fun decode(s: String): Contact = TernJson.decodeFromString(Contact.serializer(), s)
    fun card(s: String?): JsonObject? = s?.let { runCatching { TernJson.parseToJsonElement(it).jsonObject }.getOrNull() }

    /** The shown version: the local edit wins until it's pushed. */
    fun view(row: ObjectRow): Contact {
        val c = row.pending?.let { runCatching { decode(it) }.getOrNull() }
            ?: contactFromCard(card(row.data))
        return c.copy(id = row.id)
    }

    fun item(row: ObjectRow) = ContactItem(row.account, view(row), card(row.data))

    /** A row with its sort and search fields filled. `search` = lower-case name and
     * addresses, `\u0001`, then the addresses as JSON (read by the composer's suggestions). */
    fun row(account: String, id: String, data: String?, pending: String?, deleted: Boolean = false): ObjectRow {
        val shown = (pending?.let { runCatching { decode(it) }.getOrNull() } ?: contactFromCard(card(data))).copy(id = id)
        val name = shown.displayName.ifBlank { shown.computedNameOrEmpty() }
        val addresses = if (shown.isGroup) emptyList() else shown.emails.map { Address(name.ifBlank { null }, it.value.trim()) }
        val text = (listOf(shown.sortName()) + shown.addresses()).joinToString(" ")
        val json = TernJson.encodeToString(ListSerializer(Address.serializer()), addresses)
        return ObjectRow(account, KIND_CONTACT, id, data, pending, deleted, shown.sortName(), "$text\u0001$json")
    }

    private fun Contact.computedNameOrEmpty(): String = cleaned().displayName

    // --- address books ---

    suspend fun addressBooks(db: TernDb, account: String): List<AddressBook> =
        db.objects().list(account, KIND_BOOK).mapNotNull { r ->
            r.data?.let { runCatching { TernJson.decodeFromString(AddressBook.serializer(), it) }.getOrNull() }
        }.sortedWith(compareBy<AddressBook>({ !it.isDefault }, { it.sortOrder }, { it.name }))

    suspend fun replaceAddressBooks(db: TernDb, account: String, books: List<AddressBook>) {
        db.withTransaction {
            db.objects().clear(account, KIND_BOOK)
            db.objects().put(books.map { ObjectRow(account, KIND_BOOK, it.id, TernJson.encodeToString(AddressBook.serializer(), it), sortKey = it.name.lowercase()) })
        }
    }

    // --- local edits ---

    /** Store a local edit (new or changed contact); returns it with its id and uid. */
    suspend fun save(db: TernDb, account: String, contact: Contact): Contact {
        var c = contact.cleaned()
        if (c.uid.isEmpty() && (c.id.isEmpty() || c.id.startsWith("local-"))) {
            // Our own uid, so it can join a group before it's on the server.
            c = c.copy(uid = newUid())
        }
        if (c.id.startsWith("local-") && c.uid.isNotEmpty() && db.objects().get(account, KIND_CONTACT, c.id) == null) {
            // Pushed meanwhile: the card now has its server id.
            db.objects().list(account, KIND_CONTACT).firstOrNull { !it.deleted && view(it).uid == c.uid }?.let { c = c.copy(id = it.id) }
        }
        if (c.id.isEmpty()) {
            val n = db.objects().list(account, KIND_CONTACT).size
            c = c.copy(id = "local-${System.currentTimeMillis()}-$n")
        }
        db.withTransaction {
            val old = db.objects().get(account, KIND_CONTACT, c.id)
            db.objects().put(listOf(row(account, c.id, old?.data, encode(c))))
        }
        return c
    }

    suspend fun delete(db: TernDb, account: String, id: String) {
        db.withTransaction {
            val old = db.objects().get(account, KIND_CONTACT, id) ?: return@withTransaction
            if (old.data == null) {
                // Never on the server: just forget it.
                db.objects().delete(account, KIND_CONTACT, listOf(id))
            } else {
                db.objects().put(listOf(old.copy(pending = null, deleted = true)))
            }
        }
    }

    suspend fun pending(db: TernDb, account: String): List<PendingContact> =
        db.objects().pending(account, KIND_CONTACT).map {
            PendingContact(it.id, card(it.data), it.pending?.let { p -> runCatching { decode(p) }.getOrNull() }, it.deleted, it.pending)
        }

    /** The server accepted [p]. [created] is the new card for a contact that was only local. */
    suspend fun pushed(db: TernDb, account: String, p: PendingContact, created: JsonObject?) {
        val dao = db.objects()
        db.withTransaction {
            val now = dao.get(account, KIND_CONTACT, p.id)
            when {
                p.deleted -> if (now?.deleted == true) dao.delete(account, KIND_CONTACT, listOf(p.id))
                created != null -> {
                    dao.delete(account, KIND_CONTACT, listOf(p.id))
                    val newId = (created["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@withTransaction
                    var pending: String? = null
                    val still = now?.pending
                    if (still != null && still != p.editJson) {
                        // Edited while being created: keep that edit for the new id.
                        pending = runCatching { encode(decode(still).copy(id = newId)) }.getOrNull()
                    }
                    val existing = dao.get(account, KIND_CONTACT, newId)
                    dao.put(listOf(row(account, newId, created.toString(), pending ?: existing?.pending)))
                }
                now != null && now.pending == p.editJson -> dao.put(listOf(row(account, p.id, now.data, null)))
            }
        }
    }

    /** The server refused the change: drop it (the server's copy is shown again). */
    suspend fun rejected(db: TernDb, account: String, id: String) {
        val dao = db.objects()
        db.withTransaction {
            val now = dao.get(account, KIND_CONTACT, id) ?: return@withTransaction
            if (now.data == null) dao.delete(account, KIND_CONTACT, listOf(id))
            else dao.put(listOf(row(account, id, now.data, null)))
        }
    }

    // --- from the server ---

    private suspend fun upsertCards(db: TernDb, account: String, cards: List<JsonElement>) {
        val dao = db.objects()
        val rows = cards.mapNotNull { card ->
            val id = (card as? JsonObject)?.get("id")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: return@mapNotNull null
            val old = dao.get(account, KIND_CONTACT, id)
            row(account, id, card.toString(), old?.pending, old?.deleted ?: false)
        }
        if (rows.isNotEmpty()) dao.put(rows)
    }

    suspend fun applyChanges(db: TernDb, account: String, changed: List<JsonObject>, destroyed: List<String>, state: String) {
        db.withTransaction {
            upsertCards(db, account, changed)
            // Deleted on the server: that wins over a local edit.
            if (destroyed.isNotEmpty()) db.objects().delete(account, KIND_CONTACT, destroyed)
            db.mail().putState(StateRow(account, STATE_CARDS, state))
        }
    }

    /** Full resync: the server's cards replace the cached ones; contacts not yet created are kept. */
    suspend fun replaceCards(db: TernDb, account: String, cards: List<JsonObject>, state: String) {
        db.withTransaction {
            val keep = cards.mapNotNull { (it["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content }.toSet()
            val gone = db.objects().list(account, KIND_CONTACT).filter { it.data != null && it.id !in keep }.map { it.id }
            if (gone.isNotEmpty()) db.objects().delete(account, KIND_CONTACT, gone)
            upsertCards(db, account, cards)
            db.mail().putState(StateRow(account, STATE_CARDS, state))
        }
    }
}
