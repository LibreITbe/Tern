package dev.tern.core.calendar

import dev.tern.core.jmap.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

// Port of `tern_calendar::ical`: JSCalendar → iCalendar (RFC 5545) for exporting a
// calendar as an .ics file. Stalwart (v1.2) has no JMAP way to hand out iCalendar
// (events have no blob; only CalDAV, which Tern doesn't speak), so Tern writes it.
//
// Covered: title, description, location, start / duration / time zone (TZID with a
// generated VTIMEZONE), all-day dates, recurrence rules, excluded and changed
// instances (EXDATE, RECURRENCE-ID components, RDATE for extra dates), alerts
// (VALARM), organizer and attendees, status, free/busy (TRANSP), keywords
// (CATEGORIES), privacy (CLASS), priority, sequence; tasks as VTODO. Text is escaped
// and lines folded at 75 octets.

private const val PRODID = "-//Tern//Tern Calendar//EN"

private val UTC_COMPACT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
private val DATE_COMPACT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd")
private val ZONE_NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("zzz", Locale.ROOT)

/** Zones written as UTC ("…Z") instead of a TZID. */
private fun isUtc(zone: String) =
    zone in setOf("UTC", "Etc/UTC", "Etc/GMT", "GMT", "Etc/Zulu", "Zulu", "Etc/Universal")

// --- text ---------------------------------------------------------------------------

/** TEXT value escaping (RFC 5545 §3.3.11). */
internal fun icalEscapeText(s: String): String {
    val out = StringBuilder(s.length)
    val t = s.replace("\r\n", "\n")
    var i = 0
    while (i < t.length) {
        val cp = t.codePointAt(i)
        when {
            cp == '\\'.code -> out.append("\\\\")
            cp == ';'.code -> out.append("\\;")
            cp == ','.code -> out.append("\\,")
            cp == '\n'.code || cp == '\r'.code -> out.append("\\n")
            isControl(cp) && cp != '\t'.code -> {}
            else -> out.appendCodePoint(cp)
        }
        i += Character.charCount(cp)
    }
    return out.toString()
}

/** A parameter value: no quotes or control characters; quoted when it holds `:`, `;` or `,`. */
internal fun icalParam(s: String): String {
    val clean = s.filter { it != '"' && !isControl(it.code) }
    return if (clean.any { it == ':' || it == ';' || it == ',' }) "\"$clean\"" else clean
}

/** A URI / cal-address value: one line, nothing else touched. */
private fun uri(s: String): String = s.filter { !isControl(it.code) }

/** Fold a content line at 75 octets (never inside a UTF-8 character). */
internal fun icalFold(line: String, out: StringBuilder) {
    var width = 0
    var limit = 75
    var i = 0
    while (i < line.length) {
        val cp = line.codePointAt(i)
        val n = utf8Len(cp)
        if (width + n > limit) {
            out.append("\r\n ")
            width = 0
            limit = 74 // the leading space counts
        }
        out.appendCodePoint(cp)
        width += n
        i += Character.charCount(cp)
    }
    out.append("\r\n")
}

private class Writer {
    val out = StringBuilder()
    fun line(s: String) = icalFold(s, out)
    fun text(name: String, value: String) {
        if (value.isNotEmpty()) line("$name:${icalEscapeText(value)}")
    }
}

// --- dates ----------------------------------------------------------------------------

private fun compact(t: LocalDateTime): String = t.format(COMPACT_FORMAT)

private fun utcCompact(s: String): String? =
    runCatching { OffsetDateTime.parse(s).toInstant().atOffset(ZoneOffset.UTC).format(UTC_COMPACT) }.getOrNull()

/** How an event's local times are written. */
private sealed class Form {
    object Date : Form()
    object Floating : Form()
    object Utc : Form()
    class Zoned(val zone: String) : Form()

