package dev.tern.core.jmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit

/**
 * Port of `tern_jmap::health`: what the "My server" page asks the server — the
 * session document, the TLS certificate, DKIM signatures in recent mail, and (for
 * administrators) Stalwart's management API (`urn:stalwart:jmap`), read only.
 * Also the two pure parsers it returns (`tern_core::health::cert::parse_certificate`
 * and `zone::parse_zone`).
 *
 * Stalwart v1.2 (verified): every user's session lists `urn:stalwart:jmap`, but
 * the `x:Domain` methods answer `forbidden` for non-admins, so admin rights are detected by
 * trying `x:Domain/query`. The version isn't exposed (the Sieve `implementation`
 * says "Stalwart v1.0.0"), so only the name is shown.
 */

/** What the session document says about the server. */
@Serializable
data class SessionFacts(
    /** Session-wide capabilities plus the mail account's own. */
    val capabilities: List<String>,
    /** The server software, if it names itself. */
    val software: String?,
    /** Push over WebSocket offered (Tern uses EventSource either way). */
    val websocketPush: Boolean,
)

/** Parse a session document (`accountId`: the mail account). */
fun sessionFacts(session: JsonObject, accountId: String): SessionFacts {
    val keys = { v: JsonObject? -> v?.keys?.toList().orEmpty() }
    val caps = (keys(session.o("capabilities")) +
        keys(session.o("accounts")?.o(accountId)?.o("accountCapabilities"))).sorted().distinct()
    val software = session.o("capabilities")?.o(Cap.SIEVE)?.s("implementation")
        ?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.ifEmpty { null }
    val ws = session.o("capabilities")?.o("urn:ietf:params:jmap:websocket")?.b("supportsPush") == true
    return SessionFacts(caps, software, ws)
}

/** Administrator's view of the server (Stalwart's management API). */
@Serializable
data class AdminOverview(
    val domains: List<AdminDomain>,
    /** null: the server didn't let us read it. */
    val queue: QueueSummary?,
    val reports: ReportCounts?,
    val storage: ServerStorage?,
)

@Serializable
data class AdminDomain(
    val name: String,
    /** `@type` of `certificateManagement` ("Manual", "Automatic"…). */
    val certificateManagement: String,
    val dnsManagement: String,
    val dkimManagement: String,
    /** The records Stalwart expects (`dnsZoneFile`). */
    val zone: List<ZoneRecord>,
)

/** The outgoing queue (`x:QueuedMessage`), counted per recipient. */
@Serializable
data class QueueSummary(
    val messages: Long = 0,
    val scheduled: Long = 0,
    val temporaryFailures: Long = 0,
    val permanentFailures: Long = 0,
    /** Oldest message still queued (Unix seconds). */
    val oldest: Long? = null,
    /** Recipient domains with failed attempts (no addresses), most retried first. */
    val failing: List<QueueFailure> = emptyList(),
)

@Serializable
data class QueueFailure(
    val domain: String,
    val status: String,
    val retries: Long,
    /** The server's reason, as far as the status carries one. */
    val reason: String?,
)

/** Reports other servers sent about the domains (received and stored). */
@Serializable
data class ReportCounts(val dmarc: Long, val tls: Long, val arf: Long)

/** Disk use of all accounts (`x:Account` `usedDiskQuota`). */
@Serializable
data class ServerStorage(
    val used: Long,
    val accounts: Long,
    /** More accounts than were added up. */
    val partial: Boolean,
)

private const val QUEUE_PAGE = 200
private const val MAX_FAILURES = 10
private const val ACCOUNT_PAGE = 500
private const val ACCOUNT_PAGES = 20
private const val DKIM_SAMPLE = 50

private val ADMIN_USING = listOf(Cap.STALWART)

/** The session document as the server sends it now. */
suspend fun JmapClient.sessionFacts(): SessionFacts {
    val s = connect()
    return sessionFacts(s.raw, s.mailAccountId ?: "")
}

/** A part the login may not read (method error) is null. */
private suspend fun <T> optional(block: suspend () -> T): T? = try {
    block()
} catch (e: JmapException.Rejected) {
    null
}

