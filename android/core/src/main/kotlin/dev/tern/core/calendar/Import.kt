package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Port of `tern_calendar::import`: bringing iCalendar in. Events the server parsed
// (`CalendarEvent/parse`) made ready to create, plans for an import or a subscription
// refresh, and subscription URLs.
//
// Stalwart (v1.2, verified): an event UID is unique per *account* (a second event with
// the same UID in any calendar is refused: `invalidProperties` "An event with UID …
// already exists"), and parsed events carry a single `recurrenceRule` object, which
// Tern turns into `recurrenceRules`.

/** A subscribed calendar's description starts with this, then the feed URL. */
const val FEED_PREFIX = "Subscribed calendar: "

/** Fields the server manages, or that only matter in an iTIP message. */
private val META = setOf(
    "id", "uid", "calendarIds", "baseEventId", "blobId", "method", "iCalendar", "isDraft", "isOrigin",
    "created", "updated", "version",
    // Stalwart counts updates itself.
    "sequence", "useDefaultAlerts", "mayInviteSelf", "mayInviteOthers", "hideAttendees", "utcStart", "utcEnd",
)

/** FNV-1a: a stable stand-in UID for events without one. */
private fun fnv(s: String): ULong {
    var h = 0xcbf29ce484222325uL
    for (b in s.toByteArray(Charsets.UTF_8)) {
        h = h xor (b.toUByte().toULong())
        h *= 0x100000001b3uL
    }
    return h
}

private fun stripICalendar(v: JsonElement): JsonElement = when (v) {
    is JsonObject -> JsonObject(LinkedHashMap<String, JsonElement>().also { m ->
        for ((k, x) in v) if (k != "iCalendar") m[k] = stripICalendar(x)
    })
    is JsonArray -> JsonArray(v.map(::stripICalendar))
    else -> v
}

/**
 * A parsed event, ready to create: no server/iTIP fields or empty values,
 * `recurrenceRule` → `recurrenceRules`, and a UID (made from its content when the file
 * has none, so importing it again finds it).
 */
fun normalizeParsed(parsed: JsonElement): JsonElement {
    val o0 = parsed as? JsonObject ?: return parsed
    val kept = o0.filter { (k, v) -> v !is JsonNull && (k == "uid" || k !in META) }
    // Stalwart keeps iCalendar details it couldn't convert in nested `iCalendar`
    // objects (e.g. an alarm's DESCRIPTION) but doesn't store them.
    val o = LinkedHashMap((stripICalendar(JsonObject(kept)) as JsonObject))
    val rule = o.remove("recurrenceRule")
    if (rule is JsonObject) {
        val hasList = (o["recurrenceRules"] as? JsonArray)?.isNotEmpty() == true
        if (!hasList) o["recurrenceRules"] = JsonArray(listOf(rule.with("@type", JsonPrimitive("RecurrenceRule"))))
    }
    val hasUid = o["uid"].str()?.trim()?.isNotEmpty() == true
    if (!hasUid) {
        val key = listOf("title", "start", "duration", "timeZone").joinToString("|") { o[it].str() ?: "" }
        o["uid"] = JsonPrimitive("tern-" + fnv(key).toString(16).padStart(16, '0'))
    }
    return JsonObject(o)
}

/** The content of an event (what an import or refresh compares and sets). */
private fun content(v: JsonElement?): Map<String, JsonElement> =
    v.asObj()?.filter { (k, x) -> x !is JsonNull && k !in META } ?: emptyMap()

/**
 * The patch making `existing` (server JSON) hold `new`'s content: changed fields set,
 * fields `new` doesn't have removed. Empty when they match.
 */
fun replacePatch(existing: JsonElement?, new: JsonElement?): JsonObject {
    val old = content(existing)
    val n = content(new)
    val p = sortedMapOf<String, JsonElement>()
    for ((k, v) in n) if (old[k] != v) p[k] = v
    for (k in old.keys) if (k !in n) p[k] = JsonNull
    return JsonObject(p)
}

/** What an import or refresh is for. */
enum class PlanMode {
    /** Into a calendar of mine: an event already in the account (same UID, any calendar) is updated where it is. */
    IMPORT,

    /**
     * A subscription refresh: the calendar becomes the feed. Events that left the feed
     * are deleted; a UID that lives in another calendar is skipped (UIDs are unique per
     * account).
     */
    FEED,
}