    /** `NAME;params:value` for a local date-time. */
    fun prop(name: String, t: LocalDateTime): String = when (this) {
        Date -> "$name;VALUE=DATE:${t.format(DATE_COMPACT)}"
        Floating -> "$name:${compact(t)}"
        Utc -> "$name:${compact(t)}Z"
        is Zoned -> "$name;TZID=${icalParam(zone)}:${compact(t)}"
    }

    /** An RRULE UNTIL (UTC for zoned times, as RFC 5545 requires). */
    fun until(t: LocalDateTime): String? = when (this) {
        Date -> t.format(DATE_COMPACT)
        Floating -> compact(t)
        Utc -> "${compact(t)}Z"
        is Zoned -> {
            val z = namedZone(zone)
            val offsets = z?.rules?.getValidOffsets(t)
            if (offsets.isNullOrEmpty()) {
                null
            } else {
                Instant.ofEpochSecond(offsets.minOf { t.toEpochSecond(it) }).atOffset(ZoneOffset.UTC).format(UTC_COMPACT)
            }
        }
    }

    companion object {
        fun of(v: JsonElement?): Form {
            if (v["showWithoutTime"].isTrue()) return Date
            val z = v["timeZone"].str()
            return when {
                z != null && isUtc(z) -> Utc
                z != null && namedZone(z) != null -> Zoned(z)
                else -> Floating
            }
        }
    }
}

// --- time zones -------------------------------------------------------------------

/** Offset as "+HHMM" (or "+HHMMSS"). */
private fun offsetText(secs: Int): String {
    val sign = if (secs < 0) '-' else '+'
    val a = Math.abs(secs)
    val h = a / 3600
    val m = a / 60 % 60
    val s = a % 60
    return if (s == 0) {
        String.format(Locale.ROOT, "%c%02d%02d", sign, h, m)
    } else {
        String.format(Locale.ROOT, "%c%02d%02d%02d", sign, h, m, s)
    }
}

private class Observance(
    /** Local wall time (in the old offset) when it starts. */
    val start: LocalDateTime,
    val from: Int,
    val to: Int,
    val dst: Boolean,
    val name: String?,
)

private data class OffsetInfo(val offset: Int, val dst: Boolean)

/**
 * The zone's offsets in [fromYear, toYear]: the one at the start, then every change
 * (found day by day, then to the second).
 */
private fun observances(tz: ZoneId, fromYear: Int, toYear: Int): List<Observance> {
    val rules = tz.rules
    fun at(t: Long): OffsetInfo {
        val i = Instant.ofEpochSecond(t)
        return OffsetInfo(rules.getOffset(i).totalSeconds, rules.isDaylightSavings(i))
    }
    fun name(t: Long) = zoneAbbreviation(tz, Instant.ofEpochSecond(t))
    fun yearStart(y: Int) = LocalDateTime.of(y, 1, 1, 0, 0).toEpochSecond(ZoneOffset.UTC)
    val start = yearStart(fromYear)
    val end = yearStart(toYear + 1)
    val first = at(start)
    fun wall(t: Long) = LocalDateTime.ofEpochSecond(t, 0, ZoneOffset.UTC)
    val out = mutableListOf(Observance(wall(start + first.offset), first.offset, first.offset, first.dst, name(start)))
    var current = first
    var t = start
    while (t < end) {
        val next = minOf(t + 86_400, end)
        val o = at(next)
        if (o.offset != current.offset || o.dst != current.dst) {
            // The first second with the new offset, in (t, next].
            var lo = t
            var hi = next
            while (hi - lo > 1) {
                val mid = lo + (hi - lo) / 2
                val m = at(mid)
                if (m.offset == current.offset && m.dst == current.dst) lo = mid else hi = mid
            }
            val new = at(hi)
            out += Observance(wall(hi + current.offset), current.offset, new.offset, new.dst, name(hi))
            current = new
        }
        t = next
    }
    return out
}

/**
 * The zone's short name at `at` (TZNAME). The Rust app takes chrono-tz's tzdb
 * abbreviations ("CET", "+04"); Java's names match for most zones and are the legacy
 * ones elsewhere ("GST" for Asia/Dubai). "GMT+03:00" style names become "+03".
 */
