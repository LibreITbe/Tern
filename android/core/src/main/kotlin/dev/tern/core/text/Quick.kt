package dev.tern.core.text

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Quick add: "lunch with Carol friday 12:30" → an event, in English and Dutch.
 * Port of `tern_calendar::quick`.
 *
 * Understood (anywhere in the text): today / tomorrow / the day after tomorrow,
 * weekdays (optionally "next"), dates like `3/12`, `3-12-2026`, `3 dec`, `dec 3`,
 * times like `12:30`, `12.30`, `12u30`, `14u`, `2pm`, `at 3` / `om 3`, ranges
 * (`12:30-13:30`, `from 9 to 11`, `van 9 tot 11`), durations (`for 1h`,
 * `30 min`, `2 uur`) and a place after `@`, ` at ` or ` in `. What's left is the
 * title. No time with a date = all day; nothing at all = the next full hour.
 */
data class QuickEvent(
    val title: String,
    /** Local wall time. */
    val start: LocalDateTime,
    val end: LocalDateTime,
    val allDay: Boolean,
    val location: String?,
) {
    /** Start and end as `YYYY-MM-DDTHH:MM:SS` (local wall time). */
    fun times(): Pair<String, String> {
        val f = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
        return start.format(f) to end.format(f)
    }
}

internal fun quickWeekday(w: String): DayOfWeek? = when (w) {
    "mon", "monday", "ma", "maandag" -> DayOfWeek.MONDAY
    "tue", "tues", "tuesday", "di", "dinsdag" -> DayOfWeek.TUESDAY
    "wed", "wednesday", "wo", "woensdag" -> DayOfWeek.WEDNESDAY
    "thu", "thur", "thurs", "thursday", "do", "donderdag" -> DayOfWeek.THURSDAY
    "fri", "friday", "vr", "vrijdag" -> DayOfWeek.FRIDAY
    "sat", "saturday", "za", "zaterdag" -> DayOfWeek.SATURDAY
    "sun", "sunday", "zo", "zondag" -> DayOfWeek.SUNDAY
    else -> null
}

internal fun quickMonth(word: String): Int? = when (word.trimEnd('.')) {
    "jan", "january", "januari" -> 1
    "feb", "february", "februari" -> 2
    "mar", "march", "mrt", "maart" -> 3
    "apr", "april" -> 4
    "may", "mei" -> 5
    "jun", "june", "juni" -> 6
    "jul", "july", "juli" -> 7
    "aug", "august", "augustus" -> 8
    "sep", "sept", "september" -> 9
    "oct", "october", "okt", "oktober" -> 10
    "nov", "november" -> 11
    "dec", "december" -> 12
    else -> null
}

private fun hms(h: Long, m: Long): LocalTime? =
    if (h in 0..23 && m in 0..59) LocalTime.of(h.toInt(), m.toInt()) else null

/** `12:30`, `12.30`, `12u30`, `12u`, `14h`, `2pm`, `2:30pm`, `9am`. */
internal fun quickTime(w: String): LocalTime? {
    var pm = false
    var am = false
    val body = when {
        w.endsWith("pm") -> { pm = true; w.removeSuffix("pm") }
        w.endsWith("am") -> { am = true; w.removeSuffix("am") }
        else -> w
    }
    val sep = body.indexOfFirst { it == ':' || it == '.' || it == 'u' || it == 'h' }
    val hs: String
    val ms: String
    if (sep >= 0) {
        hs = body.substring(0, sep)
        ms = body.substring(sep + 1).ifEmpty { "0" }
    } else if (pm || am || body.endsWith('u') || body.endsWith('h')) {
        hs = body.trimEnd('u', 'h')
        ms = "0"
    } else {
        return null
    }
    var h = NlpScan.u32(hs) ?: return null
    val m = NlpScan.u32(ms) ?: return null
    if (h !in 1..12 && (pm || am)) return null
    if (pm && h < 12) h += 12
    if (am && h == 12L) h = 0
    return hms(h, m)
}

/** A bare hour after "at"/"om"/"from"/"van"/"to"/"tot": 1–23 (1–7 = afternoon). */
internal fun quickBareHour(w: String): LocalTime? {
    val h = NlpScan.u32(w) ?: return null
    val hh = when (h) {
        in 1..7 -> h + 12
        in 8..23 -> h
        else -> return null
    }
    return hms(hh, 0)
}

