package dev.tern.core.mail

/*
 * Port of `tern_core::merge`. Mail merge: one message, a personal copy for every
 * recipient, with placeholders filled in per person. English and Dutch names work;
 * matching ignores case and spaces inside the braces.
 */

/** The person a copy goes to. */
data class MergePerson(
    val firstName: String = "",
    val name: String = "",
    val email: String = "",
)

/** Longest placeholder name (UTF-8 bytes between the braces). */
private const val MAX_FIELD = 30

/** What a placeholder stands for, by its name inside `{…}`. */
private fun field(name: String, p: MergePerson): String? {
    val key = name.filter { !it.isWhitespace() && it != '-' && it != '_' }.lowercase()
    return when (key) {
        "firstname", "voornaam" -> p.firstName
        "name", "naam", "fullname", "volledigenaam" -> p.name
        "email", "emailaddress", "emailadres" -> p.email
        else -> null
    }
}

private fun escapeHtml(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Index of the first `}` in `after` if the name before it is short enough. */
private fun closeOf(after: String): Int? {
    val close = after.indexOf('}')
    if (close < 0) return null
    return if (after.substring(0, close).byteLen() <= MAX_FIELD) close else null
}

/**
 * `text` with every known placeholder replaced (escaped for HTML when `html`); unknown
 * `{…}` stay as they are.
 */
fun fillMerge(text: String, person: MergePerson, html: Boolean): String {
    val out = StringBuilder(text.length)
    var rest = text
    while (true) {
        val open = rest.indexOf('{')
        if (open < 0) break
        out.append(rest, 0, open)
        val after = rest.substring(open + 1)
        val close = closeOf(after)
        if (close != null) {
            val v = field(after.substring(0, close), person)
            when {
                v != null && html -> out.append(escapeHtml(v))
                v != null -> out.append(v)
                else -> out.append(rest, open, open + close + 2)
            }
            rest = after.substring(close + 1)
        } else {
            out.append('{')
            rest = after
        }
    }
    out.append(rest)
    return out.toString()
}

/** Whether `text` uses any placeholder Tern fills in. */
fun hasMergeFields(text: String): Boolean {
    val empty = MergePerson()
    var rest = text
    while (true) {
        val open = rest.indexOf('{')
        if (open < 0) return false
        val after = rest.substring(open + 1)
        val close = closeOf(after)
        if (close != null && field(after.substring(0, close), empty) != null) return true
        rest = after
    }
}

/**
 * A first name for a recipient: the contact's given name, else the first word of the
 * display name (not when that is an address).
 */
fun firstNameFor(given: String?, display: String?): String {
    given?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val d = display?.trim()?.takeIf { !it.contains('@') } ?: return ""
    val comma = d.indexOf(',')
    // "Smit, Eva" → Eva
    val word = if (comma >= 0 && d.substring(comma + 1).isNotBlank()) {
        d.substring(comma + 1).splitWhitespace().firstOrNull()
    } else {
        d.splitWhitespace().firstOrNull()
    }
    return (word ?: "").trim('"', '\'')
}
