package dev.tern.beta.contacts

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.tern.beta.TernApp
import dev.tern.beta.store.BlobRow
import dev.tern.beta.store.SettingRow
import dev.tern.core.contact.Contact
import dev.tern.core.contact.cardForNew
import dev.tern.core.contact.cardsToVcard
import dev.tern.core.contact.contactFromCard
import dev.tern.core.contact.mergeContacts
import dev.tern.core.contact.mergePatch
import dev.tern.core.contact.normalizeImported
import dev.tern.core.jmap.CardSet
import dev.tern.core.jmap.JmapException
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.contactsAccount
import dev.tern.core.jmap.parseVcards
import dev.tern.core.jmap.setCards
import dev.tern.core.jmap.supportsContactsParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream

/** What the Contacts screens do with the cache and the server (no UI). */
object ContactsData {
    private val app get() = TernApp.instance
    private val db get() = app.db

    /** Photos (raster only, ≤ 5 MB) never go further than this check. */
    const val MAX_PHOTO = 5 * 1024 * 1024
    const val MAX_IMPORT = 10 * 1024 * 1024
    private const val CHUNK_CARDS = 100
    private const val CHUNK_BYTES = 4 * 1024 * 1024

    // --- local changes (pushed by the session) ---

    suspend fun save(account: String, c: Contact): Contact {
        val saved = ContactStore.save(db, account, c)
        app.accounts.wake(account)
        return saved
    }

    suspend fun delete(account: String, id: String) {
        ContactStore.delete(db, account, id)
        app.accounts.wake(account)
    }

    suspend fun setMember(account: String, group: Contact, uid: String, member: Boolean) {
        val members = if (member) group.members + uid else group.members - uid
        save(account, group.copy(members = members))
    }

    /** Duplicates: keep one card, add the others' details, point groups at it, delete the others. */
    suspend fun merge(account: String, keep: Contact, others: List<Contact>, groups: List<Contact>) {
        val merged = ContactStore.save(db, account, mergeContacts(keep, others))
        val gone = others.map { it.uid }.filter { it.isNotEmpty() }.toSet()
        for (g in groups) {
            if (g.members.none { it in gone }) continue
            ContactStore.save(db, account, g.copy(members = (g.members.filter { it !in gone } + merged.uid).distinct()))
        }
        for (o in others) ContactStore.delete(db, account, o.id)
        app.accounts.wake(account)
    }

    // --- "not the same person" (per device) ---

    private const val NOT_DUPES = "contacts.notDuplicates"

