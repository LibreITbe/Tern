package dev.tern.core.filters

import kotlinx.serialization.Serializable

/**
 * Masked addresses: `you+tag@domain` per site or purpose (sub-addressing). Mail
 * to them reaches the normal inbox; one that gets spam is switched off by a
 * server-side rule (Sieve `envelope :detail`, Stalwart v1.2 verified: delivery to
 * `+tag`, and the test is case-insensitive). The list lives in the filters JSON on
 * the server, so every device sees it.
 */
@Serializable
data class MaskedAddress(
    /** The part after `+` (lower case: a-z, 0-9, `-`, `_`, `.`). */
    val tag: String = "",
    /** What it's for ("Webshop X"), shown in Tern only. */
    val note: String = "",
    /** Unix seconds. */
    val created: Long = 0,
    /** Switched off: its mail goes to Trash, marked read. */
    val blocked: Boolean = false,
)

const val MAX_TAG = 40

/** A tag as Tern stores it, or null when it can't be one. */
fun maskedTag(tag: String): String? {
    val t = tag.trim().lowercase()
    val ok = t.isNotEmpty() &&
        t.utf8Size <= MAX_TAG &&
        t.all { it in 'a'..'z' || it in '0'..'9' || it in "-_." } &&
        !t.startsWith('.') && !t.endsWith('.') && !t.contains("..")
    return if (ok) t else null
}

/**
 * A tag from what the address is for: "Webshop X!" → "webshop-x", plus `suffix`
 * (a few random characters from the caller) so tags stay unique and aren't
 * guessed from the site's name alone.
 */
fun tagFor(note: String, suffix: String): String {
    val slug = StringBuilder()
    for (ch in note.trim().lowercase()) {
        val c = when (ch) {
            'à', 'á', 'â', 'ä', 'ã', 'å' -> 'a'
            'è', 'é', 'ê', 'ë' -> 'e'
            'ì', 'í', 'î', 'ï' -> 'i'
            'ò', 'ó', 'ô', 'ö', 'õ' -> 'o'
            'ù', 'ú', 'û', 'ü' -> 'u'
            'ç' -> 'c'
            'ñ' -> 'n'
            else -> ch
        }
        if (c in 'a'..'z' || c in '0'..'9') {
            slug.append(c)
        } else if (slug.isNotEmpty() && !slug.endsWith('-')) {
            slug.append('-')
        }
        if (slug.length >= 24) break
    }
    val s = slug.toString().trimEnd('-')
    val suf = suffix.filter { it.isLetterOrDigit() && it.code < 128 }.lowercase().take(8)
    return when {
        s.isEmpty() && suf.isEmpty() -> "tern"
        s.isEmpty() -> suf
        suf.isEmpty() -> s
        else -> "$s-$suf"
    }
}

/** `local+tag@domain` for an account address. */
fun maskedAddress(base: String, tag: String): String? {
    val b = base.trim()
    val at = b.lastIndexOf('@')
    if (at < 0) return null
    val local = b.substring(0, at).split('+').first()
    val domain = b.substring(at + 1)
    return if (local.isNotEmpty() && domain.isNotEmpty()) "$local+$tag@$domain" else null
}

/** The tag of `address` if it is one of `base`'s masked addresses. */
fun tagOf(address: String, base: String): String? {
    val a = address.trim()
    val b = base.trim()
    val at = a.lastIndexOf('@').takeIf { it >= 0 } ?: return null
    val bat = b.lastIndexOf('@').takeIf { it >= 0 } ?: return null
    val local = a.substring(0, at)
    val domain = a.substring(at + 1)
    val plus = local.indexOf('+').takeIf { it >= 0 } ?: return null
    val user = local.substring(0, plus)
    val tag = local.substring(plus + 1)
    val same = user.equals(b.substring(0, bat), ignoreCase = true) &&
        domain.equals(b.substring(bat + 1), ignoreCase = true)
    return if (same && tag.isNotEmpty()) tag.lowercase() else null
}

/** The Sieve block sending mail for switched-off masked addresses to Trash. */
internal fun maskedBlock(list: List<MaskedAddress>, req: Requires): String? {
    val tags = list.filter { it.blocked }.mapNotNull { maskedTag(it.tag) }
    if (tags.isEmpty()) return null
    req.envelope = true
    req.subaddress = true
    req.fileinto = true
    req.specialUse = true
    req.flags = true
    return "# Masked addresses switched off\nif envelope :detail :is \"to\" ${stringList(tags)} {\n" +
        "    addflag \"\\\\Seen\";\n    fileinto :specialuse \"\\\\Trash\" \"Trash\";\n    stop;\n}"
}
