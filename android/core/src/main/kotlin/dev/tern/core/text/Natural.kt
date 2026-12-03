package dev.tern.core.text

import java.time.DayOfWeek
import java.time.LocalDate

/*
 * Searching in plain words: "from bob last week with pdf" / "van bob vorige week
 * met bijlage" → `from:bob after:2026-11-23 before:2026-11-30 has:attachment pdf`,
 * the syntax the search parser reads. English and Dutch, with quick add's
 * word lists. Port of `tern_calendar::natural`.
 *
 * Understood:
 * - people: `from X` / `van X`, `to X` / `aan X` / `naar X` (X a name or address,
 *   not a small word like "the" or "de");
 * - periods: today, yesterday, this/last week, month, year, `last N days`,
 *   `in november [2025]`, `on monday`, a weekday on its own (the last one), and
 *   `since` / `after` / `before` + a weekday, month, `3 dec`, `3/12/2026` or
 *   `2026-12-03` (Dutch: vandaag, gisteren, deze/vorige week, afgelopen N dagen,
 *   op maandag, sinds, na, vóór);
 * - `with attachment(s)` / `met bijlage(n)`; `with pdf` = an attachment + "pdf";
 * - unread / ongelezen, flagged / starred / gemarkeerd.
 *
 * Anything else stays as words. Filler ("mails", "berichten", "show me") is
 * dropped only when something was understood. null = nothing to rewrite.
 */

/** Words that can't be the person after "from"/"to" ("to the office"). */
private val SMALL = listOf(
    "the", "a", "an", "this", "that", "my", "me", "last", "next", "all", "any", "do", "be", "go",
    "see", "get", "make", "de", "het", "een", "deze", "dit", "die", "mijn", "mij", "me", "vorige",
    "volgende", "alle", "elk", "te", "om",
)

/** Dropped when the query was understood ("show me mails from bob"). */
private val FILLER = listOf(
    "mail",
    "mails",
    "email",
    "emails",
    "e-mail",
    "e-mails",
    "message",
    "messages",
    "show",
    "find",
    "me",
    "all",
    "bericht",
    "berichten",
    "toon",
    "zoek",
    "alle",
    "de",
    "the",
    "with",
    "met",
)

private class NaturalOut {
    val from = ArrayList<String>()
    val to = ArrayList<String>()
    var after: LocalDate? = null
    var before: LocalDate? = null
    var attachment = false
    var unread = false
    var flagged = false
    val words = ArrayList<String>()
    var understood = false
}

private fun mondayOf(d: LocalDate): LocalDate = d.minusDays((d.dayOfWeek.value - 1).toLong())

private fun monthStart(y: Int, m: Int): LocalDate = LocalDate.of(y, m, 1)

private fun nextMonth(d: LocalDate): LocalDate =
    if (d.monthValue == 12) monthStart(d.year + 1, 1) else monthStart(d.year, d.monthValue + 1)

/** The most recent `month` (this year if it has started, else last year). */
private fun lastMonthNamed(m: Int, today: LocalDate): LocalDate =
    monthStart(if (m <= today.monthValue) today.year else today.year - 1, m)

private fun lastWeekday(w: DayOfWeek, today: LocalDate): LocalDate {
    val back = (7 + (today.dayOfWeek.value - 1) - (w.value - 1)) % 7
    return today.minusDays(back.toLong())
}

/** chrono `with_year`: None when the day doesn't exist that year (29 February). */
private fun withYearExact(d: LocalDate, y: Int): LocalDate? =
    if (d.monthValue == 2 && d.dayOfMonth == 29 && !java.time.Year.isLeap(y.toLong())) null else d.withYear(y)

private val ISO_DATE = Regex("^([0-9]+)-([0-9]{1,2})-([0-9]{1,2})$")

/** chrono `NaiveDate::parse_from_str(w, "%Y-%m-%d")`. */
private fun isoDate(w: String): LocalDate? {
    val m = ISO_DATE.matchEntire(w) ?: return null
    val y = m.groupValues[1].toIntOrNull() ?: return null
    return quickYmd(y, m.groupValues[2].toLong(), m.groupValues[3].toLong())
}

