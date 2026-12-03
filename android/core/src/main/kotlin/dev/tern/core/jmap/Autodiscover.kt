package dev.tern.core.jmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.defaultPort
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Port of `tern_jmap::autodiscover`: finding the JMAP server from an email address,
 * so signing in needs only the address and a password.
 *
 * Stalwart (v1.2, verified) answers Thunderbird autoconfig and Outlook autodiscover
 * with IMAP/POP/SMTP and DAV entries but no JMAP one; their host name is still the
 * server. Its `/.well-known/jmap` redirects (307) to `/jmap/session`, which answers
 * without credentials with the capabilities: that is how a candidate is
 * recognised, so nothing secret is sent while searching.
 *
 * It also serves PACC (draft-ietf-mailmaint-pacc,
 * `https://ua-auto-config.<domain>/.well-known/user-agent-configuration.json`), the
 * only format that names JMAP: `protocols.jmap.url` and `authentication`
 * (`password`, `oauth-public`). Its DNS digest isn't checked (no DNS lookups); the
 * JMAP check still applies.
 *
 * Candidates, in order: PACC's JMAP server, the domain itself, the hosts named by
 * autoconfig, then by autodiscover, then `mail.<domain>` and `jmap.<domain>`. Only
 * https, only the user's own domain and the hosts it names (no outside database,
 * no public DNS service), no redirects to other hosts, no SRV lookups.
 */

/** Configuration documents are small; anything bigger isn't one. */
private const val MAX_BODY = 64 * 1024

/** Host names taken from one document. */
private const val MAX_HOSTS = 4

/** How the server was found (the login screen can say so). */
@Serializable
enum class Via {
    @SerialName("pacc") PACC,
    @SerialName("domain") DOMAIN,
    @SerialName("autoconfig") AUTOCONFIG,
    @SerialName("autodiscover") AUTODISCOVER,
    @SerialName("guess") GUESS,
}

/** Sign-in methods a PACC document offers. */
@Serializable
data class SignIn(val password: Boolean, val oauth: Boolean)

data class Discovered(
    /** The server URL without a trailing slash (`https://mail.example.com[:port]`). */
    val server: String,
    val via: Via,
    /** What the domain's PACC document says about signing in (null: no document). */
    val signIn: SignIn?,
)

/** The useful part of a PACC document: the JMAP session URL's host[:port] and the sign-in methods. */
internal data class Pacc(val jmap: String?, val signIn: SignIn)

internal fun parsePacc(doc: String): Pacc? {
    val v = runCatching { TernJson.parseToJsonElement(doc) }.getOrNull().obj() ?: return null
    val jmap = v.o("protocols")?.o("jmap")?.s("url")?.toHttpUrlOrNull()
        ?.takeIf { it.scheme == "https" && it.username.isEmpty() && it.password.isEmpty() }
        ?.let { u ->
            val host = publicHost(u.host) ?: return@let null
            if (u.port == defaultPort(u.scheme)) host else "$host:${u.port}"
        }
    val auth = v.o("authentication") ?: return null
    return Pacc(jmap, SignIn(password = auth.b("password") ?: false, oauth = auth["oauth-public"] is kotlinx.serialization.json.JsonObject))
}

/** The mail domain of an address ("Alice@Example.COM " → "example.com"), if a plausible public host name. */
fun emailDomain(email: String): String? {
    val e = email.trim()
    val at = e.lastIndexOf('@')
    if (at <= 0) return null
    return publicHost(e.substring(at + 1))
}

/**
 * A host name worth asking: a domain (IDN → punycode) with a dot, not an IP
 * address or a local-only name.
 */
internal fun publicHost(host: String): String? {
    val h = host.trim().trimEnd('.')
    if (h.isEmpty() || h.any { it in "/:@?#\\ " }) return null
    val ascii = runCatching { java.net.IDN.toASCII(h.lowercase(), java.net.IDN.ALLOW_UNASSIGNED) }.getOrNull()?.lowercase()
        ?: return null
    val labels = ascii.split('.')
    if (labels.any { l -> l.isEmpty() || !l.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } }) return null
    // A numeric last label makes it an IPv4 address (as URL parsers read it).
    val last = labels.last()
    if (last.all { it.isDigit() } || last.startsWith("0x")) return null
    val local = ascii.endsWith(".localhost") || ascii.endsWith(".local") || ascii.endsWith(".internal")
    return if (ascii.contains('.') && !local) ascii else null
}

