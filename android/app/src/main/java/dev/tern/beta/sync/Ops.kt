package dev.tern.beta.sync

import androidx.room.withTransaction
import dev.tern.beta.store.*
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.EmailSummary
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Where a move goes: a folder id, or a role resolved when the op is sent (Archive may not exist yet). */
@Serializable
data class Target(val id: String? = null, val role: String? = null)

/** A queued change to emails, applied to the cache at once and replayed on the server. */
@Serializable
sealed class EmailOp {
    abstract val ids: List<String>

    @Serializable @kotlinx.serialization.SerialName("keyword")
    data class SetKeyword(override val ids: List<String>, val keyword: String, val value: Boolean) : EmailOp()

    /** `from == null`: leave every folder. `from` equal to the target: only add. */
    @Serializable @kotlinx.serialization.SerialName("move")
    data class Move(override val ids: List<String>, val from: String?, val to: Target) : EmailOp()

    @Serializable @kotlinx.serialization.SerialName("destroy")
    data class Destroy(override val ids: List<String>) : EmailOp()
}

/** The cached state of the op's emails before it, to roll back or undo. */
@Serializable
data class Snapshot(val emails: List<SnapEmail>)

@Serializable
data class SnapEmail(val row: SnapRow, val mailboxes: List<String>)

/** [EmailRow] in serializable form. */
@Serializable
data class SnapRow(
    val id: String, val threadId: String, val receivedAt: Long, val seen: Boolean, val flagged: Boolean,
    val summary: String, val category: String, val labels: String, val sender: String, val recipients: String,
    val subject: String, val preview: String, val followUpAt: Long?, val size: Long,
) {
    fun toRow(account: String) = EmailRow(account, id, threadId, receivedAt, seen, flagged, summary, category, labels, sender, recipients, subject, preview, followUpAt, size)
    companion object {
        fun of(r: EmailRow) = SnapRow(r.id, r.threadId, r.receivedAt, r.seen, r.flagged, r.summary, r.category, r.labels, r.sender, r.recipients, r.subject, r.preview, r.followUpAt, r.size)
    }
}

class OpQueue(private val db: TernDb, private val store: Store) {
    private val mail = db.mail()

    /** Applies [op] to the cache and queues it, in one transaction. Returns the queue id. */
    suspend fun enqueue(account: String, op: EmailOp): Long = enqueueStep(account, op).queueId

    /** [enqueue], also returning the snapshot (for undo). */
    suspend fun enqueueStep(account: String, op: EmailOp): QueuedStep = db.withTransaction {
        val snap = snapshot(account, op.ids)
        applyLocally(account, op)
        val id = mail.enqueue(OpRow(account = account, op = TernJson.encodeToString<EmailOp>(op), snapshot = TernJson.encodeToString(snap), createdAt = System.currentTimeMillis()))
        QueuedStep(id, op, snap)
    }

    suspend fun snapshot(account: String, ids: List<String>): Snapshot = Snapshot(
        ids.chunked(500).flatMap { mail.emails(account, it) }.map { SnapEmail(SnapRow.of(it), mail.memberships(account, it.id)) }
    )

    suspend fun rollback(account: String, snap: Snapshot) = db.withTransaction {
        // Folder counters move with the change (before: where they are now; after: the snapshot).
        val affected = (snap.emails.flatMap { mail.memberships(account, it.row.id) } + snap.emails.flatMap { it.mailboxes }).toSet()
        counted(account, affected) {
            for (e in snap.emails) {
                mail.upsertEmails(listOf(e.row.toRow(account)))
                mail.clearMemberships(account, listOf(e.row.id))
                mail.addMemberships(e.mailboxes.map { EmailMailboxRow(account, e.row.id, it) })
            }
        }
    }

    /**
     * Takes a still-queued op back (`Store::cancel_op`): its emails return to the snapshot and
     * the op never reaches the server. False when it already left the queue.
     */
    suspend fun cancel(account: String, id: Long): Boolean = db.withTransaction {
        val row = mail.op(id)?.takeIf { it.account == account } ?: return@withTransaction false
        rollback(account, TernJson.decodeFromString<Snapshot>(row.snapshot))
        mail.dropOp(id)
        true
    }

    suspend fun applyLocally(account: String, op: EmailOp) {
        val rows = op.ids.chunked(500).flatMap { mail.emails(account, it) }
        val affected = rows.flatMap { mail.memberships(account, it.id) }.toMutableSet()
        if (op is EmailOp.Move) (op.to.id ?: op.to.role?.let { mail.mailboxByRole(account, it)?.id })?.let { affected += it }
        counted(account, affected) { change(account, op, rows) }
    }