/** chrono `NaiveDate::from_ymd_opt`. */
internal fun quickYmd(y: Int, m: Long, d: Long): LocalDate? =
    if (m !in 1..12 || d !in 1..31) null
    else runCatching { LocalDate.of(y, m.toInt(), d.toInt()) }.getOrNull()

/** `3/12`, `3-12`, `3/12/2026` (day first). */
internal fun quickNumericDate(w: String, today: LocalDate): LocalDate? {
    val parts = w.split('/', '-')
    return when (parts.size) {
        2 -> quickWithYear(NlpScan.u32(parts[0]) ?: return null, NlpScan.u32(parts[1]) ?: return null, null, today)
        3 -> quickWithYear(
            NlpScan.u32(parts[0]) ?: return null,
            NlpScan.u32(parts[1]) ?: return null,
            NlpScan.i32(parts[2]) ?: return null,
            today,
        )
        else -> null
    }
}

/** A day and month (and maybe year); without a year, the next such date from today. */
internal fun quickWithYear(d: Long, m: Long, y: Int?, today: LocalDate): LocalDate? {
    if (y != null) return quickYmd(if (y < 100) 2000 + y else y, m, d)
    val thisYear = quickYmd(today.year, m, d) ?: return null
    return if (thisYear >= today) thisYear else quickYmd(today.year + 1, m, d)
}

/** `1h`, `90m`, `30min`, followed or not by a unit word. */
private fun quickDuration(n: String, unitWord: String?): Duration? {
    val num: String
    val unit: String
    if (unitWord != null) {
        num = n
        unit = unitWord
    } else {
        val i = n.indexOfFirst { !(it in '0'..'9') && it != '.' }
        if (i < 0) return null
        num = n.substring(0, i)
        unit = n.substring(i)
    }
    val v = NlpScan.f64(num) ?: return null
    val minutes = when (unit) {
        "h", "hr", "hrs", "hour", "hours", "u", "uur" -> v * 60.0
        "m", "min", "mins", "minute", "minutes", "minuten" -> v
        else -> return null
    }
    return if (minutes > 0.0 && minutes <= 24.0 * 60.0) Duration.ofMinutes(Math.round(minutes)) else null
}

private fun daysAhead(wd: DayOfWeek, from: LocalDate): Long =
    ((7 + (wd.value - 1) - (from.dayOfWeek.value - 1)) % 7).toLong()

/** [parseQuickEvent] at the computer's local time now. */
fun parseQuickEventNow(text: String): QuickEvent = parseQuickEvent(text, LocalDateTime.now())

