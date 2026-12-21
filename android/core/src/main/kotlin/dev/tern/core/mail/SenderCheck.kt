package dev.tern.core.mail

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::sender_check`. Sender authentication (SPF / DKIM / DMARC) as the
 * receiving server recorded it in its `Authentication-Results` header (RFC 8601).
 *
 * Only the **topmost** header is used: Stalwart prepends its own to every message that
 * arrives over SMTP, so anything below it came from the sender (and may be forged). Mail
 * delivered locally has none.
 */

/** The outcome shown in the reader. */
@Serializable
enum class SenderVerdict {
    /** DMARC passed, or DKIM passed for the From domain. */
    @SerialName("verified") VERIFIED,

    /** DMARC failed: the message claims a domain it can't prove. */
    @SerialName("failed") FAILED,

    /** Some checks failed or were missing; nothing proves the sender. */
    @SerialName("unverified") UNVERIFIED,
}

/** One method's result, e.g. `dkim=pass header.d=example.com`. */
@Serializable
data class CheckResult(
    /** "pass", "fail", "softfail", "none", "neutral", "temperror", … */
    val result: String,
    /** The domain the check was about (DKIM `header.d`, SPF `smtp.mailfrom`'s domain, DMARC `header.from`). */
    val domain: String? = null,
)

@Serializable
data class SenderCheck(
    val verdict: SenderVerdict,
    val spf: CheckResult? = null,
    /** The best DKIM result (a pass for the From domain beats other signatures). */
    val dkim: CheckResult? = null,
    val dmarc: CheckResult? = null,
    /** The From address's domain the verdict is about. */
    val fromDomain: String? = null,
) {
    /**
     * The From domain when DMARC passed for exactly that domain: the only mail a BIMI brand
     * logo may show for (desktop `SenderCheck::brand_domain`).
     */
    fun brandDomain(): String? {
        val from = fromDomain ?: return null
        val d = dmarc ?: return null
        return if (d.result == "pass" && (d.domain == null || d.domain == from)) from else null
    }
}

/**
 * The `Authentication-Results` headers the receiving server wrote ([all], topmost first),
 * given the message's header names in order. Stalwart (v1.2, verified) writes its own above
 * the `Return-Path` it adds on delivery; mail from a local user gets only the `Return-Path`
 * (on top), so check headers below the first `Return-Path` came from the sender. Without a
 * `Return-Path` (imported mail) all count. Desktop `mail.rs trusted_prefix`.
 */
fun trustedAuthResults(all: List<String>, names: List<String>): List<String> {
    var above = 0
    for (n in names) {
        if (n.equals("Return-Path", true)) return all.take(above)
        if (n.equals("Authentication-Results", true)) above++
    }
    return all
}

/** Remove RFC 5322 comments `( … )` (nested, with `\` escapes), keeping quoted strings. */
internal fun stripComments(s: String): String {
    val out = StringBuilder(s.length)
    var depth = 0
    var quoted = false
    var escaped = false
    for (c in s) {
        if (escaped) {
            escaped = false
            if (depth == 0) out.append(c)
            continue
        }
        when {
            c == '\\' && (quoted || depth > 0) -> {
                escaped = true
                if (depth == 0) out.append(c)
            }
            c == '"' && depth == 0 -> {
                quoted = !quoted
                out.append(c)
            }
            c == '(' && !quoted -> depth += 1
            c == ')' && !quoted && depth > 0 -> {
                depth -= 1
                out.append(' ')
            }
            depth == 0 -> out.append(c)
        }
    }
    return out.toString()
}

/** Split on `;` outside quoted strings. */
private fun splitSemicolons(s: String): List<String> {
    val parts = mutableListOf(StringBuilder())
    var quoted = false
    for (c in s) {
        when {
            c == '"' -> {
                quoted = !quoted
                parts.last().append(c)
            }
            c == ';' && !quoted -> parts.add(StringBuilder())
            else -> parts.last().append(c)
        }
    }
    return parts.map { it.toString() }
}

private class Res(val method: String, val result: String, val props: List<Pair<String, String>>) {
    fun prop(key: String): String? = props.firstOrNull { it.first.eqIgnoreAsciiCase(key) }?.second
}

private fun parse(header: String): List<Res> {
    val clean = stripComments(header)
    // The first part is the authserv-id [version].
    return splitSemicolons(clean).drop(1).mapNotNull { part ->
        val tokens = part.splitWhitespace()
        val first = tokens.firstOrNull() ?: return@mapNotNull null
        val eq = first.indexOf('=')
        if (eq < 0) return@mapNotNull null
        // "dkim/1=pass" carries a method version.
        val method = first.substring(0, eq).split('/').first().trim().asciiLower()
        val result = first.substring(eq + 1)
        val props = tokens.drop(1).mapNotNull { t ->
            val i = t.indexOf('=')
            if (i < 0) null else t.substring(0, i).asciiLower() to t.substring(i + 1).trim('"')
        }
        Res(method, result.trim().asciiLower(), props)
    }
}

private fun domainOf(v: String): String = v.substring(v.lastIndexOf('@') + 1).trim().asciiLower()

/**
 * `a` and `b` are the same domain or one is a subdomain of the other (DMARC's relaxed
 * alignment, without a public-suffix list).
 */
private fun aligned(a: String, b: String): Boolean = a == b || a.endsWith(".$b") || b.endsWith(".$a")

/**
 * The check for a message, from its `Authentication-Results` headers in order (topmost
 * first) and its From address. `null` when the server recorded nothing.
 */
fun senderCheck(headers: List<String>, from: String?): SenderCheck? {
    val results = parse(headers.firstOrNull() ?: return null)
    if (results.isEmpty()) return null
    val fromDomain = from?.let { domainOf(it) }?.takeIf { it.isNotEmpty() }

    fun check(r: Res, key: String) = CheckResult(result = r.result, domain = r.prop(key)?.let { domainOf(it) })

    val dmarc = results.firstOrNull { it.method == "dmarc" }?.let { check(it, "header.from") }
    // SPF on the envelope sender (the HELO check is less useful). Like Rust's `max_by_key`,
    // the last of equally good results wins.
    val spf = results.filter { it.method == "spf" }
        .let { spfs -> spfs.lastOrNull { it.prop("smtp.mailfrom") != null } ?: spfs.lastOrNull() }
        ?.let { check(it, "smtp.mailfrom") }
    val dkims = results.filter { it.method == "dkim" }.map { check(it, "header.d") }
    fun dkimAligned(c: CheckResult) =
        c.result == "pass" && c.domain != null && fromDomain != null && aligned(c.domain, fromDomain)
    val dkim = dkims.firstOrNull { dkimAligned(it) }
        ?: dkims.firstOrNull { it.result == "pass" }
        ?: dkims.firstOrNull()

    val verdict = when {
        dmarc?.result == "pass" -> SenderVerdict.VERIFIED
        dmarc?.result == "fail" -> SenderVerdict.FAILED
        dkim != null && dkimAligned(dkim) -> SenderVerdict.VERIFIED
        else -> SenderVerdict.UNVERIFIED
    }
    return SenderCheck(verdict = verdict, spf = spf, dkim = dkim, dmarc = dmarc, fromDomain = fromDomain)
}
