package dev.tern.core.jmap

import dev.tern.core.mail.ASSIGNED_PREFIX
import dev.tern.core.mail.TEAM_NOTE

/*
 * Port of `src-tauri/src/team.rs`: internal notes on a conversation in a (shared) folder.
 * A note is a small text message imported into the folder, in the conversation
 * (In-Reply-To / References; Stalwart v1.2 threads it), marked `$tern-note` and read.
 * Tern shows it as a note; other mail programs see an ordinary message from the colleague.
 * Stalwart (verified) takes no uploads into another user's account, so the blob is uploaded
 * through the user's own account and imported into the shared one.
 */

/** RFC 5322 date in UTC ("Fri, 27 Nov 2026 12:50:29 +0000"). */
fun rfc5322Date(t: Long): String {
    val days = Math.floorDiv(t, 86_400L)
    val secs = Math.floorMod(t, 86_400L)
    val d = java.time.LocalDate.ofEpochDay(days)
    val wd = listOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")[Math.floorMod(days, 7L).toInt()]
    val mon = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")[d.monthValue - 1]
    return "%s, %d %s %d %02d:%02d:%02d +0000".format(wd, d.dayOfMonth, mon, d.year, secs / 3600, secs % 3600 / 60, secs % 60)
}

/** One header line: no line breaks; non-ASCII as RFC 2047 Q encoded words. */
fun headerText(s: String): String {
    val clean = s.filter { !it.isISOControl() }
    if (clean.all { it.code < 128 }) return clean
    val words = mutableListOf<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < clean.length) {
        val cp = clean.codePointAt(i)
        i += Character.charCount(cp)
        val piece = StringBuilder()
        for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) {
            val u = b.toInt() and 0xff
            when {
                u < 128 && (u.toChar().isLetterOrDigit()) -> piece.append(u.toChar())
                u == ' '.code -> piece.append('_')
                else -> piece.append("=%02X".format(u))
            }
        }
        if (cur.length + piece.length > 60) { words += cur.toString(); cur.clear() }
        cur.append(piece)
    }
    words += cur.toString()
    return words.joinToString("\r\n ") { "=?UTF-8?Q?$it?=" }
}

/** What the newest message of the conversation tells a note (to thread with it). */
data class NoteContext(val parentMessageId: String?, val references: List<String>, val firstSubject: String, val newestReceivedAt: Long)

/** The note's raw message (text/plain, UTF-8, CRLF). */
fun teamNoteMessage(me: String, text: String, ctx: NoteContext, now: Long, randomId: String): String {
    val refs = (ctx.references + listOfNotNull(ctx.parentMessageId)).takeLast(20).map { "<$it>" }
    val sb = StringBuilder()
    sb.append("From: $me\r\nTo: $me\r\nSubject: ${headerText("Note: ${ctx.firstSubject}")}\r\n")
    sb.append("Date: ${rfc5322Date(now)}\r\nMessage-ID: <note-$randomId@tern.local>\r\n")
    ctx.parentMessageId?.let { sb.append("In-Reply-To: <$it>\r\n") }
    if (refs.isNotEmpty()) sb.append("References: ${refs.joinToString(" ")}\r\n")
    sb.append("X-Tern-Note: 1\r\nMIME-Version: 1.0\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\n")
    for (line in text.lines()) sb.append(line).append("\r\n")
    return sb.toString()
}

/** The conversation's emails' threading facts (`Email/get` of [ids]). */
suspend fun JmapClient.noteContext(ids: List<String>): NoteContext {
    val r = JRaw.call(
        this, listOf(Cap.MAIL), "Email/get",
        jsonOf("accountId" to JRaw.account(this), "ids" to ids, "properties" to listOf("messageId", "references", "subject", "receivedAt")),
    )
    val list = r.a("list").orEmpty().mapNotNull { it.obj() }.sortedBy { it.s("receivedAt") ?: "" }
    val newest = list.lastOrNull()
    return NoteContext(
        parentMessageId = JRaw.strings(newest?.get("messageId")).firstOrNull(),
        references = JRaw.strings(newest?.get("references")),
        firstSubject = list.firstOrNull()?.s("subject") ?: "",
        newestReceivedAt = JRaw.parseUtc(newest?.s("receivedAt")),
    )
}

/**
 * Imports a note (already uploaded as [blobId], possibly through another account) into
 * [mailboxId] with `$seen`, `$tern-note` and the conversation's assignment keywords, just
 * before the newest message so the conversation's row stays that message.
 */
suspend fun JmapClient.importTeamNote(blobId: String, mailboxId: String, assigned: List<String>, receivedAt: Long?) {
    val keywords = (listOf("\$seen", TEAM_NOTE) + assigned.filter { it.lowercase().startsWith(ASSIGNED_PREFIX) }).associateWith { true }
    val email = buildMap<String, Any?> {
        put("blobId", blobId)
        put("mailboxIds", mapOf(mailboxId to true))
        put("keywords", keywords)
        if (receivedAt != null && receivedAt > 0) put("receivedAt", java.time.Instant.ofEpochSecond(receivedAt).toString())
    }
    val r = JRaw.call(this, listOf(Cap.MAIL), "Email/import", jsonOf("accountId" to JRaw.account(this), "emails" to mapOf("note" to email)))
    JRaw.firstSetError(r, "notCreated")?.let { e -> throw JRaw.refused(e.s("type"), e.s("description") ?: "the note wasn't added") }
}
