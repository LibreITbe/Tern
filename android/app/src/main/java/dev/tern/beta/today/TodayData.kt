package dev.tern.beta.today

import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.Row
import dev.tern.core.calendar.Occurrence
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.Task
import dev.tern.core.calendar.eventFromJson
import dev.tern.core.calendar.isTask
import dev.tern.core.calendar.occurrences
import dev.tern.core.calendar.taskFromJson
import dev.tern.core.calendar.utcOf
import dev.tern.core.mail.MUTED
import dev.tern.core.mail.REPLY_LATER
import dev.tern.core.model.Address
import dev.tern.core.model.EmailSummary
import dev.tern.core.text.DigestMessage
import dev.tern.core.text.Promise
import dev.tern.core.text.Verdict
import dev.tern.core.text.classify
import dev.tern.core.text.findPromises
import kotlinx.serialization.json.Json

/** A meeting of today, with its account. */
data class Meeting(val account: String, val occ: Occurrence)

data class DueTask(val account: String, val task: Task, val dueAt: Long?)

/** Someone who wrote often this week without an answer. */
data class Frequent(val email: String, val name: String?, val count: Int, val latest: Row)

data class Nudges(val waiting: List<Row>, val frequent: List<Frequent>)

/** A promise found in mail: mine (in Sent) or theirs (to me). */
data class FoundPromise(val row: Row, val promise: Promise, val mine: Boolean, val who: Address?, val followed: Boolean) {
    val key get() = "${row.account}|${row.summary.id}|${promise.text.hashCode()}"
}

/**
 * Keep in touch: a person (`email`) or a space (`spaceId`; `email` = who to write to, the
 * space's person in its newest conversation, or "" when none is known).
 */
data class TouchItem(val email: String, val name: String?, val days: Int, val last: Row?, val account: String?, val spaceId: String? = null) {
    /** The key "Later" remembers. */
    val id get() = spaceId ?: email
}

/** Today's data, read from the cache (port of the commands TodayView calls). */
internal object TodayData {
    private val app get() = TernApp.instance
    private const val DAY = 86_400L

    suspend fun meetings(from: Long, to: Long): List<Meeting> {
        val own = Db.ownAddresses()
        return app.db.objects().listAll("event").mapNotNull { r ->
            val json = r.data?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: return@mapNotNull null
            if (isTask(json)) return@mapNotNull null
            val occ = runCatching { occurrences(json, from, to) }.getOrDefault(emptyList())
            if (occ.isEmpty()) return@mapNotNull null
            val e = runCatching { eventFromJson(json) }.getOrNull()
            val declined = e?.participants?.any { it.email.lowercase() in own && it.status == ParticipationStatus.DECLINED } == true
            if (declined) null else occ.filter { it.status != "cancelled" }.map { Meeting(r.account, it) }
        }.flatten().sortedWith(compareBy({ !it.occ.allDay }, { it.occ.startUtc }))
    }

    suspend fun tasks(): List<DueTask> = app.db.objects().listAll("event").mapNotNull { r ->
        val json = r.data?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: return@mapNotNull null
        if (!isTask(json)) return@mapNotNull null
        val t = taskFromJson(json)
        DueTask(r.account, t, t.due?.let { utcOf(it, t.timeZone) })
    }

    /** Open tasks due today or earlier, oldest first. */
    suspend fun dueTasks(): List<DueTask> {
        val end = startOfToday() + DAY
        return tasks().filter { !it.task.done && it.dueAt != null && it.dueAt < end }.sortedBy { it.dueAt }
    }

    suspend fun unreadPeople(limit: Int): Pair<List<Row>, Int> {
        val rows = Db.inboxRows("e.seen = 0 AND e.category = 'people'", 500)
        return rows.take(limit) to rows.size
    }

    suspend fun followUps(): List<Row> = Db.inboxRows("instr(e.summary, '\"followUp\":true') > 0", 5)

    suspend fun flagged(): List<Row> = Db.rows(
        """SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
           FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
           JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND (b.role IS NULL OR b.role NOT IN ('trash', 'junk'))
           WHERE e.flagged = 1 GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT 5""",
    )

