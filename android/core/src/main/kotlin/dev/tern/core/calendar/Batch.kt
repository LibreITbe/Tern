package dev.tern.core.calendar

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

// Port of `tern_calendar::batch`: batched delivery (new mail shows and notifies only at
// set times of day), do not disturb, "their morning" and a few local-time helpers.

private val SLOT = Regex("""^(\d{1,2}):(\d{1,2})$""")

/** `HH:MM` → minutes after midnight. */
fun parseSlot(s: String): Int? {
    val m = SLOT.matchEntire(s.trim()) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    if (h > 23 || min > 59) return null
    return h * 60 + min
}

private fun earliest(ldt: LocalDateTime, zone: ZoneId): Long? {
    val offsets = zone.rules.getValidOffsets(ldt)
    return if (offsets.isEmpty()) null else offsets.minOf { ldt.toEpochSecond(it) }
}

/**
 * The latest delivery time at or before `now`, in the zone of `now`: today's if one has
 * passed, else yesterday's last. Null without slots.
 */
fun lastSlotIn(slots: List<String>, now: ZonedDateTime): Long? {
    val minutes = slots.mapNotNull { parseSlot(it) }.sorted()
    if (minutes.isEmpty()) return null
    val zone = now.zone
    val today = now.toLocalDate()
    fun at(day: LocalDate, m: Int) = earliest(day.atTime(m / 60, m % 60), zone)
    val nowTs = now.toEpochSecond()
    return minutes.asReversed().firstNotNullOfOrNull { m -> at(today, m)?.takeIf { it <= nowTs } }
        ?: at(today.minusDays(1), minutes.last())
}

/**
 * Do not disturb: is `now` inside the quiet hours (`from`..`to`, which may pass
 * midnight; equal = never) or, with `weekends`, on a Saturday or Sunday?
 */
fun isQuietIn(from: String, to: String, weekends: Boolean, now: ZonedDateTime): Boolean {
    if (weekends && (now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY)) return true
    val f = parseSlot(from) ?: return false
    val t = parseSlot(to) ?: return false
    val m = now.hour * 60 + now.minute
    return if (f <= t) m in f until t else m >= f || m < t
}

/** [isQuietIn] for the computer's own zone. */
fun isQuiet(from: String, to: String, weekends: Boolean, now: Long): Boolean =
    isQuietIn(from, to, weekends, Instant.ofEpochSecond(now).atZone(ZoneId.systemDefault()))

private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** Local "HH:MM" and "YYYY-MM-DD" of a moment (this computer's zone). */
fun localHmDate(t: Long): Pair<String, String> {
    val d = Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault())
    return d.format(HM) to d.toLocalDate().toString()
}

/** [lastSlotIn] for the computer's own zone. */
fun lastSlot(slots: List<String>, now: Long): Long? =
    lastSlotIn(slots, Instant.ofEpochSecond(now).atZone(ZoneId.systemDefault()))

/**
 * Their morning: the next 09:00 (Mon–Fri) in a zone `offsetMinutes` east of UTC, at
 * least 30 minutes from `now` (unix seconds).
 */
fun theirMorning(now: Long, offsetMinutes: Int): Long? {
    val offset = runCatching { ZoneOffset.ofTotalSeconds(offsetMinutes * 60) }.getOrNull() ?: return null
    var day = Instant.ofEpochSecond(now).atOffset(offset).toLocalDate()
    repeat(8) {
        val at = day.atTime(9, 0).toEpochSecond(offset)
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
    val parts = tail.substring(1).split(':', limit = 2)
    if (parts.size != 2) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    return sign * (h * 60 + m)
}

/** 1 January 00:00 of `now`'s year in the computer's zone (unix seconds). */
fun yearStartLocal(now: Long): Long {
    val zone = ZoneId.systemDefault()
    val year = Instant.ofEpochSecond(now).atZone(zone).year
    return earliest(LocalDate.of(year, 1, 1).atStartOfDay(), zone) ?: now
}

/** The last `n` weeks' Monday 00:00 in the computer's zone (unix seconds), oldest first. */
fun weekStarts(now: Long, n: Int): List<Long> {
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
    return (n - 1 downTo 0).mapNotNull { i -> earliest(monday.minusWeeks(i.toLong()).atStartOfDay(), zone) }
}