/**
 * Stalwart's management view, if this login may read it (null: not an
 * administrator, or not Stalwart). Parts the login may not read are null.
 */
suspend fun JmapClient.adminOverview(): AdminOverview? {
    val r = try {
        JRaw.calls(
            this, ADMIN_USING,
            "x:Domain/query" to JsonObject(emptyMap()),
            "x:Domain/get" to jsonOf(
                "#ids" to resultOf("c0", "x:Domain/query", "/ids"),
                "properties" to listOf("name", "certificateManagement", "dnsManagement", "dkimManagement", "dnsZoneFile"),
            ),
        )
    } catch (e: JmapException.Rejected) {
        // forbidden (not an admin), unknownMethod (not Stalwart), …
        return null
    }
    val domains = r[1].a("list").orEmpty().mapNotNull { it.obj() }.map(::adminDomain)
    return AdminOverview(
        domains = domains,
        queue = optional { queueSummary() },
        reports = optional { reportCounts() },
        storage = optional { serverStorage() },
    )
}

private suspend fun JmapClient.queueSummary(): QueueSummary {
    val r = JRaw.calls(
        this, ADMIN_USING,
        "x:QueuedMessage/query" to jsonOf("calculateTotal" to true, "limit" to QUEUE_PAGE),
        "x:QueuedMessage/get" to jsonOf(
            "#ids" to resultOf("c0", "x:QueuedMessage/query", "/ids"),
            "properties" to listOf("createdAt", "recipients"),
        ),
    )
    return summarizeQueue(r[0], r[1])
}

private suspend fun JmapClient.reportCounts(): ReportCounts {
    val q = { jsonOf("calculateTotal" to true, "limit" to 1) }
    val r = JRaw.calls(
        this, ADMIN_USING,
        "x:DmarcExternalReport/query" to q(),
        "x:TlsExternalReport/query" to q(),
        "x:ArfExternalReport/query" to q(),
    )
    val total = { o: JsonObject -> o.l("total") ?: 0 }
    return ReportCounts(total(r[0]), total(r[1]), total(r[2]))
}

private suspend fun JmapClient.serverStorage(): ServerStorage {
    var used = 0L
    var accounts = 0L
    for (page in 0 until ACCOUNT_PAGES) {
        val r = JRaw.calls(
            this, ADMIN_USING,
            "x:Account/query" to jsonOf("position" to page * ACCOUNT_PAGE, "limit" to ACCOUNT_PAGE, "calculateTotal" to true),
            // Only the counter: never credentials or settings.
            "x:Account/get" to jsonOf(
                "#ids" to resultOf("c0", "x:Account/query", "/ids"),
                "properties" to listOf("usedDiskQuota"),
            ),
        )
        val list = r[1].a("list").orEmpty().mapNotNull { it.obj() }
        accounts += list.size
        used += list.sumOf { it.l("usedDiskQuota")?.takeIf { n -> n >= 0 } ?: 0 }
        val total = r[0].l("total") ?: 0
        if (list.isEmpty() || accounts >= total) return ServerStorage(used, accounts, false)
    }
    return ServerStorage(used, accounts, true)
}

/**
 * The `DKIM-Signature` headers of the most recent emails (any folder): mail from
 * the user's own domain that went through the internet carries the selectors the
 * server signs with.
 */
suspend fun JmapClient.recentDkimSignatures(): List<String> {
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, listOf(Cap.MAIL),
        "Email/query" to jsonOf(
            "accountId" to account, "limit" to DKIM_SAMPLE,
            "sort" to listOf(mapOf("property" to "receivedAt", "isAscending" to false)),
        ),
        "Email/get" to jsonOf(
            "accountId" to account, "#ids" to resultOf("c0", "Email/query", "/ids"),
            "properties" to listOf("header:DKIM-Signature:asText:all"),
        ),
    )
    return r[1].a("list").orEmpty().mapNotNull { it.obj() }
        .flatMap { JRaw.strings(it["header:DKIM-Signature:asText:all"]) }
}

