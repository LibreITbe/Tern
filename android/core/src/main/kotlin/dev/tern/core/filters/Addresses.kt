package dev.tern.core.filters

import dev.tern.core.model.Address

/**
 * Small helpers from `tern_core::compose` / `tern_core::search` that the filters and
 * settings need (address lists as typed, `YYYY-MM-DD` days).
 */

/** Pragmatic check: one `@`, non-empty local part, a dotted domain, no spaces or brackets. */
fun isValidEmail(email: String): Boolean {
    val at = email.indexOf('@')
    if (at < 0) return false
    val local = email.substring(0, at)
    val domain = email.substring(at + 1)
    return local.isNotEmpty() &&
        domain.isNotEmpty() &&
        !domain.contains('@') &&
        domain.contains('.') &&
        !domain.startsWith('.') &&
        !domain.endsWith('.') &&
        email.none { it.isWhitespace() || it in "<>,;\"()" }
}

/** `Name <a@b>, c@d` → addresses; null when any part isn't an address. */
fun parseAddressList(input: String): List<Address>? {
    val out = mutableListOf<Address>()
    for (raw in splitOutsideQuotes(input)) {
        val item = raw.trim()
        if (item.isEmpty()) continue
        val lt = item.lastIndexOf('<')
        val (name, email) = if (lt >= 0 && item.endsWith('>')) {
            val n = item.substring(0, lt).trim().trim('"').trim()
            (n.ifEmpty { null }) to item.substring(lt + 1, item.length - 1).trim()
        } else {
            null to item
        }
        if (!isValidEmail(email)) return null
        out += Address(name, email)
    }
    return out
}

internal fun splitOutsideQuotes(input: String): List<String> {
    val parts = mutableListOf<String>()
    var start = 0
    var quoted = false
    var angle = false
    for ((i, c) in input.withIndex()) {
        when {
            c == '"' -> quoted = !quoted
            c == '<' && !quoted -> angle = true
            c == '>' && !quoted -> angle = false
            (c == ',' || c == ';') && !quoted && !angle -> {
                parts += input.substring(start, i)
                start = i + 1
            }
        }
    }
    parts += input.substring(start)
    return parts
}

/** Days since 1970-01-01 of a civil date (Howard Hinnant's algorithm). */
internal fun daysFromCivil(year: Long, month: Long, day: Long): Long {
    val y = if (month <= 2) year - 1 else year
    val era = Math.floorDiv(y, 400L)
    val yoe = y - era * 400
    val mp = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
}

/** `YYYY-MM-DD` → Unix seconds at 00:00 UTC (as `tern_core::parse_date`). */
fun parseDay(s: String): Long? {
    val parts = s.split('-', limit = 3)
    if (parts.size != 3) return null
    val y = parts[0].toRustInt() ?: return null
    val m = parts[1].toRustInt() ?: return null
    val d = parts[2].toRustInt() ?: return null
    if (m !in 1..12 || d !in 1..31 || y !in 1970..9999) return null
    return daysFromCivil(y, m, d) * 86_400
}

/** Rust's `str::parse::<i64>`: optional sign, digits only. */
private fun String.toRustInt(): Long? =
    if (isEmpty() || !all { it.isDigit() || it == '+' || it == '-' }) null else toLongOrNull()

/** At most [n] characters (Unicode scalar values, like Rust's `chars().take(n)`). */
internal fun String.takeChars(n: Int): String {
    if (codePointCount(0, length) <= n) return this
    return substring(0, offsetByCodePoints(0, n))
}

/** Length in bytes as UTF-8 (Rust's `str::len`). */
internal val String.utf8Size: Int get() = toByteArray(Charsets.UTF_8).size

/** Rust's `str::lines`: split on `\n`, a trailing `\r` dropped, no empty last line. */
internal fun String.rustLines(): List<String> {
    if (isEmpty()) return emptyList()
    val parts = split('\n').toMutableList()
    if (endsWith('\n')) parts.removeAt(parts.size - 1)
    return parts.map { it.removeSuffix("\r") }
}
