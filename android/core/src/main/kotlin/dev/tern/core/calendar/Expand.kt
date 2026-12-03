package dev.tern.core.calendar

import dev.tern.core.jmap.long
import dev.tern.core.jmap.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Port of `tern_calendar::expand`: the instances of an event in a time window.
// Stalwart (v1.2) doesn't expand recurrences, so Tern does: recurrence rules
// (RRule.kt), overrides (moved/changed/excluded instances, extra dates), and local
// times → UTC with the IANA database (java.time), daylight-saving changes included.

/** At most this many instances per event and window. */
private const val MAX_INSTANCES = 2000

internal val LOCAL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")
internal val COMPACT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")

@Serializable
data class Occurrence(
    val eventId: String,
    /** The instance's original start (local), for recurring events. */
    val recurrenceId: String? = null,
    /** Unix seconds. For all-day events: local midnight of `startDate`. */
    val startUtc: Long,
    val endUtc: Long,
    val allDay: Boolean,
    /** All-day events: first day and the day after the last (YYYY-MM-DD). */
    val startDate: String? = null,
    val endDate: String? = null,
    val title: String,
    val location: String,
    val status: String,
    val recurring: Boolean,
    /** The video call to join, if any ([meetingLink]). */
    val meeting: MeetingLink? = null,
)

/** A zone name chrono-tz knows (IANA names only, case-sensitive). */
internal fun namedZone(name: String?): ZoneId? =
    name?.takeIf { it in ZoneId.getAvailableZoneIds() }?.let { ZoneId.of(it) }

/** Named zone, or the computer's own for floating times and all-day dates. */
internal class Zone(val named: ZoneId?) {
    val id: ZoneId get() = named ?: ZoneId.systemDefault()

    /** Local wall time → unix seconds (DST gaps move forward, overlaps take the first). */
    fun utc(local: LocalDateTime): Long {
        val rules = id.rules
        for (shift in 0L..2L) {
            val candidate = local.plusHours(shift)
            val offsets = rules.getValidOffsets(candidate)
            if (offsets.isNotEmpty()) return offsets.minOf { candidate.toEpochSecond(it) }
        }
        return local.toEpochSecond(ZoneOffset.UTC)
    }

    companion object {
        fun of(v: JsonElement?): Zone {
            if (v["showWithoutTime"].isTrue()) return Zone(null)
            return Zone(namedZone(v["timeZone"].str()))
        }
    }
}

/** "YYYY-MM-DDTHH:MM:SS…" or "YYYY-MM-DD…" → a local date-time. */
internal fun parseLocal(s: String?): LocalDateTime? {
    if (s == null) return null
    if (s.length >= 19) {
        runCatching { LocalDateTime.parse(s.substring(0, 19), LOCAL_FORMAT) }.getOrNull()?.let { return it }
    }
    if (s.length >= 10) {
        return runCatching { LocalDate.parse(s.substring(0, 10)).atStartOfDay() }.getOrNull()
    }
    return null
}

/** Local time in a named zone (or floating) → unix seconds. */
fun utcOf(local: String, timeZone: String?): Long? {
    val t = parseLocal(local) ?: return null
    return Zone(namedZone(timeZone)).utc(t)
}

/** A JSCalendar RecurrenceRule as the crate's parsed parts (UNTIL always in UTC). */
private fun ruleParts(r: JsonElement?, zone: Zone): RuleParts? {
    val freq = r["frequency"].str()?.uppercase() ?: return null
    fun nums(key: String): List<Long>? {
        val list = r[key].asArr()?.takeIf { it.isNotEmpty() } ?: return null
        return list.mapNotNull { it.long() }
    }
    val count = r["count"].u64()
    val until = if (count == null) {
        r["until"].str()?.let(::parseLocal)?.let { Instant.ofEpochSecond(zone.utc(it)) }
    } else {
        null
    }
    val byDay = r["byDay"].asArr()?.takeIf { it.isNotEmpty() }?.mapNotNull { d ->
        val day = d["day"].str()?.uppercase() ?: return@mapNotNull null
        d["nthOfPeriod"].long() to day
    }
    val byMonth = r["byMonth"].asArr()?.takeIf { it.isNotEmpty() }
        ?.mapNotNull { m -> m.str()?.toUIntOrNull()?.toLong() }
        ?.takeIf { it.isNotEmpty() }
    return RuleParts(
        freq = freq,
        interval = r["interval"].u64()?.takeIf { it > 1 },
        count = count,
        until = until,
        wkst = r["firstDayOfWeek"].str()?.uppercase(),
        byDay = byDay,
        byMonthDay = nums("byMonthDay"),
        byYearDay = nums("byYearDay"),
        byWeekNo = nums("byWeekNo"),
        byHour = nums("byHour"),
        byMinute = nums("byMinute"),
        bySecond = nums("bySecond"),
        bySetPos = nums("bySetPosition"),
        byMonth = byMonth,
    )
}

