package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of `tern_calendar::model`: Tern's view of calendars and events, and the JSON
// going to the server.

@Serializable
data class Calendar(
    val id: String,
    val name: String,
    val color: String? = null,
    val isDefault: Boolean = false,
    val sortOrder: Int = 0,
    val mayWrite: Boolean = true,
    val isVisible: Boolean = true,
    /** A subscribed feed's URL (read-only in Tern: the feed rewrites it). */
    val subscription: String? = null,
)

fun calendarFromJson(v: JsonElement?): Calendar {
    val subscription = subscriptionUrl(v["description"].str())
    return Calendar(
        id = v["id"].str() ?: "",
        name = v["name"].str() ?: "Calendar",
        color = v["color"].str(),
        isDefault = v["isDefault"].asBool() ?: false,
        sortOrder = (v["sortOrder"].u64() ?: 0).toInt(),
        mayWrite = (v["myRights"]["mayWriteAll"].asBool() ?: true) && subscription == null,
        isVisible = v["isVisible"].asBool() ?: true,
        subscription = subscription,
    )
}

@Serializable
enum class Role {
    /** The organizer. */
    @SerialName("owner") OWNER,
    @SerialName("required") REQUIRED,
    @SerialName("optional") OPTIONAL,
}

@Serializable
enum class ParticipationStatus(val wire: String) {
    @SerialName("needs-action") NEEDS_ACTION("needs-action"),
    @SerialName("accepted") ACCEPTED("accepted"),
    @SerialName("declined") DECLINED("declined"),
    @SerialName("tentative") TENTATIVE("tentative"),
    @SerialName("delegated") DELEGATED("delegated");

    companion object {
        fun parse(s: String?): ParticipationStatus = entries.firstOrNull { it.wire == s } ?: NEEDS_ACTION
    }
}

@Serializable
data class Participant(
    /** Key in the event's map (null for a new one). */
    val key: String? = null,
    val name: String,
    val email: String,
    val role: Role = Role.REQUIRED,
    val status: ParticipationStatus = ParticipationStatus.NEEDS_ACTION,
)

@Serializable
data class Alert(
    val key: String? = null,
    /** Before the start (negative: after). */
    val minutesBefore: Long,
)

/** A repeat rule Tern can edit. Rules it can't edit are kept as they are (`Event.recurrenceCustom`). */
@Serializable
data class Recurrence(
    /** "daily", "weekly", "monthly" or "yearly". */
    val frequency: String,
    val interval: Int = 1,
    val count: Int? = null,
    /** Last day (YYYY-MM-DD, in the event's time zone). */
    val until: String? = null,
    /** Weekdays ("mo", "tu", …) for weekly rules. */
    val byDay: List<String> = emptyList(),
)

@Serializable
data class Event(
    /** Server id ("" for a new event). */
    val id: String = "",
    val uid: String = "",
    val calendarIds: List<String> = emptyList(),
    val title: String = "",
    val description: String = "",
    val location: String = "",
    /** The video call's link (the first web `virtualLocations` entry; "" = none). */
    val videoCall: String = "",
    /** Local start "YYYY-MM-DDTHH:MM:SS" in `timeZone` (null: floating). */
    val start: String = "",
    val timeZone: String? = null,
    /** An all-day event (dates, no times). */
    val allDay: Boolean = false,
    val durationSecs: Long = 0,
    val recurrence: Recurrence? = null,
    /** Repeats by rules Tern can't edit (they're kept). */
    val recurrenceCustom: Boolean = false,
    /** Some instances were moved, changed or removed. */
    val hasOverrides: Boolean = false,
    val alerts: List<Alert> = emptyList(),
    val useDefaultAlerts: Boolean = false,
    val participants: List<Participant> = emptyList(),
    /** The organizer's address (from `organizerCalendarAddress`, without "mailto:"). */
    val organizer: String? = null,
    /** "confirmed", "tentative" or "cancelled". */
    val status: String = "",
    /** Shows as busy (vs free) for availability. */
    val busy: Boolean = false,
)

/** An event's recurrence rules: `recurrenceRules` (RFC 8984), or the single
 * `recurrenceRule` Stalwart (v1.2) stores for events that came from iCalendar
 * (CalDAV clients, `CalendarEvent/parse`). */
internal fun recurrenceRules(v: JsonElement?): List<JsonElement> {
    val list = v["recurrenceRules"].asArr()
    return when {
        list != null && list.isNotEmpty() -> list.toList()
        v["recurrenceRule"] is JsonObject -> listOf(v["recurrenceRule"]!!)
        else -> emptyList()
    }
}

private fun mailto(addr: String): String {
    val a = addr.trim()
    return if (a.lowercase().startsWith("mailto:")) a else "mailto:$a"
}