/** The changes an import or refresh makes. */
data class ImportPlan(
    /** New events (with `calendarIds` set). */
    val create: List<JsonObject> = emptyList(),
    /** (event id, patch). */
    val update: List<Pair<String, JsonObject>> = emptyList(),
    val destroy: List<String> = emptyList(),
    val unchanged: Int = 0,
    val skipped: Int = 0,
)

/**
 * Plan bringing `parsed` (already [normalizeParsed]) into `calendar`. `existing`: the
 * account's events (server JSON), at least those with the same UIDs and, for a feed, all
 * of the calendar's.
 */
fun planImport(existing: List<JsonElement>, parsed: List<JsonElement>, calendar: String, mode: PlanMode): ImportPlan {
    val create = mutableListOf<JsonObject>()
    val update = mutableListOf<Pair<String, JsonObject>>()
    var unchanged = 0
    var skipped = 0
    fun inCalendar(e: JsonElement) = e["calendarIds"][calendar].isTrue()
    val seen = mutableListOf<String>()
    for (new in parsed) {
        val uid = new["uid"].str() ?: ""
        if (uid in seen) {
            skipped += 1 // the same event twice in one file
            continue
        }
        seen += uid
        val found = existing.filter { it["uid"].isStr(uid) }.firstOrNull { mode == PlanMode.IMPORT || inCalendar(it) }
            ?: existing.firstOrNull { it["uid"].isStr(uid) }
        when {
            found != null && mode == PlanMode.FEED && !inCalendar(found) -> skipped += 1
            found != null -> {
                val patch = replacePatch(found, new)
                if (patch.isEmpty()) unchanged += 1 else update += (found["id"].str() ?: "") to patch
            }
            else -> {
                val base = new as? JsonObject ?: JsonObject(emptyMap())
                create += base.with("calendarIds", JsonObject(mapOf(calendar to JsonPrimitive(true))))
            }
        }
    }
    val destroy = if (mode == PlanMode.FEED) {
        existing.filter { inCalendar(it) }
            .filter { (it["uid"].str() ?: "") !in seen }
            .mapNotNull { it["id"].str() }
    } else {
        emptyList()
    }
    return ImportPlan(create, update, destroy, unchanged, skipped)
}

/** What an import or refresh did, for the UI. */
@Serializable
data class ImportSummary(
    val created: Int = 0,
    val updated: Int = 0,
    val unchanged: Int = 0,
    val deleted: Int = 0,
    /** Left out: the same UID twice in the file, or (feeds) a UID that belongs to another calendar of the account. */
    val skipped: Int = 0,
    /** Refused by the server (the first few reasons in `errors`). */
    val failed: Int = 0,
    val errors: List<String> = emptyList(),
)

/**
 * A feed address as typed → the https URL to fetch. `webcal://` and `webcals://` become
 * https; plain http is only allowed for this computer (tests). Failures carry messages
 * for the user.
 */
fun feedUrl(input: String): Result<String> {
    fun err(msg: String) = Result.failure<String>(IllegalArgumentException(msg))
    val s = input.trim()
    if (s.isEmpty()) return err("enter the calendar's address")
    if (s.any { it.isWhitespace() || isControl(it.code) }) return err("that address isn't valid")
    val lower = s.asciiLower()
    val (https, rest) = when {
        lower.startsWith("webcals://") -> true to s.substring("webcals://".length)
        lower.startsWith("webcal://") -> true to s.substring("webcal://".length)
        lower.startsWith("https://") -> true to s.substring("https://".length)
        lower.startsWith("http://") -> false to s.substring("http://".length)
        else -> return err("use an https:// or webcal:// address")
    }
    val authority = rest.split('/', '?', '#').first()
    if ('@' in authority) return err("addresses with a user name or password aren't supported")
    val host = if (authority.startsWith("[")) {
        authority.substring(1).split(']').first()
    } else {
        authority.split(':').first()
    }
    if (host.isEmpty()) return err("that address isn't valid")
    if (!https && host !in setOf("localhost", "127.0.0.1", "::1")) return err("use an https:// or webcal:// address")
    return Result.success("${if (https) "https" else "http"}://$rest")
}

/** The description that marks a calendar as a subscription to `url`. */
fun feedDescription(url: String): String = "$FEED_PREFIX$url"

/** The feed URL of a subscribed calendar (from its description), if it is one. */
fun subscriptionUrl(description: String?): String? {
    val rest = description?.takeIf { it.startsWith(FEED_PREFIX) }?.removePrefix(FEED_PREFIX) ?: return null
    val url = rest.lineSequence().firstOrNull()?.trim() ?: return null
    return feedUrl(url).getOrNull()
}
