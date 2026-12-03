package dev.tern.core.misc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/*
 * Port of `tern_core::health::dns`: DNS-over-HTTPS (JSON API) for the health page's DNS
 * checks. Only used when the user asks ("Check DNS"): the resolver learns which domains
 * are looked up.
 */

/** The DoH resolvers the user can pick from (default Cloudflare). */
@Serializable
enum class Resolver {
    @SerialName("cloudflare") CLOUDFLARE,
    @SerialName("quad9") QUAD9,
    @SerialName("google") GOOGLE;

    /** The endpoint: JSON API (`?name=…&type=…`, `accept: application/dns-json`)
     *  or, see [wireFormat], RFC 8484 (`?dns=<base64url>`). */
    fun endpoint(): String = when (this) {
        CLOUDFLARE -> "https://cloudflare-dns.com/dns-query"
        QUAD9 -> "https://dns.quad9.net/dns-query"
        GOOGLE -> "https://dns.google/resolve"
    }

    /** Quad9 answers JSON only on port 5053 (often blocked), so it gets RFC 8484 DNS
     *  messages on 443 (`accept: application/dns-message`). */
    fun wireFormat(): Boolean = this == QUAD9

    companion object {
        val DEFAULT = CLOUDFLARE
    }
}

/** Record types the checks look up. */
@Serializable
enum class RecordType {
    A, AAAA, CNAME, MX, TXT, SRV;

    fun code(): Long = when (this) {
        A -> 1
        CNAME -> 5
        MX -> 15
        TXT -> 16
        AAAA -> 28
        SRV -> 33
    }

    /** "A", "AAAA", … */
    fun typeName(): String = name

    companion object {
        fun parse(s: String): RecordType? = when (s.uppercase()) {
            "A" -> A
            "AAAA" -> AAAA
            "CNAME" -> CNAME
            "MX" -> MX
            "TXT" -> TXT
            "SRV" -> SRV
            else -> null
        }
    }
}

/**
 * Parse a DoH JSON answer into the records of the asked type (TXT: the strings joined;
 * host names: lower case without the trailing dot). Empty: none (or the name doesn't
 * exist). NXDOMAIN is an empty answer; other failures (SERVFAIL, refused) are errors.
 */
fun parseDoh(json: ByteArray, rtype: RecordType): Result<List<String>> {
    val parsed = runCatching {
        val o = Json.parseToJsonElement(String(json, Charsets.UTF_8)) as JsonObject
        val status = (o["Status"] as JsonPrimitive).longOrNull!!
        val answer = (o["Answer"] as? JsonArray ?: JsonArray(emptyList())).map {
            val r = it as JsonObject
            ((r["type"] as JsonPrimitive).longOrNull!!) to (r["data"] as JsonPrimitive).contentOrNull!!
        }
        status to answer
    }.getOrElse { return Result.failure(Exception("unreadable DNS answer: ${it.message}")) }
    val (status, answer) = parsed
    when (status) {
        0L, 3L -> {}
        2L -> return Result.failure(Exception("DNS lookup failed: SERVFAIL"))
        5L -> return Result.failure(Exception("DNS lookup failed: REFUSED"))
        else -> return Result.failure(Exception("DNS lookup failed: status $status"))
    }
    return Result.success(
        answer
            // A TXT lookup of an alias also lists the CNAME on the way.
            .filter { it.first == rtype.code() }
            .map { (_, data) ->
                when (rtype) {
                    RecordType.TXT -> txtData(data)
                    RecordType.MX, RecordType.SRV, RecordType.CNAME -> hostData(data)
                    RecordType.A, RecordType.AAAA -> data.trim()
                }
            },
    )
}

/** TXT data as resolvers send it: `"part" "part"` (quoted, with `\"`, `\\` and `\DDD`
 *  escapes; Cloudflare, Quad9) or the bare text (Google). */
