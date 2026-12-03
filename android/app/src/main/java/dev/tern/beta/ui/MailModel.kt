package dev.tern.beta.ui

import dev.tern.beta.TernApp
import dev.tern.beta.store.ListItem
import dev.tern.beta.sync.EmailOp
import dev.tern.beta.sync.Target
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.EmailSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** What the list shows. */
sealed class Place {
    data class Folder(val account: String, val mailboxId: String) : Place()
    data object Inboxes : Place()
    data object Unread : Place()
    data object Flagged : Place()
    data class Keyword(val keyword: String, val title: String) : Place()
    data class Search(val query: String, val account: String?, val title: String? = null) : Place()
    /** A smart view (orders, bills, newsletters, …) drawn by the Today package. */
    data class Smart(val id: String, val title: String) : Place()
}

/** A list row: the summary plus its account. */
data class Row(val account: String, val summary: EmailSummary) {
    val key get() = "$account/${summary.id}"
}

object MailData {
    /** The rows the mail list shows now (the reader swipes through them). */
    @Volatile var shown: List<Row> = emptyList()

    private val app get() = TernApp.instance
    private val mail get() = app.db.mail()

    fun rows(place: Place, limit: Int, threaded: Boolean = true, tab: String? = null): Flow<List<Row>> {
        val f: Flow<List<ListItem>> = when (place) {
            is Place.Folder -> when {
                tab != null -> mail.threadPageIn(place.account, place.mailboxId, tab, limit, 0)
                threaded -> mail.threadPage(place.account, place.mailboxId, limit, 0)
                else -> mail.emailPage(place.account, place.mailboxId, limit, 0)
            }
            Place.Inboxes -> if (tab != null) mail.unifiedInboxesIn(tab, limit, 0) else mail.unifiedInboxes(limit, 0)
            Place.Unread -> mail.unifiedUnread(limit, 0)
            Place.Flagged -> mail.unifiedFlagged(limit, 0)
            is Place.Keyword -> mail.withKeyword(",${place.keyword.lowercase()},", limit, 0)
            is Place.Search, is Place.Smart -> kotlinx.coroutines.flow.flowOf(emptyList())
        }
        return f.map { list -> list.map { Row(it.account, TernJson.decodeFromString(it.summary)) } }
    }

    /** Asks the server for more of a folder when the list scrolls near its end. */
    suspend fun ensure(place: Place, upTo: Int) {
        when (place) {
            is Place.Folder -> runCatching { app.accounts.withEngine(place.account) { it.ensurePage(place.mailboxId, upTo) } }
            Place.Inboxes -> for (a in app.db.accounts().list()) {
                val inbox = mail.mailboxByRole(a.key, "inbox") ?: continue
                runCatching { app.accounts.withEngine(a.key) { it.ensurePage(inbox.id, upTo) } }
            }
            else -> Unit
        }
    }

    /** Thread-level actions (port of `actions::plan`). */
    suspend fun act(row: Row, action: String, mailboxOfRow: String?, only: Boolean = false, target: String? = null) {
        val account = row.account
        // Shared folders: no Archive, and Delete only as the confirmed permanent one ("destroy").
        if (action in setOf("archive", "trash") && app.db.accounts().get(account)?.sharedFrom != null) return
        val s = row.summary
        val thread =if (only) listOf(mail.email(account, s.id)).mapNotNull { it } else mail.threadEmails(account, s.threadId)
        val summaries = thread.map { app.accounts.store.summaryOf(it) }
        val inBox = if (mailboxOfRow == null) summaries else summaries.filter { mailboxOfRow in it.mailboxIds }
        val newest = (inBox.ifEmpty { summaries }).maxByOrNull { it.receivedAt }
        val q = app.accounts.engine(account)?.queue ?: return
        val op: EmailOp = when (action) {
            "read" -> EmailOp.SetKeyword(summaries.filter { !it.seen }.map { it.id }, "\$seen", true)
            "unread" -> EmailOp.SetKeyword(listOfNotNull(newest?.id), "\$seen", false)
            "flag" -> EmailOp.SetKeyword(listOfNotNull(newest?.id), "\$flagged", true)
            "unflag" -> EmailOp.SetKeyword(summaries.filter { it.flagged }.map { it.id }, "\$flagged", false)
            "archive" -> EmailOp.Move(inBox.map { it.id }, mailboxOfRow, Target(role = "archive"))
            "trash" -> EmailOp.Move(inBox.map { it.id }, mailboxOfRow, Target(role = "trash"))
            "destroy" -> EmailOp.Destroy(inBox.map { it.id })
            "spam" -> EmailOp.Move(inBox.map { it.id }, mailboxOfRow, Target(role = "junk"))
            "move" -> EmailOp.Move(inBox.map { it.id }, mailboxOfRow, Target(id = target))
            "label" -> EmailOp.SetKeyword(summaries.map { it.id }, target ?: return, true)
            "later" -> EmailOp.SetKeyword(summaries.map { it.id }, "\$replylater", true)
            "notspam" -> EmailOp.Move(inBox.map { it.id }, mailboxOfRow, Target(role = "inbox"))
            "unlabel" -> EmailOp.SetKeyword(summaries.map { it.id }, target ?: return, false)
            else -> return
        }
        if (op.ids.isEmpty()) return
        q.enqueue(account, op)
        app.accounts.wake(account)
    }

    /** Snooze (port of the desktop's): `$snoozed-<time>` on the conversation, then into Snoozed. */
    suspend fun snooze(row: Row, mailboxOfRow: String?, until: Long) {
        val account = row.account
        if (app.db.accounts().get(account)?.sharedFrom != null) return // no Snooze in shared folders
        val thread = mail.threadEmails(account, row.summary.threadId).map { app.accounts.store.summaryOf(it) }
        val inBox = if (mailboxOfRow == null) thread else thread.filter { mailboxOfRow in it.mailboxIds }
        val q = app.accounts.engine(account)?.queue ?: return
        val ids = inBox.ifEmpty { thread }.map { it.id }
        q.enqueue(account, EmailOp.SetKeyword(ids, dev.tern.core.mail.snoozeKeyword(until), true))
        q.enqueue(account, EmailOp.Move(ids, mailboxOfRow, Target(role = "snoozed")))
        app.accounts.wake(account)
    }
}