private val defaultHealthHttp: OkHttpClient = OkHttpClient.Builder()
    .callTimeout(30, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .cookieJar(CookieJar.NO_COOKIES)
    .build()

/**
 * The leaf certificate the server presents (null: plain http, e.g. a local test
 * server). An invalid certificate fails the handshake: that error.
 */
suspend fun tlsCertificate(serverUrl: String, http: OkHttpClient = defaultHealthHttp): CertInfo? = withContext(Dispatchers.IO) {
    val url = serverUrl.toHttpUrlOrNull() ?: throw JmapException.Protocol("that isn't a server address")
    if (url.scheme != "https") return@withContext null
    val target = url.resolve("/.well-known/jmap") ?: throw JmapException.Protocol("that isn't a server address")
    val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    val resp = try {
        client.newCall(Request.Builder().url(target).head().build()).execute()
    } catch (e: IOException) {
        throw JmapException.Network(e.message ?: "no connection", e)
    }
    val der = resp.use { (it.handshake?.peerCertificates?.firstOrNull() as? X509Certificate)?.encoded }
        ?: throw JmapException.Protocol("the server sent no certificate")
    parseCertificate(der) ?: throw JmapException.Protocol("unreadable certificate")
}

private fun typeOf(v: JsonObject?): String = v?.s("@type") ?: ""

internal fun adminDomain(d: JsonObject) = AdminDomain(
    name = d.s("name") ?: "",
    certificateManagement = typeOf(d.o("certificateManagement")),
    dnsManagement = typeOf(d.o("dnsManagement")),
    dkimManagement = typeOf(d.o("dkimManagement")),
    zone = parseZone(d.s("dnsZoneFile") ?: ""),
)

/**
 * Count a queue page (`x:QueuedMessage/query` + `get`). Stalwart v1.2 (verified):
 * `recipients` maps each address to `{retryCount, queueName, status: {"@type":
 * "Scheduled" | "Completed" | "TemporaryFailure" | "PermanentFailure", …}}`. Only
 * recipient domains leave this function.
 */
fun summarizeQueue(query: JsonObject, get: JsonObject): QueueSummary {
    val list = get.a("list").orEmpty().mapNotNull { it.obj() }
    var scheduled = 0L
    var temporary = 0L
    var permanent = 0L
    var oldest: Long? = null
    val failing = mutableListOf<QueueFailure>()
    for (m in list) {
        m.s("createdAt")?.let { val t = JRaw.parseUtc(it); oldest = oldest?.let { o -> minOf(o, t) } ?: t }
        for ((address, rv) in m.o("recipients").orEmpty()) {
            val r = rv.obj()
            val status = typeOf(r?.o("status"))
            when (status) {
                "TemporaryFailure" -> temporary++
                "PermanentFailure" -> permanent++
                "Completed" -> {}
                else -> scheduled++
            }
            val retries = r?.l("retryCount")?.takeIf { it >= 0 } ?: 0
            if (status.endsWith("Failure") || retries > 0) {
                val domain = address.substringAfterLast('@', "")
                failing += QueueFailure(domain.lowercase(), status, retries, reason(r?.get("status")))
            }
        }
    }
    val seen = HashSet<String>()
    val failures = failing.sortedByDescending { it.retries }.filter { seen.add(it.domain) }.take(MAX_FAILURES)
    return QueueSummary(
        messages = query.l("total") ?: list.size.toLong(),
        scheduled = scheduled,
        temporaryFailures = temporary,
        permanentFailures = permanent,
        oldest = oldest,
        failing = failures,
    )
}

/** A failure status's explanation: its text fields (the shape isn't documented). */
private fun reason(status: JsonElement?): String? {
    val out = mutableListOf<String>()
    fun texts(v: JsonElement?) {
        when (v) {
            is JsonPrimitive -> if (v.isString) out += v.content else if (v.content != "null" && v.content != "true" && v.content != "false") out += v.content
            is JsonObject -> v.filterKeys { it != "@type" }.values.forEach(::texts)
            is JsonArray -> v.forEach(::texts)
            else -> {}
        }
    }
    texts(status)
    val text = out.joinToString(" ").let { s -> if (s.codePointCount(0, s.length) > 300) s.substring(0, s.offsetByCodePoints(0, 300)) else s }
    return text.ifEmpty { null }
}

// --- tern_core::health::cert ---------------------------------------------------

/** What the health page shows about a server certificate. */
@Serializable
data class CertInfo(
    /** Organisation and common name of the issuer, e.g. "Let's Encrypt (R11)". */
    val issuer: String,
    /** Common name of the certificate itself. */
    val subject: String,
    /** Unix seconds. */
    val notBefore: Long,
    val notAfter: Long,
)

private class Der(val tag: Int, val content: ByteArray, val rest: ByteArray)

/** One DER element: (tag, contents, rest of the input). */
private fun element(input: ByteArray): Der? {
    if (input.size < 2) return null
    val tag = input[0].toInt() and 0xff
    val first = input[1].toInt() and 0xff
    var pos = 2
    val len: Long
    if (first < 0x80) {
        len = first.toLong()
    } else {
        val n = first and 0x7f
        if (n == 0 || n > 4 || input.size - pos < n) return null // indefinite or absurd lengths don't occur in DER
        var l = 0L
        repeat(n) { l = (l shl 8) or (input[pos + it].toLong() and 0xff) }
        len = l
        pos += n
    }
    if (input.size - pos < len) return null
    val end = pos + len.toInt()
    return Der(tag, input.copyOfRange(pos, end), input.copyOfRange(end, input.size))
}

private const val SEQUENCE = 0x30
private const val SET = 0x31
private const val OID = 0x06
private val OID_CN = byteArrayOf(0x55, 0x04, 0x03)
private val OID_O = byteArrayOf(0x55, 0x04, 0x0a)

/** Parse a DER certificate (the leaf a TLS server presented). */
fun parseCertificate(der: ByteArray): CertInfo? {
    val cert = element(der)?.takeIf { it.tag == SEQUENCE } ?: return null
    val tbs = element(cert.content)?.takeIf { it.tag == SEQUENCE } ?: return null
    var rest = tbs.content
    // Optional [0] version.
    val v = element(rest) ?: return null
    if (v.tag == 0xa0) rest = v.rest
    rest = element(rest)?.rest ?: return null // serial
    rest = element(rest)?.rest ?: return null // algorithm
    val issuer = element(rest)?.takeIf { it.tag == SEQUENCE } ?: return null
    val validity = element(issuer.rest)?.takeIf { it.tag == SEQUENCE } ?: return null
    val subject = element(validity.rest)?.takeIf { it.tag == SEQUENCE } ?: return null
    val from = element(validity.content) ?: return null
    val until = element(from.rest) ?: return null
    val o = namePart(issuer.content, OID_O)
    val cn = namePart(issuer.content, OID_CN)
    return CertInfo(
        issuer = when {
            o != null && cn != null && o != cn -> "$o ($cn)"
            o != null -> o
            cn != null -> cn
            else -> ""
        },
        subject = namePart(subject.content, OID_CN) ?: "",
        notBefore = derTime(from.tag, from.content) ?: return null,
        notAfter = derTime(until.tag, until.content) ?: return null,
    )
}

/** The first value of an attribute (`oid`) in a Name (SEQUENCE OF SET OF SEQUENCE { OID, value }). */
private fun namePart(name: ByteArray, oid: ByteArray): String? {
    var n = name
    while (true) {
        val set = element(n) ?: return null
        n = set.rest
        if (set.tag != SET) continue
        var attrs = set.content
        while (true) {
            val attr = element(attrs) ?: break
            attrs = attr.rest
            val id = element(attr.content) ?: continue
            if (id.tag != OID || !id.content.contentEquals(oid)) continue
            val value = element(id.rest) ?: return null
            return if (value.tag == 0x1e) String(value.content, Charsets.UTF_16BE) else String(value.content, Charsets.UTF_8)
        }
    }
}

/** UTCTime (0x17, YYMMDDHHMMSSZ) or GeneralizedTime (0x18, YYYYMMDDHHMMSSZ) as Unix seconds. */
internal fun derTime(tag: Int, v: ByteArray): Long? {
    val s = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(v)).toString() }.getOrNull() ?: return null
    if (!s.endsWith('Z')) return null
    val body = s.dropLast(1)
    val (year, rest) = when (tag) {
        0x17 -> {
            val yy = body.take(2).takeIf { it.length == 2 && it.all(Char::isDigit) }?.toLong() ?: return null
            (if (yy >= 50) 1900 + yy else 2000 + yy) to body.drop(2)
        }
        0x18 -> (body.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }?.toLong() ?: return null) to body.drop(4)
        else -> return null
    }
    if (rest.length < 10 || !rest.all { it in '0'..'9' }) return null
    val n = { i: Int -> rest.substring(i, i + 2).toLong() }
    val mo = n(0)
    val d = n(2)
    val h = n(4)
    val mi = n(6)
    val sec = n(8)
    if (mo !in 1..12 || d !in 1..31) return null
    return dev.tern.core.filters.daysFromCivil(year, mo, d) * 86_400 + h * 3600 + mi * 60 + sec
}