private val defaultDiscoveryHttp: OkHttpClient = OkHttpClient.Builder()
    .callTimeout(8, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .cookieJar(CookieJar.NO_COOKIES)
    .build()

/** Find the JMAP server for `email`; null when nothing answered as one. */
suspend fun discoverServer(email: String, http: OkHttpClient = defaultDiscoveryHttp): Discovered? {
    val domain = emailDomain(email) ?: return null
    return ServerFinder(http) { host -> "https://$host" }.run(email.trim(), domain)
}

/** A server URL as Tern keeps it: https (http only to this computer), no path. */
private fun serverUrlOf(s: String): String? {
    val u = s.toHttpUrlOrNull() ?: return null
    if (u.username.isNotEmpty() || u.password.isNotEmpty()) return null
    val loopback = u.host == "localhost" || u.host == "127.0.0.1" || u.host == "::1" || u.host.startsWith("127.")
    if (u.scheme != "https" && !(u.scheme == "http" && loopback)) return null
    return u.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')
}

/** The search, with the host → base URL step replaceable (tests point every host at local mock servers). */
internal class ServerFinder(http: OkHttpClient, private val base: (String) -> String) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES).build()

    suspend fun run(email: String, domain: String): Discovered? = coroutineScope {
        // Step 1: PACC, the domain itself, and the other configuration documents.
        val acQuery = "emailaddress=${urlEncode(email)}"
        val autoconfig = "${base("autoconfig.$domain")}/mail/config-v1.1.xml?$acQuery"
        val wellKnown = "${base(domain)}/.well-known/autoconfig/mail/config-v1.1.xml?$acQuery"
        val paccUrl = "${base("ua-auto-config.$domain")}/.well-known/user-agent-configuration.json"
        val paccDoc = async { getText(paccUrl) }
        val direct = async { isJmap(domain) }
        val ac1 = async { getText(autoconfig) }
        val ac2 = async { getText(wellKnown) }
        val ad = async { autodiscover(domain, email) }
        val pacc = paccDoc.await()?.let(::parsePacc)
        val signIn = pacc?.signIn
        // PACC names the JMAP server itself (with its port); still checked.
        val authority = pacc?.jmap
        if (authority != null && isJmap(authority)) return@coroutineScope found(authority, Via.PACC, signIn)
        if (direct.await()) return@coroutineScope found(domain, Via.DOMAIN, signIn)

        // Step 2: every host they name, then the usual names, checked at once.
        val candidates = mutableListOf<Pair<String, Via>>()
        val add = { host: String, via: Via ->
            if (host != domain && candidates.none { it.first == host }) candidates += host to via
        }
        for (doc in listOfNotNull(ac1.await(), ac2.await())) {
            for (host in autoconfigHosts(doc, domain)) add(host, Via.AUTOCONFIG)
        }
        for (host in ad.await()?.let(::autodiscoverHosts).orEmpty()) add(host, Via.AUTODISCOVER)
        add("mail.$domain", Via.GUESS)
        add("jmap.$domain", Via.GUESS)
        val answers = candidates.map { (host, _) -> async { isJmap(host) } }.awaitAll()
        val hit = candidates.zip(answers).firstOrNull { it.second }?.first ?: return@coroutineScope null
        found(hit.first, hit.second, signIn)
    }

    private fun found(host: String, via: Via, signIn: SignIn?): Discovered? =
        serverUrlOf(base(host))?.let { Discovered(it, via, signIn) }

    private suspend fun send(req: Request): Response? = withContext(Dispatchers.IO) {
        runCatching { http.newCall(req).execute() }.getOrNull()
    }

    /**
     * `/.well-known/jmap` (at most two redirects on the same host) ends in a session
     * document with the core capability, or asks for credentials.
     */
    suspend fun isJmap(host: String): Boolean {
        var url = "${base(host)}/.well-known/jmap".toHttpUrlOrNull() ?: return false
        repeat(3) {
            val r = send(Request.Builder().url(url).get().build()) ?: return false
            r.use { resp ->
                if (resp.isRedirect) {
                    url = sameHostLocation(url, resp) ?: return false
                    return@use
                }
                if (resp.code == 401) return true
                if (!resp.isSuccessful) return false
                val body = readCapped(resp) ?: return false
                val caps = runCatching { TernJson.parseToJsonElement(String(body, Charsets.UTF_8)) }.getOrNull().obj()?.o("capabilities")
                return caps?.containsKey(Cap.CORE) == true
            }
        }
        return false
    }

    /** GET a small text document (same-host redirects followed, at most two). */
    private suspend fun getText(start: String): String? {
        var url = start.toHttpUrlOrNull() ?: return null
        repeat(3) {
            val r = send(Request.Builder().url(url).get().build()) ?: return null
            r.use { resp ->
                if (resp.isRedirect) {
                    url = sameHostLocation(url, resp) ?: return null
                    return@use
                }
                if (!resp.isSuccessful) return null
                return readCapped(resp)?.let { utf8OrNull(it) }
            }
        }
        return null
    }

    private suspend fun autodiscover(domain: String, email: String): String? {
        val url = "${base("autodiscover.$domain")}/autodiscover/autodiscover.xml".toHttpUrlOrNull() ?: return null
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<Autodiscover xmlns=\"http://schemas.microsoft.com/exchange/autodiscover/outlook/requestschema/2006\">" +
            "<Request><EMailAddress>${xmlEscape(email)}</EMailAddress>" +
            "<AcceptableResponseSchema>http://schemas.microsoft.com/exchange/autodiscover/outlook/responseschema/2006a</AcceptableResponseSchema>" +
            "</Request></Autodiscover>"
        val req = Request.Builder().url(url).post(body.toRequestBody("text/xml; charset=utf-8".toMediaType())).build()
        val r = send(req) ?: return null
        return r.use { resp -> if (!resp.isSuccessful) null else readCapped(resp)?.let { utf8OrNull(it) } }
    }
}

