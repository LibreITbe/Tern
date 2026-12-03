package dev.tern.core.text

import kotlinx.serialization.Serializable
import java.time.LocalDate

/*
 * Port of `tern_calendar::bills`: bills to pay, what an invoice asks you to pay, read from
 * its text (the mail and its attachments). Dutch, English, French and German.
 *
 * - Amount: money next to "te betalen" / "amount due" / "à payer" beats a plain "totaal" /
 *   "total"; sub-totals and VAT lines count less; among equals the biggest (the total).
 * - Due date: after "vervaldatum" / "due date" / "échéance" / "fällig"…, else the invoice
 *   date plus a payment term ("binnen 30 dagen", "net 14").
 * - IBAN: checked with its mod-97 checksum; one named next to "IBAN" / "rekening" wins.
 * - Belgian structured reference (+++123/4567/89012+++): mod-97 checked.
 * - Invoice number after "factuurnummer" / "invoice number"…
 *
 * `sure` = amount and due date both found; the UI says "check the PDF" otherwise.
 */

@Serializable
data class Bill(
    /** In cents. */
    val amount: Long?,
    /** "EUR", "USD", "GBP", "CHF". */
    val currency: String,
    /** "YYYY-MM-DD". */
    val due: String?,
    /** Grouped by four ("BE71 0961 2345 6769"). */
    val iban: String?,
    /** Belgian structured reference, "+++123/4567/89012+++". */
    val reference: String?,
    val invoiceNumber: String?,
    val sure: Boolean,
)

private val PAY_NOW = listOf(
    "te betalen",
    "nog te betalen",
    "openstaand",
    "saldo",
    "amount due",
    "balance due",
    "total due",
    "to pay",
    "payable",
    "à payer",
    "a payer",
    "montant dû",
    "zu zahlen",
    "zahlbetrag",
    "offener betrag",
)
private val TOTAL = listOf(
    "totaal", "total", "bedrag", "amount", "montant", "gesamt", "betrag", "som",
)
private val PART = listOf(
    "subtotaal",
    "subtotal",
    "sous-total",
    "zwischensumme",
    "excl",
    "btw",
    "vat",
    "tva",
    "mwst",
    "korting",
    "discount",
)

private val DUE = listOf(
    "vervaldatum",
    "vervaldag",
    "te betalen voor",
    "te betalen vóór",
    "te betalen tegen",
    "betalen voor",
    "betalen vóór",
    "uiterlijk op",
    "uiterlijk",
    "due date",
    "due by",
    "due on",
    "payable by",
    "pay by",
    "payment due",
    "date d'échéance",
    "échéance",
    "echeance",
    "à payer avant",
    "a payer avant",
    "fällig am",
    "fällig",
    "zahlbar bis",
    "zahlungsziel",
)
private val INVOICE_DATE = listOf(
    "factuurdatum",
    "invoice date",
    "date de facture",
    "date de la facture",
    "rechnungsdatum",
    "datum",
)
private val NUMBER = listOf(
    "factuurnummer",
    "factuurnr",
    "factuur nr",
    "invoice number",
    "invoice no",
    "invoice #",
    "invoice nr",
    "n° de facture",
    "numéro de facture",
    "rechnungsnummer",
    "rechnung nr",
)
private val ACCOUNT = listOf(
    "iban",
    "rekening",
    "account",
    "compte",
    "konto",
    "bankrekening",
)

private fun Char.isDigitA() = this in '0'..'9'
private fun Char.isUpperA() = this in 'A'..'Z'
private fun Char.isAlnumA() = this in '0'..'9' || this in 'a'..'z' || this in 'A'..'Z'
private fun Char.isNumberPart() = isDigitA() || this == '.' || this == ',' || this == ' ' || this == ' ' || this == '\''

private fun currencyOf(s: String): String? = when (s) {
    "€", "eur", "euro" -> "EUR"
    "$", "usd" -> "USD"
    "£", "gbp" -> "GBP"
    "chf" -> "CHF"
    else -> null
}

/** "1.234,56" / "1 234,56" / "1,234.56" / "1234.5" / "1234" → cents. */
internal fun cents(number: String): Long? {
    val n = number.filter { !it.isWhitespace() && it != ' ' && it != '\'' }
    if (n.isEmpty() || !n[0].isDigitA()) return null
    val lastSep = n.lastIndexOfAny(charArrayOf(',', '.'))
    val (wholeRaw, frac) = if (lastSep >= 0 && (n.length - lastSep - 1) in 1..2) {
        n.substring(0, lastSep) to n.substring(lastSep + 1)
    } else {
        n to ""
    }
    val whole = wholeRaw.filter { it.isDigitA() }
    if (whole.isEmpty() || whole.length > 9 || !frac.all { it.isDigitA() }) return null
    val f = if (frac.length == 1) frac.toLong() * 10 else frac.toLongOrNull() ?: 0
    return whole.toLong() * 100 + f
}

