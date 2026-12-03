package dev.tern.core.text

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/*
 * Dates in a mail ("Thursday at 3 pm", "on 12 December", "morgen om 10u"),
 * offered as "Add to calendar". English and Dutch, using quick add's word
 * lists; read relative to when the mail was sent. Only clear mentions count:
 * a weekday or month written out, today/tomorrow, or a full numeric date;
 * quoted replies and forwarded headers are skipped, and so are dates already
 * past. Port of `tern_calendar::dates`.
 */

/**
 * A day and month (maybe a year). Without a year, a date up to three months
 * before the mail means that past date (skipped later), else the next one.
 */
private fun withYearNear(d: Long, m: Long, y: Int?, base: LocalDate): LocalDate? {
    if (y != null) return quickYmd(y, m, d)
    val thisYear = quickYmd(base.year, m, d) ?: return null
    return if (thisYear >= base || ChronoUnit.DAYS.between(thisYear, base) <= 92) thisYear
    else quickYmd(base.year + 1, m, d)
}

@Serializable
data class DateMention(
    /** The words as written (for the chip). */
    val phrase: String,
    /** Unix seconds; all-day: local midnight of the day. */
    val startUtc: Long,
    val endUtc: Long,
    val allDay: Boolean,
)

/**
 * The start of an older message (a reply's attribution line, a forwarded or
 * Outlook-style header): everything after it is skipped.
 */
internal fun olderStarts(line: String): Boolean {
    val lower = line.trim().lowercase()
    return lower.endsWith("wrote:") ||
        lower.endsWith("schreef:") ||
        lower.contains("original message") ||
        lower.contains("oorspronkelijk bericht") ||
        lower.contains("forwarded message") ||
        lower.contains("doorgestuurd bericht") ||
        listOf("from:", "van:", "sent:", "verzonden:").any { lower.startsWith(it) }
}

private fun cleanWord(w: String): String =
    w.lowercase().trim { it == ',' || it == '.' || it == ';' || it == '!' || it == '?' || it == '(' || it == ')' || it == '"' || it == '\'' }

/** A full weekday name (the short Dutch ones are ordinary words: "do", "ma"…). */
private fun weekdayWord(w: String): DayOfWeek? =
    if (NlpScan.byteLen(w) >= 6 || w == "monday" || w == "friday" || w == "sunday") quickWeekday(w) else null

/** The date the words at `i` name, and how many words that took. */
private fun dateAt(words: List<String>, i: Int, base: LocalDate): Pair<LocalDate, Int>? {
    val w = words[i]
    val next = words.getOrNull(i + 1)
    fun after(wd: DayOfWeek, from: LocalDate, skipToday: Boolean): LocalDate {
        val ahead = ((7 + (wd.value - 1) - (from.dayOfWeek.value - 1)) % 7).toLong()
        return from.plusDays(if (ahead == 0L && skipToday) 7 else ahead)
    }
    when (w) {
        "today", "vandaag" -> return base to 1
        "tomorrow", "morgen" -> return base.plusDays(1) to 1
        "overmorgen" -> return base.plusDays(2) to 1
    }
    if (w == "next" || w == "volgende" || w == "komende") {
        val wd = next?.let { weekdayWord(it) }
        if (wd != null) return after(wd, base, true) to 2
    }
    val wd = weekdayWord(w)
    if (wd != null) {
        // "Thursday 3 December": the explicit date wins.
        val explicit = if (i + 1 < words.size) dateAt(words, i + 1, base) else null
        if (explicit != null && explicit.first.dayOfWeek == wd) {
            return explicit.first to explicit.second + 1
        }
        return after(wd, base, false) to 1
    }
    val m1 = quickMonth(w)
    val d1 = next?.let { NlpScan.u32(it.trimEnd('s', 't', 'h', 'n', 'd', 'r')) }
    if (m1 != null && d1 != null) {
        // "December 3", "Dec 3rd" (+ year)
        val year = words.getOrNull(i + 2)?.let { NlpScan.i32(it) }?.takeIf { it > 1900 }
        return withYearNear(d1, m1.toLong(), year, base)?.let { it to if (year != null) 3 else 2 }
    }
    val day = NlpScan.u32(w.trimEnd('s', 't', 'h', 'n', 'd', 'r', 'e'))
    val m2 = next?.let { quickMonth(it) }
    if (day != null && m2 != null) {
        // "3 December", "3rd of"… (+ year)
        val year = words.getOrNull(i + 2)?.let { NlpScan.i32(it) }?.takeIf { it > 1900 }
        return withYearNear(day, m2.toLong(), year, base)?.let { it to if (year != null) 3 else 2 }
    }
    // Numeric dates only with a year: 3/12/2026, 03-12-2026, 2026-12-03.
    val parts = w.split('/', '-')
    if (parts.size == 3) {
        val a = NlpScan.u32(parts[0]) ?: return null
        val b = NlpScan.u32(parts[1]) ?: return null
        val c = NlpScan.i32(parts[2]) ?: return null
        if (a > 1900) return quickYmd(a.toInt(), b, c.toLong())?.let { it to 1 }
        if (c > 1900) return quickYmd(c, b, a)?.let { it to 1 }
    }
    return null
}

