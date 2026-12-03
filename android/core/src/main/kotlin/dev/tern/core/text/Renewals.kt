package dev.tern.core.text

import kotlinx.serialization.Serializable

/*
 * Port of `tern_calendar::renewals`: contracts and subscriptions that renew or end: the
 * date, whether it renews by itself, the notice period, and so the last day to cancel.
 * Read from contracts and order confirmations (mail text and attachments), Dutch, English,
 * French and German. Only actionable when a date was found.
 */

@Serializable
data class Renewal(
    /** When it ends or renews, "YYYY-MM-DD". */
    val date: String,
    /** It renews by itself unless cancelled. */
    val automatic: Boolean,
    /** The notice period in days (months counted as calendar months for [cancelBy]). */
    val noticeDays: Int?,
    /** The last day to cancel ("YYYY-MM-DD"): [date] minus the notice period. */
    val cancelBy: String?,
    /** The sentence it came from (≤ 200 chars), to show. */
    val phrase: String,
)

private val DATE_WORDS = listOf(
    "stilzwijgend verlengd tot",
    "stilzwijgend verlengd op",
    "automatisch verlengd op",
    "wordt verlengd op",
    "verlengd tot",
    "verlengd op",
    "vernieuwd op",
    "vernieuwingsdatum",
    "verlengingsdatum",
    "einddatum",
    "eindigt op",
    "loopt tot",
    "looptijd tot",
    "geldig tot",
    "vervalt op",
    "renews automatically on",
    "will renew on",
    "renews on",
    "renewal date",
    "next renewal",
    "auto-renews on",
    "end date",
    "ends on",
    "expires on",
    "expiry date",
    "expiration date",
    "valid until",
    "runs until",
    "term ends",
    "reconduction le",
    "renouvelé le",
    "date d'échéance du contrat",
    "date de fin",
    "valable jusqu'au",
    "jusqu'au",
    "verlängert sich am",
    "endet am",
    "läuft bis",
    "gültig bis",
    "vertragsende",
)
private val AUTOMATIC = listOf(
    "stilzwijgend",
    "automatisch verlengd",
    "wordt automatisch",
    "renews automatically",
    "automatically renew",
    "auto-renew",
    "will renew",
    "tacite reconduction",
    "reconduit tacitement",
    "verlängert sich automatisch",
    "verlängert sich",
)
private val NOTICE = listOf(
    "opzegtermijn",
    "opzeggingstermijn",
    "notice period",
    "notice of",
    "préavis",
    "kündigungsfrist",
    "ten minste",
    "minstens",
    "at least",
    "au moins",
    "spätestens",
)

private fun numberWord(w: String): Int? {
    w.toLongOrNull()?.let { return if (it in 0..UInt.MAX_VALUE.toLong()) it.toInt() else null }
    return when (w) {
        "een", "één", "one", "a", "un", "une", "einen", "einem", "eine" -> 1
        "twee", "two", "deux", "zwei" -> 2
        "drie", "three", "trois", "drei" -> 3
        "vier", "four", "quatre" -> 4
        "zes", "six", "sechs" -> 6
        "twaalf", "twelve", "douze", "zwölf" -> 12
        else -> null
    }
}

/** (amount, unit is months): "3 maanden" → (3, true); weeks are counted in days. */
private fun notice(text: String): Pair<Int, Boolean>? {
    val lower = text.lowercase()
    for (k in NOTICE) {
        val i = lower.indexOf(k)
        if (i < 0) continue
        val tail = lower.substring(i + k.length)
        val window = tail.substring(0, tail.offsetByCodePoints(0, minOf(70, tail.codePointCount(0, tail.length))))
        val words = window
            .splitBy { it.isWhitespace() || it == ',' || it == ':' || it == '(' || it == ')' }
            .filter { it.isNotEmpty() }
        for ((j, w) in words.withIndex()) {
            val n = numberWord(w) ?: continue
            val unit = words.getOrNull(j + 1) ?: continue
            val months = listOf("maand", "month", "mois", "monat").any { unit.startsWith(it) }
            val weeks = listOf("we", "wo", "sem").any { unit.startsWith(it) }
            val days = listOf("dag", "day", "jour", "tag").any { unit.startsWith(it) }
            if (months || weeks || days) {
                return when {
                    months -> n to true
                    weeks -> n * 7 to false
                    else -> n to false
                }
            }
        }
    }
    return null
}

/** The sentence around offset [at]. */
private fun sentenceAt(text: String, at0: Int): String {
    val at = minOf(at0, text.length)
    val start = text.substring(0, at).lastIndexOfAny(charArrayOf('.', '\n')).let { if (it < 0) 0 else it + 1 }
    val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
    val s = text.substring(start, end).splitBy { it.isWhitespace() }.filter { it.isNotEmpty() }.joinToString(" ")
    return s.substring(0, s.offsetByCodePoints(0, minOf(200, s.codePointCount(0, s.length))))
}

/** When a contract renews or ends, and when to cancel; null without a date. */
fun parseRenewal(text: String): Renewal? {
    val date = dayAfter(text, DATE_WORDS, 50) ?: return null
    val lower = text.lowercase()
    val automatic = AUTOMATIC.any { lower.contains(it) }
    val at = DATE_WORDS.mapNotNull { k -> lower.indexOf(k).takeIf { it >= 0 } }.minOrNull() ?: 0
    val found = notice(text)
    val cancelBy = found?.let { (n, months) ->
        if (months) date.minusMonths(n.toLong()) else date.minusDays(n.toLong())
    }
    return Renewal(
        date = date.toString(),
        automatic = automatic,
        noticeDays = found?.let { (n, months) -> if (months) n * 30 else n },
        cancelBy = cancelBy?.toString(),
        phrase = sentenceAt(text, at),
    )
}

private inline fun String.splitBy(pred: (Char) -> Boolean): List<String> {
    val out = mutableListOf<String>()
    var start = 0
    for ((i, c) in withIndex()) {
        if (pred(c)) {
            out += substring(start, i)
            start = i + 1
        }
    }
    out += substring(start)
    return out
}
