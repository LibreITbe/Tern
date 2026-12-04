package dev.tern.core.mail

import dev.tern.core.model.MailCategory

/**
 * Short answers offered under a new-mail notification (Android's reply chips; the user can edit
 * one before it is sent). Worked out on the device from the subject and preview, no service
 * asked. None for automated mail, lists, one-time codes or mail without text.
 * [dutch]: the app's language is Dutch (the message's own words decide when they're clear).
 */
fun quickReplies(subject: String, preview: String, category: MailCategory, from: String, code: String?, dutch: Boolean): List<String> {
    if (category != MailCategory.PEOPLE || code != null || isAutomatedSender(from)) return emptyList()
    val text = (subject.replace(REPLY_PREFIX, "") + "\n" + preview).trim()
    if (text.isBlank()) return emptyList()
    val words = WORD.findAll(text.lowercase()).map { it.value }.toList()
    val useDutch = looksDutch(text, dutch)
    val lower = " " + words.joinToString(" ") + " "
    fun has(list: List<String>) = list.any { lower.contains(" $it ") }
    val r = if (useDutch) NL else EN
    return when {
        has(THANKS) && !text.contains('?') -> r.welcome
        has(MEETING) -> r.meeting
        text.contains('?') -> r.question
        else -> r.plain
    }
}

/** Whether [text] reads as Dutch rather than English (common words counted); [fallback] when unclear. */
fun looksDutch(text: String, fallback: Boolean): Boolean {
    val words = WORD.findAll(text.lowercase()).map { it.value }.toList()
    val nl = words.count { it in DUTCH }
    val en = words.count { it in ENGLISH }
    return if (nl == en) fallback else nl > en
}

private class Replies(val question: List<String>, val meeting: List<String>, val welcome: List<String>, val plain: List<String>)

private val EN = Replies(
    question = listOf("Yes, that works.", "No, sorry.", "I'll get back to you."),
    meeting = listOf("Works for me.", "Can we move it?", "I'll check and let you know."),
    welcome = listOf("You're welcome!", "Glad to help."),
    plain = listOf("Thanks!", "Will do.", "Got it, thanks."),
)

private val NL = Replies(
    question = listOf("Ja, dat is goed.", "Nee, helaas.", "Ik kom erop terug."),
    meeting = listOf("Past mij.", "Kunnen we het verzetten?", "Ik kijk het na en laat het weten."),
    welcome = listOf("Graag gedaan!", "Fijn dat het hielp."),
    plain = listOf("Bedankt!", "Komt in orde.", "Ontvangen, bedankt."),
)

private val REPLY_PREFIX = Regex("""^((re|fw|fwd|aw|antw|tr)\s*:\s*)+""", RegexOption.IGNORE_CASE)
private val WORD = Regex("""[\p{L}']+""")
private val THANKS = listOf("thanks", "thank", "bedankt", "dank", "merci")
private val MEETING = listOf(
    "meeting", "call", "appointment", "lunch", "meet", "tomorrow", "afspraak", "vergadering", "overleg", "morgen", "lunchen", "bellen",
)
private val DUTCH = setOf(
    "de", "het", "een", "en", "ik", "je", "jij", "niet", "voor", "met", "van", "op", "dat", "wat", "kan", "kun", "wil", "is", "zijn", "graag", "ook", "nog", "maar", "bedankt", "groeten", "hoi", "hallo",
)
private val ENGLISH = setOf(
    "the", "a", "an", "and", "i", "you", "not", "for", "with", "of", "on", "that", "what", "can", "could", "will", "would", "are", "please", "also", "still", "but", "thanks", "regards", "hi", "hello",
)