private class TimeAt(val start: LocalTime, val end: LocalTime?, val len: Int)

/**
 * A time at `i`: "15:00", "3pm", "at 3", "om 10u", "10:00-11:30", "from 9
 * to 11"; with the end time if given, and how many words it took.
 */
private fun timeAt(words: List<String>, i: Int): TimeAt? {
    val w = words.getOrNull(i) ?: return null
    val next = words.getOrNull(i + 1)
    fun endAfter(k: Int): LocalTime? {
        val a = words.getOrNull(k) ?: return null
        return if (a in setOf("to", "till", "until", "tot", "-", "–")) {
            words.getOrNull(k + 1)?.let { quickTime(it) ?: quickBareHour(it) }
        } else null
    }
    val dash = w.indexOfFirst { it == '-' || it == '–' }
    if (dash >= 0) {
        val a = w.substring(0, dash)
        val b = w.substring(dash + 1)
        val s = quickTime(a)
        val e = quickTime(b) ?: quickBareHour(b)
        if (s != null && e != null) return TimeAt(s, e, 1)
    }
    val t = quickTime(w)
    val start: LocalTime
    val n: Int
    if (t != null) {
        start = t
        n = 1
    } else {
        val t2 = if (w in setOf("at", "om", "from", "van", "vanaf")) next?.let { quickTime(it) ?: quickBareHour(it) } else null
        if (t2 == null) return null
        start = t2
        n = 2
    }
    val e = endAfter(i + n)
    return if (e != null) TimeAt(start, e, n + 2) else TimeAt(start, null, n)
}

/** The local calendar day of unix time `t` ("2026-12-04"). */
fun localDate(t: Long): String? = NlpScan.localOf(t)?.toLocalDate()?.toString()

/**
 * Up to `max` dates mentioned in `text`, read relative to `sent` (unix
 * seconds) and left out when before `now`'s day.
 */
fun findDates(text: String, sent: Long, now: Long, max: Int): List<DateMention> =
    findDatesWith(text, sent, now, max, false)

private val PART_OF_DAY = listOf(
    "morning",
    "afternoon",
    "evening",
    "ochtend",
    "voormiddag",
    "middag",
    "namiddag",
    "avond",
    "'s",
)

/**
 * `findDates`; `keepSentDay`: also the day the mail was sent without a time
 * ("I'll send it today" is a promise's due date, not a newsletter's own date).
 */