private fun utf8OrNull(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}.getOrNull()

/** A redirect target on the same scheme, host and port. */
private fun sameHostLocation(from: HttpUrl, response: Response): HttpUrl? {
    val next = response.header("Location")?.let { from.resolve(it) } ?: return null
    return if (next.scheme == from.scheme && next.host == from.host && next.port == from.port) next else null
}

private fun readCapped(response: Response): ByteArray? {
    if (response.body.contentLength() > MAX_BODY) return null
    val out = java.io.ByteArrayOutputStream()
    return runCatching {
        response.body.byteStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_BODY) return null
            }
        }
        out.toByteArray()
    }.getOrNull()
}

/**
 * Host names in a Thunderbird autoconfig document: the IMAP server's first, then
 * the others. `%EMAILDOMAIN%` is the user's domain (allowed by the format).
 */
internal fun autoconfigHosts(doc: String, domain: String): List<String> {
    val imap = mutableListOf<String>()
    val other = mutableListOf<String>()
    var rest = doc
    while (true) {
        val start = rest.indexOf("<hostname>").takeIf { it >= 0 } ?: break
        val before = rest.substring(0, start)
        val after = rest.substring(start + "<hostname>".length)
        val end = after.indexOf("</hostname>").takeIf { it >= 0 } ?: break
        val raw = after.substring(0, end).trim().replace("%EMAILDOMAIN%", domain)
        // The nearest opening server element before this host name.
        val i = maxOf(before.lastIndexOf("<incomingServer"), before.lastIndexOf("<outgoingServer"))
        val element = if (i >= 0) before.substring(i) else ""
        val isImap = element.startsWith("<incomingServer") && element.substringBefore('>').contains("\"imap\"")
        publicHost(xmlUnescape(raw))?.let { if (isImap) imap += it else other += it }
        rest = after.substring(end)
    }
    val hosts = mutableListOf<String>()
    for (host in imap + other) if (host !in hosts && hosts.size < MAX_HOSTS) hosts += host
    return hosts
}

/** Host names in an Outlook autodiscover answer (`<Server>` of each protocol). */
internal fun autodiscoverHosts(doc: String): List<String> {
    val hosts = mutableListOf<String>()
    var rest = doc
    while (true) {
        val start = rest.indexOf("<Server>").takeIf { it >= 0 } ?: break
        val after = rest.substring(start + "<Server>".length)
        val end = after.indexOf("</Server>").takeIf { it >= 0 } ?: break
        val host = publicHost(xmlUnescape(after.substring(0, end).trim()))
        if (host != null && host !in hosts && hosts.size < MAX_HOSTS) hosts += host
        rest = after.substring(end)
    }
    return hosts
}

private fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

private fun xmlUnescape(s: String) =
    s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

/** Percent-encoding for a query value (RFC 3986 unreserved kept). */
internal fun urlEncode(s: String): String = buildString {
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        if (c.toChar() in 'A'..'Z' || c.toChar() in 'a'..'z' || c.toChar() in '0'..'9' || c.toChar() in "-._~") {
            append(c.toChar())
        } else {
            append('%').append(Integer.toHexString(c).uppercase().padStart(2, '0'))
        }
    }
}
