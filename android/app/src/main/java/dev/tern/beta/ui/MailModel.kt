package dev.tern.beta.ui

import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.ListItem
import dev.tern.beta.store.MailboxRow
import dev.tern.beta.sync.EmailOp
import dev.tern.beta.sync.QueuedStep
import dev.tern.beta.sync.Target
import dev.tern.beta.sync.UndoActions
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.markMailboxRead
import dev.tern.core.mail.MUTED
import dev.tern.core.model.EmailSummary
import dev.tern.core.settings.MarkRead
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** What the list shows. */
sealed class Place {
    data class Folder(val account: String, val mailboxId: String) : Place()
    data object Inboxes : Place()
    data object Unread : Place()
    data object Flagged : Place()
    data class Keyword(val keyword: String, val title: String) : Place()
    /** A search: all accounts (`account` null), one account, or one folder of it (`mailbox`). */
    data class Search(val query: String, val account: String?, val title: String? = null, val mailbox: String? = null) : Place()
    /** A smart view (orders, bills, newsletters, …) drawn by the Today package. */
    data class Smart(val id: String, val title: String) : Place()
}

/** A list row: the summary plus its account. */
data class Row(val account: String, val summary: EmailSummary) {
    val key get() = "$account/${summary.id}"
}

/** A toast with Undo (MailView `offerUndo`): every token is undone, last first. */
data class UndoOffer(val message: String, val tokens: List<Long>)

object MailData {
    /** The rows the mail list shows now (the reader swipes through them). */
    @Volatile var shown: List<Row> = emptyList()

    /** The place the mail list shows (the search screen's "this folder" scope). */
    @Volatile var currentPlace: Place = Place.Inboxes

    private val app get() = TernApp.instance
    private val mail get() = app.db.mail()

    private val _undo = MutableSharedFlow<UndoOffer>(extraBufferCapacity = 8)
    /** Undoable actions just done: MainActivity shows a 6-second toast with Undo. */
    val undoOffers: SharedFlow<UndoOffer> = _undo

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Plain toasts (already translated). */
    val notices: SharedFlow<String> = _notices

    private val _searchOffline = MutableStateFlow(false)
    /** The last search (a saved search's list) used this device's index for some account. */
    val searchOffline: StateFlow<Boolean> = _searchOffline

