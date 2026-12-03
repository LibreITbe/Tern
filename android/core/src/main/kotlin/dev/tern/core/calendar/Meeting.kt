package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Port of `tern_calendar::meeting`: the link to join an event's video call.
//
// An event's call is its JSCalendar `virtualLocations` entry (Tern writes one for
// "Add video call"; Stalwart turns it into an iCalendar CONFERENCE for invitees and
// back). Invitations from other programs often only mention the link in the location
// or description, so known services are found there too.

/** A call to join: where, and which service (for the button's wording). */
@Serializable
data class MeetingLink(
    val url: String,
    /** "jitsi", "zoom", "teams", "meet" (Google Meet), "webex", "whereby" or "other". */
    val provider: String,
)

private const val MAX_URL = 2048

private fun isUrlEnd(c: Char) = c == '/' || c == '?' || c == '#'

/**
 * An `https` link fit to hand to the system browser: no spaces or control characters,
 * no user name or password in it, a host with a dot.
 */
fun safeLink(url: String): String? {
    val u = url.trim()
    if (u.toByteArray(Charsets.UTF_8).size > MAX_URL) return null
    if (u.any { it.isWhitespace() || isControl(it.code) }) return null
    if (u.length < 8 || !u.substring(0, 8).equals("https://", ignoreCase = true)) return null
    // `eq_ignore_ascii_case`: only ASCII letters may differ.
    if (u.substring(0, 8).asciiLower() != "https://") return null
    val rest = u.substring(8)
    val hostEnd = rest.indexOfFirst(::isUrlEnd).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, hostEnd)
    if ('@' in authority || '\\' in authority) return null
    val host = authority.split(':').first()
    if (host.isEmpty() || '.' !in host || host.startsWith('.') || host.endsWith('.') ||
        !host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' }
    ) return null
    return "https://$rest"
}

private fun hostAndPath(url: String): Pair<String, String> {
    val rest = url.substring(8)
    val end = rest.indexOfFirst(::isUrlEnd).let { if (it < 0) rest.length else it }
    val host = rest.substring(0, end).split(':').first()
    return host.asciiLower() to rest.substring(end)
}

private fun on(host: String, domain: String) = host == domain || host.endsWith(".$domain")

/** The service a link belongs to, if it is a meeting link of a known one. */
fun providerOf(url: String): String? {
    if (url.length < 8) return null
    val (host, rawPath) = hostAndPath(url)
    val path = rawPath.asciiLower()
    fun room(prefix: String) = path.startsWith(prefix) && path.length > prefix.length
    if (host == "meet.jit.si" || on(host, "8x8.vc")) return if (path.length > 1) "jitsi" else null
    if (on(host, "zoom.us") || on(host, "zoom.com") || on(host, "zoomgov.com")) {
        return if (room("/j/") || room("/my/") || room("/w/") || path.startsWith("/wc/join/")) "zoom" else null
    }
    if (host == "teams.microsoft.com" || host == "teams.live.com" || host == "teams.cloud.microsoft") {
        return if (room("/l/meetup-join/") || room("/meet/")) "teams" else null
    }
    if (host == "meet.google.com") return if (path.length > 4) "meet" else null
    if (on(host, "webex.com")) {
        return if ("/meet/" in path || "/j.php" in path || "/join" in path) "webex" else null
    }
    if (on(host, "whereby.com")) return if (path.length > 1) "whereby" else null
    return null
}

/** The first meeting link of a known service in free text. */
fun findMeetingLink(text: String): MeetingLink? {
    val lower = text.asciiLower()
    var from = 0
    while (true) {
        val i = lower.indexOf("https://", from)
        if (i < 0) return null
        val start = i
        var end = text.length
        for (j in start until text.length) {
            val c = text[j]
            if (c.isWhitespace() || c in "<>\"')]") {
                end = j; break
            }
        }
        val candidate = text.substring(start, end).trimEnd('.', ',', ';', ':', '!', '?')
        val url = safeLink(candidate)
        if (url != null) {
            val provider = providerOf(url)
            if (provider != null) return MeetingLink(url, provider)
        }
        from = maxOf(end, start + 8)
        if (from > text.length) return null
    }
}

/** The key and link of the event's first web call (`virtualLocations`). */
internal fun virtualLocation(v: JsonElement?): Pair<String, String>? {
    val map = v["virtualLocations"].asObj() ?: return null
    // Video first, then by key (stable).
    val entries = map.entries.sortedWith(
        compareBy<Map.Entry<String, JsonElement>>({ !it.value["features"]["video"].isTrue() }, { it.key }),
    )
    for ((k, l) in entries) {
        val u = l["uri"].str()?.let(::safeLink) ?: continue
        return k to u
    }
    return null
}

/**
 * The call to join for an event: its virtual location, else a known service's link in
 * the location or description.
 */
fun meetingLink(v: JsonElement?): MeetingLink? {
    virtualLocation(v)?.let { (_, url) -> return MeetingLink(url, providerOf(url) ?: "other") }
    val location = v["locations"].asObj()?.sortedValues()?.mapNotNull { it["name"].str() }?.joinToString(" ") ?: ""
    return findMeetingLink(location) ?: findMeetingLink(v["description"].str() ?: "")
}
