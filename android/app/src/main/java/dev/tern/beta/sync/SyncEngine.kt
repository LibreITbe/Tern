package dev.tern.beta.sync

import android.util.Log
import androidx.room.withTransaction
import dev.tern.beta.store.*
import dev.tern.core.jmap.*
import dev.tern.core.model.Identity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What changed in a sync (for the UI and the notifier). */
data class SyncReport(
    val mailboxes: Boolean = false,
    val emails: Boolean = false,
    val identities: Boolean = false,
    val newEmailIds: List<String> = emptyList(),
    /** Other kinds that changed (`contacts`, `calendars`, `files`, …), for modules to reload. */
    val other: Set<String> = emptySet(),
) {
    operator fun plus(o: SyncReport) = SyncReport(
        mailboxes || o.mailboxes, emails || o.emails, identities || o.identities, newEmailIds + o.newEmailIds, other + o.other,
    )
    val any get() = mailboxes || emails || identities || other.isNotEmpty()
}

/** A queued op the server refused (rolled back locally). */
data class ActionFailure(val op: EmailOp, val reason: String)

/**
 * Port of `tern_sync::SyncEngine`: mailboxes → emails → threads, op queue flushed first.
 * One engine per account; never run two syncs of one account at once (the session serialises).
 */
class SyncEngine(
    val db: TernDb,
    val store: Store,
    val client: JmapClient,
    val account: String,
    private val onFailure: (ActionFailure) -> Unit = {},
) {
    private val mail = db.mail()
    val queue = OpQueue(db, store)
    private val accountId get() = client.accountId

    suspend fun syncAll(): SyncReport {
        var report = SyncReport()
        flushQueue()
        // Local drafts to the server's Drafts folder (before the pull, like the desktop).
        runCatching { if (dev.tern.beta.compose.Drafts.syncToServer(this)) report += SyncReport(emails = true) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; log("drafts $account: ${it.message}") }
        // Shared accounts: mail only when folders are shared through it (else just calendars).
        if (!client.isShared || client.sharedMail) {
            report += syncMailboxes()
            report += syncEmails()
        }
        if (!client.isShared) report += syncIdentities()
        // Due snoozed / scheduled mail, follow-up reminders, muted conversations (Settle.kt).
        report += settle()
        report += ModuleSync.syncAll(this)
        return report
    }

    // --- mailboxes ---

    suspend fun syncMailboxes(): SyncReport {
        val since = mail.state(account, "Mailbox")
        if (since != null) {
            try {
                var state: String = since
                var changed = false
                do {
                    val ch = client.mailboxChanges(state, accountId)
                    if (ch.created.isNotEmpty() || ch.updated.isNotEmpty() || ch.destroyed.isNotEmpty()) changed = true
                    db.withTransaction {
                        mail.upsertMailboxes((ch.created + ch.updated).map { store.mailboxRow(account, it) })
                        if (ch.destroyed.isNotEmpty()) mail.deleteMailboxes(account, ch.destroyed)
                        mail.putState(StateRow(account, "Mailbox", ch.newState))
                    }
                    state = ch.newState
                } while (ch.hasMore)
                return SyncReport(mailboxes = changed)
            } catch (_: CannotCalculateChanges) {
                // fall through to a full refetch
            }
        }
        val (boxes, state) = client.mailboxes(accountId)
        db.withTransaction {
            val gone = mail.mailboxList(account).map { it.id } - boxes.map { it.id }.toSet()
            if (gone.isNotEmpty()) mail.deleteMailboxes(account, gone)
            mail.upsertMailboxes(boxes.map { store.mailboxRow(account, it) })
            mail.putState(StateRow(account, "Mailbox", state))
        }
        return SyncReport(mailboxes = true)
    }

    // --- emails ---

    suspend fun syncEmails(): SyncReport {
        val since = mail.state(account, "Email")
        if (since == null) return initialEmails()
        return try {
            var state: String = since
            var report = SyncReport()
            do {
                val ch = client.emailChanges(state, accountId)
                val created = ch.created.map { it.summary.id }
                val known = knownSenders()
                store.putEmails(account, ch.created + ch.updated, known)
                if (ch.destroyed.isNotEmpty()) store.deleteEmails(account, ch.destroyed)
                // Thread sizes change with every new or removed member.
                refreshThreads((ch.created + ch.updated).map { it.summary.threadId }.distinct())
                mail.putState(StateRow(account, "Email", ch.newState))
                state = ch.newState
                if (ch.created.isNotEmpty() || ch.updated.isNotEmpty() || ch.destroyed.isNotEmpty()) {
                    report += SyncReport(emails = true, newEmailIds = created)
                }
            } while (ch.hasMore)
            // Stalwart leaves deletions out of a shared account's changes: check the cache.
            if (client.isShared && state != since) report += dropMissingEmails()
            report
        } catch (_: CannotCalculateChanges) {
            mail.dropState(account, "Email")
            initialEmails()
        }
    }

    /** Forgets cached emails the server no longer has (shared accounts, see [syncEmails]). */
    private suspend fun dropMissingEmails(): SyncReport {
        val ids = mail.allEmailIds(account)
        if (ids.isEmpty()) return SyncReport()
        val gone = client.missingEmails(ids, accountId)
        if (gone.isEmpty()) return SyncReport()
        store.deleteEmails(account, gone)
        return SyncReport(emails = true)
    }

    /** First sync: the first page of every folder (the state of the first answer is kept). */
    private suspend fun initialEmails(): SyncReport {
        var firstState: String? = null
        val boxes = mail.mailboxList(account).sortedBy { if (it.role == "inbox") 0 else 1 }
        for (b in boxes) {
            val page = client.queryPage(jsonOf("inMailbox" to b.id), PageStart.Position(0), INITIAL_PAGE, accountId = accountId)
            if (firstState == null) firstState = page.emailState
            storePage(b.id, page, 0)
        }
        firstState?.let { mail.putState(StateRow(account, "Email", it)) }
        return SyncReport(emails = true)
    }

    private suspend fun storePage(mailboxId: String, page: QueryPage, offset: Int) {
        val known = knownSenders()
        store.putEmails(account, page.threadEmails + page.rows, known)
        mail.upsertThreads(page.threads.map { (id, ids) -> ThreadRow(account, id, TernJson.encodeToString(ids)) })
        val fetched = offset + page.ids.size
        mail.putPage(PageRow(account, mailboxId, page.ids.lastOrNull() ?: mail.page(account, mailboxId)?.lastId, fetched,
            complete = page.total?.let { fetched >= it } ?: page.ids.isEmpty()))
    }

    /** Makes sure the folder's cache holds at least [upTo] conversations (scrolling down). */
    suspend fun ensurePage(mailboxId: String, upTo: Int): Boolean {
        val p = mail.page(account, mailboxId)
        if (p?.complete == true) return false
        val have = p?.fetched ?: 0
        if (have >= upTo) return false
        val limit = (upTo - have).coerceIn(50, 200)
        val start = p?.lastId?.let { PageStart.After(it) } ?: PageStart.Position(have)
        val page = try {
            client.queryPage(jsonOf("inMailbox" to mailboxId), start, limit, accountId = accountId)
        } catch (e: JmapException.Rejected) {
            if (e.type != "anchorNotFound") throw e
            client.queryPage(jsonOf("inMailbox" to mailboxId), PageStart.Position(have), limit, accountId = accountId)
        }
        storePage(mailboxId, page, have)
        return page.ids.isNotEmpty()
    }

    private suspend fun refreshThreads(ids: List<String>) {
        if (ids.isEmpty()) return
        val threads = ids.chunked(200).flatMap { client.threads(it, accountId).entries }.associate { it.key to it.value }
        mail.upsertThreads(threads.map { (id, e) -> ThreadRow(account, id, TernJson.encodeToString(e)) })
        // Members not cached yet (other folders) come too: thread actions must see them all.
        val missing = threads.values.flatten().filter { mail.email(account, it) == null }
        if (missing.isNotEmpty()) store.putEmails(account, client.listEmails(missing, accountId), knownSenders())
        // Thread sizes in the rows.
        for ((id, members) in threads) {
            val rows = mail.threadEmails(account, id)
            mail.upsertEmails(rows.map { r ->
                val s = store.summaryOf(r)
                if (s.threadSize == members.size) r else r.copy(summary = TernJson.encodeToString(s.copy(threadSize = members.size)))
            })
        }
    }

    // --- identities ---

    suspend fun syncIdentities(): SyncReport {
        if (client.session?.has(Cap.SUBMISSION, accountId) != true) return SyncReport()
        val list = runCatching { client.fetchIdentities(accountId) }.getOrElse { return SyncReport() }
        val old = mail.identities(account).associateBy { it.id }
        val rows = list.map { i ->
            val prev = old[i.id]
            // Local signature edits not yet pushed win.
            if (prev?.dirty == true) prev else IdentityRow(account, i.id, TernJson.encodeToString(i))
        }
        val changed = rows.map { it.data }.toSet() != old.values.map { it.data }.toSet()
        mail.putIdentities(rows)
        mail.pruneIdentities(account, rows.map { it.id }.ifEmpty { listOf("") })
        return SyncReport(identities = changed)
    }

    suspend fun identities(): List<Identity> = mail.identities(account).map { TernJson.decodeFromString(it.data) }

    // --- reading ---

    /** Every email of a thread with bodies: from the cache when all are there, else the server. */
    suspend fun loadThread(threadId: String): List<dev.tern.core.model.FullEmail> {
        val ids = mail.thread(account, threadId)?.let { TernJson.decodeFromString<List<String>>(it.emailIds) }
            ?: mail.threadEmails(account, threadId).map { it.id }
        val cached = store.bodies(account, ids)
        if (ids.isNotEmpty() && cached.size == ids.size) return ids.mapNotNull { cached[it] }.withCachedFlags()
        val fresh = client.threadEmails(threadId, accountId)
        fresh.forEach { store.putBody(account, it) }
        mail.upsertThreads(listOf(ThreadRow(account, threadId, TernJson.encodeToString(fresh.map { it.id }))))
        return fresh.withCachedFlags()
    }

    /** Bodies keep fetch-time keywords: overlay the current ones from the list cache. */
    private suspend fun List<dev.tern.core.model.FullEmail>.withCachedFlags() = map { f ->
        mail.email(account, f.id)?.let { r ->
            val s = store.summaryOf(r)
            f.copy(keywords = s.keywords, mailboxIds = s.mailboxIds)
        } ?: f
    }

    suspend fun blob(blobId: String, name: String = "file", type: String = "application/octet-stream"): ByteArray {
        mail.blob(account, blobId)?.let { return it.data }
        val bytes = client.download(blobId, name, type, accountId)
        if (bytes.size <= 5 * 1024 * 1024) mail.putBlob(BlobRow(account, blobId, type, bytes, System.currentTimeMillis() / 1000))
        return bytes
    }

    // --- the op queue ---

    suspend fun flushQueue() {
        for (row in mail.ops(account)) {
            val op = TernJson.decodeFromString<EmailOp>(row.op)
            try {
                val notDone = send(op)
                // notFound counts as done; other per-email refusals roll those emails back.
                val refused = notDone.filterValues { it != "notFound" }
                if (refused.isNotEmpty()) {
                    val snap = TernJson.decodeFromString<Snapshot>(row.snapshot)
                    queue.rollback(account, Snapshot(snap.emails.filter { it.row.id in refused.keys }))
                    onFailure(ActionFailure(op, refused.values.first()))
                    mail.dropState(account, "Mailbox")
                }
                mail.dropOp(row.id)
            } catch (e: JmapException.Rejected) {
                queue.rollback(account, TernJson.decodeFromString(row.snapshot))
                onFailure(ActionFailure(op, e.message ?: e.type))
                mail.dropOp(row.id)
                mail.dropState(account, "Mailbox")
            } catch (e: JmapException) {
                mail.opAttempted(row.id)
                throw e
            }
        }
    }

    private suspend fun resolve(t: Target): String {
        t.id?.let { return it }
        val role = t.role ?: error("a move without a target")
        mail.mailboxByRole(account, role)?.let { return it.id }
        syncMailboxes()
        mail.mailboxByRole(account, role)?.let { return it.id }
        val id = client.createRoleMailbox(role, role.replaceFirstChar { it.uppercase() }, accountId)
        syncMailboxes()
        return id
    }

    /** Sends one op; returns per-email errors. */
    private suspend fun send(op: EmailOp): Map<String, String> = when (op) {
        is EmailOp.SetKeyword -> op.ids.chunked(MAX_SET).fold(emptyMap()) { acc, ids ->
            acc + client.updateEmails(ids.associateWith {
                JsonObject(mapOf("keywords/${op.keyword}" to if (op.value) JsonPrimitive(true) else JsonNull))
            }, accountId).notDone
        }
        is EmailOp.Move -> {
            val to = resolve(op.to)
            op.ids.chunked(MAX_SET).fold(emptyMap()) { acc, ids ->
                acc + client.updateEmails(ids.associateWith {
                    when {
                        op.from == null -> JsonObject(mapOf("mailboxIds" to JsonObject(mapOf(to to JsonPrimitive(true)))))
                        op.from == to -> JsonObject(mapOf("mailboxIds/$to" to JsonPrimitive(true)))
                        else -> JsonObject(mapOf("mailboxIds/${op.from}" to JsonNull, "mailboxIds/$to" to JsonPrimitive(true)))
                    }
                }, accountId).notDone
            }
        }
        is EmailOp.Destroy -> op.ids.chunked(MAX_SET).fold(emptyMap()) { acc, ids -> acc + client.destroyEmails(ids, accountId).notDone }
    }

    /** Addresses whose mail always counts as People (contacts, people written to, own identities). */
    private suspend fun knownSenders(): Set<String> {
        val own = mail.identities(account).map { TernJson.decodeFromString<Identity>(it.data).email.lowercase() }
        val written = mail.recipients().map { it.email.lowercase() }
        return (own + written).toSet()
    }

    companion object {
        const val INITIAL_PAGE = 200
        const val MAX_SET = 250
        const val TAG = "TernSync"
        fun log(msg: String) = Log.i(TAG, msg)
    }
}
