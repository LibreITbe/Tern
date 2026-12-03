package dev.tern.beta.contacts

import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.sync.SyncReport
import dev.tern.core.contact.cardForNew
import dev.tern.core.contact.patchFor
import dev.tern.core.jmap.CannotCalculateChanges
import dev.tern.core.jmap.CardSet
import dev.tern.core.jmap.addressBooks
import dev.tern.core.jmap.allCards
import dev.tern.core.jmap.cardChanges
import dev.tern.core.jmap.setCards
import dev.tern.core.jmap.supportsContacts
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_sync::contacts`: push local edits (create / patch / destroy), then pull
 * the server's changes. Only for servers with JMAP Contacts.
 */
object ContactsSync {
    private val _refused = MutableSharedFlow<String>(extraBufferCapacity = 16)
    /** "Couldn't save X: reason" for edits the server refused (rolled back). */
    val refused: SharedFlow<String> = _refused

    suspend fun sync(engine: SyncEngine): SyncReport {
        if (!engine.client.supportsContacts()) return SyncReport()
        val rejected = push(engine)
        val pulled = pull(engine)
        rejected.forEach { _refused.tryEmit(it); SyncEngine.log("contacts ${engine.account}: $it") }
        return if (pulled || rejected.isNotEmpty()) SyncReport(other = setOf("contacts")) else SyncReport()
    }

    private suspend fun defaultAddressBook(engine: SyncEngine): String? {
        var books = ContactStore.addressBooks(engine.db, engine.account)
        if (books.isEmpty()) {
            books = engine.client.addressBooks()
            ContactStore.replaceAddressBooks(engine.db, engine.account, books)
        }
        return (books.firstOrNull { it.isDefault && it.mayWrite } ?: books.firstOrNull { it.mayWrite })?.id
    }

    private suspend fun push(engine: SyncEngine): List<String> {
        val db = engine.db
        val account = engine.account
        val pending = ContactStore.pending(db, account)
        if (pending.isEmpty()) return emptyList()
        val create = mutableListOf<Pair<String, JsonObject>>()
        val update = mutableListOf<Pair<String, JsonObject>>()
        val destroy = mutableListOf<String>()
        // Which pending item each request key belongs to.
        val keys = LinkedHashMap<String, Int>()
        val unchanged = mutableListOf<Int>()
        var book: String? = null
        var bookAsked = false
        pending.forEachIndexed { i, p ->
            when {
                p.deleted && p.card != null -> { destroy += p.id; keys[p.id] = i }
                p.deleted -> unchanged += i
                p.card == null && p.edit != null -> {
                    if (!bookAsked) { book = defaultAddressBook(engine); bookAsked = true }
                    val target = p.edit.addressBookIds.firstOrNull() ?: book ?: return@forEachIndexed // no writable book (yet)
                    val key = "n$i"
                    create += key to cardForNew(p.edit, target)
                    keys[key] = i
                }
                p.card != null && p.edit != null -> {
                    val patch = patchFor(p.card, p.edit)
                    if (patch.isEmpty()) unchanged += i else { update += p.id to patch; keys[p.id] = i }
                }
            }
        }
        val set = CardSet(create, update, destroy)
        // Network trouble throws: everything stays pending (the sync is aborted).
        val result = if (set.isEmpty) null else engine.client.setCards(set)
        val rejected = mutableListOf<String>()
        for (i in unchanged) ContactStore.pushed(db, account, pending[i], null)
        for ((key, i) in keys) {
            val p = pending[i]
            val reason = result?.failed?.get(key)
            if (reason != null) {
                val name = p.edit?.cleaned()?.displayName?.takeIf { it.isNotEmpty() } ?: "a contact"
                rejected += "Couldn't ${if (p.deleted) "delete" else "save"} $name: $reason"
                ContactStore.rejected(db, account, p.id)
            } else {
                ContactStore.pushed(db, account, p, result?.created?.get(key))
            }
        }
        return rejected
    }

    /** Bring the cached cards up to date. Returns whether anything changed. */
    private suspend fun pull(engine: SyncEngine): Boolean {
        val db = engine.db
        val account = engine.account
        val since = db.mail().state(account, STATE_CARDS)
        if (since != null) {
            try {
                val ch = engine.client.cardChanges(since)
                if (ch.changed.isEmpty() && ch.destroyed.isEmpty()) {
                    if (ch.newState != since) ContactStore.applyChanges(db, account, emptyList(), emptyList(), ch.newState)
                    return false
                }
                ContactStore.replaceAddressBooks(db, account, engine.client.addressBooks())
                ContactStore.applyChanges(db, account, ch.changed, ch.destroyed, ch.newState)
                return true
            } catch (_: CannotCalculateChanges) {
                // full refetch below
            }
        }
        ContactStore.replaceAddressBooks(db, account, engine.client.addressBooks())
        val (cards, state) = engine.client.allCards()
        ContactStore.replaceCards(db, account, cards, state)
        return true
    }
}