private fun zoneAbbreviation(zone: ZoneId, at: Instant): String? {
    val n = at.atZone(zone).format(ZONE_NAME)
    val m = Regex("""^GMT([+-])(\d\d):(\d\d)$""").matchEntire(n) ?: return n
    val (sign, h, min) = m.destructured
    return if (min == "00") "$sign$h" else "$sign$h$min"
}

private fun writeVtimezone(w: Writer, zone: String, fromYear: Int, toYear: Int) {
    val tz = namedZone(zone) ?: return
    w.line("BEGIN:VTIMEZONE")
    w.line("TZID:${icalParam(zone)}")
    for (o in observances(tz, fromYear, toYear)) {
        val kind = if (o.dst) "DAYLIGHT" else "STANDARD"
        w.line("BEGIN:$kind")
        w.line("DTSTART:${compact(o.start)}")
        w.line("TZOFFSETFROM:${offsetText(o.from)}")
        w.line("TZOFFSETTO:${offsetText(o.to)}")
        o.name?.takeIf { it.isNotEmpty() }?.let { w.line("TZNAME:${icalEscapeText(it)}") }
        w.line("END:$kind")
    }
    w.line("END:VTIMEZONE")
}

// --- events -------------------------------------------------------------------------

private fun address(p: JsonElement?): String? {
    val a = (p["calendarAddress"].str() ?: p["sendTo"]["imip"].str())
        ?: p["email"].str()?.let { "mailto:$it" }
        ?: return null
    return if (':' in a) a else "mailto:$a"
}

private fun writeParticipants(w: Writer, v: JsonElement?) {
    val parts = v["participants"].asObj()
    val organizer = v["organizerCalendarAddress"].str()
        ?: parts?.sortedValues()?.firstOrNull { it["roles"]["owner"].isTrue() }?.let(::address)
    if (organizer != null) {
        val name = parts?.sortedValues()
            ?.firstOrNull { p -> address(p)?.let { it.asciiLower() == organizer.asciiLower() } == true }
            ?.let { it["name"].str() }
        val cn = name?.let { ";CN=${icalParam(it)}" } ?: ""
        w.line("ORGANIZER$cn:${uri(organizer)}")
    }
    if (parts == null) return
    for (p in parts.sortedValues()) {
        val addr = address(p) ?: continue
        val roles = p["roles"]
        val isOrganizer = organizer?.asciiLower() == addr.asciiLower()
        if (isOrganizer && !roles["attendee"].isTrue() && !roles["chair"].isTrue()) continue // only the organizer, already written
        val role = when {
            roles["chair"].isTrue() || roles["owner"].isTrue() -> "CHAIR"
            roles["optional"].isTrue() -> "OPT-PARTICIPANT"
            roles["informational"].isTrue() -> "NON-PARTICIPANT"
            else -> "REQ-PARTICIPANT"
        }
        val line = StringBuilder("ATTENDEE")
        p["name"].str()?.takeIf { it.isNotEmpty() }?.let { line.append(";CN=${icalParam(it)}") }
        line.append(";ROLE=$role")
        val status = (p["participationStatus"].str() ?: "needs-action").uppercase()
        line.append(";PARTSTAT=${icalParam(status)}")
        if (p["expectReply"].isTrue()) line.append(";RSVP=TRUE")
        line.append(":${uri(addr)}")
        w.line(line.toString())
    }
}

