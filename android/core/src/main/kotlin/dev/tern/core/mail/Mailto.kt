package dev.tern.core.mail

import dev.tern.core.model.Address
import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::mailto`. `mailto:` links (RFC 6068), e.g. from another app:
 * `mailto:a@x.org,b@y.org?cc=c@z.org&subject=Hi&body=…`.
 *
 * Only what fills a new message is read: the addresses (path, `to`, `cc`, `bcc`),
 * `subject` and `body`. Everything else (`attach`, `from`, `in-reply-to`, other headers)
 * is ignored: a link must not attach local files or pose as a reply. The link comes from
 * anywhere, so values are percent-decoded, control characters dropped and everything is
 * capped in size.
 */

/** Longest link read (bytes); longer ones are refused. */
const val MAX_MAILTO_LEN = 64 * 1024

/** Recipients kept per field. */
internal const val MAX_RECIPIENTS = 100

/** Characters kept of the subject and the body. */
internal const val MAX_SUBJECT = 998
internal const val MAX_BODY = 32 * 1024

/** A new message as a `mailto:` link describes it. */
@Serializable
data class Mailto(
    val to: List<Address> = emptyList(),
    val cc: List<Address> = emptyList(),
    val bcc: List<Address> = emptyList(),
    val subject: String = "",
    /** Plain text; lines separated by `\n`. */
    val body: String = "",
)

private fun isMailtoScheme(link: String): Boolean =
    link.length >= 7 && link.substring(0, 7).eqIgnoreAsciiCase("mailto:")

/**
 * Parse a `mailto:` link (scheme case-insensitive). `null` if it isn't one, or is too long.
 * A link without any usable field still gives an empty message.
 */
fun parseMailto(link: String): Mailto? {
    val l = link.trim()
    if (l.byteLen() > MAX_MAILTO_LEN) return null
    if (!isMailtoScheme(l)) return null
    // Fragments aren't part of a mailto link; some pages add one anyway.
    var rest = l.substring(7).substringBefore('#')
    // Not valid, but seen in the wild: `mailto://a@b.c`.
    rest = rest.removePrefix("//")
    val q = rest.indexOf('?')
    val path = if (q >= 0) rest.substring(0, q) else rest
    val query = if (q >= 0) rest.substring(q + 1) else ""

    val to = ArrayList<Address>()
    val cc = ArrayList<Address>()
    val bcc = ArrayList<Address>()
    var subject = ""
    var body = ""
    addAddresses(to, path)
    for (pair in query.split('&')) {
        val eq = pair.indexOf('=')
        val name = if (eq >= 0) pair.substring(0, eq) else pair
        val value = if (eq >= 0) pair.substring(eq + 1) else ""
        when (percentDecode(name).trim().asciiLower()) {
            "to" -> addAddresses(to, value)
            "cc" -> addAddresses(cc, value)
            "bcc" -> addAddresses(bcc, value)
            "subject" -> if (subject.isEmpty()) subject = oneLine(percentDecode(value), MAX_SUBJECT)
            "body" -> if (body.isEmpty()) body = plainText(percentDecode(value), MAX_BODY)
            // attach / attachment / from / in-reply-to / anything else.
        }
    }
    return Mailto(to = to, cc = cc, bcc = bcc, subject = subject, body = body)
}

/** The first `mailto:` link among command-line arguments. */
fun mailtoFromArgs(args: Iterable<String>): Mailto? =
    args.firstNotNullOfOrNull { a ->
        val t = a.trim()
        if (isMailtoScheme(t)) parseMailto(t) else null
    }

/**
 * What another app hands Tern on Android: "Share" (text, a subject, sometimes recipients)
 * or a mail link with the same extras. Unlike a link these values aren't percent-encoded.
 */
@Serializable
data class Shared(
    val mailto: String? = null,
    val to: List<String> = emptyList(),
    val cc: List<String> = emptyList(),
    val bcc: List<String> = emptyList(),
    val subject: String? = null,
    val text: String? = null,
)

/**
 * A new message from what was shared: the link first, then the extras (they add
 * recipients and fill an empty subject or body). Cleaned like a link.
 */
fun fromShared(shared: Shared): Mailto {
    val m = shared.mailto?.let { parseMailto(it) } ?: Mailto()
    val to = m.to.toMutableList()
    val cc = m.cc.toMutableList()
    val bcc = m.bcc.toMutableList()
    for ((list, extra) in listOf(to to shared.to, cc to shared.cc, bcc to shared.bcc)) {
        for (raw in extra.take(MAX_RECIPIENTS)) addPlainAddresses(list, oneLine(raw, MAX_MAILTO_LEN))
    }
    var subject = m.subject
    if (subject.isEmpty() && shared.subject != null) subject = oneLine(shared.subject, MAX_SUBJECT)
    var body = m.body
    if (body.isEmpty() && shared.text != null) body = plainText(shared.text, MAX_BODY)
    return Mailto(to = to, cc = cc, bcc = bcc, subject = subject, body = body)
}

/**
 * Decoded, valid addresses of `raw` (comma-separated, maybe with names), added to `list`
 * without duplicates; invalid ones are skipped.
 */
private fun addAddresses(list: MutableList<Address>, raw: String) {
    addPlainAddresses(list, oneLine(percentDecode(raw), MAX_MAILTO_LEN))
}

private fun addPlainAddresses(list: MutableList<Address>, decoded: String) {
    for (item in splitOutsideQuotes(decoded)) {
        if (list.size >= MAX_RECIPIENTS) return
        val found = parseAddresses(item).getOrNull() ?: continue
        for (a in found) {
            val known = list.any { it.email.eqIgnoreAsciiCase(a.email) }
            if (isValidEmail(a.email) && !known && list.size < MAX_RECIPIENTS) list.add(a)
        }
    }
}

/** Code points of `s`, as Rust iterates `chars()`. */
private fun String.cps(): IntArray = codePoints().toArray()

/**
 * One line: control characters (CR/LF too: no header injection) become spaces, runs of
 * spaces collapse, at most `max` characters.
 */
internal fun oneLine(s: String, max: Int): String {
    val spaced = StringBuilder(s.length)
    for (cp in s.cps()) {
        if (isUnsafe(cp) || isWhitespace(cp)) spaced.append(' ') else spaced.appendCodePoint(cp)
    }
    return spaced.split(' ').filter { it.isNotEmpty() }.joinToString(" ").takeChars(max)
}

/** Body text: CRLF / CR become `\n`; tabs stay; other control characters go. */
internal fun plainText(s: String, max: Int): String {
    val out = StringBuilder()
    var n = 0
    for (cp in s.replace("\r\n", "\n").replace('\r', '\n').cps()) {
        if (n >= max) break
        if (cp == '\n'.code || cp == '\t'.code || !isUnsafe(cp)) {
            out.appendCodePoint(cp)
            n += 1
        }
    }
    return out.toString()
}

/** Rust `char::is_whitespace` (Unicode White_Space). */
private fun isWhitespace(cp: Int): Boolean =
    if (cp <= 0xFFFF) cp.toChar().isWhitespace() else false

/**
 * Control and invisible direction-changing characters (they can make an address or
 * subject read differently than it is).
 */
private fun isUnsafe(cp: Int): Boolean =
    Character.getType(cp) == Character.CONTROL.toInt() ||
        cp in 0x200b..0x200f || cp in 0x202a..0x202e || cp in 0x2066..0x2069 || cp == 0xfeff