/**
 * A JSCalendar RecurrenceRule as an RRULE value; `until` writes the (local) UNTIL time.
 * Null (no rule) without a frequency or when `until` can't be written.
 */
internal fun rruleValue(r: JsonElement?, until: (LocalDateTime) -> String?): String? {
    val freq = r["frequency"].str()?.uppercase() ?: return null
    val parts = mutableListOf("FREQ=$freq")
    r["interval"].u64()?.takeIf { it > 1 }?.let { parts += "INTERVAL=$it" }
    val count = r["count"].u64()
    if (count != null) {
        parts += "COUNT=$count"
    } else {
        val u = r["until"].str()?.let(::parseLocal)
        if (u != null) parts += "UNTIL=${until(u) ?: return null}"
    }
    r["byDay"].asArr()?.takeIf { it.isNotEmpty() }?.let { days ->
        val list = days.mapNotNull { d ->
            val day = d["day"].str()?.uppercase() ?: return@mapNotNull null
            d["nthOfPeriod"].long()?.let { "$it$day" } ?: day
        }
        parts += "BYDAY=${list.joinToString(",")}"
    }
    for ((key, name) in listOf(
        "byMonthDay" to "BYMONTHDAY", "byYearDay" to "BYYEARDAY", "byWeekNo" to "BYWEEKNO",
        "byHour" to "BYHOUR", "byMinute" to "BYMINUTE", "bySecond" to "BYSECOND", "bySetPosition" to "BYSETPOS",
    )) {
        val list = r[key].asArr()?.takeIf { it.isNotEmpty() } ?: continue
        parts += "$name=${list.mapNotNull { it.long()?.toString() }.joinToString(",")}"
    }
    r["byMonth"].asArr()?.takeIf { it.isNotEmpty() }?.let { months ->
        // JSCalendar months are strings ("3", or "3L" for leap months, which we skip).
        val nums = months.mapNotNull { it.str()?.toUIntOrNull()?.toString() }
        if (nums.isNotEmpty()) parts += "BYMONTH=${nums.joinToString(",")}"
    }
    r["firstDayOfWeek"].str()?.let { parts += "WKST=${it.uppercase()}" }
    return parts.joinToString(";")
}

/** The local start times (as strings) of all instances in [from, to) of the rules. */
private fun ruleStarts(v: JsonElement?, start: LocalDateTime, zone: Zone, from: Long, to: Long, duration: Long): List<String> {
    val first = listOf(start.format(LOCAL_FORMAT))
    val parts = recurrenceRules(v).mapNotNull { ruleParts(it, zone) }
    // `excludedRecurrenceRules` would be EXRULEs, which the Rust app's `rrule` build
    // ignores (its `exrule` feature is off): ignored here too.
    if (parts.isEmpty()) return first
    val zoneId = zone.id
    val dtStart = strictLocal(start, zoneId) ?: return first
    val rules = try {
        parts.map { buildRule(it, dtStart) }
    } catch (e: RRuleException) {
        // A rule we can't read: show the first instance only.
        return first
    }
    val after = Instant.ofEpochSecond(from - maxOf(duration, 0) - 1)
    val before = Instant.ofEpochSecond(to)
    return expandRules(rules, dtStart, after, before, MAX_INSTANCES)
        .map { it.toLocalDateTime().format(LOCAL_FORMAT) }
}

