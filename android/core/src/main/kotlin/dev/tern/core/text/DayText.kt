package dev.tern.core.text

import java.time.LocalDate

/*
 * Port of `tern_calendar::daytext`: calendar days written in invoices and contracts:
 * "15/12/2026", "15-12-26", "2026-12-15", "15 december 2026", "December 15, 2026",
 * "15 déc. 2026", "15. Dezember 2026". Day first for numbers (Europe). Days, not times:
 * a due date is a day wherever you are.
 *
 * Offsets are Kotlin char indices (UTF-16), where Rust used byte offsets.
 */

private val MONTHS: List<Pair<String, Int>> = listOf(
    "januari" to 1,
    "january" to 1,
    "janvier" to 1,
    "januar" to 1,
    "jan" to 1,
    "februari" to 2,
    "february" to 2,
    "février" to 2,
    "fevrier" to 2,
    "februar" to 2,
    "feb" to 2,
    "fév" to 2,
    "fev" to 2,
    "maart" to 3,
    "march" to 3,
    "mars" to 3,
    "märz" to 3,
    "marz" to 3,
    "mrt" to 3,
    "mar" to 3,
    "april" to 4,
    "avril" to 4,
    "apr" to 4,
    "avr" to 4,
    "mei" to 5,
    "may" to 5,
    "mai" to 5,
    "juni" to 6,
    "june" to 6,
    "juin" to 6,
    "jun" to 6,
    "juli" to 7,
    "july" to 7,
    "juillet" to 7,
    "jul" to 7,
    "juil" to 7,
    "augustus" to 8,
    "august" to 8,
    "août" to 8,
    "aout" to 8,
    "aug" to 8,
    "september" to 9,
    "septembre" to 9,
    "sept" to 9,
    "sep" to 9,
    "oktober" to 10,
    "october" to 10,
    "octobre" to 10,
    "okt" to 10,
    "oct" to 10,
    "november" to 11,
    "novembre" to 11,
    "nov" to 11,
    "december" to 12,
    "décembre" to 12,
    "decembre" to 12,
    "dezember" to 12,
    "dec" to 12,
    "déc" to 12,
    "dez" to 12,
)

private fun monthOf(word: String): Int? {
    val w = word.trimEnd('.').lowercase()
    return MONTHS.firstOrNull { it.first == w }?.second
}

private fun yearOf(s: String): Int? {
    val y = s.toIntOrNull() ?: return null
    return when (s.length) {
        2 -> 2000 + y
        4 -> if (y in 1990..2100) y else null
        else -> null
    }
}

/** A valid date or null (chrono's `from_ymd_opt`). */
private fun ymd(y: Int, m: Int, d: Int): LocalDate? =
    runCatching { LocalDate.of(y, m, d) }.getOrNull()

/** Rust `trim_end_matches(suffix)`: removes the suffix as often as it's there. */
private fun String.trimEndAll(suffix: String): String {
    var s = this
    while (s.endsWith(suffix)) s = s.dropLast(suffix.length)
    return s
}

/** Words split on whitespace and commas, with their offsets. */
private fun words(text: String): List<Pair<Int, String>> {
    val out = mutableListOf<Pair<Int, String>>()
    var start: Int? = null
    for ((i, c) in text.withIndex()) {
        val sep = c.isWhitespace() || c == ','
        if (!sep && start == null) {
            start = i
        } else if (sep && start != null) {
            out += start to text.substring(start, i)
            start = null
        }
    }
    if (start != null) out += start to text.substring(start)
    return out
}

private fun Char.isAsciiDigit() = this in '0'..'9'
private fun Char.isAsciiAlnum() = this in '0'..'9' || this in 'a'..'z' || this in 'A'..'Z'

/** A numeric date in one word: d/m/y, d-m-y, d.m.y (2- or 4-digit year) or y-m-d. */
private fun numeric(word: String): LocalDate? {
    val w = word.trim { !it.isAsciiAlnum() }
    val parts = w.split('/', '-', '.')
    if (parts.size != 3 || parts.any { p -> p.isEmpty() || !p.all { it.isAsciiDigit() } }) return null
    val (d, m, y) = if (parts[0].length == 4) Triple(parts[2], parts[1], parts[0]) else Triple(parts[0], parts[1], parts[2])
    return ymd(yearOf(y) ?: return null, m.toIntOrNull() ?: return null, d.toIntOrNull() ?: return null)
}

/** The first date in [text] (any form above), with where it ends. */
fun firstDay(text: String): Pair<LocalDate, Int>? {
    val w = words(text)
    val clean = { s: String -> s.trim { !it.isLetterOrDigit() } }
    for ((i, entry) in w.withIndex()) {
        val (at, word) = entry
        numeric(word)?.let { return it to at + word.length }
        // "15 december 2026" / "15. Dezember 2026" / "1er janvier 2027"
        val day = clean(word)
            .trimEndAll("er")
            .trimEndAll("st")
            .trimEndAll("nd")
            .trimEndAll("rd")
            .trimEndAll("th")
            .toIntOrNull()
        val m = w.getOrNull(i + 1)
        val y = w.getOrNull(i + 2)
        if (day != null && m != null && y != null) {
            val month = monthOf(clean(m.second))
            val year = yearOf(clean(y.second))
            if (month != null && year != null) {
                ymd(year, month, day)?.let { return it to y.first + y.second.length }
            }
        }
        // "December 15, 2026"
        val month = monthOf(clean(word))
        if (month != null && m != null && y != null) {
            val d = clean(m.second).toIntOrNull()
            val year = yearOf(clean(y.second))
            if (d != null && year != null) {
                ymd(year, month, d)?.let { return it to y.first + y.second.length }
            }
        }
    }
    return null
}

/**
 * The date written right after a keyword in [text] (within [reach] chars of it, the next
 * line included): the first keyword that has one wins.
 */
fun dayAfter(text: String, keywords: List<String>, reach: Int): LocalDate? {
    val lower = text.lowercase()
    for (k in keywords) {
        var from = 0
        while (true) {
            val i = lower.indexOf(k, from)
            if (i < 0) break
            val start = i + k.length
            val end = minOf(start + reach, text.length)
            if (start <= end) {
                firstDay(text.substring(start, end))?.let { return it.first }
            }
            from = start
        }
    }
    return null
}