    private fun parked(s: EmailSummary) = s.labels.any { it.equals(REPLY_LATER, true) || it.equals(MUTED, true) }

    /**
     * Port of `Store::nudges`: inbox conversations whose newest message (outside Drafts,
     * Trash, Junk) is theirs, People tab, not answered / reply later / muted, waiting 2–30
     * days; and senders with ≥ 3 such in 7 days.
     */
    suspend fun nudges(minDays: Int = 2): Nudges {
        val now = nowSecs()
        val own = Db.ownAddresses()
        val roles = Db.roles()
        val cands = Db.inboxRows("e.category = 'people' AND e.receivedAt >= ?", 300, now - 30 * DAY)
        val open = ArrayList<Row>()
        for (r in cands) {
            val s = r.summary
            val from = s.from.firstOrNull()?.email?.lowercase() ?: continue
            if (from in own || s.answered || parked(s)) continue
            val skip = roles[r.account].orEmpty().filterKeys { it in setOf("drafts", "trash", "junk") }.values.toSet()
            val newest = app.db.mail().threadEmails(r.account, s.threadId).map { app.accounts.store.summaryOf(it) }
                .filter { e -> e.mailboxIds.none { it in skip } }.maxByOrNull { it.receivedAt } ?: continue
            if (newest.from.any { it.email.lowercase() in own }) continue
            open += r
        }
        val waiting = open.filter { now - it.summary.receivedAt >= minDays * DAY }
        val frequent = open.filter { now - it.summary.receivedAt <= 7 * DAY }
            .groupBy { it.summary.from.first().email.lowercase() }
            .filter { it.value.size >= 3 }
            .map { (email, l) -> Frequent(email, l.first().summary.from.first().name, l.size, l.maxBy { it.summary.receivedAt }) }
            .sortedByDescending { it.count }
        val frequentSenders = frequent.map { it.email }.toSet()
        return Nudges(waiting.filter { it.summary.from.first().email.lowercase() !in frequentSenders }, frequent)
    }

    /**
     * Promises of the last 60 days (port of `promise_texts` + `spaces::find`): mine in Sent,
     * theirs in People mail. Only cached bodies are read (the preview otherwise).
     */
    suspend fun promises(days: Int = 60): List<FoundPromise> {
        val since = nowSecs() - days * DAY
        val own = Db.ownAddresses()
        val rows = Db.rows(
            """SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
               FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
               JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role IN ('sent', 'inbox', 'archive')
               JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
               WHERE e.receivedAt >= ? GROUP BY e.account, e.id ORDER BY e.receivedAt DESC LIMIT 400""",
            since,
        )
        val out = ArrayList<FoundPromise>()
        for ((account, list) in rows.groupBy { it.account }) {
            val bodies = Db.bodies(account, list.map { it.summary.id })
            for (r in list) {
                val s = r.summary
                val mine = s.from.any { it.email.lowercase() in own }
                if (!mine && s.category.key != "people") continue
                val text = bodies[s.id]?.let(::textOf) ?: s.preview
                val found = findPromises(text, s.receivedAt, 2)
                if (found.isEmpty()) continue
                // Followed: a later message in the conversation from the same side.
                val later = app.db.mail().threadEmails(account, s.threadId).map { app.accounts.store.summaryOf(it) }
                    .filter { it.receivedAt > s.receivedAt }
                val followed = later.any { l -> l.from.any { (it.email.lowercase() in own) == mine } }
                val who = if (mine) s.to.firstOrNull() else s.from.firstOrNull()
                found.forEach { out += FoundPromise(r, it, mine, who, followed) }
            }
        }
        return out
    }