fun txtData(data0: String): String {
    val data = data0.trim()
    if (!data.startsWith('"')) return data
    val bytes = data.toByteArray(Charsets.UTF_8)
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    var quoted = false
    fun isDigit(b: Byte) = b in '0'.code.toByte()..'9'.code.toByte()
    while (i < bytes.size) {
        val c = bytes[i++]
        when {
            c == '"'.code.toByte() -> quoted = !quoted
            c == '\\'.code.toByte() && quoted -> {
                val digits = ArrayList<Byte>()
                while (digits.size < 3 && i < bytes.size && isDigit(bytes[i])) digits.add(bytes[i++])
                when {
                    digits.size == 3 -> {
                        val n = digits.fold(0) { a, d -> a * 10 + (d - '0'.code.toByte()) }
                        out.write(if (n <= 255) n else '?'.code)
                    }
                    digits.isEmpty() -> if (i < bytes.size) out.write(bytes[i++].toInt())
                    else -> digits.forEach { out.write(it.toInt()) }
                }
            }
            quoted -> out.write(c.toInt())
            else -> {} // spaces between the strings
        }
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

/** MX / SRV / CNAME data: lower case, host names without the trailing dot. */
fun hostData(data: String): String =
    data.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        .joinToString(" ") { it.trimEnd('.').lowercaseAscii() }

private fun String.lowercaseAscii(): String =
    String(CharArray(length) { val c = this[it]; if (c in 'A'..'Z') c + 32 else c })

/** An RFC 8484 GET query (`?dns=` value, base64url without padding) for `name` (checked
 *  with [validName]): ID 0, recursion desired. */
fun wireQuery(name: String, rtype: RecordType): String {
    val q = java.io.ByteArrayOutputStream()
    q.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
    for (label in name.trimEnd('.').split('.')) {
        val b = label.toByteArray(Charsets.UTF_8)
        q.write(b.size and 0xff)
        q.write(b)
    }
    q.write(0)
    val code = rtype.code().toInt()
    q.write((code shr 8) and 0xff)
    q.write(code and 0xff)
    q.write(byteArrayOf(0, 1)) // class IN
    return base64url(q.toByteArray())
}

internal fun base64url(data: ByteArray): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data)

/** Parse an RFC 8484 answer (a DNS message) into the same form as [parseDoh]. */
fun parseWire(msg: ByteArray, rtype: RecordType): Result<List<String>> {
    fun bad() = Result.failure<List<String>>(Exception("unreadable DNS answer"))
    fun u16At(i: Int): Int? =
        if (i >= 0 && i + 1 < msg.size) ((msg[i].toInt() and 0xff) shl 8) or (msg[i + 1].toInt() and 0xff) else null
    val flags = u16At(2) ?: return bad()
    when (val rc = flags and 0x0f) {
        0, 3 -> {}
        2 -> return Result.failure(Exception("DNS lookup failed: SERVFAIL"))
        5 -> return Result.failure(Exception("DNS lookup failed: REFUSED"))
        else -> return Result.failure(Exception("DNS lookup failed: status $rc"))
    }
    val questions = u16At(4) ?: return bad()
    val answers = u16At(6) ?: return bad()
    var pos = 12
    repeat(questions) {
        pos = (readName(msg, pos) ?: return bad()).second + 4
    }
    val out = ArrayList<String>()
    repeat(answers) {
        pos = (readName(msg, pos) ?: return bad()).second
        val t = u16At(pos) ?: return bad()
        val len = u16At(pos + 8) ?: return bad()
        val start = pos + 10
        if (start + len > msg.size) return bad()
        val data = msg.copyOfRange(start, start + len)
        pos = start + len
        if (t.toLong() != rtype.code()) return@repeat
        fun nameAt(i: Int): String? = readName(msg, start + i)?.first
        fun field(i: Int): Int? = u16At(start + i)
        out.add(
            when (rtype) {
                RecordType.TXT -> {
                    val text = java.io.ByteArrayOutputStream()
                    var i = 0
                    while (i < data.size) {
                        val n = data[i].toInt() and 0xff
                        if (i + 1 + n > data.size) return bad()
                        text.write(data, i + 1, n)
                        i += 1 + n
                    }
                    String(text.toByteArray(), Charsets.UTF_8)
                }
                RecordType.MX -> "${field(0) ?: return bad()} ${nameAt(2) ?: return bad()}"
                RecordType.SRV ->
                    "${field(0) ?: return bad()} ${field(2) ?: return bad()} ${field(4) ?: return bad()} ${nameAt(6) ?: return bad()}"
                RecordType.CNAME -> nameAt(0) ?: return bad()
                RecordType.A -> data.joinToString(".") { (it.toInt() and 0xff).toString() }
                RecordType.AAAA -> data.toList().chunked(2).joinToString(":") { c ->
                    val hi = c[0].toInt() and 0xff
                    val lo = if (c.size > 1) c[1].toInt() and 0xff else 0
                    Integer.toHexString((hi shl 8) or lo)
                }
            },
        )
    }
    return Result.success(out)
}

/** A (possibly compressed) name at `pos`: (lower case, no trailing dot; position after it
 *  in the message). */
private fun readName(msg: ByteArray, pos0: Int): Pair<String, Int>? {
    var pos = pos0
    val labels = ArrayList<String>()
    var end: Int? = null
    repeat(128) {
        if (pos !in msg.indices) return null
        val len = msg[pos].toInt() and 0xff
        if (len == 0) return labels.joinToString(".") to (end ?: (pos + 1))
        if (len and 0xc0 == 0xc0) {
            if (pos + 1 !in msg.indices) return null
            val target = ((len and 0x3f) shl 8) or (msg[pos + 1].toInt() and 0xff)
            if (end == null) end = pos + 2
            pos = target
            return@repeat
        }
        if (pos + 1 + len > msg.size) return null
        labels.add(String(msg, pos + 1, len, Charsets.UTF_8).lowercaseAscii())
        pos += 1 + len
    }
    return null // a pointer loop
}

/** A DNS name Tern may send to a resolver: letters, digits, `-` and `_` labels of up to
 *  63 characters, at most 253 in all. */
fun validName(name0: String): Boolean {
    val name = name0.trimEnd('.')
    val bytes = name.toByteArray(Charsets.UTF_8).size
    return name.isNotEmpty() && bytes <= 253 &&
        name.split('.').all { l ->
            l.isNotEmpty() && l.toByteArray(Charsets.UTF_8).size <= 63 &&
                l.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        }
}
