package dev.tern.core.text

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/*
 * Port of `tern_calendar::batch`. Batched delivery: new mail shows (and notifies) only at
 * set times of day; also do not disturb, their morning, week and year starts.
 * chrono's `Local` = ZoneId.systemDefault() (a `zone` parameter, defaulting to it).
 */

private val SLOT = Regex("^([0-9]{1,2}):([0-9]{1,2})$")

/** `HH:MM` → minutes after midnight. */
fun parseSlot(s: String): Int? {
    val m = SLOT.matchEntire(s.trim()) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    if (h > 23 || min > 59) return null
    return h * 60 + min
}

/**
 * The earliest instant of a local time in [zone] (chrono `from_local_datetime().earliest()`):
 * null in a gap (daylight saving), the earlier one in an overlap.
 */
private fun earliestLocal(ldt: LocalDateTime, zone: ZoneId): Long? {
    val offsets = zone.rules.getValidOffsets(ldt)
    if (offsets.isEmpty()) return null
    return offsets.minOf { ldt.toEpochSecond(it) }
}

/**
 * The latest delivery time at or before [now] (unix seconds), in the zone of [now]: today's
 * if one has passed, else yesterday's last. Null without slots.
 */
fun lastSlotIn(slots: List<String>, now: ZonedDateTime): Long? {
    val minutes = slots.mapNotNull { parseSlot(it) }.sorted()
    if (minutes.isEmpty()) return null
    val zone = now.zone
    val today = now.toLocalDate()
    fun at(day: LocalDate, m: Int): Long? = earliestLocal(day.atTime(m / 60, m % 60), zone)
    val nowTs = now.toEpochSecond()
    return minutes.asReversed().firstNotNullOfOrNull { m -> at(today, m)?.takeIf { it <= nowTs } }
        ?: at(today.minusDays(1), minutes.last())
}

/**
 * Do not disturb: is [now] inside the quiet hours ([from]..[to], which may pass midnight;
 * equal = never) or, with [weekends], on a Saturday or Sunday?
 */
fun isQuietIn(from: String, to: String, weekends: Boolean, now: ZonedDateTime): Boolean {
    if (weekends && (now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY)) return true
    val f = parseSlot(from) ?: return false
    val t = parseSlot(to) ?: return false
    val m = now.hour * 60 + now.minute
    return if (f <= t) m in f until t else m >= f || m < t
}

private fun localOf(t: Long, zone: ZoneId): ZonedDateTime = Instant.ofEpochSecond(t).atZone(zone)

/** [isQuietIn] for the computer's own zone (or [zone]). */
fun isQuiet(from: String, to: String, weekends: Boolean, now: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean =
    isQuietIn(from, to, weekends, localOf(now, zone))

/** Local "HH:MM" and "YYYY-MM-DD" of a moment (this computer's zone, or [zone]). */
fun localHmDate(t: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<String, String> {
    val d = localOf(t, zone)
    return d.format(DateTimeFormatter.ofPattern("HH:mm")) to d.toLocalDate().toString()
}

/** [lastSlotIn] for the computer's own zone (or [zone]). */
fun lastSlot(slots: List<String>, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? =
    lastSlotIn(slots, localOf(now, zone))

/**
 * Their morning: the next 09:00 (Mon–Fri) in a zone [offsetMinutes] east of UTC, at least
 * 30 minutes from [now] (unix seconds).
 */
fun theirMorning(now: Long, offsetMinutes: Int): Long? {
    val tz = runCatching { ZoneOffset.ofTotalSeconds(offsetMinutes * 60) }.getOrNull() ?: return null
    var day = Instant.ofEpochSecond(now).atOffset(tz).toLocalDate()
    repeat(8) {
        val at = day.atTime(LocalTime.of(9, 0)).toEpochSecond(tz)
        val weekend = day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY
        if (!weekend && at >= now + 30 * 60) return at
        day = day.plusDays(1)
    }
    return null
}

/**
 * The UTC offset (minutes) in a JMAP date with an offset (`sentAt`, the Date header):
 * `2026-11-26T08:13:00+01:00` → 60, `…Z` → 0.
 */
fun utcOffsetMinutes(date: String): Int? {
    val d = date.trim()
    if (d.endsWith('Z') || d.endsWith('z')) return 0
    if (d.length < 6) return null
    val tail = d.substring(d.length - 6)
    val sign = when (tail[0]) {
        '+' -> 1
        '-' -> -1
        else -> return null
    }
    val rest = tail.substring(1)
    val colon = rest.indexOf(':')
    if (colon < 0) return null
    val h = rest.substring(0, colon).toIntOrNull() ?: return null
    val m = rest.substring(colon + 1).toIntOrNull() ?: return null
    return sign * (h * 60 + m)
}

/** 1 January 00:00 of [now]'s year in the computer's zone (or [zone]), unix seconds. */
fun yearStartLocal(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val year = localOf(now, zone).year
    return earliestLocal(LocalDate.of(year, 1, 1).atStartOfDay(), zone) ?: now
}

/** The last [n] weeks' Monday 00:00 in the computer's zone (or [zone]), unix seconds, oldest first. */
fun weekStarts(now: Long, n: Int, zone: ZoneId = ZoneId.systemDefault()): List<Long> {
    val today = localOf(now, zone).toLocalDate()
    val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    return (n - 1 downTo 0).mapNotNull { i ->
        earliestLocal(monday.minusWeeks(i.toLong()).atStartOfDay(), zone)
    }
}

/**
 * The next delivery time after [now] (unix seconds; vip.svelte.ts `nextDelivery`): today's
 * first slot still ahead, else tomorrow's first. Null without slots.
 */
fun nextSlotIn(slots: List<String>, now: ZonedDateTime): Long? {
    val minutes = slots.mapNotNull { parseSlot(it) }.sorted()
    if (minutes.isEmpty()) return null
    val today = now.toLocalDate()
    fun at(day: LocalDate, m: Int): Long? = earliestLocal(day.atTime(m / 60, m % 60), now.zone)
    val nowTs = now.toEpochSecond()
    return minutes.firstNotNullOfOrNull { m -> at(today, m)?.takeIf { it > nowTs } }
        ?: minutes.firstNotNullOfOrNull { m -> at(today.plusDays(1), m) }
}

/** [nextSlotIn] for the computer's own zone (or [zone]). */
fun nextSlot(slots: List<String>, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? =
    nextSlotIn(slots, localOf(now, zone))
