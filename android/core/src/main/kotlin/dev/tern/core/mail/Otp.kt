package dev.tern.core.mail

/*
 * Port of `tern_core::otp`. One-time codes ("Your verification code is 482 913"):
 * found in a message's subject and text so the reader and the list can offer
 * "Copy code". Only a number (or a capital-letter code with digits) near words like
 * "code", "verification" or "inlogcode" counts; years, amounts, times, phone numbers
 * and links don't.
 *
 * Offsets are UTF-16 indices here (byte offsets in Rust); distances are counted in
 * characters (code points), as in Rust.
 */

/**
 * Words that mean "a code to type in". `whole`: only as a word of its own ("pin", not
 * "shipping"); otherwise also inside a word ("inlogcode", "verification").
 */
private val STRONG: List<Pair<String, Boolean>> = listOf(
    "code" to false,
    "otp" to true,
    "verif" to false,
    "passcode" to false,
    "one-time" to false,
    "one time" to false,
    "eenmalig" to false,
    "pin" to true,
    "2fa" to true,
    "two-factor" to false,
    "two factor" to false,
    "tweestaps" to false,
    "token" to true,
    "authenticat" to false,
)

/** Weaker hints ("sign in", "confirm"): enough for a number, not for a letter code. */
private val WEAK = listOf("sign in", "sign-in", "log in", "login", "inlog", "aanmeld", "bevestig", "confirm")

/** "…code" words that aren't one-time codes. */
private val NOT_CODES = listOf(
    "postcode",
    "barcode",
    "zipcode",
    "zip code",
    "promocode",
    "promo code",
    "kortingscode",
    "couponcode",
    "coupon code",
    "discount code",
    "actiecode",
    "cadeaucode",
    "vouchercode",
    "voucher code",
    "qr-code",
    "qr code",
    "dresscode",
    "dress code",
    "source code",
    "broncode",
)

/** Words just before a number that make it a reference, not a code. */
private val REFERENCES = listOf(
    "booking",
    "boeking",
    "order",
    "bestel",
    "invoice",
    "factuur",
    "reservation",
    "reserver",
    "ticket",
    "tracking",
    "track",
    "account",
    "klant",
    "customer",
    "reference",
    "referentie",
    "dossier",
    "case",
    "member",
    "lid",
    "flight",
    "vlucht",
    "seat",
    "gate",
    "room",
    "kamer",
    "discount",
    "korting",
    "promo",
    "coupon",
    "voucher",
    "gift",
    "cadeau",
)

/** How far (characters) after a keyword the code may be ("482913 is your code": 40 before). */
private const val NEAR = 90

private data class Candidate(val start: Int, val end: Int, val code: String)

private fun isCodeChar(c: Int) = (c in '0'.code..'9'.code) || (c in 'A'.code..'Z'.code)
private fun isDigit(c: Int) = c in '0'.code..'9'.code

/**
 * Tokens that look like codes: 4–8 digits (also "123 456" / "123-456"), or 6–8 capitals
 * and digits with at least one of each.
 */
private fun candidates(text: String): List<Candidate> {
    // (index, code point)
    val chars = ArrayList<Pair<Int, Int>>()
    var k = 0
    while (k < text.length) {
        val cp = text.codePointAt(k)
        chars.add(k to cp)
        k += Character.charCount(cp)
    }
    val out = ArrayList<Candidate>()
    var i = 0
    while (i < chars.size) {
        val (start, c) = chars[i]
        val prev = if (i > 0) chars[i - 1].second else null
        if (!isCodeChar(c) || (prev != null && (isAlphanumeric(prev) || "€$£¥+#/.:,@_-".codePoints().anyMatch { it == prev }))) {
            i += 1
            continue
        }
        // Read the token, allowing one inner space or dash between digit groups.
        var j = i
        val code = StringBuilder()
        var separators = 0
        while (j < chars.size) {
            val ch = chars[j].second
            if (isCodeChar(ch)) {
                code.append(ch.toChar())
                j += 1
            } else if ((ch == ' '.code || ch == '-'.code) &&
                separators == 0 &&
                code.length >= 3 &&
                code.all { it.isAsciiDigit() } &&
                (j + 1 < chars.size && isDigit(chars[j + 1].second))
            ) {
                separators += 1
                j += 1
            } else {
                break
            }
        }
        val next = chars.getOrNull(j)?.second
        val end = chars.getOrNull(j)?.first ?: text.length
        val codeStr = code.toString()
        val digits = codeStr.count { it.isAsciiDigit() }
        val allDigits = digits == codeStr.length
        val shape = if (allDigits) {
            codeStr.length in 4..8
        } else {
            codeStr.length in 6..8 && digits > 0 && digits < codeStr.length && separators == 0
        }
        val glued = (next != null && (isAlphanumeric(next) || "%€$:/@_".codePoints().anyMatch { it == next })) ||
            // "1.000", "3,50", "12.5", but not a sentence's full stop.
            ((next == '.'.code || next == ','.code) && j + 1 < chars.size && isDigit(chars[j + 1].second))
        val year = allDigits && codeStr.length == 4 && codeStr.toInt() in 1900..2099
        if (shape && !glued && !year) out.add(Candidate(start, end, codeStr))
        i = maxOf(j, i + 1)
    }
    return out
}

