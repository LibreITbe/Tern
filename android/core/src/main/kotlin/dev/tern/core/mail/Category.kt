package dev.tern.core.mail

import dev.tern.core.model.ListHeaders
import dev.tern.core.model.MailCategory
import dev.tern.core.model.Unsubscribe
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/*
 * Port of `tern_core::category`. Smart inbox split: which tab an email belongs in
 * (people / newsletters / notifications), judged from a few headers, and how to
 * unsubscribe from a mailing list (RFC 2369 `List-Unsubscribe`, RFC 8058 one-click).
 *
 * The rule set is deliberately small (see [classify]); the store adds one more: mail
 * from contacts and people written to is always `PEOPLE`.
 *
 * [MailCategory], [ListHeaders] and [Unsubscribe] live in `dev.tern.core.model`.
 */

/** Local parts of addresses that only machines send from. */
private val AUTOMATED_LOCAL_PARTS = listOf(
    "noreply",
    "no-reply",
    "no_reply",
    "donotreply",
    "do-not-reply",
    "do_not_reply",
    "notifications",
    "notification",
    "notify",
    "mailer-daemon",
    "postmaster",
    "bounces",
)

/**
 * Whether the address looks like a machine's (`noreply@`, `notifications@`,
 * `mailer-daemon@`, also with a suffix like `noreply+abc@` / `no-reply-x@`).
 */
fun isAutomatedSender(address: String): Boolean {
    val a = address.trim()
    val at = a.lastIndexOf('@')
    if (at < 0) return false
    val local = a.substring(0, at).asciiLower()
    return AUTOMATED_LOCAL_PARTS.any { p ->
        local == p || (local.startsWith(p) && local.length > p.length && local[p.length] in "+-_.")
    }
}

private fun value(v: String?): String? = v?.trim()?.asciiLower()?.takeIf { it.isNotEmpty() }

/**
 * The category from the headers alone, first match wins:
 * 1. `Auto-Submitted` other than `no` (RFC 3834), or `Precedence: junk` → notifications;
 * 2. an automated sender address (`noreply@`, `notifications@`, …) → notifications
 *    (GitHub-style notification mail also carries list headers);
 * 3. `List-Unsubscribe`, `List-Id` or `Precedence: bulk|list` → newsletters;
 * 4. `X-Auto-Response-Suppress` or `Feedback-ID` (bulk-sender transactional mail) → notifications;
 * 5. otherwise people.
 */
fun classify(h: ListHeaders, from: String?): MailCategory {
    val precedence = value(h.precedence)
    if (value(h.autoSubmitted)?.let { !it.startsWith("no") } == true) return MailCategory.NOTIFICATIONS
    if (precedence == "junk") return MailCategory.NOTIFICATIONS
    if (from != null && isAutomatedSender(from)) return MailCategory.NOTIFICATIONS
    if (h.listUnsubscribe.isNotEmpty() || value(h.listId) != null || precedence == "bulk" || precedence == "list") {
        return MailCategory.NEWSLETTERS
    }
    if (value(h.xAutoResponseSuppress) != null || value(h.feedbackId) != null) return MailCategory.NOTIFICATIONS
    return MailCategory.PEOPLE
}

/** At most this many URLs, each at most this long, are kept. */
private const val MAX_URLS = 4
private const val MAX_URL_LEN = 2048

/** The unsubscribe info of an email, if it has a usable `List-Unsubscribe`. */
fun unsubscribeInfo(h: ListHeaders): Unsubscribe? {
    val urls = h.listUnsubscribe
        .asSequence()
        .map { it.trim().trimStart('<').trimEnd('>').trim() }
        .filter { it.byteLen() <= MAX_URL_LEN }
        .filter { u -> WebUrl.parse(u)?.scheme in setOf("https", "http", "mailto") }
        .take(MAX_URLS)
        .toList()
    if (urls.isEmpty()) return null
    val oneClick = h.listUnsubscribePost?.trim()?.eqIgnoreAsciiCase("List-Unsubscribe=One-Click") == true
    return Unsubscribe(urls = urls, oneClick = oneClick)
}

/** What Tern does to unsubscribe. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed class UnsubscribeMethod {
    /** RFC 8058: POST `List-Unsubscribe=One-Click` to this https URL. */
    @Serializable
    @SerialName("oneClick")
    data class OneClick(val url: String) : UnsubscribeMethod()

    /** Send a message to this address. */
    @Serializable
    @SerialName("mailto")
    data class Mailto(val to: String, val subject: String, val body: String) : UnsubscribeMethod()

    /** Only a web page: the user opens it in the browser (Tern doesn't fetch it). */
    @Serializable
    @SerialName("openPage")
    data class OpenPage(val url: String) : UnsubscribeMethod()
}

/**
 * The best way to unsubscribe: one-click POST (https only), else an email,
 * else the web page in the browser.
 */
