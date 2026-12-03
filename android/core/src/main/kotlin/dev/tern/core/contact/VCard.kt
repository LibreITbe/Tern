package dev.tern.core.contact

import dev.tern.core.calendar.asObj
import dev.tern.core.calendar.get
import dev.tern.core.calendar.isStr
import dev.tern.core.calendar.isTrue
import dev.tern.core.calendar.sortedEntries
import dev.tern.core.calendar.u64
import dev.tern.core.calendar.utf8Len
import dev.tern.core.jmap.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

// Port of `tern_core::vcard`: JSContact cards (RFC 9553, as Stalwart stores them) →
// vCard 4.0 (RFC 6350) for "Export contacts". Stalwart has no JMAP way to hand out
// vCard text, so Tern writes it: names, emails, phones, organizations, titles,
// addresses, notes, anniversaries, links, categories, photos and groups (KIND:group +
// MEMBER), with RFC 6350 escaping and line folding.

/** Escape a TEXT value (RFC 6350 §3.4): backslash, comma, semicolon and line breaks. */
fun escapeText(s: String): String {
    val out = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when (c) {
            '\\' -> out.append("\\\\")
            ',' -> out.append("\\,")
            ';' -> out.append("\\;")
            '\r' -> if (s.getOrNull(i + 1) != '\n') out.append("\\n")
            '\n' -> out.append("\\n")
            else -> out.append(c)
        }
        i += 1
    }
    return out.toString()
}

/** A parameter value (RFC 6868 caret encoding; quoted when needed). */
internal fun paramValue(s: String): String {
    val v = StringBuilder(s.length)
    for (c in s) {
        when (c) {
            '^' -> v.append("^^")
            '\n' -> v.append("^n")
            '"' -> v.append("^'")
            '\r' -> {}
            else -> v.append(c)
        }
    }
    val t = v.toString()
    return if (t.any { it == ':' || it == ';' || it == ',' }) "\"$t\"" else t
}

/**
 * Fold a content line to at most 75 octets per line (RFC 6350 §3.2), never inside a
 * UTF-8 character. Lines end with CRLF.
 */
fun foldLine(line: String): String {
    val out = StringBuilder(line.length + line.length / 70 * 3 + 2)
    var width = 0
    var limit = 75
    var i = 0
    while (i < line.length) {
        val cp = line.codePointAt(i)
        val n = utf8Len(cp)
        if (width + n > limit) {
            out.append("\r\n ")
            width = 0
            // Continuation lines start with the space: 74 octets of content.
            limit = 74
        }
        out.appendCodePoint(cp)
        width += n
        i += Character.charCount(cp)
    }
    out.append("\r\n")
    return out.toString()
}

private class Writer {
    val out = StringBuilder()

    /** `name` + `params` (already encoded `KEY=value`) + raw `value`. */
    fun raw(name: String, params: List<String>, value: String) {
        val line = StringBuilder(name)
        for (p in params) line.append(';').append(p)
        line.append(':').append(value)
        out.append(foldLine(line.toString()))
    }

    fun text(name: String, params: List<String>, value: String) = raw(name, params, escapeText(value))
}

private fun strOf(v: JsonElement?, field: String): String? = v[field].str()?.trim()?.takeIf { it.isNotEmpty() }

/** Entries of a map property, preferred first, then by key. */
private fun sortedEntries(card: JsonElement?, prop: String): List<Pair<String, JsonElement>> =
    (card[prop].asObj()?.entries?.map { it.key to it.value } ?: emptyList())
        .sortedWith(compareBy({ it.second["pref"].u64() ?: 101L }, { it.first }))

/** TYPE (contexts + extra types) and PREF parameters of an entry. */
private fun entryParams(entry: JsonElement?, extra: List<String>): List<String> {
    val types = mutableListOf<String>()
    if (entry["contexts"]["work"].isTrue()) types += "work"
    if (entry["contexts"]["private"].isTrue()) types += "home"
    types += extra
    val params = mutableListOf<String>()
    if (types.isNotEmpty()) params += "TYPE=${types.joinToString(",") { paramValue(it) }}"
    entry["pref"].u64()?.takeIf { it in 1..100 }?.let { params += "PREF=$it" }
    strOf(entry, "label")?.let { params += "LABEL=${paramValue(it)}" }
    return params
}

