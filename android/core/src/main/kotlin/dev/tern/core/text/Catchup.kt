package dev.tern.core.text

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Welcome back: what a conversation that got new mail while you were away needs
 * from you. Pure: the app passes the conversation (oldest first, `people` = To),
 * your addresses, the start of the away period and the conversation's category.
 * Port of `tern_calendar::catchup`.
 *
 * - Needs you: a question to you that nobody answered, or mail to you alone.
 * - Solved without you: you already replied (from another device), the asker
 *   says it's sorted ("never mind", "laat maar"), or someone else answered the
 *   question after it was asked.
 * - For your information: newsletters and notifications, mail where you're not
 *   in To (Cc, Bcc, lists), and group mail without a question.
 */

@Serializable
enum class Bucket {
    @SerialName("needs") NEEDS,
    @SerialName("solved") SOLVED,
    @SerialName("fyi") FYI,
}

@Serializable
data class Verdict(
    val bucket: Bucket,
    /**
     * Why: question | onlyYou | youReplied | sorted | answeredBy | notYou | group |
     * newsletters | notifications.
     */
    val reason: String,
    /** The question, or who answered / said it's sorted. */
    val detail: String? = null,
    /** Messages from others since the away period began. */
    val newMessages: Int,
)

/** Words that close a question without you (lower case, English and Dutch). */
private val SORTED = listOf(
    "never mind",
    "nevermind",
    "found it",
    "figured it out",
    "sorted it",
    "all sorted",
    "it's sorted",
    "problem solved",
    "solved it",
    "no longer needed",
    "not needed anymore",
    "please ignore",
    "ignore my previous",
    "ignore my last",
    "all good now",
    "works now",
    "laat maar",
    "al opgelost",
    "is opgelost",
    "is gelukt",
    "werkt nu",
    "niet meer nodig",
    "zelf gevonden",
    "al gevonden",
    "negeer mijn vorige",
    "vergeet mijn vorige",
    "hoeft niet meer",
)

private fun isSorted(text: String): Boolean {
    val own = ownText(text).joinToString(" ").lowercase().replace('’', '\'')
    return SORTED.any { own.contains(it) }
}

private fun nameOf(m: DigestMessage): String = m.fromName ?: m.fromEmail

/** The verdict for one conversation; null when nobody else wrote since `since`. */
fun classify(messages: List<DigestMessage>, own: Set<String>, since: Long, category: String): Verdict? {
    val new = messages.filter { it.at >= since && !it.mine }
    if (new.isEmpty()) return null
    fun verdict(bucket: Bucket, reason: String, detail: String? = null) =
        Verdict(bucket, reason, detail, new.size)
    when (category) {
        "newsletters" -> return verdict(Bucket.FYI, "newsletters")
        "notifications" -> return verdict(Bucket.FYI, "notifications")
    }
    val last = messages.lastOrNull() ?: return null
    if (last.mine) return verdict(Bucket.SOLVED, "youReplied")
    // The asker (newest incoming message) says it's sorted.
    if (last.text?.let(::isSorted) == true) return verdict(Bucket.SOLVED, "sorted", nameOf(last))
    // A question after your last message, answered by someone else later on.
    val myLast = messages.filter { it.mine }.maxOfOrNull { it.at }
    data class Open(val index: Int, val message: DigestMessage, val question: String)
    val open = messages.withIndex()
        .filter { (_, m) -> !m.mine && (myLast == null || m.at > myLast) }
        .mapNotNull { (i, m) ->
            val q = m.text?.let { questions(it).firstOrNull() } ?: return@mapNotNull null
            Open(i, m, q)
        }
    val lastOpen = open.lastOrNull()
    if (lastOpen != null) {
        val answer = messages.subList(lastOpen.index + 1, messages.size)
            .firstOrNull { !it.mine && it.fromEmail != lastOpen.message.fromEmail }
        if (answer != null) return verdict(Bucket.SOLVED, "answeredBy", nameOf(answer))
    }
    // Was it for you? (The cache knows To; Cc and lists aren't in it.)
    fun toMe(m: DigestMessage) = m.people.any { it.second in own }
    if (new.none { toMe(it) }) return verdict(Bucket.FYI, "notYou")
    if (lastOpen != null) return verdict(Bucket.NEEDS, "question", lastOpen.question)
    val onlyYou = new.any { m -> toMe(m) && m.people.all { it.second in own } }
    if (onlyYou) return verdict(Bucket.NEEDS, "onlyYou")
    return verdict(Bucket.FYI, "group")
}
