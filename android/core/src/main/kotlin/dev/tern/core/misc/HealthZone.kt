package dev.tern.core.misc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::health::zone`: the DNS records Stalwart expects for a domain
 * (`x:Domain` `dnsZoneFile`, zone-file text) and their comparison with what DNS really has.
 */

/** One expected record from the zone file. */
@Serializable
data class ZoneRecord(
    /** Owner name without the trailing dot, lower case. */
    val name: String,
    val rtype: RecordType,
    /** TXT: the strings joined (as a DNS panel wants it); others: the data, host names
     *  without the trailing dot. */
    val value: String,
)

private sealed class Token {
    data class Word(val s: String) : Token()
    data class Quoted(val s: String) : Token()
    data object Open : Token()
    data object Close : Token()
}

private fun String.asciiLowerZ(): String =
    String(CharArray(length) { val c = this[it]; if (c in 'A'..'Z') c + 32 else c })

/** Split zone-file text into records: comments (`;`) dropped, parentheses join lines,
 *  quoted strings kept whole. Unknown types are skipped. */
fun parseZone(text: String): List<ZoneRecord> {
    val out = ArrayList<ZoneRecord>()
    val tokens = ArrayList<Token>()
    var depth = 0
    val lines = text.split('\n').map { it.removeSuffix("\r") }.let {
        if (text.endsWith('\n')) it.dropLast(1) else it
    }
    for (line in lines) {
        for (t in tokenize(line)) {
            when (t) {
                Token.Open -> depth += 1
                Token.Close -> depth = maxOf(0, depth - 1)
                else -> tokens.add(t)
            }
        }
        if (depth > 0) continue
        record(tokens)?.let { out.add(it) }
        tokens.clear()
    }
    record(tokens)?.let { out.add(it) }
    return out
}

/** Tokens of one line (an unclosed quote ends with the line). */
private fun tokenize(line: String): List<Token> {
    val out = ArrayList<Token>()
    var i = 0
    while (i < line.length) {
        val c = line[i++]
        when {
            c == ';' -> break
            c == '(' -> out.add(Token.Open)
            c == ')' -> out.add(Token.Close)
            c == '"' -> {
                val s = StringBuilder()
                while (i < line.length) {
                    val q = line[i++]
                    if (q == '\\') {
                        if (i < line.length) s.append(line[i++])
                    } else if (q == '"') {
                        break
                    } else {
                        s.append(q)
                    }
                }
                out.add(Token.Quoted(s.toString()))
            }
            c.isWhitespace() -> {}
            else -> {
                val w = StringBuilder().append(c)
                while (i < line.length) {
                    val n = line[i]
                    if (n.isWhitespace() || n == '(' || n == ')' || n == '"' || n == ';') break
                    w.append(n)
                    i++
                }
                out.add(Token.Word(w.toString()))
            }
        }
    }
    return out
}

private fun record(tokens: List<Token>): ZoneRecord? {
    val name = (tokens.firstOrNull() as? Token.Word)?.s ?: return null
    // [TTL] [class] type, in either order of TTL and class.
    var rtype: RecordType? = null
    var idx = 1
    while (idx < tokens.size) {
        val w = (tokens[idx++] as? Token.Word)?.s ?: return null
        if (w.all { it in '0'..'9' } || w.equals("IN", ignoreCase = true)) continue
        rtype = RecordType.parse(w) ?: return null
        break
    }
    if (rtype == null) return null
    val rest = tokens.drop(idx)
    val value = if (rtype == RecordType.TXT) {
        rest.joinToString("") {
            when (it) {
                is Token.Quoted -> it.s
                is Token.Word -> it.s
                else -> ""
            }
        }
    } else {
        hostData(
            rest.mapNotNull {
                when (it) {
                    is Token.Word -> it.s
                    is Token.Quoted -> it.s
                    else -> null
                }
            }.joinToString(" "),
        )
    }
    return ZoneRecord(name = name.trimEnd('.').asciiLowerZ(), rtype = rtype, value = value)
}

/** What a record is for (the UI explains each kind). */
fun purpose(r: ZoneRecord): String {
    val v = r.value.asciiLowerZ()
    val auto = r.name.startsWith("autoconfig.") || r.name.startsWith("autodiscover.") ||
        r.name.contains("ua-auto-config.")
    return when {
        r.rtype == RecordType.MX -> "mx"
        r.rtype == RecordType.TXT && r.name.contains("._domainkey.") -> "dkim"
        r.rtype == RecordType.TXT && v.startsWith("v=spf1") -> "spf"
        r.rtype == RecordType.TXT && v.startsWith("v=dmarc1") -> "dmarc"
        r.rtype == RecordType.TXT && v.startsWith("v=stsv1") -> "mtaSts"
        r.rtype == RecordType.TXT && v.startsWith("v=tlsrptv1") -> "tlsRpt"
        r.rtype == RecordType.SRV -> "srv"
        r.rtype == RecordType.CNAME && r.name.startsWith("mta-sts.") -> "mtaSts"
        (r.rtype == RecordType.CNAME || r.rtype == RecordType.TXT) && auto -> "autoconfig"
        else -> "other"
    }
}

/** How much a missing or different record matters: delivery and authentication records
 *  are problems, conveniences (SRV, autoconfig, MTA-STS, TLS reports) warnings. */
fun importance(r: ZoneRecord): Level = when (purpose(r)) {
    "mx", "spf", "dkim", "dmarc" -> Level.PROBLEM
    else -> Level.WARNING
}

@Serializable
enum class Match {
    /** DNS has the expected record. */
    @SerialName("same") SAME,

    /** DNS has a record of this kind, but with other data. */
    @SerialName("different") DIFFERENT,
    @SerialName("missing") MISSING,
}

/** Compare an expected record with the live records of its name and type. */
fun compare(expected: ZoneRecord, live: List<String>): Match {
    val kin = when (expected.rtype) {
        // Only the TXT records of the same kind (SPF next to site verifications…).
        RecordType.TXT -> {
            val family = txtFamily(expected.value)
            live.filter { txtFamily(it) == family }
        }
        else -> live
    }
    if (kin.isEmpty()) return Match.MISSING
    val want = normalize(expected.rtype, expected.value)
    return if (kin.any { normalize(expected.rtype, it) == want }) Match.SAME else Match.DIFFERENT
}

private val WS = Regex("\\s+")

private fun ws(s: String): List<String> = s.trim().split(WS).filter { it.isNotEmpty() }

/** `v=spf1`, `v=dkim1`… (lower case), or "" for TXT records without a version. */
private fun txtFamily(txt: String): String {
    val first = txt.trim().split(';', ' ').first()
    return when {
        first.asciiLowerZ().startsWith("v=") -> first.asciiLowerZ()
        txt.contains("p=") && txt.contains("k=") -> "v=dkim1" // DKIM keys may leave out v=
        else -> ""
    }
}

/** Comparable form: tag records as sorted tags, SPF as lower-case words, MX by host (the
 *  priority is the admin's choice), SRV by port and target. */
private fun normalize(rtype: RecordType, value: String): String = when (rtype) {
    RecordType.TXT -> {
        val fam = txtFamily(value)
        when {
            fam == "v=spf1" -> ws(value).joinToString(" ") { it.asciiLowerZ() }
            fam.isEmpty() -> value.trim()
            else -> tags(value)
                // Spaces inside base64 keys don't matter.
                .map { (k, v) -> "$k=${ws(v).joinToString("")}" }
                .sorted()
                .joinToString(";")
        }
    }
    RecordType.MX -> ws(hostData(value)).lastOrNull() ?: ""
    RecordType.SRV -> ws(hostData(value)).drop(2).joinToString(" ")
    else -> hostData(value)
}