/** Components of `kinds` (in card order), escaped and joined. */
private fun components(parts: List<JsonElement>, kinds: List<String>, joiner: String): String =
    parts.filter { p -> p["kind"].str()?.let { it in kinds } == true }
        .mapNotNull { it["value"].str() }
        .map { escapeText(it.trim()) }
        .filter { it.isNotEmpty() }
        .joinToString(joiner)

/** A JSContact date (PartialDate or Timestamp) as a vCard date-and-or-time. */
private fun dateValue(date: JsonElement?): String? {
    date["utc"].str()?.let { utc ->
        // 2024-05-06T07:08:09Z → 20240506T070809Z
        return utc.filter { it != '-' && it != ':' }
    }
    val y = date["year"].u64()
    val m = date["month"].u64()
    val d = date["day"].u64()
    return when {
        y != null && m != null && d != null -> "${pad(y, 4)}${pad(m, 2)}${pad(d, 2)}"
        y != null && m != null && d == null -> "${pad(y, 4)}-${pad(m, 2)}"
        y != null && m == null && d == null -> pad(y, 4)
        y == null && m != null && d != null -> "--${pad(m, 2)}${pad(d, 2)}"
        y == null && m != null && d == null -> "--${pad(m, 2)}"
        y == null && m == null && d != null -> "---${pad(d, 2)}"
        else -> null
    }
}

private val PHONE_FEATURES = mapOf(
    "mobile" to "cell", "voice" to "voice", "fax" to "fax", "pager" to "pager",
    "text" to "text", "video" to "video", "textphone" to "textphone",
)

