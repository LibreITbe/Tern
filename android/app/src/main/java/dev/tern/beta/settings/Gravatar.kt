package dev.tern.beta.settings

import dev.tern.beta.TernApp
import dev.tern.beta.contacts.ContactStore
import dev.tern.beta.contacts.ContactsData
import dev.tern.beta.store.BlobRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Opt-in Gravatar profile pictures (port of src-tauri gravatar.rs; `Settings.gravatar`, off by
 * default). Privacy: asking Gravatar tells it which addresses this phone writes to, so only
 * people written to (recipients, cached Sent mail) or contacts are looked up, never arbitrary
 * senders. Fetched without cookies or referer, short timeouts, ≤ 1 MB, raster sniffed. Answers
 * (404 included) are cached for a week in the `blob` table under the pseudo account
 * [CACHE]; network failures aren't (retried after 10 minutes). Turning it off clears the cache.
 */
object Gravatar {
    const val CACHE = "gravatar"
    private const val BASE = "https://gravatar.com/avatar/"
    private const val MAX_BYTES = 1024 * 1024
    private const val WEEK = 7 * 86_400L
    private const val RETRY_AFTER_FAILURE = 600L
    private val limit = Semaphore(4)
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val app get() = TernApp.instance

    private val http by lazy {
        OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            // Redirects only within https.
            .followSslRedirects(false)
            .build()
    }

    /** Gravatar's key: hex SHA-256 of the trimmed, lower-cased address. */
    fun hash(address: String): String =
        MessageDigest.getInstance("SHA-256").digest(address.trim().lowercase().toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Someone written to or a contact (never just any sender). */
    suspend fun eligible(address: String): Boolean = withContext(Dispatchers.IO) {
        val a = address.trim().lowercase()
        if (a.isEmpty() || '@' !in a) return@withContext false
        exactRecipient(a) || isContact(a)
    }

    private fun exactRecipient(a: String): Boolean {
        val sql = """
            SELECT 1 FROM recipient WHERE lower(email) = ?
            UNION ALL
            SELECT 1 FROM email e
              JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
              JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'sent'
              WHERE (' ' || e.recipients || ' ') LIKE ? ESCAPE '\'
            LIMIT 1
        """.trimIndent()
        val like = "% " + a.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + " %"
        return app.db.query(androidx.sqlite.db.SimpleSQLiteQuery(sql, arrayOf<Any>(a, like))).use { it.moveToFirst() }
    }

    private suspend fun isContact(a: String): Boolean =
        app.db.objects().search("contact", a, 20).any { r -> ContactStore.view(r).emails.any { it.value.trim().equals(a, true) } }

    /**
     * The cached picture for [address] (bytes), or null. When the setting is on and the address
     * is eligible, a missing or week-old answer is fetched now (call off the main thread).
     */
    suspend fun picture(address: String): ByteArray? = withContext(Dispatchers.IO) {
        if (!Prefs.current.gravatar) return@withContext null
        if (!eligible(address)) return@withContext null
        val h = hash(address)
        val now = System.currentTimeMillis() / 1000
        val cached = app.db.mail().blob(CACHE, h)
        if (cached != null && now - cached.storedAt < WEEK) return@withContext cached.data.takeIf { it.isNotEmpty() }
        failed[h]?.let { if (now - it < RETRY_AFTER_FAILURE) return@withContext cached?.data?.takeIf { d -> d.isNotEmpty() } }
        when (val f = fetch(h)) {
            is Fetched.Image -> { store(h, f.mime, f.data); f.data }
            Fetched.Missing -> { store(h, "", ByteArray(0)); null }
            Fetched.Failed -> { failed[h] = now; cached?.data?.takeIf { it.isNotEmpty() } }
        }
    }

    private suspend fun store(h: String, mime: String, data: ByteArray) {
        // The setting may have been switched off meanwhile.
        if (!Prefs.current.gravatar) return
        app.db.mail().putBlob(BlobRow(CACHE, h, mime, data, System.currentTimeMillis() / 1000))
    }

    private sealed class Fetched {
        class Image(val mime: String, val data: ByteArray) : Fetched()
        data object Missing : Fetched()
        data object Failed : Fetched()
    }

    private suspend fun fetch(h: String): Fetched = limit.withPermit {
        val req = Request.Builder().url("$BASE$h?s=128&d=404").header("User-Agent", "Tern").build()
        val resp = try { http.newCall(req).execute() } catch (e: Exception) { return Fetched.Failed }
        resp.use { r ->
            if (r.code == 404) return Fetched.Missing
            if (!r.isSuccessful) return Fetched.Failed
            if (r.request.url.scheme != "https") return Fetched.Missing
            val len = r.body.contentLength()
            if (len > MAX_BYTES) return Fetched.Missing
            val bytes = try { ContactsData.readMax(r.body.byteStream(), MAX_BYTES) } catch (e: Exception) { return Fetched.Failed }
                ?: return Fetched.Missing
            val mime = ContactsData.sniffRaster(bytes) ?: return Fetched.Missing
            Fetched.Image(mime, bytes)
        }
    }

    /** Settings › Reading switched it off: forget every answer. */
    suspend fun clear() = withContext(Dispatchers.IO) {
        app.db.openHelper.writableDatabase.execSQL("DELETE FROM blob WHERE account = ?", arrayOf(CACHE))
        failed.clear()
    }
}