private fun occurrence(v: JsonElement?, eventId: String, recurrenceId: String?, recurring: Boolean): Occurrence? {
    val zone = Zone.of(v)
    val start = parseLocal(v["start"].str() ?: return null) ?: return null
    val duration = maxOf(v["duration"].str()?.let(::parseDuration) ?: 0, 0)
    val allDay = v["showWithoutTime"].isTrue()
    val startUtc = zone.utc(start)
    var startDate: String? = null
    var endDate: String? = null
    val endUtc: Long
    if (allDay) {
        val days = maxOf((duration + 86_399) / 86_400, 1)
        val firstDay = start.toLocalDate()
        val afterLast = firstDay.plusDays(days)
        startDate = firstDay.toString()
        endDate = afterLast.toString()
        endUtc = zone.utc(afterLast.atStartOfDay())
    } else {
        endUtc = startUtc + duration
    }
    return Occurrence(
        eventId = eventId,
        recurrenceId = recurrenceId,
        startUtc = startUtc,
        endUtc = endUtc,
        allDay = allDay,
        startDate = startDate,
        endDate = endDate,
        title = v["title"].str() ?: "",
        location = firstLocationName(v) ?: "",
        status = v["status"].str() ?: "confirmed",
        recurring = recurring,
        meeting = meetingLink(v),
    )
}

/** `v` with the value at a `/`-separated path set (null removes), like serde_json's IndexMut. */
private fun setPath(node: JsonElement?, parts: List<String>, i: Int, value: JsonElement): JsonElement {
    val key = parts[i]
    if (i == parts.size - 1) {
        return if (value is JsonNull) {
            if (node is JsonObject) node.without(key) else (node ?: JsonNull)
        } else {
            (node as? JsonObject ?: JsonObject(emptyMap())).with(key, value)
        }
    }
    val obj = node as? JsonObject ?: JsonObject(emptyMap())
    return obj.with(key, setPath(obj[key] ?: JsonNull, parts, i + 1, value))
}

/** Apply a recurrence override (a patch) to the base event. */
internal fun patched(base: JsonElement?, patch: JsonElement?, recurrenceId: String): JsonObject {
    // An instance starts at its recurrence id unless the override moves it.
    var v: JsonElement = (base as? JsonObject ?: JsonObject(emptyMap())).with("start", JsonPrimitive(recurrenceId))
    patch.asObj()?.sortedEntries()?.forEach { (path, value) ->
        v = setPath(v, path.split('/'), 0, value)
    }
    return v as JsonObject
}

/**
 * Is `recurrenceId` (local start) one of the instances the event's rules make?
 * (Overrides for other dates are extra instances: RDATE.)
 */
internal fun isRuleInstance(event: JsonElement?, recurrenceId: String): Boolean {
    val start = parseLocal(event["start"].str()) ?: return false
    val rid = parseLocal(recurrenceId) ?: return false
    val zone = Zone.of(event)
    val at = zone.utc(rid)
    return rid.format(LOCAL_FORMAT) in ruleStarts(event, start, zone, at, at + 1, 0)
}

private fun inWindow(o: Occurrence, from: Long, to: Long) =
    (o.endUtc > from && o.startUtc < to) || (o.startUtc == o.endUtc && o.startUtc >= from && o.startUtc < to)

/** Instances of `event` (server JSON) overlapping [from, to) (unix seconds), sorted by start. */
fun occurrences(event: JsonElement?, from: Long, to: Long): List<Occurrence> {
    if (isTask(event)) return emptyList() // tasks are listed on their own, by due date
    val id = event["id"].str() ?: ""
    val start = parseLocal(event["start"].str()) ?: return emptyList()
    val zone = Zone.of(event)
    val duration = event["duration"].str()?.let(::parseDuration) ?: 0
    val overrides = event["recurrenceOverrides"].asObj()
    val recurring = recurrenceRules(event).isNotEmpty() || (overrides != null && overrides.isNotEmpty())
    if (!recurring) {
        return listOfNotNull(occurrence(event, id, null, false)?.takeIf { inWindow(it, from, to) })
    }
    val ids = ruleStarts(event, start, zone, from, to, duration).toMutableList()
    // Overrides for dates outside the rules are extra instances (RDATE).
    overrides?.keys?.sorted()?.forEach { if (it !in ids) ids += it }
    return ids.mapNotNull { rid ->
        val patch = overrides?.get(rid)
        if (patch != null && patch["excluded"].isTrue()) return@mapNotNull null
        val v = if (patch != null) patched(event, patch, rid) else (event as JsonObject).with("start", JsonPrimitive(rid))
        occurrence(v, id, rid, true)
    }.filter { inWindow(it, from, to) }.sortedBy { it.startUtc }
}

/** Seconds east of UTC in `zone` at `utc` (for tests and display). */
internal fun offsetAt(zone: String, utc: Long): Int? {
    val z = namedZone(zone) ?: return null
    return z.rules.getOffset(Instant.ofEpochSecond(utc)).totalSeconds
}
