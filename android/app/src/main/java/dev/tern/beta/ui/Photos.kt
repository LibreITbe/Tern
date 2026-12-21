package dev.tern.beta.ui

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.tern.beta.TernApp
import dev.tern.beta.contacts.ContactStore
import dev.tern.beta.contacts.ContactsData
import dev.tern.beta.settings.BrandLogos
import dev.tern.beta.settings.Gravatar
import dev.tern.beta.settings.Prefs
import dev.tern.core.contact.Contact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Pictures for avatars (people.svelte.ts `photoForEmail`): a contact's photo first, else (when
 * Settings › Reading › Gravatar is on and the person is eligible) their Gravatar. Remembered
 * in memory for a few minutes; [Avatar] shows initials until a picture is known.
 */
object Photos {
    private class Entry(val bitmap: ImageBitmap?, val at: Long)
    private val cache = ConcurrentHashMap<String, Entry>()
    private const val FRESH_MS = 5 * 60_000L

    /** Bumped when pictures may have changed (setting switched, contacts edited). */
    private val version = mutableIntStateOf(0)

    @Volatile private var contacts: Pair<Long, Map<String, Pair<String, Contact>>>? = null

    /** The picture for [email], or null (initials). */
    @Composable
    fun forEmail(email: String, brand: String? = null): ImageBitmap? {
        val key = email.trim().lowercase()
        val v = version.intValue
        val state: State<ImageBitmap?> = produceState(cache[key]?.bitmap, key, brand, v) {
            if (key.isEmpty()) return@produceState
            // Contact photo > verified brand logo > Gravatar (people.svelte.ts / Avatar.svelte).
            if (brand != null && Prefs.current.brandLogos && contactPhotoCached(key) == null) {
                BrandLogos.logo(brand)?.let { value = it; return@produceState }
            }
            value = lookup(key)
        }
        return state.value
    }

    private suspend fun contactPhotoCached(key: String): ImageBitmap? =
        withContext(Dispatchers.IO) { runCatching { contactPhoto(key) }.getOrNull() }

    /** Forget what is known (Gravatar switched on/off, a contact photo changed). */
    fun invalidate() {
        cache.clear()
        contacts = null
        version.intValue++
    }

    /** The picture for [email] outside Compose (notifications, shortcuts), or null. */
    suspend fun bitmapFor(email: String): ImageBitmap? = email.trim().lowercase().takeIf { it.isNotEmpty() }?.let { lookup(it) }

    private suspend fun lookup(key: String): ImageBitmap? {
        val now = System.currentTimeMillis()
        cache[key]?.let { if (now - it.at < FRESH_MS) return it.bitmap }
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                contactPhoto(key) ?: if (Prefs.current.gravatar) Gravatar.picture(key)?.let { decode(it) } else null
            }.getOrNull()
        }
        cache[key] = Entry(bmp, now)
        return bmp
    }

    private suspend fun contactPhoto(key: String): ImageBitmap? {
        val (account, c) = contactsWithPhotos()[key] ?: return null
        return ContactsData.photo(account, c)
    }

    /** Address → contact, for contacts that have a photo (rebuilt every 2 minutes). */
    private suspend fun contactsWithPhotos(): Map<String, Pair<String, Contact>> {
        val now = System.currentTimeMillis()
        contacts?.let { (at, m) -> if (now - at < 2 * 60_000L) return m }
        val m = mutableMapOf<String, Pair<String, Contact>>()
        for (r in TernApp.instance.db.objects().listAll("contact")) {
            val c = runCatching { ContactStore.view(r) }.getOrNull() ?: continue
            if (c.photo == null || c.isGroup) continue
            for (e in c.emails) m.putIfAbsent(e.value.trim().lowercase(), r.account to c)
        }
        contacts = now to m
        return m
    }

    private fun decode(bytes: ByteArray): ImageBitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / (sample * 2) >= 128 && opts.outHeight / (sample * 2) >= 128) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }
}