internal fun findDatesWith(
    text: String,
    sent: Long,
    now: Long,
    max: Int,
    keepSentDay: Boolean,
): List<DateMention> {
    val base = NlpScan.localOf(sent)?.toLocalDate() ?: return emptyList()
    val today = NlpScan.localOf(now)?.toLocalDate() ?: return emptyList()
    val out = ArrayList<DateMention>()
    val lines = NlpScan.lines(text)
        .takeWhile { !olderStarts(it) }
        .filter { !it.trimStart().startsWith('>') }
        .take(400)
    for (line in lines) {
        // "3:00 PM" (also with a narrow no-break space, as calendar servers write it)
        // is one time: "pm"/"am" joins the number before it.
        val raw = ArrayList<String>()
        val words = ArrayList<String>()
        for (r in NlpScan.words(line)) {
            val w = cleanWord(r)
            val meridiem = w == "am" || w == "pm" || w == "a.m" || w == "p.m"
            val prev = words.lastOrNull()
            if (prev != null && meridiem && prev.lastOrNull()?.let { it in '0'..'9' } == true) {
                words[words.size - 1] = prev + if (w.startsWith('p')) "pm" else "am"
                if (raw.isNotEmpty()) raw[raw.size - 1] = raw.last() + " " + r
            } else {
                raw.add(r)
                words.add(w)
            }
        }
        var i = 0
        while (i < words.size && out.size < max) {
            val found = dateAt(words, i, base)
            if (found == null) {
                i += 1
                continue
            }
            val (day, n) = found
            // A time right after the date ("Thursday at 3"), or just before it
            // ("at 15:00 on Thursday").
            var used0 = i
            var used1 = i + n
            var whenStart: LocalTime? = null
            var whenEnd: LocalTime? = null
            // Right after it, maybe past a part of the day ("tomorrow morning
            // at 9"), not past a comma or the end of the sentence.
            for (k in (i + n) until minOf(i + n + 3, words.size)) {
                if (raw[k - 1].lastOrNull()?.let { it in ",.;?!:" } == true) break
                val t = timeAt(words, k)
                if (t != null) {
                    whenStart = t.start
                    whenEnd = t.end
                    used1 = k + t.len
                    break
                }
                if (words[k] !in PART_OF_DAY) break
            }
            if (whenStart == null) {
                // Only right before it: "at 15:00 on Thursday", "om 10u op dinsdag".
                for (k in maxOf(0, i - 4) until i) {
                    val t = timeAt(words, k) ?: continue
                    val gap = words.subList(minOf(k + t.len, i), i)
                    val joined = gap.all { it == "on" || it == "op" || it == "the" }
                    val sentenceEnd = raw.subList(k, i).any { r -> r.lastOrNull()?.let { it in ".?!" } == true }
                    if (k + t.len <= i && gap.size <= 1 && joined && !sentenceEnd) {
                        whenStart = t.start
                        whenEnd = t.end
                        used0 = k
                        break
                    }
                }
            }
            i += n
            if (day < today || day > today.plusDays(730)) continue
            // The day the mail was sent, without a time ("today", a
            // newsletter's own date): nothing to plan.
            if (whenStart == null && day == base && !keepSentDay) continue
            val ws = whenStart
            val start: java.time.LocalDateTime
            val end: java.time.LocalDateTime
            val allDay: Boolean
            if (ws != null) {
                start = day.atTime(ws)
                end = whenEnd?.let { day.atTime(it) }?.takeIf { it > start } ?: start.plusHours(1)
                allDay = false
            } else {
                start = day.atStartOfDay()
                end = start.plusDays(1)
                allDay = true
            }
            val startUtc = NlpScan.localToUtc(start) ?: continue
            val endUtc = NlpScan.localToUtc(end) ?: continue
            if (out.any { it.startUtc == startUtc && it.allDay == allDay }) continue
            val phrase = NlpScan.take(
                raw.subList(used0, minOf(used1, raw.size)).joinToString(" ")
                    .trimEnd(',', '.', ';', ':', '!', '?'),
                60,
            )
            out.add(DateMention(phrase, startUtc, endUtc, allDay))
        }
        if (out.size >= max) break
    }
    return out
}
