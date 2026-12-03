package dev.tern.core.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// Port of `tern_calendar::birthdays`: birthdays from contacts as a computed, read-only
// calendar: the days a birthday falls on in a range, in the computer's zone (all-day,
// like the calendar's own all-day events). 29 February is kept on 28 February in other
// years.

data class BirthdayDay(
    val date: LocalDate,
    /** Local midnight and the next one (unix seconds). */
    val start: Long,
    val end: Long,
    /** The age turned that day, when the birth year is known. */
    val age: Int?,
)

/** Birthday days that overlap `from`..`to` (unix seconds) in `zone`. */
fun birthdayDaysIn(zone: ZoneId, year: Int?, month: Int, day: Int, from: Long, to: Long): List<BirthdayDay> {
    val a = Instant.ofEpochSecond(from).atZone(zone)
    val b = Instant.ofEpochSecond(to).atZone(zone)
    fun midnight(d: LocalDate): Long? {
        val ldt = d.atStartOfDay()
        val offsets = zone.rules.getValidOffsets(ldt)
        return if (offsets.isEmpty()) null else offsets.minOf { ldt.toEpochSecond(it) }
    }
    val out = mutableListOf<BirthdayDay>()
    for (y in a.year..b.year) {
        if (year != null && y < year) continue
        val date = runCatching { LocalDate.of(y, month, day) }.getOrNull()
            ?: (if (month == 2 && day == 29) runCatching { LocalDate.of(y, 2, 28) }.getOrNull() else null)
            ?: continue
        val start = midnight(date) ?: continue
        val end = midnight(date.plusDays(1)) ?: continue
        if (end > from && start < to) {
            out += BirthdayDay(date, start, end, year?.let { maxOf(y - it, 0) })
        }
    }
    return out
}

/** [birthdayDaysIn] in the computer's zone. */
fun birthdayDays(year: Int?, month: Int, day: Int, from: Long, to: Long): List<BirthdayDay> =
    birthdayDaysIn(ZoneId.systemDefault(), year, month, day, from, to)
