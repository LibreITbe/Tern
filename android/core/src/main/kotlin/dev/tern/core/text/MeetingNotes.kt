package dev.tern.core.text

/*
 * Port of ui/src/meetingnotes.ts: the meeting companion's notes pad, plain text in,
 * a summary and tasks out.
 *   - "[ ] Send the quote @Eva"  → an action item for Eva (an attendee, matched by
 *     first name, full name or the start of the address); without @ it's yours
 *   - "[x] …"                    → an action item already done
 *   - any other line             → a note (a leading "- ", "* " or "• " is dropped)
 * Also the key under which a meeting's notes are kept (`meetingNoteKey`).
 */

/** Who's in the meeting, as the notes pad needs it. */
data class NoteAttendee(val name: String, val email: String, val me: Boolean)

data class NoteAction(
    val text: String,
    /** The attendee it's for; null = you (or [ownerName]). */
    val owner: NoteAttendee?,
    /** "@Someone" who isn't an attendee. */
    val ownerName: String?,
    val done: Boolean,
)

data class ParsedNotes(val notes: List<String>, val actions: List<NoteAction>)

private val ACTION = Regex("^\\s*(?:[-*]\\s*)?\\[( |x|X)?]\\s*(.*)$")
private val MENTION = Regex("(^|\\s)@([\\p{L}\\p{N}._-]+)")

/** The notes key of a meeting: `event:<id>` plus `@<recurrence id>` for one occurrence. */
fun meetingNoteKey(eventId: String, recurrenceId: String?): String =
    "event:$eventId" + (recurrenceId?.let { "@$it" } ?: "")

/** First name, as written in mail ("Eva Smit" → "Eva"; "eva.smit@x" → "eva"). */
fun firstName(a: NoteAttendee): String =
    a.name.trim().split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotEmpty() }
        ?: a.email.split(Regex("[.@_-]")).first().trim()

private fun findAttendee(name: String, attendees: List<NoteAttendee>): NoteAttendee? {
    val n = name.lowercase()
    return attendees.firstOrNull { firstName(it).lowercase() == n }
        ?: attendees.firstOrNull { it.name.lowercase().replace(Regex("\\s+"), "") == n }
        ?: attendees.firstOrNull { it.email.lowercase().startsWith(n) }
}

fun parseNotes(text: String, attendees: List<NoteAttendee>): ParsedNotes {
    val notes = ArrayList<String>()
    val actions = ArrayList<NoteAction>()
    for (raw in text.split("\n")) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val m = ACTION.find(line)
        if (m == null) {
            notes += line.replace(Regex("^[-*•]\\s+"), "")
            continue
        }
        var body = m.groupValues[2].trim()
        if (body.isEmpty()) continue
        var owner: NoteAttendee? = null
        var ownerName: String? = null
        val mention = MENTION.find(body)
        if (mention != null) {
            val who = findAttendee(mention.groupValues[2], attendees)
            if (who != null && !who.me) owner = who else if (who == null) ownerName = mention.groupValues[2]
            body = body.replaceFirst(mention.value, mention.groupValues[1]).replace(Regex("\\s{2,}"), " ").trim()
        }
        actions += NoteAction(body, owner, ownerName, m.groupValues[1].lowercase() == "x")
    }
    return ParsedNotes(notes, actions)
}

/** The words of the summary mail (translated by the caller). */
data class SummaryWords(val intro: String, val notes: String, val actions: String, val you: String, val done: String, val thanks: String)

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/** The summary mail's body (HTML for the composer, sanitized again when sent). */
fun summaryHtml(parsed: ParsedNotes, words: SummaryWords): String {
    val parts = mutableListOf("<p>${esc(words.intro)}</p>")
    if (parsed.notes.isNotEmpty()) parts += "<p><b>${esc(words.notes)}</b></p><ul>" + parsed.notes.joinToString("") { "<li>${esc(it)}</li>" } + "</ul>"
    if (parsed.actions.isNotEmpty()) {
        val items = parsed.actions.joinToString("") { a ->
            val who = a.owner?.let { it.name.ifEmpty { it.email } } ?: a.ownerName ?: words.you
            "<li><b>${esc(who)}</b>: ${esc(a.text)}${if (a.done) " (${esc(words.done)})" else ""}</li>"
        }
        parts += "<p><b>${esc(words.actions)}</b></p><ul>$items</ul>"
    }
    parts += "<p>${esc(words.thanks)}</p>"
    return parts.joinToString("")
}

/** The same summary as plain text (the beta's composer takes text). */
fun summaryText(parsed: ParsedNotes, words: SummaryWords): String {
    val out = StringBuilder(words.intro).append("\n\n")
    if (parsed.notes.isNotEmpty()) {
        out.append(words.notes).append('\n')
        parsed.notes.forEach { out.append("- ").append(it).append('\n') }
        out.append('\n')
    }
    if (parsed.actions.isNotEmpty()) {
        out.append(words.actions).append('\n')
        parsed.actions.forEach { a ->
            val who = a.owner?.let { it.name.ifEmpty { it.email } } ?: a.ownerName ?: words.you
            out.append("- ").append(who).append(": ").append(a.text)
            if (a.done) out.append(" (").append(words.done).append(')')
            out.append('\n')
        }
        out.append('\n')
    }
    return out.append(words.thanks).toString()
}
