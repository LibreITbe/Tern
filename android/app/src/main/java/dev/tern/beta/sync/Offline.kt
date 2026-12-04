package dev.tern.beta.sync

import android.content.Context
import android.net.ConnectivityManager
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.BodyRender
import dev.tern.core.jmap.emailsFull
import dev.tern.core.render.isSafeImageType
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Mail kept offline (port of src-tauri offline.rs): the contents of recent conversations
 * are fetched in the background, so they open and can be searched without a connection.
 * `Settings.offlineDays` (0 = off) picks the conversations: every email of a conversation
 * with mail outside Trash/Junk in that many days (the reader needs all of them). Inline
 * images come along within the reader's limits; remote images never. With
 * `offlineWifiOnly` only on an unmetered network. Runs after every sync (cheap when nothing
 * is missing: one query), when the setting changes and every 10 minutes.
 */
object Offline {
    /** Emails per request: bodies can be large. */
    private const val BATCH = 10
    /** At most this many emails per run; the next sync continues. */
    private const val MAX_PER_RUN = 2000
    private const val MAX_INLINE_IMAGE = 5_000_000L
    private const val MAX_INLINE_TOTAL = 20_000_000L

    private val app get() = TernApp.instance
    private val busy = ConcurrentHashMap.newKeySet<String>()
    private var loop: Job? = null

    /** May we download now? The number of days, or null. */
    fun allowed(context: Context = app): Int? {
        val s = Prefs.current
        if (s.offlineDays == 0) return null
        if (s.offlineWifiOnly && metered(context)) return null
        return s.offlineDays
    }

    private fun metered(context: Context): Boolean = runCatching {
        context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
    }.getOrDefault(true)

    /** Fetch what's missing for [key] in the background (returns at once). */
    fun start(key: String) {
        ensureLoop()
        if (!busy.add(key)) return
        app.scope.launch(Dispatchers.IO) {
            try {
                val n = fill(key)
                if (n > 0) SyncEngine.log("offline: $n emails of $key kept for offline reading")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncEngine.log("offline $key: ${e.message}")
            } finally {
                busy.remove(key)
                // Then the attachments of cached bodies, for searching inside them.
                AttachIndex.start(key, download = allowed() != null)
            }
        }
    }

    /** Every account (the setting changed, or the 10-minute check). */
    fun startAll() {
        app.scope.launch { for (a in app.db.accounts().list()) start(a.key) }
    }

    private fun ensureLoop() {
        if (loop?.isActive == true) return
        synchronized(this) {
            if (loop?.isActive == true) return
            loop = app.scope.launch {
                while (isActive) {
                    delay(10 * 60_000L)
                    startAll()
                }
            }
        }
    }

    private suspend fun fill(key: String): Int {
        var done = 0
        val skip = mutableSetOf<String>()
        while (done < MAX_PER_RUN) {
            val days = allowed() ?: break
            val engine = app.accounts.engine(key) ?: break
            if (engine.client.session == null) break
            val since = System.currentTimeMillis() / 1000 - days * 86_400L
            val ids = candidates(key, since, BATCH + skip.size).filter { it !in skip }.take(BATCH)
            if (ids.isEmpty()) break
            val emails = try { engine.client.emailsFull(ids) } catch (e: CancellationException) { throw e } catch (e: Exception) { break }
            ids.filter { id -> emails.none { it.id == id } }.forEach { skip += it }
            done += emails.size
            for (e in emails) {
                // putBody also writes the body text into the search index.
                app.accounts.store.putBody(key, e)
                var budget = MAX_INLINE_TOTAL
                for ((_, a) in BodyRender.wantedImages(e)) {
                    if (!isSafeImageType(a.mimeType) || a.size > MAX_INLINE_IMAGE || a.size > budget) continue
                    budget -= a.size
                    runCatching { engine.blob(a.blobId, a.name ?: "image", a.mimeType) }
                }
            }
            if (emails.isEmpty()) continue
        }
        return done
    }

    /**
     * Emails without a cached body, of conversations with mail outside Trash/Junk received
     * since [since] (unix seconds), newest first.
     */
    private fun candidates(key: String, since: Long, limit: Int): List<String> {
        val sql = """
            SELECT e.id FROM email e
            WHERE e.account = ?
              AND e.threadId IN (
                SELECT e2.threadId FROM email e2
                JOIN email_mailbox m ON m.account = e2.account AND m.emailId = e2.id
                WHERE e2.account = ? AND e2.receivedAt >= ?
                  AND m.mailboxId NOT IN (SELECT id FROM mailbox WHERE account = ? AND role IN ('trash', 'junk'))
              )
              AND NOT EXISTS (SELECT 1 FROM body b WHERE b.account = e.account AND b.emailId = e.id)
            ORDER BY e.receivedAt DESC
            LIMIT ?
        """.trimIndent()
        return app.db.query(androidx.sqlite.db.SimpleSQLiteQuery(sql, arrayOf<Any>(key, key, since, key, limit))).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    /** "{n} messages available offline · {size} on this device" for Settings › Reading. */
    fun stats(): Pair<Int, Long> {
        val n = app.db.query(androidx.sqlite.db.SimpleSQLiteQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(data)), 0) FROM body")).use { c ->
            if (c.moveToFirst()) c.getInt(0) to c.getLong(1) else 0 to 0L
        }
        val blobs = app.db.query(androidx.sqlite.db.SimpleSQLiteQuery("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM blob WHERE account NOT LIKE 'gravatar%'")).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
        return n.first to n.second + blobs
    }
}

/**
 * What runs after each sync of an account (one hook in [Accounts]): mail kept offline,
 * the home-screen widget and the invoice collector.
 */
object AfterSync {
    fun synced(key: String, report: SyncReport) {
        Offline.start(key)
        dev.tern.beta.settings.StorageUse.synced(key) // Settings › Server's "Last sync"
        if (report.emails || report.mailboxes) dev.tern.beta.widget.TernWidget.refresh(TernApp.instance)
        dev.tern.beta.settings.Invoices.afterSync(key, report.emails)
    }
}
