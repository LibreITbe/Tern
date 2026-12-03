package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.json.JsonElement

// Port of `tern_calendar::alerts`: which alerts of an event fall in a time window.

/** A reminder to show. */
data class DueAlert(
    /** Stable per event, instance and alert (to show each once). */
    val key: String,
    /** When to show it (unix seconds). */
    val at: Long,
    val occurrence: Occurrence,
)

private class Trigger(val key: String, val offset: Long?, val fromEnd: Boolean, val absolute: Long?)

/**
 * The alerts of `event` (its own, or the calendar's defaults when it uses them) that
 * are due in [from, to). Cancelled events have none.
 */
fun dueAlerts(event: JsonElement?, calendar: JsonElement?, from: Long, to: Long): List<DueAlert> {
    if (event["status"].isStr("cancelled")) return emptyList()
    val allDay = event["showWithoutTime"].isTrue()
    val alerts = if (event["useDefaultAlerts"].isTrue()) {
        calendar?.let { it[if (allDay) "defaultAlertsWithoutTime" else "defaultAlertsWithTime"] }
    } else {
        event["alerts"]
    }
    val map = alerts.asObj()?.takeIf { it.isNotEmpty() } ?: return emptyList()
    // Offsets relative to the start (or end), in seconds; absolute triggers as times.
    val triggers = map.sortedEntries()
        .filter { (_, a) -> a["acknowledged"].isNull() }
        .mapNotNull { (k, a) ->
            val t = a["trigger"]
            if (t["@type"].isStr("AbsoluteTrigger")) {
                val when_ = t["when"].str()?.let { utcOf(it.trimEnd('Z'), "UTC") } ?: return@mapNotNull null
                Trigger(k, null, false, when_)
            } else {
                val offset = t["offset"].str()?.let(::parseDuration) ?: return@mapNotNull null
                Trigger(k, offset, t["relativeTo"].isStr("end"), null)
            }
        }
    if (triggers.isEmpty()) return emptyList()
    // Instances whose reminders could fall in the window (offsets up to a week either way).
    val margin = 8 * 86_400L
    val out = mutableListOf<DueAlert>()
    for (occ in occurrences(event, from - margin, to + margin)) {
        for (tr in triggers) {
            val at = when {
                tr.absolute != null -> tr.absolute
                tr.offset != null -> (if (tr.fromEnd) occ.endUtc else occ.startUtc) + tr.offset
                else -> continue
            }
            if (at in from until to) {
                out += DueAlert("${occ.eventId}/${occ.recurrenceId ?: "-"}/${tr.key}", at, occ)
            }
        }
    }
    return out.sortedBy { it.at }
}
