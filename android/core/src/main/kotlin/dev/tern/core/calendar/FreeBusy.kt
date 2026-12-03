package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.time.DayOfWeek
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Port of `tern_calendar::freebusy`: busy times and finding a slot when everyone is free.

/** A busy period, unix seconds [start, end). */
@Serializable
data class Busy(val start: Long, val end: Long)

/** Sorted, with overlapping and touching periods joined; empty ones dropped. */
fun mergeBusy(list: List<Busy>): List<Busy> {
    val sorted = list.filter { it.end > it.start }.sortedWith(compareBy({ it.start }, { it.end }))
    val out = mutableListOf<Busy>()
    for (b in sorted) {
        val last = out.lastOrNull()
        if (last != null && b.start <= last.end) {
            out[out.size - 1] = last.copy(end = maxOf(last.end, b.end))
        } else {
            out += b
        }
    }
    return out
}

/**
 * The first start ≥ `from` (rounded up to `step`) where [start, start + `duration`)
 * touches no busy period and `allowed` (e.g. working hours) agrees, starting before
 * `until`. `busy` must be merged ([mergeBusy]).
 */
fun freeSlot(
    busy: List<Busy>,
    from: Long,
    until: Long,
    duration: Long,
    step: Long,
    allowed: (Long, Long) -> Boolean,
): Long? {
    val st = maxOf(step, 60)
    val dur = maxOf(duration, st)
    fun roundUp(t: Long) = Math.floorDiv(t, st) * st + if (Math.floorMod(t, st) == 0L) 0 else st
    var t = roundUp(from)
    // Never loop forever: at most a year of steps.
    var guard = 0
    while (t < until && guard < 400_000) {
        guard += 1
        val end = t + dur
        val b = busy.firstOrNull { it.start < end && it.end > t }
        when {
            b != null -> t = maxOf(roundUp(b.end), t + st)
            allowed(t, end) -> return t
            else -> t += st
        }
    }
    return null
}

private val UTC_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'Z'")

/** Unix seconds as an RFC 3339 UTC time ("2026-12-02T09:00:00Z"). */
fun utcText(t: Long): String = UTC_TEXT.format(Instant.ofEpochSecond(t).atOffset(ZoneOffset.UTC))

private fun rfc3339(s: String?): Long? =
    s?.let { runCatching { OffsetDateTime.parse(it).toEpochSecond() }.getOrNull() }

/** Busy periods from `Principal/getAvailability`'s list (`free` entries left out). */
fun busyFromAvailability(list: List<JsonElement>): List<Busy> = mergeBusy(
    list.filter { !it["busyStatus"].isStr("free") }.mapNotNull { b ->
        Busy(rfc3339(b["utcStart"].str()) ?: return@mapNotNull null, rfc3339(b["utcEnd"].str()) ?: return@mapNotNull null)
    },
)

/**
 * Busy periods in [from, to) from cached events (server JSON): not free, not cancelled,
 * not all-day, not in a calendar left out of availability (`includeInAvailability:
 * "none"`), and not `skip`ped (e.g. declined).
 */
fun busyFromEvents(
    events: List<JsonElement>,
    calendars: List<JsonElement>,
    from: Long,
    to: Long,
    skip: (JsonElement) -> Boolean,
): List<Busy> {
    val excluded = calendars.filter { it["includeInAvailability"].isStr("none") }.mapNotNull { it["id"].str() }
    val out = mutableListOf<Busy>()
    for (e in events) {
        if (e["freeBusyStatus"].isStr("free") || e["status"].isStr("cancelled") ||
            e["showWithoutTime"].isTrue() || skip(e)
        ) continue
        val ids = e["calendarIds"].asObj()
        if (ids != null && ids.isNotEmpty() && ids.keys.all { it in excluded }) continue
        for (o in occurrences(e, from, to)) {
            if (o.status != "cancelled" && !o.allDay) out += Busy(o.startUtc, o.endUtc)
        }
    }
    return mergeBusy(out)
}

/** Working hours in `zone`: Monday–Friday, 08:00–18:00, start and end on the same day. */
fun workingHoursIn(zone: ZoneId, start: Long, end: Long): Boolean {
    val s = Instant.ofEpochSecond(start).atZone(zone)
    val e = Instant.ofEpochSecond(end - 1).atZone(zone)
    val weekday = s.dayOfWeek != DayOfWeek.SATURDAY && s.dayOfWeek != DayOfWeek.SUNDAY
    return weekday && s.toLocalDate() == e.toLocalDate() && s.hour >= 8 && e.hour < 18
}

/** Working hours on this computer: Monday–Friday, 08:00–18:00 local time, start and end on the same day. */
fun workingHours(start: Long, end: Long): Boolean = workingHoursIn(ZoneId.systemDefault(), start, end)

/**
 * The first slot from `from` (within two weeks, 15-minute steps, working hours) when
 * nobody in `busy` (merged across people) is busy.
 */
fun suggestSlot(busy: List<Busy>, from: Long, duration: Long): Long? =
    freeSlot(busy, from, from + 14 * 86_400, duration, 900, ::workingHours)

/**
 * Free times to propose in a mail: up to `count` slots of `duration` in working hours
 * from `from` on (within three weeks, on the half hour), at most one per morning and
 * one per afternoon, so they spread over days.
 */
fun proposeSlots(busy: List<Busy>, from: Long, duration: Long, count: Int): List<Long> {
    val zone = ZoneId.systemDefault()
    val until = from + 21 * 86_400
    val out = mutableListOf<Long>()
    var t = from
    while (out.size < count) {
        val slot = freeSlot(busy, t, until, duration, 1800) { s, e -> workingHoursIn(zone, s, e) } ?: break
        out += slot
        val at = Instant.ofEpochSecond(slot).atZone(zone)
        // Next: this afternoon (13:00) after a morning slot, else tomorrow 08:00.
        val next = if (at.hour < 12) at.toLocalDate().atTime(13, 0) else at.toLocalDate().plusDays(1).atTime(8, 0)
        val offsets = zone.rules.getValidOffsets(next)
        if (offsets.isEmpty()) break
        val n = offsets.minOf { next.toEpochSecond(it) }
        t = maxOf(n, slot + duration)
    }
    return out
}