/** Money in a line: (cents, currency, offset). "€ 1.234,56", "1.234,56 EUR", "EUR 50". */
internal fun moneyIn(line: String): List<Triple<Long, String, Int>> {
    val lower = line.lowercase()
    val out = mutableListOf<Triple<Long, String, Int>>()
    fun numberAt(from: Int): Pair<String, Int>? {
        val rest = lower.substring(from)
        val restTrim = rest.trimStart()
        val skip = rest.length - restTrim.length
        val len = restTrim.takeWhile { it.isNumberPart() }.length
        val n = restTrim.substring(0, len).trimEnd(' ', '.', ',', ' ')
        return if (n.isNotEmpty()) n to from + skip else null
    }
    for ((i, c) in lower.withIndex()) {
        // A currency word or sign, not inside another word.
        val token = if (c.isLetter()) {
            val starts = i == 0 || !lower[i - 1].isLetter()
            if (!starts) continue
            var end = i
            while (end < lower.length && lower[end].isLetter()) end++
            lower.substring(i, end)
        } else {
            c.toString()
        }
        val cur = currencyOf(token) ?: continue
        val after = i + token.length
        // Number after: "€ 12,50" / "EUR 12,50".
        val na = numberAt(after)
        if (na != null) {
            val v = cents(na.first)
            if (v != null) {
                out += Triple(v, cur, na.second)
                continue
            }
        }
        // Number before: "12,50 €" / "12,50 EUR".
        val before = lower.substring(0, i).trimEnd()
        var s = before.length
        while (s > 0 && before[s - 1].isNumberPart()) s--
        if (s < before.length) {
            cents(before.substring(s).trim())?.let { out += Triple(it, cur, s) }
        }
    }
    return out
}

private fun amount(text: String): Pair<Pair<Long, String>?, Boolean> {
    val lines = text.lines()
    var best: Triple<Int, Long, String>? = null
    for ((n, line) in lines.withIndex()) {
        val found = moneyIn(line)
        if (found.isEmpty()) continue
        // The label may be on this line or the one above (tables).
        val label = "${if (n > 0) lines[n - 1] else ""} $line".lowercase()
        val own = line.lowercase()
        var score = 0
        if (PAY_NOW.any { own.contains(it) }) {
            score = 3
        } else if (PAY_NOW.any { label.contains(it) } || TOTAL.any { own.contains(it) }) {
            score = 2
        }
        if (PART.any { own.contains(it) } && !PAY_NOW.any { own.contains(it) }) score -= 2
        for ((v, cur, _) in found) {
            if (v == 0L) continue
            val b = best
            val better = b == null || score > b.first || (score == b.first && v > b.second)
            if (better) best = Triple(score, v, cur)
        }
    }
    val b = best ?: return null to false
    return (b.second to b.third) to (b.first >= 2)
}

private fun mod97(digits: String): Int =
    digits.fold(0) { r, c -> (r * 10 + (c.digitToIntOrNull() ?: 0)) % 97 }

/** Is this (no spaces, upper case) a valid IBAN? */
fun validIban(iban: String): Boolean {
    if (iban.length !in 15..34 ||
        !iban.all { it.isAlnumA() } ||
        !iban.substring(0, 2).all { it.isUpperA() } ||
        !iban.substring(2, 4).all { it.isDigitA() }
    ) return false
    val moved = iban.substring(4) + iban.substring(0, 4)
    val digits = buildString {
        for (c in moved) {
            if (c.isDigitA()) append(c) else append(c.code - 'A'.code + 10)
        }
    }
    return mod97(digits) == 1
}

/**
 * Valid IBANs in the text with their offset (groups of up to 4 characters separated by
 * single spaces, or written in one piece).
 */