private fun writeAlerts(w: Writer, v: JsonElement?) {
    val alerts = v["alerts"].asObj() ?: return
    val title = v["title"].str()?.takeIf { it.isNotEmpty() }
    for (a in alerts.sortedValues()) {
        val t = a["trigger"]
        val trigger = if (t["@type"].isStr("AbsoluteTrigger")) {
            val whenText = t["when"].str()?.let(::utcCompact) ?: continue
            "TRIGGER;VALUE=DATE-TIME:$whenText"
        } else {
            val offset = t["offset"].str()?.takeIf { parseDuration(it) != null } ?: continue
            if (t["relativeTo"].isStr("end")) "TRIGGER;RELATED=END:$offset" else "TRIGGER:$offset"
        }
        w.line("BEGIN:VALARM")
        w.line("ACTION:DISPLAY")
        w.line(trigger)
        w.text("DESCRIPTION", title ?: "Reminder")
        w.line("END:VALARM")
    }
}

/** The parts every component shares (UID, stamps, texts, people, alerts…). */
private fun writeCommon(w: Writer, v: JsonElement?, uid: String, now: String) {
    w.text("UID", uid)
    val stamp = v["updated"].str()?.let(::utcCompact)
    w.line("DTSTAMP:${stamp ?: now}")
    v["created"].str()?.let(::utcCompact)?.let { w.line("CREATED:$it") }
    stamp?.let { w.line("LAST-MODIFIED:$it") }
    v["sequence"].u64()?.takeIf { it > 0 }?.let { w.line("SEQUENCE:$it") }
    w.text("SUMMARY", v["title"].str() ?: "")
    w.text("DESCRIPTION", v["description"].str() ?: "")
    firstLocationName(v)?.let { w.text("LOCATION", it) }
    // RFC 7986 CONFERENCE for web calls (video calls Tern adds, dial-ins of others).
    v["virtualLocations"].asObj()?.let { m ->
        for (l in m.sortedValues()) {
            val link = l["uri"].str()?.let(::safeLink) ?: continue
            val features = listOf("audio", "video", "screen", "chat").filter { l["features"][it].isTrue() }
            val line = StringBuilder("CONFERENCE;VALUE=URI")
            if (features.isNotEmpty()) line.append(";FEATURE=${features.joinToString(",") { it.uppercase() }}")
            l["name"].str()?.takeIf { it.isNotEmpty() }?.let { line.append(";LABEL=${icalParam(it)}") }
            line.append(':').append(link)
            w.line(line.toString())
        }
    }
    val keywords = v["keywords"].asObj()?.keys?.sorted()?.map(::icalEscapeText) ?: emptyList()
    if (keywords.isNotEmpty()) w.line("CATEGORIES:${keywords.joinToString(",")}")
    when (v["privacy"].str()) {
        "private" -> w.line("CLASS:PRIVATE")
        "secret" -> w.line("CLASS:CONFIDENTIAL")
    }
    v["priority"].u64()?.takeIf { it in 1..9 }?.let { w.line("PRIORITY:$it") }
    writeParticipants(w, v)
}

/** One VEVENT: the series (`recurrenceId` null) or a changed instance. */
private fun writeEvent(w: Writer, v: JsonElement?, uid: String, now: String, recurrenceId: Pair<String, Form>?) {
    val form = Form.of(v)
    val start = parseLocal(v["start"].str()) ?: return
    val duration = v["duration"].str()?.takeIf { parseDuration(it) != null }
    w.line("BEGIN:VEVENT")
    writeCommon(w, v, uid, now)
    if (recurrenceId != null) {
        parseLocal(recurrenceId.first)?.let { w.line(recurrenceId.second.prop("RECURRENCE-ID", it)) }
    }
    w.line(form.prop("DTSTART", start))
    if (form === Form.Date) {
        val secs = duration?.let(::parseDuration) ?: 86_400
        val days = maxOf((secs + 86_399) / 86_400, 1)
        w.line(form.prop("DTEND", start.plusDays(days)))
    } else if (duration != null) {
        w.line("DURATION:$duration")
    }
    if (recurrenceId == null) {
        for (r in recurrenceRules(v)) {
            rruleValue(r) { form.until(it) }?.let { w.line("RRULE:$it") }
        }
        v["recurrenceOverrides"].asObj()?.let { overrides ->
            for ((rid, patch) in overrides.sortedEntries()) {
                val t = parseLocal(rid) ?: continue
                if (patch["excluded"].isTrue()) {
                    w.line(form.prop("EXDATE", t))
                } else if (!isRuleInstance(v, rid)) {
                    w.line(form.prop("RDATE", t))
                }
            }
        }
    }
    v["status"].str()?.takeIf { it in setOf("confirmed", "tentative", "cancelled") }?.let {
        w.line("STATUS:${it.uppercase()}")
    }
    w.line(if (v["freeBusyStatus"].isStr("free")) "TRANSP:TRANSPARENT" else "TRANSP:OPAQUE")
    writeAlerts(w, v)
    w.line("END:VEVENT")
}

