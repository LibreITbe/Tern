package dev.tern.core.mail

/* Port of `tern_core::later`. Send later and snooze: time formats and the snooze / follow-up keywords. */

/** Unix seconds → "2026-11-25T20:23:00Z". */
fun formatUtc(t: Long): String {
    val days = Math.floorDiv(t, 86_400L)
    val secs = Math.floorMod(t, 86_400L)
    // Civil from days (Howard Hinnant's algorithm).
    val z = days + 719_468
    val era = Math.floorDiv(z, 146_097L)
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    val y = yoe + era * 400 + (if (m <= 2) 1 else 0)
    return String.format(java.util.Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02dZ", y, m, d, secs / 3600, secs % 3600 / 60, secs % 60)
}

/**
 * Prefix of the keyword that marks a snoozed message and when it wakes
 * (`$snoozed-<unix seconds>`): kept on the server, so every device agrees.
 */
const val SNOOZE_PREFIX = "\$snoozed-"

fun snoozeKeyword(until: Long): String = "$SNOOZE_PREFIX$until"

/** The wake time in a snooze keyword. */
fun snoozeUntil(keyword: String): Long? = timeAfter(keyword, SNOOZE_PREFIX)

/**
 * Prefix of the keyword on a sent message that asks for a follow-up reminder
 * (`$followup-<unix seconds>`): if nobody has replied by then, the message comes back to
 * the Inbox, unread, marked with [FOLLOW_UP].
 */
const val FOLLOW_UP_PREFIX = "\$followup-"

/** A sent message that came back because nobody replied ("Follow up" chip). */
const val FOLLOW_UP = "\$followup"

fun followUpKeyword(at: Long): String = "$FOLLOW_UP_PREFIX$at"

/** The reminder time in a follow-up keyword. */
fun followUpDue(keyword: String): Long? = timeAfter(keyword, FOLLOW_UP_PREFIX)

private fun timeAfter(keyword: String, prefix: String): Long? {
    val k = keyword.asciiLower()
    return if (k.startsWith(prefix)) k.substring(prefix.length).toLongOrNull() else null
}