    /** Keep in touch: people and spaces with a rhythm, whose last mail is older than it. */
    suspend fun keepInTouch(): List<TouchItem> {
        val s = Prefs.current
        val now = nowSecs()
        val out = ArrayList<TouchItem>()
        for (k in s.keepInTouch) {
            val last = lastMail(listOf(k.email))
            if (last == null || now - last.summary.receivedAt > k.days * DAY) out += TouchItem(k.email, k.name, k.days, last, last?.account)
        }
        for (sp in s.spaces.filter { it.cadenceDays > 0 }) {
            val terms = sp.addresses + sp.domains.map { "@$it" }
            val last = lastMail(terms)
            if (last == null || now - last.summary.receivedAt > sp.cadenceDays * DAY) {
                // Who to write to: the space's person in its newest conversation (KeepInTouch `recipient`).
                val people = last?.summary?.let { it.from + it.to }.orEmpty()
                val who = people.firstOrNull { sp.matches(it.email) }
                out += TouchItem(who?.email ?: "", sp.name, sp.cadenceDays, last, last?.account, spaceId = sp.id)
            }
        }
        return out.filter { it.email.isNotEmpty() || it.spaceId != null }
    }

    /** The newest cached mail from or to any of these terms (addresses or "@domain"). */
    suspend fun lastMail(terms: List<String>): Row? {
        if (terms.isEmpty()) return null
        val cond = terms.joinToString(" OR ") { "instr(e.sender, ?) > 0 OR instr(e.recipients, ?) > 0" }
        val args = terms.flatMap { listOf(it.lowercase(), it.lowercase()) }.toTypedArray()
        return Db.rows(
            "SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email e WHERE $cond ORDER BY e.receivedAt DESC LIMIT 1",
            *args,
        ).firstOrNull()
    }

    /** The conversation as the text readers want it (oldest first). */
    suspend fun digestMessages(account: String, threadId: String, own: Set<String>): List<DigestMessage> {
        val list = app.db.mail().threadEmails(account, threadId).map { app.accounts.store.summaryOf(it) }
        val bodies = Db.bodies(account, list.map { it.id })
        return list.sortedBy { it.receivedAt }.map { s ->
            val f = s.from.firstOrNull()
            DigestMessage(
                id = s.id, at = s.receivedAt, fromName = f?.name, fromEmail = f?.email?.lowercase() ?: "",
                people = s.to.map { it.name to it.email.lowercase() },
                mine = s.from.any { it.email.lowercase() in own },
                text = bodies[s.id]?.let(::textOf) ?: s.preview,
            )
        }
    }

    /**
     * Welcome back's meetings (`catch_up`): invitations (someone else planned or moved them)
     * updated since `since`, with their next occurrence in the coming 60 days; at most 12.
     */
    suspend fun changedMeetings(since: Long): List<Meeting> {
        val now = nowSecs()
        val own = Db.ownAddresses()
        val owned = Db.ownAccounts().toSet()
        return app.db.objects().listAll("event").mapNotNull { r ->
            if (r.account !in owned) return@mapNotNull null
            val json = r.data?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: return@mapNotNull null
            if (isTask(json)) return@mapNotNull null
            val updated = (json as? kotlinx.serialization.json.JsonObject)?.get("updated")
                ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                ?.let { runCatching { java.time.Instant.parse(it).epochSecond }.getOrNull() } ?: return@mapNotNull null
            if (updated < since) return@mapNotNull null
            if (dev.tern.beta.calendar.CalendarData.myStatus(json, own) == null) return@mapNotNull null
            runCatching { occurrences(json, now, now + 60 * DAY) }.getOrDefault(emptyList())
                .firstOrNull { it.status != "cancelled" }?.let { Meeting(r.account, it) }
        }.sortedBy { it.occ.startUtc }.take(12)
    }

    /** Welcome back (`catch_up`): newest inbox email per conversation since `since`, sorted. */
    suspend fun catchUp(since: Long): List<Pair<Row, Verdict>> {
        val own = Db.ownAddresses()
        return Db.inboxRows("e.receivedAt >= ?", 600, since).mapNotNull { r ->
            val v = classify(digestMessages(r.account, r.summary.threadId, own), own, since, r.summary.category.key) ?: return@mapNotNull null
            r to v
        }
    }
}
