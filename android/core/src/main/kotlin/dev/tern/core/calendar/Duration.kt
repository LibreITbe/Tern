package dev.tern.core.calendar

// Port of `tern_calendar::duration`: ISO 8601 durations as used by JSCalendar
// ("PT1H30M", "P1D", "P2W", "-PT15M").

/**
 * Seconds in a duration ("P1D" counts as 24 hours; JSCalendar's nominal days only
 * differ on daylight-saving days, which we accept). Null if malformed.
 */
fun parseDuration(s: String): Long? {
    val t = s.trim()
    val sign: Long
    val rest0: String
    if (t.startsWith("-")) {
        sign = -1; rest0 = t.substring(1)
    } else {
        sign = 1; rest0 = t.removePrefix("+")
    }
    if (!rest0.startsWith("P")) return null
    val rest = rest0.substring(1)
    val tIdx = rest.indexOf('T')
    val date = if (tIdx >= 0) rest.substring(0, tIdx) else rest
    val time = if (tIdx >= 0) rest.substring(tIdx + 1) else null
    var total = 0L
    var seen = false
    fun eat(part: String, units: Map<Char, Long>): Boolean {
        val num = StringBuilder()
        for (c in part) {
            if (c in '0'..'9') {
                num.append(c)
            } else {
                val secs = units[c] ?: return false
                val n = num.toString().toLongOrNull() ?: return false
                total += n * secs
                num.clear()
                seen = true
            }
        }
        return num.isEmpty()
    }
    if (!eat(date, mapOf('W' to 7 * 86_400L, 'D' to 86_400L))) return null
    if (time != null) {
        if (time.isEmpty()) return null
        if (!eat(time, mapOf('H' to 3_600L, 'M' to 60L, 'S' to 1L))) return null
    }
    return if (seen) sign * total else null
}

/** Seconds → the shortest ISO 8601 duration ("PT0S" for zero). */
fun formatDuration(secs: Long): String {
    val sign = if (secs < 0) "-" else ""
    var s = if (secs < 0) -secs else secs
    if (s == 0L) return "PT0S"
    val out = StringBuilder("${sign}P")
    if (s % 86_400 == 0L && s / 86_400 % 7 == 0L) return "$out${s / 604_800}W"
    val days = s / 86_400
    s %= 86_400
    if (days > 0) out.append("${days}D")
    if (s > 0) {
        out.append('T')
        val h = s / 3600
        val m = s % 3600 / 60
        val sec = s % 60
        if (h > 0) out.append("${h}H")
        if (m > 0) out.append("${m}M")
        if (sec > 0) out.append("${sec}S")
    }
    return out.toString()
}