private fun writeCard(w: Writer, card: JsonElement?, photo: String?) {
    w.out.append("BEGIN:VCARD\r\n")
    w.raw("VERSION", emptyList(), "4.0")
    strOf(card, "uid")?.let { w.raw("UID", emptyList(), it) }
    val kind = strOf(card, "kind") ?: "individual"
    if (kind != "individual") w.text("KIND", emptyList(), kind)
    // FN is required: the name as Tern shows it.
    val full = strOf(card["name"], "full") ?: contactFromCard(card).displayName
    w.text("FN", emptyList(), full)
    (card["name"]["components"] as? JsonArray)?.let { parts ->
        val n = listOf(
            components(parts, listOf("surname", "surname2"), ","),
            components(parts, listOf("given"), ","),
            components(parts, listOf("given2"), ","),
            components(parts, listOf("title"), ","),
            components(parts, listOf("credential", "generation"), ","),
        )
        if (n.any { it.isNotEmpty() }) w.raw("N", emptyList(), n.joinToString(";"))
    }
    for ((_, nick) in sortedEntries(card, "nicknames")) {
        strOf(nick, "name")?.let { w.text("NICKNAME", entryParams(nick, emptyList()), it) }
    }
    for ((_, e) in sortedEntries(card, "emails")) {
        strOf(e, "address")?.let { w.text("EMAIL", entryParams(e, emptyList()), it) }
    }
    for ((_, p) in sortedEntries(card, "phones")) {
        val number = strOf(p, "number") ?: continue
        val extra = p["features"].asObj()?.sortedEntries()
            ?.filter { it.second.isTrue() }
            ?.mapNotNull { PHONE_FEATURES[it.first] } ?: emptyList()
        w.text("TEL", entryParams(p, extra), number)
    }
    for ((_, org) in sortedEntries(card, "organizations")) {
        val fields = mutableListOf(escapeText(strOf(org, "name") ?: ""))
        (org["units"] as? JsonArray)?.let { units ->
            fields += units.mapNotNull { it["name"].str() }.map { escapeText(it.trim()) }
        }
        if (fields.any { it.isNotEmpty() }) w.raw("ORG", entryParams(org, emptyList()), fields.joinToString(";"))
    }
    for ((_, title) in sortedEntries(card, "titles")) {
        strOf(title, "name")?.let { w.text(if (title["kind"].isStr("role")) "ROLE" else "TITLE", emptyList(), it) }
    }
    for ((_, adr) in sortedEntries(card, "addresses")) {
        val parts = (adr["components"] as? JsonArray)?.toList() ?: emptyList()
        val street = components(parts, listOf("name", "number", "block", "direction", "landmark"), " ")
        val fields = listOf(
            components(parts, listOf("postOfficeBox"), ","),
            components(parts, listOf("apartment", "room", "floor", "building"), " "),
            street,
            components(parts, listOf("locality", "district", "subdistrict"), ","),
            components(parts, listOf("region"), ","),
            components(parts, listOf("postcode"), ","),
            components(parts, listOf("country"), ","),
        )
        val params = entryParams(adr, emptyList()).toMutableList()
        strOf(adr, "full")?.let { params += "LABEL=${paramValue(it)}" }
        strOf(adr, "countryCode")?.let { params += "CC=${paramValue(it)}" }
        if (fields.any { it.isNotEmpty() }) w.raw("ADR", params, fields.joinToString(";"))
    }
    var birthday = false
    for ((_, a) in sortedEntries(card, "anniversaries")) {
        val date = dateValue(a["date"]) ?: continue
        val params = if (a["date"]["utc"].let { it is JsonPrimitive && it.isString }) listOf("VALUE=timestamp") else emptyList()
        when (a["kind"].str()) {
            "birth" -> if (!birthday) {
                birthday = true
                w.raw("BDAY", params, date)
            }
            "wedding" -> w.raw("ANNIVERSARY", params, date)
            "death" -> w.raw("DEATHDATE", params, date)
        }
    }
    for ((_, link) in sortedEntries(card, "links")) {
        strOf(link, "uri")?.let { w.raw("URL", entryParams(link, emptyList()), it) }
    }
    for ((_, svc) in sortedEntries(card, "onlineServices")) {
        strOf(svc, "uri")?.let { w.raw("IMPP", entryParams(svc, emptyList()), it) }
    }
    card["keywords"].asObj()?.let { keywords ->
        val list = keywords.sortedEntries().filter { it.second.isTrue() }.map { escapeText(it.first) }
        if (list.isNotEmpty()) w.raw("CATEGORIES", emptyList(), list.joinToString(","))
    }
    for ((_, note) in sortedEntries(card, "notes")) {
        note["note"].str()?.takeIf { it.trim().isNotEmpty() }?.let { w.text("NOTE", emptyList(), it) }
    }
    var wrotePhoto = false
    for ((_, m) in sortedEntries(card, "media")) {
        val prop = when (m["kind"].str()) {
            "photo" -> "PHOTO"
            "logo" -> "LOGO"
            "sound" -> "SOUND"
            else -> continue
        }
        val uri = if (prop == "PHOTO" && !wrotePhoto && m["blobId"].let { it is JsonPrimitive && it.isString }) {
            // A server blob: the caller downloaded it as a data: URL.
            photo
        } else {
            strOf(m, "uri")
        }
        if (uri != null) {
            if (prop == "PHOTO") wrotePhoto = true
            val params = entryParams(m, emptyList()).toMutableList()
            strOf(m, "mediaType")?.takeIf { !uri.startsWith("data:") }?.let { params += "MEDIATYPE=${paramValue(it)}" }
            w.raw(prop, params, uri)
        }
    }
    card["members"].asObj()?.let { members ->
        for (m in members.entries.filter { it.value.isTrue() }.map { it.key }.sorted()) w.raw("MEMBER", emptyList(), m)
    }
    w.raw("PRODID", emptyList(), "-//Tern//Tern Mail//EN")
    w.out.append("END:VCARD\r\n")
}

/**
 * One vCard 4.0 file for these cards. Each card may come with its photo as a `data:`
 * URL (for photos stored as server blobs).
 */
fun cardsToVcard(cards: List<Pair<JsonElement, String?>>): String {
    val w = Writer()
    for ((card, photo) in cards) writeCard(w, card, photo)
    return w.out.toString()
}