private fun writeTask(w: Writer, v: JsonElement?, uid: String, now: String) {
    val form = Form.of(v)
    w.line("BEGIN:VTODO")
    writeCommon(w, v, uid, now)
    parseLocal(v["start"].str())?.let { w.line(form.prop("DTSTART", it)) }
    parseLocal(v["due"].str())?.let { w.line(form.prop("DUE", it)) }
    when (v["progress"].str()) {
        "completed" -> {
            w.line("STATUS:COMPLETED")
            w.line("PERCENT-COMPLETE:100")
        }
        "in-process" -> w.line("STATUS:IN-PROCESS")
        "cancelled" -> w.line("STATUS:CANCELLED")
        else -> w.line("STATUS:NEEDS-ACTION")
    }
    writeAlerts(w, v)
    w.line("END:VTODO")
}

private fun years(v: JsonElement?, range: IntArray?): IntArray? {
    var r = range
    fun see(s: String?) {
        val y = parseLocal(s)?.year ?: return
        r = r?.let { intArrayOf(minOf(it[0], y), maxOf(it[1], y)) } ?: intArrayOf(y, y)
    }
    see(v["start"].str())
    see(v["due"].str())
    v["recurrenceOverrides"].asObj()?.let { o ->
        for ((rid, patch) in o.sortedEntries()) {
            see(rid)
            see(patch["start"].str())
        }
    }
    return r
}

/**
 * A whole calendar as an iCalendar document (CRLF lines). `events` are the server's
 * JSCalendar objects; `now` (unix seconds) stamps the ones without an `updated` time.
 */
fun exportCalendar(name: String, events: List<JsonElement>, now: Long): String {
    val nowText = Instant.ofEpochSecond(now).atOffset(ZoneOffset.UTC).format(UTC_COMPACT)
    val w = Writer()
    w.line("BEGIN:VCALENDAR")
    w.line("VERSION:2.0")
    w.line("PRODID:$PRODID")
    w.line("CALSCALE:GREGORIAN")
    w.text("X-WR-CALNAME", name)

    // Every named zone in use, with its offsets over the years the events span
    // (recurring ones run on: a few years past today).
    val zones = mutableListOf<String>()
    var range: IntArray? = null
    for (v in events) {
        val z = v["timeZone"].str()
        if (!v["showWithoutTime"].isTrue() && z != null && !isUtc(z) && namedZone(z) != null && z !in zones) zones += z
        range = years(v, range)
    }
    zones.sort()
    val thisYear = Instant.ofEpochSecond(now).atOffset(ZoneOffset.UTC).year
    val first = range?.get(0) ?: thisYear
    val last = range?.get(1) ?: thisYear
    val from = maxOf(first - 1, 1900)
    val to = minOf(maxOf(last, thisYear) + 5, from + 80)
    for (z in zones) writeVtimezone(w, z, from, to)

    for (v in events) {
        val uid = v["uid"].str()?.takeIf { it.isNotEmpty() } ?: "${v["id"].str() ?: "event"}@tern"
        if (isTask(v)) {
            writeTask(w, v, uid, nowText)
            continue
        }
        writeEvent(w, v, uid, nowText, null)
        val form = Form.of(v)
        v["recurrenceOverrides"].asObj()?.let { overrides ->
            for ((rid, patch) in overrides.sortedEntries()) {
                if (patch["excluded"].isTrue()) continue
                val instance: JsonObject = patched(v, patch, rid)
                    .without("recurrenceRules").without("recurrenceRule").without("recurrenceOverrides")
                writeEvent(w, instance, uid, nowText, rid to form)
            }
        }
    }
    w.line("END:VCALENDAR")
    return w.out.toString()
}