/**
 * A single day at `words[i..]`: (day, tokens used). Weekdays and day+month look
 * back (the last such day); ISO and numeric dates are as written.
 */
private fun dayAt(words: List<String>, i: Int, today: LocalDate): Pair<LocalDate, Int>? {
    val w = words.getOrNull(i) ?: return null
    isoDate(w)?.let { return it to 1 }
    val numeric = quickNumericDate(w, today)
    if (numeric != null) {
        // Without a year, a date after today means last year.
        val separators = w.count { it == '/' || it == '-' }
        val d = if (numeric > today && separators != 2) {
            withYearExact(numeric, numeric.year - 1) ?: return null
        } else numeric
        return d to 1
    }
    if (NlpScan.byteLen(w) > 2) {
        val wd = quickWeekday(w)
        if (wd != null) return lastWeekday(wd, today) to 1
    }
    val day = NlpScan.u32(w)?.takeIf { it in 1..31 }
    val m = words.getOrNull(i + 1)?.let { quickMonth(it) }
    if (day != null && m != null) {
        val year = words.getOrNull(i + 2)?.let { NlpScan.i32(it) }?.takeIf { it in 1990..2100 }
        var date = quickYmd(year ?: today.year, m.toLong(), day) ?: return null
        if (year == null && date > today) {
            date = withYearExact(date, date.year - 1) ?: return null
        }
        return date to if (year != null) 3 else 2
    }
    val m2 = quickMonth(w)
    val d2 = words.getOrNull(i + 1)?.let { NlpScan.u32(it) }
    if (m2 != null && d2 != null) {
        var date = quickYmd(today.year, m2.toLong(), d2) ?: return null
        if (date > today) {
            date = withYearExact(date, date.year - 1) ?: return null
        }
        return date to 2
    }
    return null
}

private data class Period(val from: LocalDate, val until: LocalDate?, val used: Int)

/** A period at `words[i..]`: (from, until exclusive, tokens used). */
private fun periodAt(words: List<String>, i: Int, today: LocalDate): Period? {
    val w = words[i]
    val next = words.getOrNull(i + 1) ?: ""
    val thisWord = w == "this" || w == "deze"
    val lastWord = w == "last" || w == "vorige" || w == "afgelopen"
    when {
        w == "today" || w == "vandaag" -> return Period(today, null, 1)
        w == "yesterday" || w == "gisteren" -> return Period(today.minusDays(1), today, 1)
        thisWord && next == "week" -> return Period(mondayOf(today), null, 2)
        lastWord && next == "week" -> {
            val m = mondayOf(today)
            return Period(m.minusDays(7), m, 2)
        }
        thisWord && (next == "month" || next == "maand") ->
            return Period(monthStart(today.year, today.monthValue), null, 2)
        lastWord && (next == "month" || next == "maand") -> {
            val thisMonth = monthStart(today.year, today.monthValue)
            val prev = thisMonth.minusDays(1).withDayOfMonth(1)
            return Period(prev, thisMonth, 2)
        }
        (w == "this" || w == "dit") && (next == "year" || next == "jaar") ->
            return Period(monthStart(today.year, 1), null, 2)
        (w == "last" || w == "vorig") && (next == "year" || next == "jaar") ->
            return Period(monthStart(today.year - 1, 1), monthStart(today.year, 1), 2)
    }
    // last / past / afgelopen N days|weeks / dagen|weken
    if (w == "last" || w == "past" || w == "afgelopen") {
        val n = NlpScan.i64(next)
        val unit = words.getOrNull(i + 2)
        if (n != null && unit != null) {
            val days = when (unit) {
                "day", "days", "dag", "dagen" -> n
                "week", "weeks", "weken" -> n * 7
                "month", "months", "maand", "maanden" -> n * 30
                else -> return null
            }
            if (days in 1..3650) return Period(today.minusDays(days), null, 3)
        }
        return null
    }
    // in november [2025]
    if (w == "in") {
        val m = quickMonth(next)
        if (m != null) {
            val year = words.getOrNull(i + 2)?.let { NlpScan.i32(it) }?.takeIf { it in 1990..2100 }
            val start = if (year != null) monthStart(year, m) else lastMonthNamed(m, today)
            return Period(start, nextMonth(start), if (year != null) 3 else 2)
        }
        return null
    }
    // on monday / op maandag / on 3 dec
    if (w == "on" || w == "op") {
        val (d, n) = dayAt(words, i + 1, today) ?: return null
        return Period(d, d.plusDays(1), n + 1)
    }
    // A weekday written out on its own: that day (the last one).
    if (NlpScan.byteLen(w) > 3) {
        val wd = quickWeekday(w)
        if (wd != null) {
            val d = lastWeekday(wd, today)
            return Period(d, d.plusDays(1), 1)
        }
    }
    return null
}

