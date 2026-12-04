package dev.tern.beta.settings

import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.core.calendar.localHmDate
import dev.tern.core.jmap.*
import dev.tern.core.misc.INVOICE_KEYWORD
import dev.tern.core.misc.invoiceFileName
import dev.tern.core.misc.isInvoice
import dev.tern.core.misc.isPdf
import dev.tern.core.model.Address
import dev.tern.core.model.Identity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Invoice collector (port of src-tauri invoices.rs; Settings › Filters): after syncs with new
 * mail, incoming mail with attachments since the collector was switched on is checked; an
 * invoice's PDFs become files in `<folder>/<year>/<month>` (the attachment's blob is reused,
 * nothing is uploaded), it is optionally forwarded, and the mail gets `$tern-invoice` so no
 * device handles it twice.
 */
object Invoices {
    private const val BATCH = 50
    private val app get() = TernApp.instance
    private val busy = Mutex()
    private val lastRun = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Files invoices that just arrived (shown as a toast by whoever listens). */
    val filed = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 4)

    private fun sinceKey(key: String) = "invoices_since:$key"

    /** New mail arrived (or every 30 minutes otherwise, e.g. the first sync). */
    fun afterSync(key: String, emails: Boolean) {
        // Every finished sync passes here (AfterSync): Settings › Server's "Last sync".
        StorageUse.synced(key)
        if (!Prefs.current.invoices.enabled) return
        val now = System.currentTimeMillis()
        if (!emails && now - (lastRun[key] ?: 0) < 30 * 60_000L) return
        lastRun[key] = now
        app.scope.launch {
            runCatching { val n = checkOnce(key).first; if (n > 0) filed.tryEmit(n) }
                .onFailure { if (it is CancellationException) throw it; SyncEngine.log("invoices $key: ${it.message}") }
        }
    }

    /** Accounts the collector works for: own accounts with Files. */
    suspend fun accounts() = app.db.accounts().list().filter { it.sharedFrom == null && Cap.FILENODE in it.capabilities }

    /** "Collect earlier invoices too": look back [days] (then on as usual). */
    suspend fun collectEarlier(key: String, days: Int): Int {
        app.accounts.engine(key) ?: throw JmapException.Network("you're offline: connect to collect invoices")
        val from = System.currentTimeMillis() / 1000 - days.coerceIn(1, 3 * 366) * 86_400L
        app.db.settings().put(SettingRow(sinceKey(key), from.toString()))
        var total = 0
        repeat(60) {
            val (n, more) = checkOnce(key)
            total += n
            if (!more) return total
        }
        return total
    }

    /** One batch: invoices filed, and whether more mail may be waiting. */
    private suspend fun checkOnce(key: String): Pair<Int, Boolean> = busy.withLock {
        val c = Prefs.current.invoices
        if (!c.enabled) return 0 to false
        val acc = app.db.accounts().get(key) ?: return 0 to false
        if (acc.sharedFrom != null || Cap.FILENODE !in acc.capabilities) return 0 to false
        val engine = app.accounts.engine(key) ?: return 0 to false
        val client = engine.client
        if (client.session == null) return 0 to false
        val since = app.db.settings().get(sinceKey(key))?.toLongOrNull() ?: run {
            // Switched on now: from a day back (mail that just came in counts).
            val t = System.currentTimeMillis() / 1000 - 86_400
            app.db.settings().put(SettingRow(sinceKey(key), t.toString()))
            t
        }
        val exclude = app.db.mail().mailboxList(key).filter { it.role in setOf("sent", "drafts", "trash", "junk", "scheduled") }.map { it.id }
        val identities = app.db.mail().identities(key).mapNotNull { runCatching { TernJson.decodeFromString<Identity>(it.data) }.getOrNull() }
        val own = identities.map { it.email.lowercase() }
        val login = acc.username.lowercase()
        val sender = identities.firstOrNull { it.email.equals(login, true) } ?: identities.firstOrNull()
        val mails = client.invoiceCandidates(exclude, since, BATCH)
        val more = mails.size == BATCH
        var filed = 0
        var last = since
        val folders = mutableMapOf<Pair<String, String>, String>()
        for (m in mails) {
            last = maxOf(last, m.receivedAt)
            val fromMe = m.from?.let { it.email.lowercase() in own } == true
            val kinds = m.attachments.map { it.mediaType to it.name }
            if (m.done || fromMe || !isInvoice(m.subject, kinds)) continue
            val date = localHmDate(m.receivedAt).second
            val ym = date.substring(0, 4) to date.substring(5, 7)
            val folder = folders.getOrPut(ym) {
                val root = client.ensureFileFolder(null, c.folder)
                val y = client.ensureFileFolder(root, ym.first)
                client.ensureFileFolder(y, ym.second)
            }
            val senderName = m.from?.let { it.name ?: it.email } ?: ""
            val pdfs = m.attachments.filter { isPdf(it.mediaType, it.name) }
            for (p in pdfs) client.createFileUnique(folder, invoiceFileName(date, p.name, senderName), p.blobId, "application/pdf")
            if (c.forwardTo.isNotEmpty() && sender != null) {
                val text = "Invoice from $senderName, received $date: ${m.subject}\n\nForwarded by Tern."
                val html = "<p>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n\n", "</p><p>") + "</p>"
                client.send(
                    OutgoingMessage(
                        from = Address(sender.name.ifBlank { null }, sender.email),
                        to = listOf(Address(null, c.forwardTo)),
                        subject = m.subject, html = html, text = text,
                        attachments = pdfs.map { OutgoingPart("application/pdf", it.name ?: "invoice.pdf", blobId = it.blobId) },
                    ),
                    sender.id, null, Hold.Now,
                )
            }
            client.updateEmails(mapOf(m.id to buildJsonObject { put("keywords/$INVOICE_KEYWORD", JsonPrimitive(true)) }))
            filed++
        }
        if (last > since) app.db.settings().put(SettingRow(sinceKey(key), last.toString()))
        if (filed > 0) app.accounts.wake(key)
        filed to more
    }
}
