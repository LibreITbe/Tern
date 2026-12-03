package dev.tern.core.text

import kotlinx.serialization.Serializable

/*
 * A digest of a long conversation: questions to you that are still open, promises
 * on both sides (with whether the promiser wrote again), dates mentioned, and who
 * joined along the way. Pure: the app passes the conversation's messages with
 * their plain text (cached), oldest first. Port of `tern_calendar::digest`.
 */

/** One message of the conversation. */
data class DigestMessage(
    val id: String = "",
    /** Unix seconds. */
    val at: Long = 0,
    val fromName: String? = null,
    /** Lower case. */
    val fromEmail: String = "",
    /** Everyone on it (from, to, cc): (name, lower-case address). */
    val people: List<Pair<String?, String>> = emptyList(),
    /** Sent by you. */
    val mine: Boolean = false,
    /** Plain text (null: not cached). */
    val text: String? = null,
)

@Serializable
data class DigestLine(
    val emailId: String,
    val at: Long,
    /** Name or address of the writer ("" for you). */
    val who: String,
    val mine: Boolean,
    val text: String,
    /** Promises: when it's due. */
    val due: Long? = null,
    /** Promises: the promiser wrote again in the conversation after it. */
    val followed: Long? = null,
)

@Serializable
data class DigestPerson(
    val name: String? = null,
    val email: String,
    /** When they first appear (unix seconds). */
    val at: Long,
)

@Serializable
data class Digest(
    /** Questions in their messages after your last one (not answered yet), newest first. */
    val questions: List<DigestLine> = emptyList(),
    val promises: List<DigestLine> = emptyList(),
    /** Dates still ahead, mentioned in the conversation (at most four). */
    val dates: List<DigestLine> = emptyList(),
    /** People who weren't on the first message, in the order they joined. */
    val joined: List<DigestPerson> = emptyList(),
    /** Messages whose text wasn't cached (the digest leaves them out). */
    val unreadTexts: Int = 0,
)

private fun who(m: DigestMessage): String = if (m.mine) "" else m.fromName ?: m.fromEmail

/** Questions in `text`: sentences of the writer's own text that end in "?". */
internal fun questions(text: String): List<String> {
    val out = ArrayList<String>()
    for (p in ownText(text)) {
        for (sentence in sentences(p)) {
            val s = withoutGreeting(sentence)
            if (s.endsWith('?') && NlpScan.charCount(s) >= 8) out.add(NlpScan.take(s, 220))
        }
    }
    return out
}

/** The digest of `messages` (oldest first); `own`: your addresses (lower case). */
fun digest(messages: List<DigestMessage>, own: Set<String>, now: Long): Digest {
    val openQuestions = ArrayList<DigestLine>()
    val promises = ArrayList<DigestLine>()
    val dates = ArrayList<DigestLine>()
    val joined = ArrayList<DigestPerson>()
    var unreadTexts = 0
    val myLast = messages.filter { it.mine }.maxOfOrNull { it.at }
    for ((i, m) in messages.withIndex()) {
        val text = m.text
        if (text == null) {
            unreadTexts += 1
            continue
        }
        if (!m.mine && (myLast == null || m.at > myLast)) {
            for (q in questions(text).take(4)) {
                openQuestions.add(DigestLine(m.id, m.at, who(m), false, q, null, null))
            }
        }
        for (p in findPromises(text, m.at, 3)) {
            val followed = messages.subList(i + 1, messages.size)
                .firstOrNull { n -> if (m.mine) n.mine else !n.mine && n.fromEmail == m.fromEmail }
                ?.at
            promises.add(DigestLine(m.id, m.at, who(m), m.mine, p.text, p.due, followed))
        }
    }
    // Dates: the newest messages first, each phrase once.
    val seen = HashSet<Long>()
    for (m in messages.asReversed()) {
        val text = m.text ?: continue
        for (found in findDates(text, m.at, now, 3)) {
            if (dates.size < 4 && seen.add(found.startUtc)) {
                dates.add(DigestLine(m.id, found.startUtc, who(m), m.mine, found.phrase, null, null))
            }
        }
    }
    dates.sortBy { it.at }
    // People who joined after the first message.
    val first = messages.firstOrNull()
    if (first != null) {
        val known = HashSet<String>()
        first.people.forEach { known.add(it.second) }
        known.add(first.fromEmail)
        for (m in messages.drop(1)) {
            for ((name, email) in m.people + listOf(m.fromName to m.fromEmail)) {
                if (email in own || !email.contains('@')) continue
                if (email !in known && joined.none { it.email == email }) {
                    joined.add(DigestPerson(name, email, m.at))
                }
            }
            for ((_, e) in m.people) known.add(e)
        }
    }
    // Newest message first; a message's questions in reading order.
    openQuestions.sortByDescending { it.at }
    return Digest(openQuestions, promises, dates, joined, unreadTexts)
}
