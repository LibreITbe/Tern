package dev.tern.beta.calendar

import dev.tern.beta.TernApp
import dev.tern.beta.store.ObjectRow
import dev.tern.beta.store.SettingRow
import dev.tern.core.calendar.*
import dev.tern.core.contact.Contact
import dev.tern.core.contact.contactFromCard
import dev.tern.core.contact.parseBirthday
import dev.tern.core.jmap.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** A calendar of an account. */
data class CalInfo(val account: String, val cal: Calendar, val accountColor: String?) {
    val key get() = "$account|${cal.id}"
    val color: String get() = cal.color?.takeIf { it.startsWith("#") } ?: accountColor?.takeIf { it.startsWith("#") } ?: "#4f46e5"
}

/** A cached event (server JSON). */
data class EventRef(val account: String, val json: JsonObject) {
    val id get() = json.s("id") ?: ""
    val calendarId get() = json.o("calendarIds")?.entries?.firstOrNull { it.value.bool() == true }?.key ?: ""
}

data class BirthdayPerson(val account: String, val contactId: String, val name: String, val year: Int?, val month: Int, val day: Int)

enum class OccKind { EVENT, BIRTHDAY, DUE }

/** One thing shown in the calendar (an event's instance, a birthday, a task's due day). */
data class Occ(
    val account: String,
    val calendarId: String,
    val o: Occurrence,
    val kind: OccKind = OccKind.EVENT,
    /** My answer when I'm invited (not the organizer); null for my own events. */
    val myStatus: ParticipationStatus? = null,
    val color: String,
    val age: Int? = null,
    /** Due rows from mail (promises, follow-ups, bills, renewals): clicking opens it. */
    val mail: DueMail? = null,
) {
    val key get() = "$account|$calendarId|${o.eventId}|${o.recurrenceId ?: ""}"
}

/** Everything the calendar screens read, from the cache. */
data class CalSnapshot(
    val calendars: List<CalInfo> = emptyList(),
    val events: List<EventRef> = emptyList(),
    val birthdays: List<BirthdayPerson> = emptyList(),
    /** Own addresses per account (identities + login), lower case. */
    val own: Map<String, Set<String>> = emptyMap(),
    val hidden: Set<String> = emptySet(),
    val accountNames: Map<String, String> = emptyMap(),
    val loaded: Boolean = false,
) {
    fun calendar(account: String, id: String) = calendars.firstOrNull { it.account == account && it.cal.id == id }
    fun event(account: String, id: String) = events.firstOrNull { it.account == account && it.id == id }
    val several get() = calendars.map { it.account }.distinct().size > 1
    val tasks get() = events.filter { isTask(it.json) }
}

const val BIRTHDAYS = "tern:birthdays"
const val DUE = "tern:due"
const val BIRTHDAY_COLOR = "#db2777"
const val DUE_COLOR = "#d97706"

/** Stalwart's default "Stalwart Calendar (address)" reads as just "Calendar". */
fun calName(c: CalInfo?): String =
    if (c == null) dev.tern.beta.ui.tr("Calendar")
    else if (c.cal.isDefault && c.cal.name.startsWith("Stalwart")) dev.tern.beta.ui.tr("Calendar") else c.cal.name

object CalendarData {
    private val app get() = TernApp.instance
    private val db get() = app.db
    private const val HIDDEN_KEY = "calendar_hidden"
    private val listOfStrings = ListSerializer(String.serializer())