// --- tern_core::health::zone (the parser) -------------------------------------

/** One expected record from the zone file. */
@Serializable
data class ZoneRecord(
    /** Owner name without the trailing dot, lower case. */
    val name: String,
    /** "A", "AAAA", "CNAME", "MX", "TXT" or "SRV". */
    val rtype: String,
    /** TXT: the strings joined; others: the data, host names without the trailing dot. */
    val value: String,
)

private val RECORD_TYPES = setOf("A", "AAAA", "CNAME", "MX", "TXT", "SRV")

private sealed class Token {
    data class Word(val s: String) : Token()
    data class Quoted(val s: String) : Token()
    data object Open : Token()
    data object Close : Token()
}

/**
 * Split zone-file text into records: comments (`;`) dropped, parentheses join
 * lines, quoted strings kept whole. Unknown types are skipped.
 */
fun parseZone(text: String): List<ZoneRecord> {
    val out = mutableListOf<ZoneRecord>()
    val tokens = mutableListOf<Token>()
    var depth = 0
    for (line in text.lines()) {
        for (t in tokenize(line)) {
            when (t) {
                Token.Open -> depth++
                Token.Close -> depth = maxOf(0, depth - 1)
                else -> tokens += t
            }
        }
        if (depth > 0) continue
        record(tokens)?.let { out += it }
        tokens.clear()
    }
    record(tokens)?.let { out += it }
    return out
}

