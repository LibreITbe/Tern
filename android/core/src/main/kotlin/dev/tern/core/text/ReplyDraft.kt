package dev.tern.core.text

/*
 * Smart reply drafts: the reader lists what a message asks (the reply coach's [Ask]s), the
 * user taps an answer per ask, and this words the reply: a greeting with their first name,
 * each ask quoted with its answer under it (the composer's coach then counts it as covered),
 * and a sign-off. English or Dutch, as the message is written. Nothing leaves the device.
 */

enum class AnswerKind { YES, NO, CHECK, WILL_DO, DONE, CANT }

/** The answers offered for an ask: questions get yes / no / I'll check, requests will do / done / can't. */
fun answerChoices(kind: AskKind): List<AnswerKind> = when (kind) {
    AskKind.QUESTION -> listOf(AnswerKind.YES, AnswerKind.NO, AnswerKind.CHECK)
    AskKind.REQUEST -> listOf(AnswerKind.WILL_DO, AnswerKind.DONE, AnswerKind.CANT)
}

/** The sentence an answer becomes in the reply. */
fun answerSentence(a: AnswerKind, dutch: Boolean): String = if (dutch) when (a) {
    AnswerKind.YES -> "Ja, dat is goed."
    AnswerKind.NO -> "Nee, helaas lukt dat niet."
    AnswerKind.CHECK -> "Ik kijk het na en laat het je weten."
    AnswerKind.WILL_DO -> "Doe ik."
    AnswerKind.DONE -> "Is gebeurd."
    AnswerKind.CANT -> "Sorry, dat lukt me niet."
} else when (a) {
    AnswerKind.YES -> "Yes, that works."
    AnswerKind.NO -> "No, sorry, that doesn't work for me."
    AnswerKind.CHECK -> "I'll check and get back to you."
    AnswerKind.WILL_DO -> "Will do."
    AnswerKind.DONE -> "Done."
    AnswerKind.CANT -> "Sorry, I can't do that."
}

/** The worded reply: [items] are (the ask as written, the answer sentence). */
data class ReplyDraft(val greeting: String, val items: List<Pair<String, String>>, val signOff: String)

/**
 * The reply for the answered asks, in order. [name] is the sender's display name (its first
 * word greets them; an address or nothing gives a plain greeting). Unanswered asks are left out.
 */
fun replyDraft(answered: List<Pair<Ask, AnswerKind>>, name: String?, dutch: Boolean): ReplyDraft {
    val first = name?.trim()?.takeIf { it.isNotEmpty() && !it.contains('@') }
        ?.split(Regex("""[\s,]+"""))?.firstOrNull { w -> w.any { it.isLetter() } }
        ?.trim('"', '\'')
    val greeting = if (dutch) (if (first != null) "Hoi $first," else "Hoi,") else (if (first != null) "Hi $first," else "Hi,")
    return ReplyDraft(
        greeting,
        answered.map { (ask, a) -> ask.text to answerSentence(a, dutch) },
        if (dutch) "Groeten," else "Best regards,",
    )
}
