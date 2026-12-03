package dev.tern.core.mail

/*
 * Port of `tern_core::typos`. Typos in mail addresses ("gmial.com", "outlook.con"): the
 * composer asks before sending, and a bounce offers the fixed address. Only well-known
 * mail domains ([SHARED_MAIL_DOMAINS]) and top-level domains that don't exist are
 * corrected; company domains can't be guessed.
 */

/** Endings that aren't top-level domains, and what was meant. */
private val TLD_FIXES = listOf(
    "con" to "com",
    "cmo" to "com",
    "ocm" to "com",
    "vom" to "com",
    "xom" to "com",
    "cpm" to "com",
    "comm" to "com",
    "coom" to "com",
    "nte" to "net",
    "nett" to "net",
    "ogr" to "org",
    "orgg" to "org",
    "nll" to "nl",
)

/** Edits (insert, delete, change, swap two neighbours) between two strings. */
private fun distance(a0: String, b0: String): Int {
    val a = a0.codePoints().toArray()
    val b = b0.codePoints().toArray()
    val d = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in 0..a.size) d[i][0] = i
    for (j in 0..b.size) d[0][j] = j
    for (i in 1..a.size) {
        for (j in 1..b.size) {
            val cost = if (a[i - 1] != b[j - 1]) 1 else 0
            var v = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = minOf(v, d[i - 2][j - 2] + 1)
            d[i][j] = v
        }
    }
    return d[a.size][b.size]
}

private fun nameOf(domain: String): String = domain.lastIndexOf('.').let { if (it < 0) domain else domain.substring(0, it) }

/**
 * The domain that was probably meant, if `domain` looks like a slip of a well-known one.
 * Short domains (me.com, web.de) are too close to real others to guess.
 */
fun fixDomain(input: String): String? {
    val domain = input.trim().trimEnd('.').lowercase()
    if (domain.isEmpty() || domain in SHARED_MAIL_DOMAINS) return null
    // A top-level domain that doesn't exist.
    val fixedTld = domain.lastIndexOf('.').takeIf { it >= 0 }?.let { dot ->
        val base = domain.substring(0, dot)
        val tld = domain.substring(dot + 1)
        TLD_FIXES.firstOrNull { it.first == tld }?.let { "$base.${it.second}" }
    }
    val base = fixedTld ?: domain
    if (base in SHARED_MAIL_DOMAINS) return base
    val len = base.charCount()
    if (len >= 8) {
        val most = if (len >= 11) 2 else 1
        val best = SHARED_MAIL_DOMAINS
            .filter { it.length >= 8 }
            // Only the country differs (hotmail.de, hotmail.it): real domains.
            .filter { nameOf(it) != nameOf(base) }
            .map { distance(base, it) to it }
            .filter { (n, _) -> n in 1..most }
            .minByOrNull { it.first }
        if (best != null) return best.second
    }
    return fixedTld
}

/** `address` with its domain fixed, if it has a likely typo. */
fun fixAddress(address: String): String? {
    val a = address.trim()
    val at = a.lastIndexOf('@')
    if (at < 0) return null
    val local = a.substring(0, at)
    if (local.isEmpty()) return null
    return fixDomain(a.substring(at + 1))?.let { "$local@$it" }
}
