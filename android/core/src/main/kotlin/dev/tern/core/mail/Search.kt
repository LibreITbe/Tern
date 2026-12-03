package dev.tern.core.mail

import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::search`. Search queries: one small syntax, used for both the
 * server's `Email/query` filters and the offline FTS index.
 *
 * `free text "exact phrase" from:carol to:bob subject:plan has:attachment
 *  is:unread is:read is:flagged is:vip label:Work space:Acme before:2026-01-31 after:2025-12-01`
 */

/** Matches no address: what an `is:vip` without VIPs or an unknown space resolves to. */
const val MATCHES_NOBODY = "\u0000nobody"

@Serializable
data class SearchQuery(
    /** Words or quoted phrases that must all match somewhere. */
    val text: List<String> = emptyList(),
    val from: List<String> = emptyList(),
    val to: List<String> = emptyList(),
    val subject: List<String> = emptyList(),
    val hasAttachment: Boolean = false,
    /** `false` = unread only, `true` = read only. */
    val seen: Boolean? = null,
    val flagged: Boolean = false,
    /** `label:`/`tag:` names as typed; [resolveLabels] turns them into keywords. */
    val labels: List<String> = emptyList(),
    /** `is:vip`: from any of the VIPs ([resolveVips] fills [anyFrom]). */
    val vip: Boolean = false,
    /** From any of these addresses (one condition, OR). */
    val anyFrom: List<String> = emptyList(),
    /** `space:` names as typed; [resolveSpaces] fills [anyParty]. */
    val space: List<String> = emptyList(),
    /** From, to or cc any of these addresses or domains (one condition, OR). */
    val anyParty: List<String> = emptyList(),
    /** Unix seconds (UTC): received before / at-or-after. */
    val before: Long? = null,
    val after: Long? = null,
) {
    fun isEmpty(): Boolean = this == SearchQuery()

    /** `is:vip` → the VIP addresses (an `is:vip` without VIPs matches nothing). */
    fun resolveVips(vips: List<String>): SearchQuery =
        if (vip) copy(anyFrom = vips.ifEmpty { listOf(MATCHES_NOBODY) }) else this

    /** `space:` names (or ids) → the spaces' domains and addresses. An unknown space matches nothing. */
    fun resolveSpaces(spaces: List<Space>): SearchQuery {
        if (space.isEmpty()) return this
        val terms = ArrayList<String>()
        for (name in space) {
            spaces.firstOrNull { it.name.eqIgnoreAsciiCase(name.trim()) || it.id == name }
                ?.let { terms.addAll(it.domains + it.addresses) }
        }
        if (terms.isEmpty()) terms.add(MATCHES_NOBODY)
        return copy(anyParty = terms)
    }

    /** Label names → keywords (by the user's label definitions). */
    fun resolveLabels(defs: List<LabelDef>): SearchQuery = copy(labels = labels.map { resolveLabel(defs, it) })
}

/** Split on whitespace, keeping `"quoted phrases"` (also after `key:`) together. */
private fun tokens(input: String): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var quoted = false
    for (c in input) {
        when {
            c == '"' -> quoted = !quoted
            c.isWhitespace() && !quoted -> if (cur.isNotEmpty()) {
                out.add(cur.toString())
                cur.clear()
            }
            else -> cur.append(c)
        }
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out
}

/** Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's algorithm). */
internal fun daysFromCivil(y0: Long, m: Long, d: Long): Long {
    val y = if (m <= 2) y0 - 1 else y0
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val mp = (m + 9) % 12
    val doy = (153 * mp + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
}

/** `YYYY-MM-DD` → Unix seconds at 00:00 UTC. */
fun parseDate(s: String): Long? {
    val parts = s.split('-', limit = 3)
    if (parts.size < 3) return null
    val y = parts[0].toLongOrNull() ?: return null
    val m = parts[1].toLongOrNull() ?: return null
    val d = parts[2].toLongOrNull() ?: return null
    if (m !in 1..12 || d !in 1..31 || y !in 1970..9999) return null
    return daysFromCivil(y, m, d) * 86_400
}

/**
 * Parse the search box. Unknown `key:value` pairs and malformed values are kept as plain
 * text, so nothing the user typed is silently dropped.
 */
fun parseSearch(input: String): SearchQuery {
    val text = ArrayList<String>()
    val from = ArrayList<String>()
    val to = ArrayList<String>()
    val subject = ArrayList<String>()
    val labels = ArrayList<String>()
    val space = ArrayList<String>()
    var q = SearchQuery()
    for (token in tokens(input)) {
        val colon = token.indexOf(':')
        if (colon < 0 || colon == token.length - 1) {
            text.add(token)
            continue
        }
        val key = token.substring(0, colon).asciiLower()
        val value = token.substring(colon + 1)
        val lower = value.asciiLower()
        when {
            key == "from" -> from.add(value)
            key == "to" -> to.add(value)
            key == "subject" -> subject.add(value)
            key == "has" && (lower == "attachment" || lower == "attachments") -> q = q.copy(hasAttachment = true)
            key == "is" && lower == "unread" -> q = q.copy(seen = false)
            key == "is" && lower == "read" -> q = q.copy(seen = true)
            key == "is" && (lower == "flagged" || lower == "starred") -> q = q.copy(flagged = true)
            key == "is" && lower == "vip" -> q = q.copy(vip = true)
            key == "label" || key == "tag" -> labels.add(value)
            key == "space" -> space.add(value)
            key == "before" && parseDate(value) != null -> q = q.copy(before = parseDate(value))
            key == "after" && parseDate(value) != null -> q = q.copy(after = parseDate(value))
            else -> text.add(token)
        }
    }
    return q.copy(text = text, from = from, to = to, subject = subject, labels = labels, space = space)
}