/** Rust's `String::from_utf8_lossy` (the JDK's decoder replaces bad bytes too). */
private fun lossy(data: ByteArray, max: Int): String =
    String(data, 0, minOf(data.size, max), Charsets.UTF_8)

/** Does this look like iCalendar (whatever the server called it)? */
fun looksLikeIcalendar(data: ByteArray): Boolean {
    val text = lossy(data, 1024).trimStart('﻿').trimStart()
    return text.length >= 15 && text.substring(0, 15).asciiUpper() == "BEGIN:VCALENDAR"
}

private fun unfold(text: String) = text.replace("\r\n ", "").replace("\r\n\t", "").replace("\n ", "")

/** Rust's `str::lines`: split at `\n`, one trailing `\r` removed, no last empty line. */
private fun rustLines(s: String): List<String> {
    if (s.isEmpty()) return emptyList()
    val parts = s.split('\n').toMutableList()
    if (parts.last().isEmpty()) parts.removeAt(parts.size - 1)
    return parts.map { it.removeSuffix("\r") }
}

/** The calendar's own name (`X-WR-CALNAME`), if the file has one. */
fun calendarName(data: ByteArray): String? {
    val text = lossy(data, 64 * 1024)
    val line = rustLines(unfold(text)).firstOrNull {
        val u = it.asciiUpper()
        u.startsWith("X-WR-CALNAME:") || u.startsWith("X-WR-CALNAME;")
    } ?: return null
    val colon = line.indexOf(':')
    if (colon < 0) return null
    val value = line.substring(colon + 1).trimEnd('\r')
    val out = StringBuilder()
    var i = 0
    while (i < value.length) {
        val cp = value.codePointAt(i)
        i += Character.charCount(cp)
        if (cp == '\\'.code) {
            if (i < value.length) {
                val next = value.codePointAt(i)
                i += Character.charCount(next)
                if (next == 'n'.code || next == 'N'.code) out.append(' ') else out.appendCodePoint(next)
            }
        } else if (!isControl(cp)) {
            out.appendCodePoint(cp)
        }
    }
    val trimmed = out.toString().trim()
    val name = trimmed.codePoints().limit(100).collect(::StringBuilder, StringBuilder::appendCodePoint, StringBuilder::append).toString()
    return name.ifEmpty { null }
}

/**
 * How many events (and tasks) a file holds: distinct UIDs of VEVENT/VTODO components
 * (changed instances share their series' UID). A quick look before importing; the
 * server does the real parsing.
 */
fun countEvents(data: ByteArray): Int {
    val text = String(data, Charsets.UTF_8)
    // Unfold first (a UID may be folded).
    val uids = mutableListOf<String>()
    var withoutUid = 0
    var depth = 0
    var uidSeen = false
    for (raw in rustLines(unfold(text))) {
        val line = raw.trimEnd('\r')
        val upper = line.asciiUpper()
        if (upper == "BEGIN:VEVENT" || upper == "BEGIN:VTODO") {
            depth += 1
            uidSeen = false
        } else if ((upper == "END:VEVENT" || upper == "END:VTODO") && depth > 0) {
            depth -= 1
            if (!uidSeen) withoutUid += 1
        } else if (depth > 0 && (upper.startsWith("UID:") || upper.startsWith("UID;"))) {
            uidSeen = true
            val colon = line.indexOf(':')
            val value = if (colon < 0) "" else line.substring(colon + 1).trim()
            if (value !in uids) uids += value
        }
    }
    return uids.size + withoutUid
}