fun parseQuickEvent(input: String, now: LocalDateTime): QuickEvent {
    val today = now.toLocalDate()
    // Place: after "@", or the last " at "/" in " whose rest has no digits.
    var text = input.trim()
    var location: String? = null
    val atSign = text.indexOf(" @")
    if (atSign >= 0) {
        location = text.substring(atSign + 2).trim()
        text = text.substring(0, atSign)
    } else {
        val lower = text.lowercase()
        val cut = listOf(" at ", " in ", " bij ")
            .mapNotNull { k -> lower.lastIndexOf(k).takeIf { it >= 0 }?.let { it to k.length } }
            .maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
        if (cut != null) {
            val (i, len) = cut
            val rest = text.substring(i + len).trim()
            if (rest.isNotEmpty() &&
                rest.none { it in '0'..'9' } &&
                NlpScan.words(rest).all { w ->
                    quickWeekday(w.lowercase()) == null &&
                        w.lowercase() !in setOf("today", "tomorrow", "vandaag", "morgen", "noon", "middag")
                }
            ) {
                location = rest
                text = text.substring(0, i)
            }
        }
    }

    val words = NlpScan.words(text)
    val lower = words.map { it.lowercase().trimEnd(',', '.') }
    val used = BooleanArray(words.size)
    var date: LocalDate? = null
    var start: LocalTime? = null
    var end: LocalTime? = null
    var length: Duration? = null
    val timeOrHour = { n: String -> quickTime(n) ?: quickBareHour(n) }

    var i = 0
    while (i < lower.size) {
        val w = lower[i]
        val next = lower.getOrNull(i + 1)
        val take = { n: Int -> for (k in i until i + n) used[k] = true }
        val dayNum = NlpScan.u32(w)
        if (w == "today" || w == "vandaag") {
            date = today
            take(1)
        } else if (w == "tomorrow" || w == "morgen") {
            date = today.plusDays(1)
            take(1)
        } else if (w == "overmorgen") {
            date = today.plusDays(2)
            take(1)
        } else if ((w == "next" || w == "volgende") && next?.let { quickWeekday(it) } != null) {
            val ahead = daysAhead(quickWeekday(next)!!, today)
            date = today.plusDays(if (ahead == 0L) 7 else ahead)
            take(2)
            i += 1
        } else if (quickWeekday(w) != null) {
            date = today.plusDays(daysAhead(quickWeekday(w)!!, today))
            take(1)
        } else if (quickMonth(w) != null && next?.let { NlpScan.u32(it) } != null) {
            date = quickWithYear(NlpScan.u32(next)!!, quickMonth(w)!!.toLong(), null, today)
            take(2)
            i += 1
        } else if (dayNum != null && next?.let { quickMonth(it) } != null) {
            val year = lower.getOrNull(i + 2)?.let { NlpScan.i32(it) }?.takeIf { it > 1900 }
            date = quickWithYear(dayNum, quickMonth(next)!!.toLong(), year, today)
            val n = if (year != null) 3 else 2
            take(n)
            i += n - 1
        } else if ((w.contains('/') || w.contains('-')) && !w.contains(':') && quickNumericDate(w, today) != null) {
            date = quickNumericDate(w, today)
            take(1)
        } else if (w.contains('-') && (w.contains(':') || w.contains('.'))) {
            // 12:30-13:30
            val dash = w.indexOf('-')
            val a = w.substring(0, dash)
            val b = w.substring(dash + 1)
            val s = timeOrHour(a)
            val e = timeOrHour(b)
            if (s != null && e != null) {
                start = s
                end = e
                take(1)
            }
        } else if (quickTime(w) != null) {
            val t = quickTime(w)
            if (start == null) start = t else end = t
            take(1)
        } else if (w in setOf("at", "om", "from", "van") && next?.let(timeOrHour) != null) {
            start = timeOrHour(next)
            take(2)
            i += 1
        } else if (w in setOf("to", "till", "until", "tot") && start != null && next?.let(timeOrHour) != null) {
            end = timeOrHour(next)
            take(2)
            i += 1
        } else if ((w == "for" || w == "voor") &&
            next?.let { quickDuration(it, lower.getOrNull(i + 2)) ?: quickDuration(it, null) } != null
        ) {
            val d = lower.getOrNull(i + 2)?.let { quickDuration(next, it) }
            if (d != null) {
                length = d
                take(3)
                i += 2
            } else {
                length = quickDuration(next, null)
                take(2)
                i += 1
            }
        } else if (w.all { it in '0'..'9' } && quickDuration(w, next) != null) {
            length = quickDuration(w, next)
            take(2)
            i += 1
        } else if (w.firstOrNull()?.let { it in '0'..'9' } == true && quickDuration(w, null) != null) {
            length = quickDuration(w, null)
            take(1)
        }
        i += 1
    }

    // A weekday that is today but whose time has passed: next week.
    val d0 = date
    val t0 = start
    if (d0 != null && t0 != null && d0 == today && t0 < now.toLocalTime() &&
        lower.indices.any { used[it] && quickWeekday(lower[it]) != null }
    ) {
        date = d0.plusDays(7)
    }

    // Connector words left at the ends of the title ("on", "op", "at", …).
    val glue = setOf(
        "on", "op", "at", "om", "from", "van", "the", "de", "het", "next", "volgende", "and", "en",
    )
    val titleWords = words.filterIndexed { k, _ -> !used[k] }.toMutableList()
    while (titleWords.lastOrNull()?.let { it.lowercase() in glue } == true) {
        titleWords.removeAt(titleWords.size - 1)
    }
    while (titleWords.firstOrNull()?.let { it.lowercase() in glue && titleWords.size > 1 } == true) {
        titleWords.removeAt(0)
    }
    val title = titleWords.joinToString(" ").trim(',', ' ')

    val fd = date
    val fs = start
    val fe = end
    val fl = length
    if (fd != null && fs == null && fe == null && fl == null) {
        return QuickEvent(title, fd.atStartOfDay(), fd.plusDays(1).atStartOfDay(), true, location)
    }
    val startAt = when {
        fs != null -> (fd ?: today).atTime(fs)
        fd != null -> fd.atTime(9, 0)
        else -> now.toLocalDate().atTime(now.hour, 0).plusHours(1)
    }
    val endAt = when {
        fe != null -> {
            val e = startAt.toLocalDate().atTime(fe)
            if (e > startAt) e else e.plusDays(1)
        }
        fl != null -> startAt.plus(fl)
        else -> startAt.plusHours(1)
    }
    return QuickEvent(title, startAt, endAt, false, location)
}