    private suspend fun change(account: String, op: EmailOp, rows: List<EmailRow>) {
        when (op) {
            is EmailOp.SetKeyword -> {
                val k = op.keyword.lowercase()
                mail.upsertEmails(rows.map { r ->
                    val s = store.summaryOf(r)
                    val kw = (s.keywords.filterNot { it.equals(k, true) } + if (op.value) listOf(op.keyword) else emptyList())
                    val labels = if (Derive.isCachedKeyword(k)) {
                        (s.labels.filterNot { it == k } + if (op.value) listOf(k) else emptyList()).sorted()
                    } else s.labels
                    val ns: EmailSummary = s.copy(
                        keywords = kw, labels = labels,
                        seen = if (k == "\$seen") op.value else s.seen,
                        flagged = if (k == "\$flagged") op.value else s.flagged,
                        answered = if (k == "\$answered") op.value else s.answered,
                        followUp = if (k == "\$followup") op.value else s.followUp,
                    )
                    r.copy(summary = TernJson.encodeToString(ns), seen = ns.seen, flagged = ns.flagged, labels = ns.labels.joinToString(",", ",", ","))
                })
            }
            is EmailOp.Move -> {
                val to = op.to.id ?: op.to.role?.let { mail.mailboxByRole(account, it)?.id }
                for (r in rows) {
                    val now = mail.memberships(account, r.id).toMutableSet()
                    if (op.from != null && op.from != to) now.remove(op.from) else if (op.from == null) now.clear()
                    if (to != null) now.add(to)
                    mail.clearMemberships(account, listOf(r.id))
                    mail.addMemberships(now.map { EmailMailboxRow(account, r.id, it) })
                    val s = store.summaryOf(r)
                    mail.upsertEmails(listOf(r.copy(summary = TernJson.encodeToString(s.copy(mailboxIds = now.toList())))))
                }
            }
            is EmailOp.Destroy -> {
                mail.clearMemberships(account, op.ids)
                mail.deleteEmails(account, op.ids)
            }
        }
    }

    private data class Counts(val total: Int, val unread: Int, val threads: Int)

    private fun counts(account: String, mailbox: String): Counts = db.query(
        androidx.sqlite.db.SimpleSQLiteQuery(
            "SELECT COUNT(*), COALESCE(SUM(CASE WHEN e.seen = 0 THEN 1 ELSE 0 END), 0), COUNT(DISTINCT e.threadId) FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id WHERE e.account = ? AND m.mailboxId = ?",
            arrayOf(account, mailbox),
        )
    ).use { c -> if (c.moveToFirst()) Counts(c.getInt(0), c.getInt(1), c.getInt(2)) else Counts(0, 0, 0) }

    /** Runs [change] and moves the folder counters by what it changed in the cache. */
    internal suspend fun counted(account: String, affected: Set<String>, change: suspend () -> Unit) {
        val before = affected.associateWith { counts(account, it) }
        change()
        val after = affected.associateWith { counts(account, it) }
        val boxes = affected.mapNotNull { mail.mailbox(account, it) }
        mail.upsertMailboxes(boxes.map { b ->
            val x = before.getValue(b.id); val y = after.getValue(b.id)
            b.copy(
                totalEmails = (b.totalEmails + y.total - x.total).coerceAtLeast(0),
                unreadEmails = (b.unreadEmails + y.unread - x.unread).coerceAtLeast(0),
                totalThreads = (b.totalThreads + y.threads - x.threads).coerceAtLeast(0),
            )
        })
    }

}

/** The emails of a snapshot as summaries, with their folders as they were. */
fun Snapshot.summaries(): List<EmailSummary> = emails.map { e ->
    TernJson.decodeFromString<EmailSummary>(e.row.summary).copy(mailboxIds = e.mailboxes)
}

/**
 * The ops that undo [this] (port of `EmailOp::inverse`, through core's tested version), given
 * the cached state before it and the folder id a move's target resolved to. Null when it can't
 * be undone: a permanent delete, a move that left every folder, or a target not known yet.
 */
fun EmailOp.inverse(before: Snapshot, target: String?): List<EmailOp>? {
    val core: dev.tern.core.misc.EmailOp = when (this) {
        is EmailOp.SetKeyword -> dev.tern.core.misc.EmailOp.SetKeyword(ids, keyword, value)
        is EmailOp.Move -> dev.tern.core.misc.EmailOp.Move(ids, from ?: return null, dev.tern.core.misc.MailboxTarget.Id(target ?: return null))
        is EmailOp.Destroy -> return null
    }
    return core.inverse(before.summaries(), target)?.map { op ->
        when (op) {
            is dev.tern.core.misc.EmailOp.SetKeyword -> EmailOp.SetKeyword(op.emailIds, op.keyword, op.value)
            is dev.tern.core.misc.EmailOp.Move -> EmailOp.Move(op.emailIds, op.from, Target(id = (op.to as dev.tern.core.misc.MailboxTarget.Id).id))
            is dev.tern.core.misc.EmailOp.Destroy -> EmailOp.Destroy(op.emailIds)
        }
    }
}
