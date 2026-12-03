package dev.tern.core.mail

import dev.tern.core.model.Address

/*
 * Port of the address helpers in `tern_core::compose` (recipient fields, address checks,
 * subject prefixes), needed by mailto, category and bounce.
 */

class AddressException(val item: String) : IllegalArgumentException("not a valid email address: $item")

/**
 * Parse a recipient field like `Alice <a@x.org>, "Doe, John" <j@d.org>, b@y.org`.
 * Fails with [AddressException] on the first invalid item.
 */
fun parseAddresses(input: String): Result<List<Address>> {
    val out = ArrayList<Address>()
    for (raw in splitOutsideQuotes(input)) {
        val item = raw.trim()
        if (item.isEmpty()) continue
        val lt = item.lastIndexOf('<')
        val (name, email) = if (lt >= 0 && item.endsWith('>')) {
            val name = item.substring(0, lt).trim().trim('"').trim()
            name.ifEmpty { null } to item.substring(lt + 1, item.length - 1).trim()
        } else {
            null to item
        }
        if (!isValidEmail(email)) return Result.failure(AddressException(item))
        out.add(Address(name = name, email = email))
    }
    return Result.success(out)
}

/** Split on `,` / `;` outside quotes and angle brackets. */
internal fun splitOutsideQuotes(input: String): List<String> {
    val parts = ArrayList<String>()
    var start = 0
    var quoted = false
    var angle = false
    for ((i, c) in input.withIndex()) {
        when {
            c == '"' -> quoted = !quoted
            c == '<' && !quoted -> angle = true
            c == '>' && !quoted -> angle = false
            (c == ',' || c == ';') && !quoted && !angle -> {
                parts.add(input.substring(start, i))
                start = i + 1
            }
        }
    }
    parts.add(input.substring(start))
    return parts
}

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

/** `Re: ` / `Fwd: ` prefix unless already present (case-insensitive). */
fun prefixedSubject(prefix: String, subject: String): String {
    val trimmed = subject.trim()
    val lower = trimmed.lowercase()
    val p = prefix.lowercase()
    return if (lower.startsWith("$p:") || (p == "fwd" && lower.startsWith("fw:"))) {
        trimmed
    } else {
        "$prefix: $trimmed"
    }
}