/** Keyword occurrences: (start, end, strong). Lower-casing ASCII keeps the offsets. */
private fun keywordPositions(text: String): List<Triple<Int, Int, Boolean>> {
    val lower = text.asciiLower()
    fun alpha(i: Int): Boolean = i >= 0 && i < lower.length && lower[i].isAsciiAlpha()
    val out = ArrayList<Triple<Int, Int, Boolean>>()
    fun find(k: String, whole: Boolean, strong: Boolean) {
        var from = 0
        while (true) {
            val at = lower.indexOf(k, from)
            if (at < 0) break
            val end = at + k.length
            from = end
            if (whole && (alpha(at - 1) || alpha(end))) continue
            val notCode = NOT_CODES.any { n ->
                val ns = maxOf(end - n.length, 0)
                val ne = minOf(at + n.length, lower.length)
                lower.substring(ns, end) == n || lower.substring(at, ne) == n
            }
            if (!notCode) out.add(Triple(at, end, strong))
        }
    }
    for ((k, whole) in STRONG) find(k, whole, true)
    for (k in WEAK) find(k, false, false)
    return out
}

/** A reference number ("booking RXJ34P", "order 5551234")? */
private fun isReference(text: String, start: Int): Boolean {
    val before = text.substring(0, start).asciiLower()
    val count = before.charCount()
    val tail = if (count > 30) before.substring(before.offsetByCodePoints(0, count - 30)) else before
    // The last word or two before the candidate.
    val words = ArrayList<String>()
    val cur = StringBuilder()
    var k = 0
    while (k < tail.length) {
        val cp = tail.codePointAt(k)
        if (isAlphanumeric(cp)) {
            cur.appendCodePoint(cp)
        } else {
            if (cur.isNotEmpty()) words.add(cur.toString())
            cur.clear()
        }
        k += Character.charCount(cp)
    }
    if (cur.isNotEmpty()) words.add(cur.toString())
    return words.asReversed().take(3).any { w -> REFERENCES.any { w.startsWith(it) } }
}

private fun inLink(text: String, at: Int): Boolean {
    val before = text.substring(0, at)
    val wordStart = before.indexOfLast { it.isWhitespace() } + 1
    val word = before.substring(wordStart)
    return word.contains("://") || word.contains("www.") || word.contains('=')
}

private fun find(text: String): String? {
    val keys = keywordPositions(text)
    if (keys.isEmpty()) return null
    return candidates(text)
        .asSequence()
        // Codes have digits; "VERIFY" in capitals isn't one.
        .filter { c -> c.code.any { it.isAsciiDigit() } }
        .filter { c -> !inLink(text, c.start) && !isReference(text, c.start) }
        .firstOrNull { c ->
            val letters = c.code.any { it.isAsciiUpper() }
            keys.any { (ks, ke, strong) ->
                (strong || !letters) &&
                    ((c.start >= ke && text.charCount(ke, c.start) <= NEAR) ||
                        (c.end <= ks && text.charCount(c.end, ks) <= 40))
            }
        }
        ?.code
}

/** The one-time code of a message, if it has one: the subject first, then the start of the text. */
fun oneTimeCode(subject: String, text: String): String? {
    find(subject)?.let { return it }
    val head = text.takeChars(1500)
    find(head)?.let { return it }
    // A subject about a code makes a lone code in the text count too.
    val keys = keywordPositions(subject)
    if (keys.isEmpty()) return null
    // Letter codes only under a real code word.
    val lettersOk = keys.any { it.third }
    val found = candidates(head).filter { c ->
        !inLink(head, c.start) &&
            !isReference(head, c.start) &&
            c.code.any { it.isAsciiDigit() } &&
            (lettersOk || c.code.all { it.isAsciiDigit() })
    }
    return if (found.size == 1) found[0].code else null
}
