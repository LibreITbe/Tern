package dev.tern.beta.sync

import dev.tern.beta.TernApp
import dev.tern.beta.store.AttachmentFts
import dev.tern.beta.store.AttachmentHit
import dev.tern.beta.store.AttachmentTextRow
import dev.tern.core.extract.Extract
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.emailsFull
import dev.tern.core.mail.SearchQuery
import dev.tern.core.model.Attachment
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Searching inside attachments (port of src-tauri attach_index.rs): the text of
 * attachments is read on this device and kept in the local search index
 * (`attachment_fts`), so "that document with the IBAN" is found offline too, and search
 * results can say *where* they matched.
 *
 * - Background: attachments of cached bodies (mail kept offline, messages opened), newest
 *   first, after each offline run; at most [PER_RUN] attachments / [BYTES_PER_RUN] per run.
 *   Downloads only while mail kept offline may download ([Offline.allowed]: Wi-Fi only…);
 *   otherwise only what is in the blob cache already. Attachment bytes are never stored.
 * - On demand ([hits]): the results of a search; emails whose attachments weren't read
 *   yet are fetched and read first (≤ 12), then the matching sentence is quoted.
 *
 * PDFs aren't read on Android (like the Tauri app): recorded as without text (the server
 * still finds them online). Decrypted parts never get here: bodies are cached as the
 * server has them (encrypted), and pseudo blob ids (`pgp:`) are skipped anyway.
 */
object AttachIndex {
    private const val PER_RUN = 80
    private const val BYTES_PER_RUN = 200L * 1024 * 1024
    /** Emails of search results read on demand. */
    private const val ON_DEMAND = 12

    private val app get() = TernApp.instance
    private val dao get() = app.db.attachText()
    private val busy = ConcurrentHashMap.newKeySet<String>()

    /** Read what's waiting for [key] in the background (returns at once). */
    fun start(key: String, download: Boolean) {
        if (!busy.add(key)) return
        app.scope.launch(Dispatchers.IO) {
            try {
                val n = run(key, download)
                if (n > 0) SyncEngine.log("attachments: read $n attachments of $key for search")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncEngine.log("attachments $key: ${e.message}")
            } finally {
                busy.remove(key)
            }
        }
    }

    private suspend fun run(key: String, download: Boolean): Int {
        dao.pruneFts(key)
        dao.pruneText(key)
        var done = 0
        var bytes = 0L
        val skipped = mutableSetOf<String>()
        while (done < PER_RUN && bytes < BYTES_PER_RUN) {
            val todo = dao.toRead(key, 20 + skipped.size).filter { it.emailId !in skipped }.take(20)
            if (todo.isEmpty()) break
            for (b in todo) {
                val email = runCatching { TernJson.decodeFromString<FullEmail>(b.data) }.getOrNull()
                if (email == null) { skipped += b.emailId; continue }
                val seen = dao.done(key, email.id).toSet()
                var complete = true
                for (a in email.attachments) {
                    if (a.blobId in seen) continue
                    if (done >= PER_RUN || bytes >= BYTES_PER_RUN) { complete = false; break }
                    val n = indexOne(key, email.id, a, download)
                    if (n == null) complete = false else { bytes += n; done++ }
                }
                if (complete) markEmail(key, email.id) else skipped += email.id
            }
        }
        return done
    }

    /** Read one attachment and record it: the bytes fetched, or null when they aren't available now. */
    private suspend fun indexOne(key: String, emailId: String, a: Attachment, download: Boolean): Long? {
        if (a.blobId.startsWith("pgp:")) return 0
        val kind = Extract.kindOf(a.name, a.mimeType)?.takeIf { it != Extract.Kind.PDF }
        if (kind == null || a.size > Extract.MAX_BYTES) {
            record(key, emailId, a, null, "none")
            return 0
        }
        val data = bytesOf(key, a, download) ?: return null
        if (data.size > Extract.MAX_BYTES) { record(key, emailId, a, null, "none"); return data.size.toLong() }
        val text = withContext(Dispatchers.Default) { Extract.extract(kind, data) }
        record(key, emailId, a, text, if (text != null) "ok" else "none")
        return data.size.toLong()
    }

    /** From the blob cache, else downloaded (when allowed and connected). */
    private suspend fun bytesOf(key: String, a: Attachment, download: Boolean): ByteArray? {
        app.db.mail().blob(key, a.blobId)?.let { return it.data }
        if (!download) return null
        val engine = app.accounts.engine(key) ?: return null
        if (engine.client.session == null) return null
        return try {
            engine.client.download(a.blobId, a.name ?: "file", a.mimeType)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun record(key: String, emailId: String, a: Attachment, text: String?, status: String) {
        dao.deleteFts(key, emailId, a.blobId)
        dao.put(AttachmentTextRow(key, emailId, a.blobId, a.name, status, System.currentTimeMillis() / 1000))
        if (text != null) dao.putFts(AttachmentFts(key, emailId, a.blobId, a.name ?: "", text))
    }

    private suspend fun markEmail(key: String, emailId: String) =
        dao.put(AttachmentTextRow(key, emailId, "", null, "email", System.currentTimeMillis() / 1000))

    /**
     * Only the plain words of a query (no from:/to:/subject:) as an FTS4 MATCH: each term
     * quoted, its last word a prefix. Null: no words.
     */
    fun wordsMatch(q: SearchQuery): String? = ftsTerms(q.text)

    fun ftsTerms(terms: List<String>): String? = terms.map { t ->
        val words = t.replace("\"", " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) "" else "\"" + words.joinToString(" ") + "*\""
    }.filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }

    /**
     * Where the words of [q] occur in attachments of these emails (search results). Emails
     * whose attachments weren't read yet are fetched and read first (online; ≤ 12).
     */
    suspend fun hits(account: String, emailIds: List<String>, q: SearchQuery): List<AttachmentHit> = withContext(Dispatchers.IO) {
        val match = wordsMatch(q) ?: return@withContext emptyList()
        val touched = emailIds.chunked(500).flatMap { dao.touched(account, it) }.toSet()
        fetchAndRead(account, emailIds.filter { it !in touched }.take(ON_DEMAND))
        emailIds.flatMap { id -> runCatching { dao.hits(account, id, match) }.getOrDefault(emptyList()) }
    }

    /** Fetch these emails (online), keep their bodies and read their attachments. */
    private suspend fun fetchAndRead(account: String, ids: List<String>) {
        if (ids.isEmpty()) return
        val engine = app.accounts.engine(account) ?: return
        if (engine.client.session == null) return
        val emails = try {
            engine.client.emailsFull(ids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        for (e in emails) {
            // Bodies fetched for this are kept like opened ones (and indexed).
            app.accounts.store.putBody(account, e)
            var complete = true
            for (a in e.attachments) {
                if (a.cid != null && a.mimeType.startsWith("image/")) {
                    record(account, e.id, a, null, "none")
                    continue
                }
                if (indexOne(account, e.id, a, true) == null) complete = false
            }
            if (complete) markEmail(account, e.id)
        }
    }

    /** Attachments (`account|blobId`) whose name or text holds every word of [query] (the Attachments view). */
    suspend fun blobsMatching(query: String): Set<String> = withContext(Dispatchers.IO) {
        val match = ftsTerms(query.trim().split(Regex("\\s+"))) ?: return@withContext emptySet()
        runCatching { dao.matchingBlobs(match).toSet() }.getOrDefault(emptySet())
    }
}