    suspend fun notDuplicates(): Set<String> =
        db.settings().get(NOT_DUPES)?.let { runCatching { TernJson.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }?.toSet() ?: emptySet()

    suspend fun addNotDuplicate(key: String) {
        db.settings().put(SettingRow(NOT_DUPES, TernJson.encodeToString(ListSerializer(String.serializer()), (notDuplicates() + key).toList())))
    }

    // --- photos ---

    private val photos = LruCache<String, ImageBitmap>(64)
    private val missing = HashSet<String>()

    fun cachedPhoto(account: String, c: Contact): ImageBitmap? = photoKey(account, c)?.let { photos.get(it) }

    private fun photoKey(account: String, c: Contact): String? {
        c.newPhoto?.let { np -> return np.takeIf { it.startsWith("data:") }?.let { "new:${it.hashCode()}:${it.length}" } }
        val p = c.photo ?: return null
        return p.blobId?.let { "$account/$it" } ?: p.uri?.takeIf { it.startsWith("data:") }?.let { "uri:${it.hashCode()}:${it.length}" }
    }

    /** The contact's photo as a bitmap: `data:` URIs and server blobs only (http links are never fetched). */
    suspend fun photo(account: String, c: Contact): ImageBitmap? {
        val key = photoKey(account, c) ?: return null
        photos.get(key)?.let { return it }
        if (key in missing) return null
        val bytes = photoBytes(account, c)
        val bmp = bytes?.let { withContext(Dispatchers.Default) { decode(it, 256) } }
        if (bmp == null) { synchronized(missing) { missing += key }; return null }
        return bmp.asImageBitmap().also { photos.put(key, it) }
    }

    private suspend fun photoBytes(account: String, c: Contact): ByteArray? {
        c.newPhoto?.let { return fromDataUrl(it) }
        val p = c.photo ?: return null
        p.uri?.takeIf { it.startsWith("data:") }?.let { return fromDataUrl(it) }
        val blobId = p.blobId ?: return null
        db.mail().blob(account, blobId)?.let { return it.data.takeIf { d -> sniffRaster(d) != null } }
        val client = app.accounts.engine(account)?.client ?: return null
        val data = try {
            client.download(blobId, "photo", p.mediaType ?: "application/octet-stream", client.contactsAccount())
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return null
        }
        if (data.size > MAX_PHOTO) return null
        val type = sniffRaster(data) ?: return null
        db.mail().putBlob(BlobRow(account, blobId, type, data, System.currentTimeMillis()))
        return data
    }

    /** The photo as a checked `data:` URL (export). */
    suspend fun photoDataUrl(account: String, c: Contact): String? {
        val bytes = photoBytes(account, c) ?: return null
        val type = sniffRaster(bytes) ?: return null
        if (bytes.size > MAX_PHOTO) return null
        return "data:$type;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun fromDataUrl(url: String): ByteArray? {
        if (!url.startsWith("data:")) return null
        val comma = url.indexOf(',')
        if (comma < 0 || !url.substring(0, comma).endsWith(";base64")) return null
        val bytes = runCatching { Base64.decode(url.substring(comma + 1), Base64.DEFAULT) }.getOrNull() ?: return null
        return bytes.takeIf { it.size <= MAX_PHOTO && sniffRaster(it) != null }
    }

    /** Raster image type from the magic bytes (PNG, JPEG, GIF, WebP, BMP), else null. */
    fun sniffRaster(b: ByteArray): String? {
        fun at(i: Int, vararg v: Int) = b.size >= i + v.size && v.indices.all { (b[i + it].toInt() and 0xff) == v[it] }
        return when {
            at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
            at(0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
            at(0, 0x47, 0x49, 0x46, 0x38) -> "image/gif"
            at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> "image/webp"
            at(0, 0x42, 0x4D) -> "image/bmp"
            else -> null
        }
    }

    private fun decode(bytes: ByteArray, max: Int): Bitmap? {
        if (sniffRaster(bytes) == null) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= max && bounds.outHeight / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** A picked image → a small JPEG `data:` URL for the card (the server turns it into a blob). */
    suspend fun photoFromUri(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { s -> readMax(s, 30 * 1024 * 1024) } ?: return@withContext null
        val bmp = decode(bytes, 512) ?: return@withContext null
        val scale = minOf(1f, 512f / maxOf(bmp.width, bmp.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true) else bmp
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 85, out)
        "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun readMax(s: java.io.InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) return null
        }
        return out.toByteArray()
    }

    // --- export ---

    /** vCard 4.0 for these contacts; photos stored as blobs go in as `data:` URLs. */
    suspend fun vcard(items: List<ContactItem>): String {
        val cards = items.map { item ->
            val card: JsonElement = item.card ?: cardForNew(item.contact, "")
            val photo = if (item.contact.photo?.blobId != null) photoDataUrl(item.account, item.contact.copy(newPhoto = null)) else null
            card to photo
        }
        return withContext(Dispatchers.Default) { cardsToVcard(cards) }
    }

    // --- import ---

    enum class ImportAction { SKIP, MERGE, IMPORT }

    data class Duplicate(val id: String, val name: String)
    data class ImportCard(val index: Int, val name: String, val emails: List<String>, val isGroup: Boolean, val duplicate: Duplicate?)
    data class ImportPreview(val account: String, val fileName: String, val cards: List<JsonObject>, val items: List<ImportCard>)
    data class ImportSummary(val created: Int, val merged: Int, val skipped: Int, val failed: List<String>)

    private fun offline() = JmapException.Network("importing contacts needs a connection to the server")

    /** Let the server read a vCard file (online only). */
    suspend fun importOpen(account: String, fileName: String, data: ByteArray): ImportPreview {
        val client = app.accounts.engine(account)?.client ?: throw offline()
        if (client.session == null) throw offline()
        if (!client.supportsContactsParse()) {
            throw JmapException.Rejected("this server can't read vCard files", null)
        }
        val cards = client.parseVcards(data).map { (normalizeImported(it) as? JsonObject) ?: it }
        if (cards.isEmpty()) throw JmapException.Rejected("no contacts found: $fileName", null)
        // Duplicates in this account: same uid, else a shared email address.
        val existing = db.objects().list(account, KIND_CONTACT).filter { !it.deleted }.map { ContactStore.view(it) }
        val items = cards.mapIndexed { i, card ->
            val v = contactFromCard(card)
            val dup = existing.firstOrNull { v.uid.isNotEmpty() && it.uid == v.uid }
                ?: v.addresses().takeIf { it.isNotEmpty() }?.let { mine -> existing.firstOrNull { e -> !e.isGroup && e.addresses().any { it in mine } } }
            ImportCard(i, v.displayName, v.emails.map { it.value }, v.isGroup, dup?.let { Duplicate(it.id, it.displayName) })
        }
        return ImportPreview(account, fileName, cards, items)
    }

    /** Create / merge the previewed cards into [book]. */
    suspend fun importRun(p: ImportPreview, book: String, actions: Map<Int, ImportAction>): ImportSummary {
        val client = app.accounts.engine(p.account)?.client ?: throw offline()
        val existing = db.objects().list(p.account, KIND_CONTACT).associate { it.id to ContactStore.card(it.data) }
        var created = 0; var merged = 0; var skipped = 0
        val failed = mutableListOf<String>()
        val names = HashMap<String, String>()
        val sets = mutableListOf<Pair<MutableList<Pair<String, JsonObject>>, MutableList<Pair<String, JsonObject>>>>(mutableListOf<Pair<String, JsonObject>>() to mutableListOf())
        var size = 0
        p.cards.forEachIndexed { i, original ->
            val item = p.items[i]
            val dup = item.duplicate
            val action = actions[i] ?: if (dup != null) ImportAction.SKIP else ImportAction.IMPORT
            val (create, update) = sets.last()
            when {
                action == ImportAction.SKIP -> { skipped++; return@forEachIndexed }
                action == ImportAction.MERGE && dup != null -> {
                    val old = existing[dup.id]
                    // Only cards on the server can be patched.
                    if (old == null || dup.id.startsWith("local-")) { skipped++; return@forEachIndexed }
                    val patch = mergePatch(old, original)
                    if (patch.isEmpty()) { merged++; return@forEachIndexed }
                    size += patch.toString().length
                    names[dup.id] = item.name
                    update += dup.id to patch
                }
                else -> {
                    val card = LinkedHashMap<String, JsonElement>(original)
                    // A second card: the server refuses a uid twice in an account.
                    if (dup != null) card.remove("uid")
                    card["addressBookIds"] = JsonObject(mapOf(book to JsonPrimitive(true)))
                    val obj = JsonObject(card)
                    size += obj.toString().length
                    val key = "i$i"
                    names[key] = item.name
                    create += key to obj
                }
            }
            if (create.size + update.size >= CHUNK_CARDS || size >= CHUNK_BYTES) {
                sets += mutableListOf<Pair<String, JsonObject>>() to mutableListOf()
                size = 0
            }
        }
        for ((create, update) in sets) {
            if (create.isEmpty() && update.isEmpty()) continue
            val r = client.setCards(CardSet(create = create, update = update))
            for ((key, _) in create) r.failed[key]?.let { failed += "${names[key]}: $it" } ?: created++
            for ((id, _) in update) r.failed[id]?.let { failed += "${names[id]}: $it" } ?: merged++
        }
        // The session pulls the new cards (and the photos' blob ids).
        app.accounts.wake(p.account)
        return ImportSummary(created, merged, skipped, failed)
    }
}
