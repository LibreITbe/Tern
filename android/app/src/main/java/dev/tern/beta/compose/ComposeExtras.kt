package dev.tern.beta.compose

import dev.tern.beta.TernApp
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.sync.EmailOp
import dev.tern.beta.sync.Target
import dev.tern.core.calendar.Busy
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.busyFromEvents
import dev.tern.core.calendar.mergeBusy
import dev.tern.core.calendar.proposeSlots
import dev.tern.core.calendar.theirMorning
import dev.tern.core.calendar.utcOffsetMinutes
import dev.tern.core.jmap.Cap
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.lastSentAt
import dev.tern.core.mail.fixAddress
import dev.tern.core.misc.DraftAttachment
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The composer's helpers beyond drafts: send and archive, checks, free times, Files. */
object ComposeExtras {
    private val app get() = TernApp.instance
    private val mail get() = app.db.mail()

    /** Folders a conversation can't be archived from (like the reader's rules). */
    private val NO_ARCHIVE = setOf("archive", "trash", "junk", "drafts", "sent", "scheduled", "snoozed")

    /**
     * The folder a reply's conversation can be archived from after sending ("Send and
     * archive"), or null: own accounts only, never from Archive/Trash/Junk/Sent/Drafts.
     */
    suspend fun archiveFolder(account: String?, original: FullEmail?): String? {
        if (account == null || original == null) return null
        val row = app.db.accounts().get(account) ?: return null
        if (row.sharedFrom != null) return null
        val boxes = original.mailboxIds.mapNotNull { mail.mailbox(account, it) }
        val ok = boxes.filter { it.role == null || it.role !in NO_ARCHIVE }
        return (ok.firstOrNull { it.role == "inbox" } ?: ok.firstOrNull())?.id
    }

    /** Archives the conversation of [original] in [mailbox] (queued, like the reader's Archive). */
    suspend fun archive(account: String, original: FullEmail, mailbox: String): ArchivedWithSend? {
        val ids = mail.threadEmails(account, original.threadId).map { app.accounts.store.summaryOf(it) }
            .filter { mailbox in it.mailboxIds }.map { it.id }.ifEmpty { listOf(original.id) }
        val q = app.accounts.engine(account)?.queue ?: return null
        q.enqueue(account, EmailOp.Move(ids, mailbox, Target(role = "archive")))
        app.accounts.wake(account)
        return ArchivedWithSend(account, ids, mailbox)
    }

    /** Undoes [archive]: back from Archive into the folder it came from. */
    suspend fun unarchive(a: ArchivedWithSend) {
        val q = app.accounts.engine(a.account)?.queue ?: return
        val archive = mail.mailboxByRole(a.account, "archive")?.id
        q.enqueue(a.account, EmailOp.Move(a.ids, archive, Target(id = a.mailbox)))
        app.accounts.wake(a.account)
    }

    /**
     * Likely typos in addresses (port of `check_addresses`): `address → fix`, leaving out
     * people written to before and contacts (their address is known to work).
     */
    suspend fun typos(addresses: List<String>): List<Pair<String, String>> {
        val list = addresses.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        val fixes = list.mapNotNull { a -> fixAddress(a)?.let { a to it } }
        if (fixes.isEmpty()) return emptyList()
        val written = mail.recipients().map { it.email.lowercase() }.toSet()
        return fixes.filter { (a, _) ->
            val k = a.lowercase()
            k !in written && app.db.objects().search("contact", k, 1).isEmpty()
        }
    }

    /** Any own account with a calendar (the composer's "Propose times"). */
    suspend fun hasCalendar(): Boolean =
        app.db.accounts().list().any { it.sharedFrom == null && it.capabilities.contains(Cap.CALENDARS) }

    /** Any own account with Files ("Attach from Files"). */
    suspend fun hasFiles(): Boolean =
        app.db.accounts().list().any { it.sharedFrom == null && it.capabilities.contains(Cap.FILENODE) }

    private fun parse(s: String?): JsonObject? = s?.let { runCatching { TernJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    /**
     * Free times to offer (port of `propose_times`): busy time from the cached calendars of
     * every own account (declined, free, all-day and cancelled left out), from an hour from now.
     */
    suspend fun freeTimes(duration: Long, count: Int): List<Long> = withContext(Dispatchers.Default) {
        val now = System.currentTimeMillis() / 1000
        val from = now + 3600
        val to = from + 22 * 86_400
        val busy = mutableListOf<Busy>()
        for (a in app.db.accounts().list().filter { it.sharedFrom == null }) {
            val objs = app.db.objects()
            val events: List<JsonElement> = objs.list(a.key, "event").filter { !it.deleted }.mapNotNull { parse(it.data) }
            val cals: List<JsonElement> = objs.list(a.key, "calendar").filter { !it.deleted }.mapNotNull { parse(it.data) }
            if (events.isEmpty()) continue
            val own = (mail.identities(a.key).mapNotNull { parse(it.data)?.get("email")?.let { e -> (e as? kotlinx.serialization.json.JsonPrimitive)?.content?.lowercase() } } +
                a.username.lowercase()).toSet()
            busy += busyFromEvents(events, cals, from, to) { e -> CalendarData.myStatus(e, own) == ParticipationStatus.DECLINED }
        }
        proposeSlots(mergeBusy(busy), from, duration, count)
    }

    /**
     * "Their morning" for [address] (port of `their_morning`): 09:00 on their next weekday,
     * from the time zone of their newest message. `(time, offset minutes)` or null.
     */
    suspend fun theirMorningFor(account: String, address: String): Pair<Long, Int>? {
        val engine = app.accounts.engine(account) ?: return null
        val sent = runCatching { engine.client.lastSentAt(address) }.getOrNull() ?: return null
        val offset = utcOffsetMinutes(sent) ?: return null
        val at = theirMorning(System.currentTimeMillis() / 1000, offset) ?: return null
        return at to offset
    }

    /**
     * Attaches files from Files (port of `attach_from_files`): the same account reuses the
     * file's blob; another account's file is downloaded and attached as bytes (online).
     */
    suspend fun attachFromFiles(draftAccount: String, draftId: String, filesAccount: String, nodes: List<dev.tern.core.misc.FileNode>): List<DraftAttachment> {
        val out = mutableListOf<DraftAttachment>()
        for (n in nodes) {
            val blob = n.blobId ?: continue
            val type = n.mediaType ?: dev.tern.beta.files.mimeFor(n.name)
            if (filesAccount == draftAccount) {
                out += DraftAttachment(Drafts.newId("a"), n.name, type, n.size, blob)
            } else {
                val engine = app.accounts.engine(filesAccount) ?: error("the account isn't connected")
                val bytes = engine.client.download(blob, n.name, type)
                out += Drafts.addAttachment(draftId, n.name, type, bytes)
            }
        }
        return out
    }
}