/** [naturalSearch] against the computer's local today. */
fun naturalSearchNow(input: String): String? = naturalSearch(input, LocalDate.now())

/**
 * The rewritten query, or null when nothing in `input` was understood (or it
 * already uses operators or quotes: then it's meant literally).
 */
fun naturalSearch(input: String, today: LocalDate): String? {
    if (input.contains(':') || input.contains('"')) return null
    val originals = NlpScan.words(input)
    val words = originals.map { w -> w.trim { it == ',' || it == '?' || it == '!' || it == ';' }.lowercase() }
    val o = NaturalOut()
    var i = 0
    while (i < words.size) {
        val w = words[i]
        val next = words.getOrNull(i + 1)
        // People
        if (w in setOf("from", "van", "to", "aan", "naar")) {
            val x = next?.takeIf { x ->
                x !in SMALL && dayAt(words, i + 1, today) == null && x.any { it.isLetter() }
            }
            if (x != null) {
                if (w == "from" || w == "van") o.from.add(x) else o.to.add(x)
                o.understood = true
                i += 2
                continue
            }
        }
        // since / after / na / sinds X — before / vóór / voor X
        if (w in setOf("since", "after", "sinds", "na", "before", "vóór", "voor")) {
            val at = if (next == "de" || next == "the") i + 2 else i + 1
            val found = dayAt(words, at, today)
                // A month alone: its first day.
                ?: words.getOrNull(at)?.let { quickMonth(it) }?.let { lastMonthNamed(it, today) to 1 }
            if (found != null) {
                val (d, n) = found
                if (w == "before" || w == "vóór" || w == "voor") o.before = d else o.after = d
                o.understood = true
                i = at + n
                continue
            }
        }
        val period = periodAt(words, i, today)
        if (period != null) {
            o.after = period.from
            o.before = period.until
            o.understood = true
            i += period.used
            continue
        }
        // with attachment(s) / met bijlage(n) / with (a) pdf
        if (w == "with" || w == "met") {
            val at = if (next == "a" || next == "an" || next == "een") i + 2 else i + 1
            when (val kind = words.getOrNull(at)) {
                "attachment", "attachments", "bijlage", "bijlagen", "attachement" -> {
                    o.attachment = true
                    o.understood = true
                    i = at + 1
                    continue
                }
                "pdf", "pdfs", "photo", "photos", "foto", "fotos", "foto's",
                "image", "images", "invoice", "factuur" -> {
                    o.attachment = true
                    o.understood = true
                    o.words.add(kind.trimEnd('s'))
                    i = at + 1
                    continue
                }
            }
        }
        when (w) {
            "unread", "ongelezen" -> {
                o.unread = true
                o.understood = true
            }
            "flagged", "starred", "gemarkeerd", "gemarkeerde" -> {
                o.flagged = true
                o.understood = true
            }
            else -> o.words.add(originals[i])
        }
        i += 1
    }
    if (!o.understood) return null
    val parts = ArrayList<String>()
    for (f in o.from) parts.add("from:$f")
    for (t in o.to) parts.add("to:$t")
    o.after?.let { parts.add("after:$it") }
    o.before?.let { parts.add("before:$it") }
    if (o.attachment) parts.add("has:attachment")
    if (o.unread) parts.add("is:unread")
    if (o.flagged) parts.add("is:flagged")
    parts.addAll(o.words.filter { it.lowercase() !in FILLER })
    return parts.joinToString(" ")
}
