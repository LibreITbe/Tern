package dev.tern.beta.sync

import androidx.room.withTransaction
import dev.tern.beta.store.EmailMailboxRow
import dev.tern.core.jmap.JmapException
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.finishFollowUp
import dev.tern.core.jmap.moveDueMail
import dev.tern.core.jmap.threadSenders
import dev.tern.core.mail.FOLLOW_UP
import dev.tern.core.mail.FOLLOW_UP_PREFIX
import dev.tern.core.mail.MUTED
import dev.tern.core.model.EmailSummary
import dev.tern.core.model.Identity
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

/*
 * The end of `SyncEngine::sync_all` on the desktop: what any online Tern does for the
 * account, so it works on a phone-only setup too.
 *  - `move_due_mail`: scheduled mail that went out → Sent, snoozed mail that is due → Inbox.
 *  - `settle_follow_ups`: "remind me if nobody replies" (crates/sync/src/followup.rs).
 *  - `settle_muted`: replies in a muted conversation skip the Inbox.
 */

/** Runs the three steps; a failing one is logged and doesn't stop the others. */
suspend fun SyncEngine.settle(): SyncReport {
    var report = SyncReport()
    val now = System.currentTimeMillis() / 1000
    suspend fun step(name: String, block: suspend () -> SyncReport) {
        try {
            report += block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncEngine.log("$name $account: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
    step("due mail") { moveDue(now) }
    step("follow-ups") { settleFollowUps(now) }
    step("muted") { settleMuted() }
    return report
}

/** Asks the server only when the cache shows something waiting; then pulls the moves. */
private suspend fun SyncEngine.moveDue(now: Long): SyncReport {
    val waiting = db.mail().mailboxList(account).any { it.role in setOf("scheduled", "snoozed") && it.totalEmails > 0 }
    if (!waiting) return SyncReport()
    val moved = try {
        client.moveDueMail(now)
    } catch (_: JmapException.Rejected) {
        0
    }
    if (moved == 0) return SyncReport()
    // The moves come back through push too; pulling now shows them at once.
    return syncMailboxes() + syncEmails()
}

/**
 * Due follow-up reminders: back to the Inbox unread (marked `$followup`) when nobody else
 * wrote in the conversation since; the reminder keywords go either way.
 */
private suspend fun SyncEngine.settleFollowUps(now: Long): SyncReport {
    val mail = db.mail()
    val due = mail.dueFollowUps(account, now)
    if (due.isEmpty()) return SyncReport()
    val identities = mail.identities(account).map { TernJson.decodeFromString<Identity>(it.data).email.lowercase() }
    var changed = false
    for (row in due) {
        val sent = store.summaryOf(row)
        val own = (identities + sent.from.map { it.email.lowercase() }).toSet()
        // The cached thread when it holds every member, else the server.
        val members = mail.thread(account, sent.threadId)?.let { TernJson.decodeFromString<List<String>>(it.emailIds) }
        val cached = mail.threadEmails(account, sent.threadId)
        val senders: List<Pair<List<String>, Long>> =
            if (members != null && members.all { id -> cached.any { it.id == id } }) {
                cached.map { r -> store.summaryOf(r).let { s -> s.from.map { it.email.lowercase() } to s.receivedAt } }
            } else client.threadSenders(sent.threadId)
        val replied = senders.any { (from, at) -> at > sent.receivedAt && from.isNotEmpty() && from.all { it !in own } }
        try {
            client.finishFollowUp(sent.id, now, !replied)
        } catch (_: JmapException.Rejected) {
            // Gone or refused: the local copy is settled anyway (the next pull corrects it).
        }
        finishFollowUpLocally(sent, !replied)
        changed = changed || !replied
    }
    return SyncReport(emails = true, mailboxes = changed)
}

/** `Store::finish_follow_up`: the same change in the cache at once. */
private suspend fun SyncEngine.finishFollowUpLocally(sent: EmailSummary, backToInbox: Boolean) {
    val mail = db.mail()
    val inbox = mail.mailboxByRole(account, "inbox")?.id
    val affected = (mail.memberships(account, sent.id) + listOfNotNull(inbox)).toSet()
    db.withTransaction {
        queue.counted(account, affected) {
            val row = mail.email(account, sent.id) ?: return@counted
            val s = store.summaryOf(row)
            var keywords = s.keywords.filterNot { it.lowercase().startsWith(FOLLOW_UP_PREFIX) }
            var ns = s.copy(followUpAt = null)
            if (backToInbox) {
                keywords = keywords.filterNot { it.equals("\$seen", true) || it.equals(FOLLOW_UP, true) } + FOLLOW_UP
                val boxes = (s.mailboxIds + listOfNotNull(inbox)).distinct()
                ns = ns.copy(seen = false, followUp = true, mailboxIds = boxes)
                if (inbox != null) mail.addMemberships(listOf(EmailMailboxRow(account, sent.id, inbox)))
            }
            ns = ns.copy(keywords = keywords)
            mail.upsertEmails(listOf(row.copy(summary = TernJson.encodeToString(ns), seen = ns.seen, followUpAt = null)))
        }
    }
}

/** Muted conversations: new arrivals get `$muted` + `$seen` and go to Archive, then the queue is sent. */
private suspend fun SyncEngine.settleMuted(): SyncReport {
    // Someone else's folders have no Archive of ours.
    if (db.accounts().get(account)?.sharedFrom != null) return SyncReport()
    val found = db.mail().mutedArrivals(account)
    if (found.isEmpty()) return SyncReport()
    for ((inbox, list) in found.groupBy { it.mailboxId }) {
        val ids = list.map { it.emailId }.distinct()
        queue.enqueue(account, EmailOp.SetKeyword(ids, MUTED, true))
        queue.enqueue(account, EmailOp.SetKeyword(ids, "\$seen", true))
        queue.enqueue(account, EmailOp.Move(ids, inbox, Target(role = "archive")))
    }
    flushQueue()
    return SyncReport(emails = true, mailboxes = true)
}