private fun stripMailto(s: String): String = when {
    s.startsWith("mailto:") -> s.removePrefix("mailto:")
    s.startsWith("MAILTO:") -> s.removePrefix("MAILTO:")
    else -> s
}

internal fun participantEmail(p: JsonElement?): String? =
    p["calendarAddress"].str()?.let(::stripMailto)
        ?: p["sendTo"]["imip"].str()?.let(::stripMailto)
        ?: p["email"].str()

private val SIMPLE_RULE_KEYS = setOf(
    "@type", "frequency", "interval", "count", "until", "byDay", "rscale", "skip", "firstDayOfWeek",
)

private fun recurrenceFrom(event: JsonElement?): Pair<Recurrence?, Boolean> {
    val list = recurrenceRules(event)
    if (list.isEmpty()) return null to false
    val r = list[0]
    val byDay = r["byDay"]
    val editable = list.size == 1 &&
        (r as? JsonObject)?.keys?.all { it in SIMPLE_RULE_KEYS } == true &&
        (byDay.asArr()?.all { it["nthOfPeriod"].isNull() } ?: true) &&
        (byDay.isNull() || r["frequency"].isStr("weekly"))
    val rec = Recurrence(
        frequency = r["frequency"].str() ?: "daily",
        interval = (r["interval"].u64() ?: 1).toInt(),
        count = r["count"].u64()?.toInt(),
        until = r["until"].str()?.let { if (it.length >= 10) it.substring(0, 10) else null },
        byDay = byDay.asArr()?.mapNotNull { it["day"].str() } ?: emptyList(),
    )
    return rec to !editable
}

/** Tern's view of a server event. */
fun eventFromJson(v: JsonElement?): Event {
    val (recurrence, recurrenceCustom) = recurrenceFrom(v)
    val alerts = (v["alerts"].asObj()?.sortedEntries()?.mapNotNull { (k, a) ->
        val trigger = a["trigger"]
        if (!trigger["@type"].isStr("OffsetTrigger") && trigger["offset"].isNull()) return@mapNotNull null
        if (trigger["relativeTo"].isStr("end")) return@mapNotNull null
        val secs = trigger["offset"].str()?.let(::parseDuration) ?: return@mapNotNull null
        Alert(key = k, minutesBefore = -secs / 60)
    } ?: emptyList()).sortedBy { -it.minutesBefore }
    val participants = (v["participants"].asObj()?.sortedEntries()?.mapNotNull { (k, p) ->
        val roles = p["roles"]
        val role = when {
            roles["owner"].isTrue() || roles["chair"].isTrue() -> Role.OWNER
            roles["optional"].isTrue() -> Role.OPTIONAL
            else -> Role.REQUIRED
        }
        Participant(
            key = k,
            name = p["name"].str() ?: "",
            email = participantEmail(p) ?: return@mapNotNull null,
            role = role,
            status = ParticipationStatus.parse(p["participationStatus"].str() ?: ""),
        )
    } ?: emptyList()).sortedWith(compareBy<Participant>({ it.role != Role.OWNER }, { it.email }))
    val organizer = v["organizerCalendarAddress"].str()?.let(::stripMailto)
        ?: participants.firstOrNull { it.role == Role.OWNER }?.email
    return Event(
        id = v["id"].str() ?: "",
        uid = v["uid"].str() ?: "",
        calendarIds = v["calendarIds"].asObj()?.sortedEntries()?.filter { it.second.isTrue() }?.map { it.first }
            ?: emptyList(),
        title = v["title"].str() ?: "",
        description = v["description"].str() ?: "",
        location = firstLocationName(v) ?: "",
        videoCall = virtualLocation(v)?.second ?: "",
        start = v["start"].str() ?: "",
        timeZone = v["timeZone"].str(),
        allDay = v["showWithoutTime"].asBool() ?: false,
        durationSecs = v["duration"].str()?.let(::parseDuration) ?: 0,
        recurrence = recurrence,
        recurrenceCustom = recurrenceCustom,
        hasOverrides = v["recurrenceOverrides"].asObj()?.isNotEmpty() ?: false,
        alerts = alerts,
        useDefaultAlerts = v["useDefaultAlerts"].asBool() ?: false,
        participants = participants,
        organizer = organizer,
        status = v["status"].str() ?: "confirmed",
        busy = v["freeBusyStatus"].str() != "free",
    )
}

/** The first location's name (by key), as `m.values().find_map(|l| l["name"].as_str())`. */
internal fun firstLocationName(v: JsonElement?): String? =
    v["locations"].asObj()?.sortedValues()?.firstNotNullOfOrNull { it["name"].str() }