private fun ibans(text: String): List<Pair<String, Int>> {
    val b = text.uppercase()
    val out = mutableListOf<Pair<String, Int>>()
    var i = 0
    while (i + 4 <= b.length) {
        val starts = (i == 0 || !b[i - 1].isAlnumA()) &&
            b[i].isUpperA() && b[i + 1].isUpperA() && b[i + 2].isDigitA() && b[i + 3].isDigitA()
        if (!starts) {
            i++
            continue
        }
        // Gather alphanumerics, allowing single spaces; test each length.
        val acc = StringBuilder()
        var j = i
        var found: String? = null
        while (j < b.length && acc.length < 34) {
            val c = b[j]
            if (c.isAlnumA()) {
                acc.append(c)
                if (acc.length >= 15 && validIban(acc.toString()) &&
                    (j + 1 >= b.length || !b[j + 1].isAlnumA())
                ) {
                    found = acc.toString()
                }
            } else if (c != ' ' || j + 1 >= b.length || !b[j + 1].isAlnumA()) {
                break
            }
            j++
        }
        if (found != null) {
            if (out.none { it.first == found }) out += found to i
            i = j
        } else {
            i++
        }
    }
    return out
}

private fun grouped(iban: String): String = iban.chunked(4).joinToString(" ")

/** Belgian structured reference: 12 digits, the last two = first ten mod 97 (0 → 97). */
private fun structured(text: String): String? {
    for (marker in listOf("+++", "***")) {
        var from = 0
        while (true) {
            val i = text.indexOf(marker, from)
            if (i < 0) break
            val start = i + 3
            val endAt = text.indexOf(marker, start)
            if (endAt < 0) break
            val inner = text.substring(start, endAt)
            val digits = inner.filter { it.isDigitA() }
            if (digits.length == 12 && inner.all { it.isDigitA() || it == '/' || it == ' ' }) {
                val check = digits.substring(10).toIntOrNull() ?: 99
                val rest = mod97(digits.substring(0, 10))
                if ((if (rest == 0) 97 else rest) == check) {
                    return "+++${digits.substring(0, 3)}/${digits.substring(3, 7)}/${digits.substring(7)}+++"
                }
            }
            from = endAt + 3
        }
    }
    return null
}

private fun invoiceNumber(text: String): String? {
    val lower = text.lowercase()
    for (k in NUMBER) {
        val i = lower.indexOf(k)
        if (i < 0) continue
        val rest = text.substring(minOf(i + k.length, text.length))
        val token = rest
            .trimStart { it.isWhitespace() || it == ':' || it == '.' || it == '#' || it == '°' }
            .takeWhile { it.isAlnumA() || it == '-' || it == '/' || it == '_' }
        if (token.length >= 3 && token.any { it.isDigitA() }) return token
    }
    return null
}

/** "binnen 30 dagen" / "within 14 days" / "net 30" / "dans les 30 jours" / "innerhalb von 14 Tagen". */
private fun termDays(text: String): Long? {
    val lower = text.lowercase()
    val words = lower.splitBy { it.isWhitespace() || it == ',' || it == '.' }.filter { it.isNotEmpty() }
    fun nextNum(k: Int): Long? = words.getOrNull(k)?.toLongOrNull()
    for ((i, w) in words.withIndex()) {
        if (w == "net") nextNum(i + 1)?.let { return it }
        if (w == "binnen" || w == "within" || w == "dans" || w == "innerhalb") {
            for (k in i + 1 until minOf(i + 4, words.size)) {
                val n = nextNum(k) ?: continue
                val u = words.getOrNull(k + 1) ?: continue
                if (u.startsWith("dag") || u.startsWith("day") || u.startsWith("jour") || u.startsWith("tag")) {
                    return n
                }
            }
        }
    }
    return null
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

/** What the invoice asks to pay; null when nothing payable was found. */
fun parseBill(text: String): Bill? {
    val (money, moneySure) = amount(text)
    val due: LocalDate? = dayAfter(text, DUE, 60) ?: run {
        val issued = dayAfter(text, INVOICE_DATE, 40) ?: return@run null
        val term = termDays(text) ?: return@run null
        issued.plusDays(term)
    }
    val found = ibans(text)
    val lower = text.lowercase()
    val iban = (
        found.firstOrNull { (_, at0) ->
            val at = minOf(at0, lower.length)
            val lineStart = lower.lastIndexOf('\n', at - 1).let { if (it < 0) 0 else it + 1 }
            val before = lower.substring(maxOf(lineStart, at - 60).coerceAtMost(at), at)
            ACCOUNT.any { before.contains(it) }
        } ?: found.firstOrNull()
        )?.let { grouped(it.first) }
    val reference = structured(text)
    if (money == null && iban == null && reference == null) return null
    return Bill(
        amount = money?.first,
        currency = money?.second ?: "EUR",
        sure = moneySure && due != null,
        due = due?.toString(),
        iban = iban,
        reference = reference,
        invoiceNumber = invoiceNumber(text),
    )
}

/** The first date in a text, as "YYYY-MM-DD" (for callers without their own). */
fun firstDate(text: String): String? = firstDay(text)?.first?.toString()
