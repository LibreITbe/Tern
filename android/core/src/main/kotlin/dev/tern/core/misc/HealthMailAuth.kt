package dev.tern.core.misc

/*
 * Port of `tern_core::health::mailauth`: judge a domain's published mail authentication
 * (SPF, DKIM, DMARC, MX) against common best practice.
 */

private fun asciiEqIgnoreCase(a: String, b: String): Boolean =
    a.length == b.length && a.indices.all { i ->
        val x = a[i]
        val y = b[i]
        x == y || (x.code < 128 && y.code < 128 && x.lowercaseChar() == y.lowercaseChar())
    }

private fun String.asciiLower(): String =
    String(CharArray(length) { val c = this[it]; if (c in 'A'..'Z') c + 32 else c })

private val WHITESPACE = Regex("\\s+")

private fun String.words(): List<String> = trim().split(WHITESPACE).filter { it.isNotEmpty() }

/** The TXT records that start with `v=<version>` (case-insensitive). */
private fun versioned(txts: List<String>, version: String): List<String> =
    txts.map { it.trim() }.filter { t ->
        t.length >= version.length &&
            asciiEqIgnoreCase(t.substring(0, version.length), version) &&
            t.getOrNull(version.length).let { it == null || it == ' ' || it == ';' }
    }

/** `tag=value` pairs of a DKIM / DMARC record (tags lower case). */
fun tags(record: String): List<Pair<String, String>> =
    record.split(';').mapNotNull { p ->
        val i = p.indexOf('=')
        if (i < 0) null else p.substring(0, i).trim().asciiLower() to p.substring(i + 1).trim()
    }

private fun tag(tags: List<Pair<String, String>>, name: String): String? =
    tags.firstOrNull { it.first == name }?.second

/** SPF (the domain's TXT records): one `v=spf1` record ending in `-all` (or `~all`), or
 *  delegating with `redirect=`. */
fun checkSpf(txts: List<String>): Finding {
    val spf = versioned(txts, "v=spf1")
    val record = when (spf.size) {
        0 -> return Finding(Level.PROBLEM, "spfMissing")
        1 -> spf[0]
        else -> return Finding(Level.PROBLEM, "spfMultiple").with(spf.joinToString("\n"))
    }
    val terms = record.words().drop(1).map { it.asciiLower() }
    val all = terms.lastOrNull { it.endsWith("all") }
    val finding = when {
        all == "-all" -> Finding(Level.OK, "spfStrict")
        all == "~all" -> Finding(Level.OK, "spfSoft")
        all == "all" || all == "+all" -> Finding(Level.PROBLEM, "spfPassAll")
        all != null -> Finding(Level.WARNING, "spfNeutral")
        terms.any { it.startsWith("redirect=") } -> Finding(Level.OK, "spfRedirect")
        else -> Finding(Level.WARNING, "spfNeutral")
    }
    return finding.with(record)
}

/** DMARC (TXT records of `_dmarc.<domain>`): p=quarantine or reject, with aggregate
 *  reports (`rua`), for all mail (`pct` 100). */
fun checkDmarc(txts: List<String>): Finding {
    val dmarc = versioned(txts, "v=DMARC1")
    val record = when (dmarc.size) {
        0 -> return Finding(Level.PROBLEM, "dmarcMissing")
        1 -> dmarc[0]
        else -> return Finding(Level.PROBLEM, "dmarcMultiple").with(dmarc.joinToString("\n"))
    }
    val t = tags(record)
    val policy = (tag(t, "p") ?: "").asciiLower()
    val pct = tag(t, "pct")?.let { p -> if (p.all { it in '0'..'9' }) p.toLongOrNull()?.takeIf { it <= 0xffffffffL } else null }
    val finding = when {
        policy != "quarantine" && policy != "reject" -> Finding(Level.WARNING, "dmarcMonitorOnly")
        tag(t, "rua").isNullOrEmpty() -> Finding(Level.WARNING, "dmarcNoReports")
        pct != null && pct < 100 -> Finding(Level.WARNING, "dmarcPartial")
        else -> Finding(Level.OK, "dmarcGood")
    }
    return finding.with(record)
}

/**
 * DKIM: the TXT records found per selector tried (`<selector>._domainkey.<domain>`).
 * `known` says whether the selectors are the ones the server signs with (from Stalwart or
 * seen in sent mail) or just common guesses.
 */
fun checkDkim(found: List<Pair<String, List<String>>>, known: Boolean): Finding {
    val good = ArrayList<String>()
    val revoked = ArrayList<String>()
    for ((selector, txts) in found) {
        val record = txts.firstOrNull { t ->
            t.contains("p=") && (t.trimStart().startsWith("v=DKIM1") || !t.contains("v="))
        } ?: continue
        val p = tag(tags(record), "p")
        if (!p.isNullOrEmpty()) good.add(selector) else revoked.add(selector)
    }
    val missing = found.map { it.first }.filter { it !in good && it !in revoked }
    return when {
        good.isNotEmpty() -> {
            if (known && missing.isNotEmpty()) {
                // The server signs with a selector that isn't published.
                Finding(Level.WARNING, "dkimSomeMissing").with(missing.joinToString(", "))
            } else {
                Finding(Level.OK, "dkimFound").with(good.joinToString(", "))
            }
        }
        revoked.isNotEmpty() -> Finding(Level.PROBLEM, "dkimRevoked").with(revoked.joinToString(", "))
        found.isEmpty() -> Finding(Level.WARNING, "dkimNoSelector")
        known -> Finding(Level.PROBLEM, "dkimMissing").with(missing.joinToString(", "))
        else -> Finding(Level.WARNING, "dkimNotFound").with(missing.joinToString(", "))
    }
}

/** MX: at least one mail host, and not the "null MX" (`0 .`, RFC 7505). */
fun checkMx(mx: List<String>): Finding {
    if (mx.isEmpty()) return Finding(Level.PROBLEM, "mxMissing")
    val hosts = mx.mapNotNull { it.words().getOrNull(1) }
    if (hosts.all { it.isEmpty() || it == "." } || mx.any { it.trim() == "0" }) {
        return Finding(Level.PROBLEM, "mxNull")
    }
    return Finding(Level.OK, "mxOk").with(mx.joinToString(", "))
}

/** DKIM selectors in `DKIM-Signature` headers that sign for `domain`. */
fun dkimSelectors(headers: List<String>, domain: String): List<String> {
    val out = ArrayList<String>()
    for (h in headers) {
        val t = tags(h.words().joinToString(" "))
        val d = tag(t, "d") ?: continue
        val s0 = tag(t, "s") ?: continue
        val s = s0.replace(" ", "")
        if (asciiEqIgnoreCase(d, domain) && validName(s) && s !in out) out.add(s)
    }
    return out
}