private fun ruleJson(r: Recurrence, timeZoneEnd: String): JsonObject {
    val m = LinkedHashMap<String, JsonElement>()
    m["@type"] = JsonPrimitive("RecurrenceRule")
    m["frequency"] = JsonPrimitive(r.frequency)
    if (r.interval > 1) m["interval"] = JsonPrimitive(r.interval)
    if (r.count != null) {
        m["count"] = JsonPrimitive(r.count)
    } else if (r.until != null) {
        // The whole last day.
        m["until"] = JsonPrimitive("${r.until}$timeZoneEnd")
    }
    if (r.frequency == "weekly" && r.byDay.isNotEmpty()) {
        m["byDay"] = JsonArray(r.byDay.map { JsonObject(mapOf("@type" to JsonPrimitive("NDay"), "day" to JsonPrimitive(it))) })
    }
    return JsonObject(m)
}

private fun alertsJson(alerts: List<Alert>): JsonObject {
    val map = LinkedHashMap<String, JsonElement>()
    alerts.forEachIndexed { i, a ->
        val key = a.key ?: "a${i + 1}"
        map[key] = JsonObject(
            mapOf(
                "@type" to JsonPrimitive("Alert"),
                "action" to JsonPrimitive("display"),
                "trigger" to JsonObject(
                    mapOf(
                        "@type" to JsonPrimitive("OffsetTrigger"),
                        "offset" to JsonPrimitive(formatDuration(-a.minutesBefore * 60)),
                    ),
                ),
            ),
        )
    }
    return JsonObject(map)
}

private fun participantsJson(original: JsonElement?, list: List<Participant>): JsonObject {
    val map = LinkedHashMap<String, JsonElement>()
    var n = 1
    for (p in list) {
        val base = p.key?.let { original[it].asObj() }
        val key = if (p.key != null && base != null) {
            p.key
        } else {
            var k: String
            while (true) {
                k = "p$n"
                n += 1
                if ((original == null || original[k].isNull()) && list.none { it.key == k }) break
            }
            k
        }
        val entry = LinkedHashMap<String, JsonElement>(base ?: emptyMap())
        entry["@type"] = JsonPrimitive("Participant")
        if (p.name.isNotBlank()) entry["name"] = JsonPrimitive(p.name.trim())
        entry["calendarAddress"] = JsonPrimitive(mailto(p.email))
        entry.remove("sendTo")
        entry["roles"] = when (p.role) {
            Role.OWNER -> JsonObject(mapOf("owner" to JsonPrimitive(true), "attendee" to JsonPrimitive(true)))
            Role.REQUIRED -> JsonObject(mapOf("attendee" to JsonPrimitive(true)))
            Role.OPTIONAL -> JsonObject(mapOf("attendee" to JsonPrimitive(true), "optional" to JsonPrimitive(true)))
        }
        entry["participationStatus"] = JsonPrimitive(p.status.wire)
        if (p.role != Role.OWNER && p.status == ParticipationStatus.NEEDS_ACTION) {
            entry["expectReply"] = JsonPrimitive(true)
        }
        map[key] = JsonObject(entry)
    }
    return JsonObject(map)
}

/** A JSCalendar virtual location for a video call. */
private fun videoLocation(url: String): JsonObject = JsonObject(
    mapOf(
        "@type" to JsonPrimitive("VirtualLocation"),
        "name" to JsonPrimitive("Video call"),
        "uri" to JsonPrimitive(url),
        "features" to JsonObject(
            mapOf(
                "video" to JsonPrimitive(true),
                "audio" to JsonPrimitive(true),
                "screen" to JsonPrimitive(true),
                "chat" to JsonPrimitive(true),
            ),
        ),
    ),
)

private fun isBlankRust(s: String) = s.trim().isEmpty()

/**
 * The JSON for a new event in `calendar`. With attendees, `ownEmail` becomes the
 * organizer (replies go there).
 */
fun cardForNewEvent(e: Event, calendar: String, ownEmail: String?): JsonObject {
    val o = LinkedHashMap<String, JsonElement>()
    o["@type"] = JsonPrimitive("Event")
    o["calendarIds"] = JsonObject(mapOf(calendar to JsonPrimitive(true)))
    o["title"] = JsonPrimitive(e.title.trim())
    o["start"] = JsonPrimitive(e.start)
    o["duration"] = JsonPrimitive(formatDuration(maxOf(e.durationSecs, 0)))
    o["showWithoutTime"] = JsonPrimitive(e.allDay)
    o["freeBusyStatus"] = JsonPrimitive(if (e.busy) "busy" else "free")
    if (e.timeZone != null && !e.allDay) o["timeZone"] = JsonPrimitive(e.timeZone)
    if (!isBlankRust(e.description)) o["description"] = JsonPrimitive(e.description.trim())
    if (!isBlankRust(e.location)) {
        o["locations"] = JsonObject(
            mapOf("l1" to JsonObject(mapOf("@type" to JsonPrimitive("Location"), "name" to JsonPrimitive(e.location.trim())))),
        )
    }
    safeLink(e.videoCall)?.let { o["virtualLocations"] = JsonObject(mapOf("v1" to videoLocation(it))) }
    e.recurrence?.let { o["recurrenceRules"] = JsonArray(listOf(ruleJson(it, if (e.allDay) "T00:00:00" else "T23:59:59"))) }
    if (e.alerts.isNotEmpty()) o["alerts"] = alertsJson(e.alerts)
    val attendees = e.participants.filter { it.role != Role.OWNER }
    if (attendees.isNotEmpty() && ownEmail != null) {
        val all = listOf(Participant(null, "", ownEmail, Role.OWNER, ParticipationStatus.ACCEPTED)) + attendees
        o["participants"] = participantsJson(null, all)
        o["replyTo"] = JsonObject(mapOf("imip" to JsonPrimitive(mailto(ownEmail))))
    }
    return JsonObject(o)
}