    fun notice(text: String) { _notices.tryEmit(text) }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun rows(place: Place, limit: Int, threaded: Boolean = true, tab: String? = null): Flow<List<Row>> {
        val f: Flow<List<ListItem>> = when (place) {
            // "Show mail as": conversations (newest email per thread) or separate messages.
            is Place.Folder -> when {
                tab != null && threaded -> mail.threadPageIn(place.account, place.mailboxId, tab, limit, 0)
                tab != null -> mail.emailPageIn(place.account, place.mailboxId, tab, limit, 0)
                threaded -> mail.threadPage(place.account, place.mailboxId, limit, 0)
                else -> mail.emailPage(place.account, place.mailboxId, limit, 0)
            }
            Place.Inboxes -> when {
                tab != null && threaded -> mail.unifiedInboxesIn(tab, limit, 0)
                tab != null -> mail.unifiedInboxEmailsIn(tab, limit, 0)
                threaded -> mail.unifiedInboxes(limit, 0)
                else -> mail.unifiedInboxEmails(limit, 0)
            }
            Place.Unread -> if (threaded) mail.unifiedUnread(limit, 0) else mail.unifiedUnreadEmails(limit, 0)
            Place.Flagged -> if (threaded) mail.unifiedFlagged(limit, 0) else mail.unifiedFlaggedEmails(limit, 0)
            is Place.Keyword -> if (threaded) mail.withKeyword(",${place.keyword.lowercase()},", limit, 0)
                else mail.withKeywordEmails(",${place.keyword.lowercase()},", limit, 0)
            // Saved searches: the servers (or this device's index), then the cached rows live.
            is Place.Search -> return flow {
                val (found, offline) = MailSearch.run(place.query, place.account, place.mailbox)
                _searchOffline.value = offline
                emit(found)
            }.flatMapLatest { found -> MailSearch.live(found, place.mailbox) }
            is Place.Smart -> flowOf(emptyList())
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

    /**
     * The folder an action on [row] works in (MailView `actionMailbox`): the open folder when
     * the row is in it, else its Inbox, else its first folder.
     */
    fun actionMailbox(row: Row, place: Place, boxes: List<MailboxRow>): String? {
        if (place is Place.Folder && place.account == row.account && (place.mailboxId in row.summary.mailboxIds || row.summary.mailboxIds.isEmpty())) {
            return place.mailboxId
        }
        val own = row.summary.mailboxIds.mapNotNull { id -> boxes.firstOrNull { it.account == row.account && it.id == id } }
        return (own.firstOrNull { it.role == "inbox" } ?: own.firstOrNull())?.id ?: row.summary.mailboxIds.firstOrNull()
    }

    /** [actionMailbox] for a row opened from the current place (the reader's folder). */
    suspend fun mailboxFor(row: Row): String? = actionMailbox(row, currentPlace, mail.mailboxList(row.account))

    // --- actions (port of `actions::plan` / `perform`) ---

    private val UNDOABLE = setOf("archive", "trash", "move", "snooze", "spam", "notspam")

    private fun newestPerThread(list: List<EmailSummary>) =
        list.groupBy { it.threadId }.values.mapNotNull { g -> g.maxByOrNull { it.receivedAt } }

    /** What [perform] did: whether anything was queued, and the undo token when it can be undone. */
    private data class Done(val queued: Boolean, val token: Long?)

    /**
     * Applies [action] to the conversations of [rows] (one account) in [mailbox] (null: every
     * folder), queued for the server. [only]: just these emails (one message per row), not the
     * whole conversation.
     */
    private suspend fun perform(
        account: String, rows: List<Row>, action: String, mailbox: String?, only: Boolean,
        target: String? = null, until: Long? = null,
    ): Done {
        val acc = app.db.accounts().get(account)
        val shared = acc?.sharedFrom != null
        if (shared && action in setOf("archive", "snooze", "spam", "notspam")) {
            notice(translateMessage("that isn't possible in a shared folder"))
            return Done(false, null)
        }
        val engine = app.accounts.engine(account)
        val q = engine?.queue ?: return Done(false, null)
        val store = app.accounts.store
        val ids = rows.map { it.summary.id }.toSet()
        val threads = rows.map { it.summary.threadId }.distinct()
        var inThread = threads.flatMap { mail.threadEmails(account, it) }.map { store.summaryOf(it) }
        // A row whose thread isn't cached (a search result) still counts.
        if (inThread.isEmpty()) inThread = rows.map { it.summary }
        if (only) inThread = inThread.filter { it.id in ids }
        val inMailbox = if (mailbox == null) inThread else inThread.filter { mailbox in it.mailboxIds }
        // Someone else's mail has no Trash of ours: deleting there is for good.
        val role = if (shared && action == "trash") "trash" else mailbox?.let { mail.mailbox(account, it)?.role }
        val idsIn = inMailbox.map { it.id }
        fun kw(k: String, v: Boolean, list: List<EmailSummary>) = listOf(EmailOp.SetKeyword(list.map { it.id }, k, v))
        fun label(k: String, v: Boolean): List<EmailOp> {
            val key = k.lowercase()
            return kw(k, v, inThread.filter { (key in it.labels) != v })
        }
        fun moveTo(t: Target) = listOf(EmailOp.Move(idsIn, mailbox, t))
        val ops: List<EmailOp> = when (action) {
            "read" -> kw("\$seen", true, inThread.filter { !it.seen })
            "unread" -> kw("\$seen", false, newestPerThread(inMailbox.ifEmpty { inThread }).filter { it.seen })
            "flag" -> kw("\$flagged", true, newestPerThread(inMailbox.ifEmpty { inThread }).filter { !it.flagged })
            "unflag" -> kw("\$flagged", false, inThread.filter { it.flagged })
            "archive" -> if (role == "archive") emptyList() else moveTo(Target(role = "archive"))
            "trash" -> if (role == "trash") listOf(EmailOp.Destroy(idsIn)) else moveTo(Target(role = "trash"))
            "destroy" -> listOf(EmailOp.Destroy(idsIn))
            "move" -> if (target == null || target == mailbox) emptyList() else moveTo(Target(id = target))
            "spam", "notspam" -> {
                val spam = action == "spam"
                val (on, off, to) = if (spam) Triple("\$junk", "\$notjunk", "junk") else Triple("\$notjunk", "\$junk", "inbox")
                listOf(EmailOp.SetKeyword(idsIn, on, true), EmailOp.SetKeyword(idsIn, off, false)) +
                    (if (role == to) emptyList() else moveTo(Target(role = to)))
            }
            "snooze" -> {
                val t = until ?: return Done(false, null)
                listOf(EmailOp.SetKeyword(idsIn, dev.tern.core.mail.snoozeKeyword(t), true)) +
                    (if (role == "snoozed") emptyList() else moveTo(Target(role = "snoozed")))
            }
            "label" -> label(target ?: return Done(false, null), true)
            "unlabel" -> label(target ?: return Done(false, null), false)
            "later" -> label("\$replylater", true)
            "notlater" -> label("\$replylater", false)
            "mute" -> label(MUTED, true)
            "unmute" -> label(MUTED, false)
            "followUpDone" -> kw(dev.tern.core.mail.FOLLOW_UP, false, inThread.filter { it.followUp })
            else -> emptyList()
        }.filter { it.ids.isNotEmpty() }
        if (ops.isEmpty()) return Done(false, null)
        val steps = mutableListOf<QueuedStep>()
        for (op in ops) steps += q.enqueueStep(account, op)
        app.accounts.wake(account)
        val undoable = action in UNDOABLE && ops.none { it is EmailOp.Destroy }
        return Done(true, if (undoable) UndoActions.remember(account, steps) else null)
    }

    /** Separate-messages mode acts on the one email (`actions::perform(.., only)`). */
    private fun onlyDefault(only: Boolean?) = only ?: !Prefs.current.threaded

    /**
     * Thread-level actions (port of `actions::plan` + MailView `act`). Undoable ones (archive,
     * delete to Trash, move, spam) offer Undo unless [quiet]. Returns the undo token.
     */
    suspend fun act(row: Row, action: String, mailboxOfRow: String?, only: Boolean? = null, target: String? = null, quiet: Boolean = false): Long? {
        if (action == "mute") return mute(row, mailboxOfRow, quiet)
        val done = perform(row.account, listOf(row), action, mailboxOfRow, onlyDefault(only), target)
        val token = done.token
        if (!quiet && token != null) _undo.tryEmit(UndoOffer(message(action, 1, row.account, target), listOf(token)))
        if (!quiet && done.queued && action == "unmute") notice(tr("Conversation unmuted."))
        return token
    }

    /** Mute (`$muted` on the whole conversation) and archive it; later replies skip the Inbox too. */
    private suspend fun mute(row: Row, mailbox: String?, quiet: Boolean): Long? {
        perform(row.account, listOf(row), "mute", mailbox, only = false)
        val shared = app.db.accounts().get(row.account)?.sharedFrom != null
        val role = mailbox?.let { mail.mailbox(row.account, it)?.role }
        val token = if (!shared && role != "archive") perform(row.account, listOf(row), "archive", mailbox, only = false).token else null
        if (!quiet) {
            val text = tr("Conversation muted: new replies skip your inbox.")
            if (token != null) _undo.tryEmit(UndoOffer(text, listOf(token))) else notice(text)
        }
        return token
    }

    /** Snooze (port of the desktop's): `$snoozed-<time>` on the conversation, then into Snoozed. */
    suspend fun snooze(row: Row, mailboxOfRow: String?, until: Long, only: Boolean? = null, quiet: Boolean = false): Long? {
        val token = perform(row.account, listOf(row), "snooze", mailboxOfRow, onlyDefault(only), until = until).token
        val text = tr("Snoozed until {when}.", "when" to whenText(until))
        if (!quiet) if (token != null) _undo.tryEmit(UndoOffer(text, listOf(token))) else notice(text)
        return token
    }

    /**
     * Several conversations at once (MailView `bulk`): grouped per account + action folder,
     * one toast with one Undo for all. Scheduled mail is skipped for moves (it wouldn't stop
     * it), and Archive in Archive or shared folders.
     */
    suspend fun bulk(rows: List<Row>, action: String, mailboxOf: (Row) -> String?, target: String? = null, until: Long? = null) {
        val groups = linkedMapOf<Pair<String, String?>, MutableList<Row>>()
        for (r in rows) {
            val box = mailboxOf(r)
            val role = box?.let { mail.mailbox(r.account, it)?.role }
            if (role == "scheduled" && action in setOf("archive", "trash", "move", "snooze")) continue
            if (action == "archive" && (role == "archive" || app.db.accounts().get(r.account)?.sharedFrom != null)) continue
            if (action == "move" && r.account != rows.first().account) continue
            groups.getOrPut(r.account to box) { mutableListOf() } += r
        }
        val tokens = mutableListOf<Long>()
        for ((k, list) in groups) {
            val done = if (action == "mute") {
                list.forEach { mute(it, k.second, quiet = true)?.let(tokens::add) }
                continue
            } else perform(k.first, list, action, k.second, onlyDefault(null), target, until)
            done.token?.let(tokens::add)
        }
        val n = rows.size
        val text = when (action) {
            "archive" -> tn("{n} conversation archived.", "{n} conversations archived.", n)
            "trash", "destroy" -> tn("{n} conversation deleted.", "{n} conversations deleted.", n)
            "move" -> tn("{n} conversation moved.", "{n} conversations moved.", n)
            "spam" -> tn("{n} conversation reported as spam.", "{n} conversations reported as spam.", n)
            "notspam" -> tn("{n} conversation moved to the Inbox.", "{n} conversations moved to the Inbox.", n)
            "snooze" -> until?.let { tr("Snoozed until {when}.", "when" to whenText(it)) }
            "mute" -> tr("Conversation muted: new replies skip your inbox.")
            else -> null
        } ?: return
        if (tokens.isEmpty()) notice(text) else _undo.tryEmit(UndoOffer(text, tokens))
    }

    /** Undo button of a toast: every token, last first. */
    suspend fun undo(offer: UndoOffer) {
        var ok = true
        for (t in offer.tokens.asReversed()) ok = UndoActions.undo(t) && ok
        notice(if (ok) tr("Undone.") else translateMessage("couldn't undo: it's too late"))
    }

    private suspend fun message(action: String, n: Int, account: String, target: String?): String = when (action) {
        "archive" -> tr("Archived.")
        "trash" -> tr("Moved to Trash.")
        "move" -> target?.let { mail.mailbox(account, it) }?.let { tr("Moved to {folder}.", "folder" to folderName(it)) } ?: tr("Moved.")
        "spam" -> tr("Reported as spam.")
        "notspam" -> tr("Not spam: moved to the Inbox.")
        else -> tn("{n} conversation moved.", "{n} conversations moved.", n)
    }

    /**
     * Opening a conversation marks it read per Settings › Reading (`markRead` / `markReadDelay`):
     * at once, after the delay (call it from a coroutine that ends when the reader closes), or
     * never. The reader calls this instead of `act(row, "read", …)`.
     */
    suspend fun markReadOnOpen(row: Row, mailbox: String?) {
        val s = Prefs.current
        when (s.markRead) {
            MarkRead.MANUALLY -> return
            MarkRead.AFTER_DELAY -> delay(s.markReadDelay * 1000L)
            MarkRead.IMMEDIATELY -> Unit
        }
        act(row, "read", mailbox)
    }

    // --- folders ---

    /**
     * "Mark all as read": queued `$seen` for the cached unread mail, then the server for the
     * rest (online only). Throws when that server step fails (the folder menu says so).
     */
    suspend fun markFolderRead(account: String, mailboxId: String) {
        val q = app.accounts.engine(account)?.queue ?: throw dev.tern.core.jmap.JmapException.Network("the account isn't connected")
        mail.unreadIn(account, mailboxId).chunked(500).forEach { q.enqueue(account, EmailOp.SetKeyword(it, "\$seen", true)) }
        app.accounts.wake(account)
        // Uncached unread mail (the counter still shows some): online only.
        if ((mail.mailbox(account, mailboxId)?.unreadEmails ?: 0) > 0 &&
            app.accounts.status.value[account]?.state == dev.tern.beta.sync.ConnState.ONLINE) {
            try {
                app.accounts.engine(account)?.client?.markMailboxRead(mailboxId)
            } finally {
                app.accounts.wake(account)
            }
        }
    }

}