fun unsubscribeMethod(u: Unsubscribe): UnsubscribeMethod? {
    val parsed = u.urls.mapNotNull { WebUrl.parse(it) }
    if (u.oneClick) {
        parsed.firstOrNull { it.scheme == "https" }?.let { return UnsubscribeMethod.OneClick(it.toString()) }
    }
    parsed.firstNotNullOfOrNull { mailtoMethod(it) }?.let { return it }
    return parsed.firstOrNull { it.scheme == "https" || it.scheme == "http" }
        ?.let { UnsubscribeMethod.OpenPage(it.toString()) }
}

private fun mailtoMethod(url: WebUrl): UnsubscribeMethod? {
    if (url.scheme != "mailto") return null
    val path = percentDecode(url.path)
    val to = path.split(',').first().trim()
    if (!isValidEmail(to)) return null
    var subject = ""
    var body = ""
    for ((k, v) in url.queryPairs()) {
        when (k.asciiLower()) {
            "subject" -> subject = v.trim().takeChars(200)
            "body" -> body = v.takeChars(2000)
        }
    }
    if (subject.isBlank()) subject = "unsubscribe"
    if (body.isBlank()) body = "unsubscribe"
    return UnsubscribeMethod.Mailto(to = to, subject = subject, body = body)
}

/**
 * A small absolute-URL parser standing in for Rust's `url::Url` (WHATWG) where the
 * unsubscribe code needs it: the scheme, a host for http(s), the path and query.
 * `toString()` normalises like `url::Url` does for simple cases (lower-case scheme and
 * host, default port dropped, `/` for an empty http(s) path).
 */
internal class WebUrl private constructor(
    val scheme: String,
    /** `user@host:port` part for http(s) (already normalised); null for opaque URLs. */
    private val authority: String?,
    val path: String,
    val query: String?,
    private val fragment: String?,
) {
    fun queryPairs(): List<Pair<String, String>> =
        (query ?: "").split('&').filter { it.isNotEmpty() }.map { pair ->
            val eq = pair.indexOf('=')
            if (eq < 0) formDecode(pair) to "" else formDecode(pair.substring(0, eq)) to formDecode(pair.substring(eq + 1))
        }

    override fun toString(): String = buildString {
        append(scheme).append(':')
        if (authority != null) append("//").append(authority)
        append(path)
        if (query != null) append('?').append(query)
        if (fragment != null) append('#').append(fragment)
    }

    companion object {
        private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*$")
        private val SPECIAL = setOf("http" to 80, "https" to 443, "ws" to 80, "wss" to 443, "ftp" to 21)

        fun parse(input: String): WebUrl? {
            // WHATWG: leading/trailing C0 controls and spaces are dropped, tabs and newlines removed.
            val s = input.trim { it <= ' ' }.filterNot { it == '\t' || it == '\n' || it == '\r' }
            val colon = s.indexOf(':')
            if (colon <= 0) return null
            val scheme = s.substring(0, colon)
            if (!SCHEME.matches(scheme)) return null
            val lower = scheme.asciiLower()
            var rest = s.substring(colon + 1)
            var fragment: String? = null
            rest.indexOf('#').takeIf { it >= 0 }?.let { fragment = rest.substring(it + 1); rest = rest.substring(0, it) }
            var query: String? = null
            rest.indexOf('?').takeIf { it >= 0 }?.let { query = rest.substring(it + 1); rest = rest.substring(0, it) }
            val defaultPort = SPECIAL.firstOrNull { it.first == lower }?.second
            // Not http(s)/ws/ftp (mailto:, file:, javascript:, …): kept as given, host not checked.
            if (defaultPort == null) return WebUrl(lower, null, rest, query, fragment)
            val r = rest.trimStart('/', '\\')
            val end = r.indexOfFirst { it == '/' || it == '\\' }.let { if (it < 0) r.length else it }
            var auth = r.substring(0, end)
            val path = r.substring(end).replace('\\', '/').ifEmpty { "/" }
            val at = auth.lastIndexOf('@')
            val user = if (at >= 0) auth.substring(0, at) else null
            if (at >= 0) auth = auth.substring(at + 1)
            var host = auth
            var port: String? = null
            val pc = auth.lastIndexOf(':')
            if (pc >= 0 && !auth.endsWith(']')) {
                host = auth.substring(0, pc)
                port = auth.substring(pc + 1)
            }
            if (host.isEmpty()) return null
            if (host.any { it.isWhitespace() || it in "<>^|%\"#?@[]\\/" && !(host.startsWith("[") && (it == '[' || it == ']')) }) {
                return null
            }
            if (port != null && port.isNotEmpty()) {
                val n = port.toIntOrNull() ?: return null
                if (port.any { !it.isAsciiDigit() } || n > 65535) return null
                port = if (n == defaultPort) null else n.toString()
            } else {
                port = null
            }
            val authority = buildString {
                if (user != null) append(user).append('@')
                append(host.lowercase())
                if (port != null) append(':').append(port)
            }
            return WebUrl(lower, authority, path, query, fragment)
        }
    }
}