/** The patch turning `server` into `edited` (Tern's fields, only what changed). */
fun eventPatch(server: JsonElement?, edited: Event): JsonObject {
    val before = eventFromJson(server)
    val e = edited
    val p = LinkedHashMap<String, JsonElement>()
    if (e.title.trim() != before.title) p["title"] = JsonPrimitive(e.title.trim())
    if (e.description.trim() != before.description.trim()) p["description"] = JsonPrimitive(e.description.trim())
    if (e.location.trim() != before.location) {
        val key = server["locations"].asObj()?.firstKey() ?: "l1"
        p["locations"] = if (isBlankRust(e.location)) {
            JsonNull
        } else {
            JsonObject(mapOf(key to JsonObject(mapOf("@type" to JsonPrimitive("Location"), "name" to JsonPrimitive(e.location.trim())))))
        }
    }
    val call = safeLink(e.videoCall) ?: ""
    if (call != before.videoCall) {
        val existing = virtualLocation(server)
        if (existing != null) {
            // Only that entry: other virtual locations (phone dial-ins…) stay.
            p["virtualLocations/${existing.first}"] = if (call.isEmpty()) JsonNull else videoLocation(call)
        } else if (call.isNotEmpty()) {
            if (server["virtualLocations"] is JsonObject) {
                p["virtualLocations/tern-video"] = videoLocation(call)
            } else {
                p["virtualLocations"] = JsonObject(mapOf("v1" to videoLocation(call)))
            }
        }
    }
    if (e.start != before.start) p["start"] = JsonPrimitive(e.start)
    if (e.allDay != before.allDay) p["showWithoutTime"] = JsonPrimitive(e.allDay)
    val tz = if (e.allDay) null else e.timeZone
    if (tz != before.timeZone) p["timeZone"] = tz?.let { JsonPrimitive(it) } ?: JsonNull
    if (e.durationSecs != before.durationSecs) p["duration"] = JsonPrimitive(formatDuration(maxOf(e.durationSecs, 0)))
    if (!before.recurrenceCustom && e.recurrence != before.recurrence) {
        p["recurrenceRules"] = e.recurrence?.let {
            JsonArray(listOf(ruleJson(it, if (e.allDay) "T00:00:00" else "T23:59:59")))
        } ?: JsonNull
        if (!server["recurrenceRule"].isNull()) {
            // Stalwart's single-rule form (from iCalendar): replaced by the list.
            p["recurrenceRule"] = JsonNull
        }
    }
    if (e.alerts != before.alerts) {
        p["alerts"] = if (e.alerts.isEmpty()) JsonNull else alertsJson(e.alerts)
        p["useDefaultAlerts"] = JsonPrimitive(false)
    }
    if (e.participants != before.participants) {
        p["participants"] = if (e.participants.isEmpty()) JsonNull else participantsJson(server["participants"], e.participants)
    }
    if (e.status != before.status && e.status.isNotEmpty()) p["status"] = JsonPrimitive(e.status)
    if (e.busy != before.busy) p["freeBusyStatus"] = JsonPrimitive(if (e.busy) "busy" else "free")
    if (e.calendarIds != before.calendarIds && e.calendarIds.isNotEmpty()) {
        p["calendarIds"] = JsonObject(e.calendarIds.associateWith { JsonPrimitive(true) })
    }
    return JsonObject(p)
}

/**
 * Answer an invitation: set our participant's status. Null if we aren't invited (no
 * participant with one of `ownAddresses`).
 */
fun rsvpPatch(server: JsonElement?, ownAddresses: List<String>, status: ParticipationStatus): JsonObject? {
    val lower = ownAddresses.map { it.lowercase() }
    val (key, _) = server["participants"].asObj()?.sortedEntries()
        ?.firstOrNull { (_, p) -> participantEmail(p)?.let { it.lowercase() in lower } == true }
        ?: return null
    return JsonObject(mapOf("participants/$key/participationStatus" to JsonPrimitive(status.wire)))
}