    private fun parse(s: String?): JsonObject? = s?.let { runCatching { TernJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    val snapshot: StateFlow<CalSnapshot> by lazy {
        val objs = db.objects()
        val base = combine(
            objs.watchAll("calendar"), objs.watchAll("event"), objs.watchAll("contact"),
            db.accounts().all(), db.mail().allIdentities(),
        ) { cals, events, contacts, accounts, identities ->
            val colors = accounts.associate { it.key to it.color }
            val own = accounts.associate { a ->
                a.key to (identities.filter { it.account == a.key }.mapNotNull { parse(it.data)?.s("email")?.lowercase() } +
                    a.username.lowercase()).toSet()
            }
            CalSnapshot(
                calendars = cals.mapNotNull { r -> parse(r.data)?.let { CalInfo(r.account, calendarFromJson(it), colors[r.account]) } }
                    .sortedWith(compareBy({ accounts.indexOfFirst { a -> a.key == it.account } }, { it.cal.sortOrder }, { !it.cal.isDefault }, { it.cal.name.lowercase() })),
                events = events.mapNotNull { r -> parse(r.data)?.let { EventRef(r.account, it) } },
                birthdays = contacts.mapNotNull { r -> birthdayOf(r) },
                own = own,
                accountNames = accounts.associate { it.key to it.displayName.ifBlank { it.username } },
                loaded = true,
            )
        }.flowOn(Dispatchers.Default)
        val hidden = db.settings().watch(HIDDEN_KEY).map { s ->
            s?.let { runCatching { TernJson.decodeFromString(listOfStrings, it).toSet() }.getOrNull() } ?: emptySet()
        }
        combine(base, hidden) { b, h -> b.copy(hidden = h) }
            .stateIn(app.scope, SharingStarted.WhileSubscribed(10_000), CalSnapshot())
    }

    private fun birthdayOf(r: ObjectRow): BirthdayPerson? {
        val c: Contact = r.pending?.let { runCatching { TernJson.decodeFromString(Contact.serializer(), it) }.getOrNull() }
            ?: parse(r.data)?.let { runCatching { contactFromCard(it) }.getOrNull() } ?: return null
        if (c.isGroup || c.birthday.isBlank()) return null
        val b = parseBirthday(c.birthday) ?: return null
        val name = c.displayName.ifBlank { listOf(c.given, c.surname).filter { it.isNotBlank() }.joinToString(" ") }
        return BirthdayPerson(r.account, r.id, name.ifBlank { "?" }, b.year, b.month, b.day)
    }

    suspend fun setHidden(key: String, hide: Boolean) {
        val cur = db.settings().get(HIDDEN_KEY)?.let { runCatching { TernJson.decodeFromString(listOfStrings, it).toSet() }.getOrNull() } ?: emptySet()
        val next = if (hide) cur + key else cur - key
        db.settings().put(SettingRow(HIDDEN_KEY, TernJson.encodeToString(listOfStrings, next.toList())))
    }

    /** My status in an event I'm invited to (not as organizer). */
    fun myStatus(json: JsonElement?, own: Set<String>): ParticipationStatus? {
        val e = eventFromJson(json)
        if (e.participants.isEmpty()) return null
        if (e.organizer != null && e.organizer!!.lowercase() in own) return null
        return e.participants.firstOrNull { it.email.lowercase() in own && it.role != Role.OWNER }?.status
    }

    /** What's shown in [from, to) (unix seconds), visible calendars only. */
    fun occurrencesIn(s: CalSnapshot, from: Long, to: Long, due: List<DueItem> = emptyList()): List<Occ> {
        val out = mutableListOf<Occ>()
        for (e in s.events) {
            if (isTask(e.json)) continue
            val cal = s.calendar(e.account, e.calendarId)
            if (cal != null && cal.key in s.hidden) continue
            val status = myStatus(e.json, s.own[e.account].orEmpty())
            val color = cal?.color ?: "#4f46e5"
            for (o in runCatching { occurrences(e.json, from, to) }.getOrDefault(emptyList())) {
                out += Occ(e.account, e.calendarId, o, OccKind.EVENT, status, color)
            }
        }
        if (BIRTHDAYS !in s.hidden) {
            for (p in s.birthdays.distinctBy { "${it.name}|${it.month}|${it.day}" }) {
                for (d in birthdayDays(p.year, p.month, p.day, from, to)) {
                    out += Occ(
                        p.account, BIRTHDAYS,
                        Occurrence(p.contactId, null, d.start, d.end, true, d.date.toString(), d.date.plusDays(1).toString(),
                            if ((d.age ?: 0) > 0) dev.tern.beta.ui.tr("{name} turns {age}", "name" to p.name, "age" to d.age)
                            else dev.tern.beta.ui.tr("{name}'s birthday", "name" to p.name),
                            "", "confirmed", true),
                        OccKind.BIRTHDAY, null, BIRTHDAY_COLOR, d.age,
                    )
                }
            }
        }
        if (DUE !in s.hidden) {
            val zone = ZoneId.systemDefault()
            for (e in s.tasks) {
                val t = taskFromJson(e.json)
                if (t.done || t.due == null) continue
                val day = runCatching { LocalDate.parse(t.due!!.take(10)) }.getOrNull() ?: continue
                val start = day.atStartOfDay(zone).toEpochSecond()
                val end = day.plusDays(1).atStartOfDay(zone).toEpochSecond()
                if (end <= from || start >= to) continue
                out += Occ(
                    e.account, DUE,
                    Occurrence(t.id, null, start, end, true, day.toString(), day.plusDays(1).toString(),
                        dev.tern.beta.ui.tr("Task: {title}", "title" to if (t.title.length > 70) t.title.take(68).trimEnd() + "…" else t.title),
                        "", "confirmed", false),
                    OccKind.DUE, null, DUE_COLOR,
                )
            }
            for (d in due) {
                val start = d.date.atStartOfDay(zone).toEpochSecond()
                val end = d.date.plusDays(1).atStartOfDay(zone).toEpochSecond()
                if (end <= from || start >= to) continue
                out += Occ(
                    d.account, DUE,
                    Occurrence(d.key, null, start, end, true, d.date.toString(), d.date.plusDays(1).toString(), d.title, "", "confirmed", false),
                    OccKind.DUE, null, DUE_COLOR, mail = d.mail,
                )
            }
        }
        return out.sortedWith(compareBy({ !it.o.allDay }, { it.o.startUtc }, { it.o.title }))
    }

    // --- writing (online, like the desktop; the cache gets the result at once) ---

    fun client(account: String): JmapClient =
        app.accounts.engine(account)?.client ?: throw JmapException.Network("the account isn't connected")

    private fun row(account: String, json: JsonObject, kind: String = "event") = ObjectRow(
        account = account, kind = kind, id = json.s("id") ?: "", data = json.toString(),
        sortKey = if (kind == "event") (json.s("start") ?: json.s("due") ?: "") else (json.s("name") ?: ""),
        search = listOfNotNull(json.s("title"), json.s("description"), json.s("name")).joinToString(" ").lowercase(),
    )

    suspend fun putEvents(account: String, list: List<JsonObject>) {
        if (list.isNotEmpty()) db.objects().put(list.map { row(account, it) })
    }

    private suspend fun refetch(account: String, ids: List<String>) {
        val got = client(account).getEvents(ids.filter { it.isNotEmpty() })
        putEvents(account, got)
        val missing = ids - got.mapNotNull { it.s("id") }.toSet()
        if (missing.isNotEmpty()) db.objects().delete(account, "event", missing)
    }

    private suspend fun cachedEvents(account: String): List<EventRef> =
        db.objects().list(account, "event").filter { !it.deleted }.mapNotNull { r -> parse(r.data)?.let { EventRef(account, it) } }

    fun ownEmail(account: String): String? {
        val s = snapshot.value
        return s.own[account]?.firstOrNull { it.contains('@') }
    }

    private suspend fun ownAddresses(account: String): Set<String> {
        val ids = db.mail().identities(account).mapNotNull { parse(it.data)?.s("email")?.lowercase() }
        val user = db.accounts().get(account)?.username?.lowercase()
        return (ids + listOfNotNull(user)).toSet()
    }

    private suspend fun identityEmail(account: String): String? =
        db.mail().identities(account).mapNotNull { parse(it.data)?.s("email") }.firstOrNull()
            ?: db.accounts().get(account)?.username?.takeIf { it.contains('@') }

    /** Create an event; returns its id. */
    suspend fun createEvent(account: String, calendarId: String, e: Event, notify: Boolean): String {
        val card = cardForNewEvent(e, calendarId, identityEmail(account))
        val c = client(account)
        val id = c.createEvent(card, notify && e.participants.any { it.role != Role.OWNER })
        refetch(account, listOf(id))
        app.accounts.wake(account)
        return id
    }

    /** The JSON of one instance of a repeating event (its override applied). */
    fun instanceJson(base: JsonObject, recurrenceId: String): JsonObject {
        var v = JsonObject(base + ("start" to JsonPrimitive(recurrenceId)))
        base.o("recurrenceOverrides")?.o(recurrenceId)?.forEach { (path, value) -> v = setPath(v, path.split('/'), value) as JsonObject }
        return JsonObject(v - setOf("recurrenceOverrides", "recurrenceRules", "recurrenceRule", "excludedRecurrenceRules"))
    }

    private fun setPath(node: JsonElement, parts: List<String>, value: JsonElement): JsonElement {
        val obj = node as? JsonObject ?: JsonObject(emptyMap())
        val key = parts[0].replace("~1", "/").replace("~0", "~")
        if (parts.size == 1) return if (value is JsonNull) JsonObject(obj - key) else JsonObject(obj + (key to value))
        return JsonObject(obj + (key to setPath(obj[key] ?: JsonNull, parts.drop(1), value)))
    }

    /** Save changes to an event: the whole series, or only one instance (`recurrenceId`). */
    suspend fun updateEvent(account: String, base: JsonObject, edited: Event, recurrenceId: String?, notify: Boolean) {
        val id = base.s("id") ?: return
        val scheduling = notify && (eventFromJson(base).participants.isNotEmpty() || edited.participants.isNotEmpty())
        val patch: JsonObject = if (recurrenceId == null) {
            eventPatch(base, edited)
        } else {
            val inst = instanceJson(base, recurrenceId)
            val change = eventPatch(inst, edited).filterKeys { k ->
                !k.startsWith("recurrence") && k != "calendarIds"
            }
            val existing = base.o("recurrenceOverrides")
            val merged = JsonObject((existing?.o(recurrenceId) ?: JsonObject(emptyMap())) + change)
            if (existing != null) JsonObject(mapOf("recurrenceOverrides/$recurrenceId" to merged))
            else JsonObject(mapOf("recurrenceOverrides" to JsonObject(mapOf(recurrenceId to merged))))
        }
        if (patch.isEmpty()) return
        val withReply = if (recurrenceId == null && base["replyTo"] == null && edited.participants.any { it.role != Role.OWNER }) {
            identityEmail(account)?.let { me -> JsonObject(patch + ("replyTo" to JsonObject(mapOf("imip" to JsonPrimitive("mailto:$me"))))) } ?: patch
        } else patch
        client(account).updateEvent(id, withReply, scheduling)
        refetch(account, listOf(id))
        app.accounts.wake(account)
    }

    /** Delete an event, or only one instance of a repeating one. */
    suspend fun deleteEvent(account: String, base: JsonObject, recurrenceId: String?, notify: Boolean) {
        val id = base.s("id") ?: return
        val scheduling = notify && eventFromJson(base).participants.isNotEmpty()
        val c = client(account)
        if (recurrenceId == null) {
            c.destroyEvent(id, scheduling)
            db.objects().delete(account, "event", listOf(id))
        } else {
            val excluded = JsonObject(mapOf("excluded" to JsonPrimitive(true)))
            val patch = if (base.o("recurrenceOverrides") != null) JsonObject(mapOf("recurrenceOverrides/$recurrenceId" to excluded))
            else JsonObject(mapOf("recurrenceOverrides" to JsonObject(mapOf(recurrenceId to excluded))))
            c.updateEvent(id, patch, scheduling)
            refetch(account, listOf(id))
        }
        app.accounts.wake(account)
    }

    // --- invitations ---

    /** An invitation (a mail's .ics) as the server read it. */
    data class Invitation(
        /** iTIP method: "request", "reply", "cancel", … */
        val method: String?,
        val event: Event,
        val json: JsonObject,
        /** The first instance (times as unix seconds). */
        val first: Occurrence?,
        /** The same event in my calendar (Stalwart puts invitations there), if cached. */
        val existingId: String?,
        val myStatus: ParticipationStatus?,
        val meeting: MeetingLink?,
    )

    /** Reads a mail's calendar attachment (`blobId` in the mail account) with `CalendarEvent/parse`. */
    suspend fun parseInvitation(account: String, blobId: String): Invitation? {
        val c = client(account)
        val parsed = c.parseEvents(blobId, c.accountId).firstOrNull() ?: return null
        val ev = eventFromJson(parsed)
        val own = ownAddresses(account)
        val existing = if (ev.uid.isEmpty()) null else cachedEvents(account).firstOrNull { it.json.s("uid") == ev.uid }
        val now = System.currentTimeMillis() / 1000
        val first = runCatching { occurrences(parsed, now - 366 * 86400L, now + 5 * 366 * 86400L).firstOrNull() }.getOrNull()
        return Invitation(
            method = parsed.s("method"), event = ev, json = parsed, first = first, existingId = existing?.id,
            myStatus = myStatus(existing?.json ?: parsed, own), meeting = meetingLink(parsed),
        )
    }

    /**
     * Answer an invitation: `idOrBlob` is a cached event id, or the blob of a mail's
     * .ics (the event Stalwart put in my calendar is found by its UID). Tells the organizer.
     */
    suspend fun rsvp(account: String, idOrBlob: String, status: ParticipationStatus) {
        val c = client(account)
        var json: JsonObject? = db.objects().get(account, "event", idOrBlob)?.data?.let(::parse)
        if (json == null) {
            val uid = c.parseEvents(idOrBlob, c.accountId).firstOrNull()?.s("uid") ?: throw JmapException.Rejected("notFound", "the invitation couldn't be read")
            json = cachedEvents(account).firstOrNull { it.json.s("uid") == uid }?.json
                ?: c.eventsByUid(listOf(uid)).firstOrNull()
                ?: throw JmapException.Rejected("notFound", "the event isn't in your calendar yet")
        }
        val patch = rsvpPatch(json, ownAddresses(account).toList(), status)
            ?: throw JmapException.Rejected("notFound", "you aren't invited to this event")
        val id = json.s("id") ?: return
        c.updateEvent(id, patch, true)
        refetch(account, listOf(id))
        app.accounts.wake(account)
    }

    // --- tasks ---

    suspend fun saveTask(account: String, t: Task) {
        val c = client(account)
        if (t.id.isEmpty()) {
            val id = c.createEvent(cardForNewTask(t, t.calendarId), false)
            refetch(account, listOf(id))
        } else {
            val server = db.objects().get(account, "event", t.id)?.data?.let(::parse)
            val patch = taskPatch(server, t)
            if (patch.isNotEmpty()) c.updateEvent(t.id, patch, false)
            refetch(account, listOf(t.id))
        }
        app.accounts.wake(account)
    }

    suspend fun deleteTask(account: String, id: String) {
        client(account).destroyEvent(id, false)
        db.objects().delete(account, "event", listOf(id))
        app.accounts.wake(account)
    }

    // --- calendars, import / export, subscriptions ---

    suspend fun putCalendars(account: String, list: List<JsonObject>) {
        val old = db.objects().list(account, "calendar").map { it.id }.toSet()
        val ids = list.mapNotNull { it.s("id") }.toSet()
        if ((old - ids).isNotEmpty()) db.objects().delete(account, "calendar", (old - ids).toList())
        if (list.isNotEmpty()) db.objects().put(list.map { row(account, it, "calendar") })
    }

    private suspend fun refreshCalendars(account: String) {
        putCalendars(account, client(account).calendarList().first)
    }

    suspend fun importIcs(account: String, calendarId: String, bytes: ByteArray): ImportSummary {
        val c = client(account)
        val parsed = c.parseIcs(bytes).map { normalizeParsed(it) }
        val existing = cachedEvents(account).map { it.json }
        val plan = planImport(existing, parsed, calendarId, PlanMode.IMPORT)
        val b = c.applyEvents(plan.create, plan.update, plan.destroy)
        var updated = b.updated
        var unchanged = plan.unchanged
        val errors = b.errors.toMutableList()
        if (b.uidTaken.isNotEmpty()) {
            val taken = b.uidTaken.mapNotNull { plan.create.getOrNull(it) }
            val found = c.eventsByUid(taken.mapNotNull { it.s("uid") })
            val again = planImport(found, taken, calendarId, PlanMode.IMPORT)
            val b2 = c.applyEvents(emptyList(), again.update, emptyList())
            updated += b2.updated
            unchanged += again.unchanged
            errors += b2.errors
        }
        app.accounts.wake(account)
        return ImportSummary(b.created, updated, unchanged, b.destroyed, plan.skipped, errors.size, errors.take(5))
    }

    fun exportIcs(name: String, events: List<JsonObject>): String = exportCalendar(name, events, System.currentTimeMillis() / 1000)

    private fun feedKey(account: String, calendarId: String) = "feed:$account|$calendarId"

    suspend fun subscribe(account: String, input: String, name: String): ImportSummary {
        val url = feedUrl(input).getOrElse { throw JmapException.Rejected("refused", it.message) }
        val bytes = fetchFeed(url)
        val title = name.trim().ifEmpty { calendarName(bytes) ?: runCatching { java.net.URI(url).host }.getOrNull() ?: url }
        val id = client(account).createCalendar(title, null, feedDescription(url))
        refreshCalendars(account)
        return refreshFeed(account, id, url, bytes)
    }

    /** Re-reads a subscribed calendar: the calendar becomes the feed. */
    suspend fun refreshFeed(account: String, calendarId: String, url: String, prefetched: ByteArray? = null): ImportSummary {
        val key = feedKey(account, calendarId)
        try {
            val c = client(account)
            val bytes = prefetched ?: fetchFeed(url)
            val parsed = c.parseIcs(bytes).map { normalizeParsed(it) }
            val existing = db.objects().list(account, "event").mapNotNull { parse(it.data) }
            val plan = planImport(existing, parsed, calendarId, PlanMode.FEED)
            val b = c.applyEvents(plan.create, plan.update, plan.destroy)
            db.settings().put(SettingRow(key, "${System.currentTimeMillis()}|ok"))
            app.accounts.wake(account)
            return ImportSummary(b.created, b.updated, plan.unchanged, b.destroyed, plan.skipped + b.uidTaken.size, b.errors.size, b.errors.take(5))
        } catch (e: Exception) {
            db.settings().put(SettingRow(key, "${System.currentTimeMillis()}|fail"))
            throw e
        }
    }

    /** Feeds due for a refresh (every 12 h; failures again after 1 h). */
    suspend fun dueFeeds(account: String): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        return db.objects().list(account, "calendar").mapNotNull { r ->
            val cal = parse(r.data)?.let(::calendarFromJson) ?: return@mapNotNull null
            val url = cal.subscription ?: return@mapNotNull null
            val last = db.settings().get(feedKey(account, cal.id))
            val at = last?.substringBefore('|')?.toLongOrNull() ?: 0
            val wait = if (last?.endsWith("fail") == true) 3_600_000L else 12 * 3_600_000L
            if (now - at >= wait) cal.id to url else null
        }
    }

    suspend fun unsubscribe(account: String, calendarId: String) {
        client(account).destroyCalendar(calendarId)
        db.objects().delete(account, "calendar", listOf(calendarId))
        val gone = db.objects().list(account, "event").filter { r -> parse(r.data)?.o("calendarIds")?.containsKey(calendarId) == true }
        if (gone.isNotEmpty()) db.objects().delete(account, "event", gone.map { it.id })
        db.settings().delete(feedKey(account, calendarId))
        app.accounts.wake(account)
    }

    suspend fun createCalendar(account: String, name: String, color: String?) {
        client(account).createCalendar(name, color, null)
        refreshCalendars(account)
    }

    fun instant(t: Long): Instant = Instant.ofEpochSecond(t)
}