/** Tokens of one line (an unclosed quote ends with the line). */
private fun tokenize(line: String): List<Token> {
    val out = mutableListOf<Token>()
    var i = 0
    while (i < line.length) {
        val c = line[i++]
        when {
            c == ';' -> break
            c == '(' -> out += Token.Open
            c == ')' -> out += Token.Close
            c == '"' -> {
                val s = StringBuilder()
                while (i < line.length) {
                    val q = line[i++]
                    if (q == '\\') { if (i < line.length) s.append(line[i++]) } else if (q == '"') break else s.append(q)
                }
                out += Token.Quoted(s.toString())
            }
            c.isWhitespace() -> {}
            else -> {
                val w = StringBuilder().append(c)
                while (i < line.length && !line[i].isWhitespace() && line[i] !in "()\";") w.append(line[i++])
                out += Token.Word(w.toString())
            }
        }
    }
    return out
}

private fun record(tokens: List<Token>): ZoneRecord? {
    val name = (tokens.firstOrNull() as? Token.Word)?.s ?: return null
    var idx = 1
    // [TTL] [class] type, in either order of TTL and class.
    var rtype: String? = null
    while (idx < tokens.size) {
        val w = (tokens[idx++] as? Token.Word)?.s ?: return null
        if (w.all { it in '0'..'9' } || w.equals("IN", ignoreCase = true)) continue
        rtype = w.uppercase().takeIf { it in RECORD_TYPES } ?: return null
        break
    }
    val type = rtype ?: return null
    val rest = tokens.drop(idx)
    val value = if (type == "TXT") {
        rest.joinToString("") { (it as? Token.Quoted)?.s ?: (it as? Token.Word)?.s ?: "" }
    } else {
        rest.mapNotNull { (it as? Token.Word)?.s ?: (it as? Token.Quoted)?.s }.joinToString(" ")
            .trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .joinToString(" ") { it.trimEnd('.').lowercase() }
    }
    return ZoneRecord(name.trimEnd('.').lowercase(), type, value)
}
