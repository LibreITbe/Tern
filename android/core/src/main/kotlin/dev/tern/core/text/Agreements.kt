package dev.tern.core.text

import kotlinx.serialization.Serializable

/*
 * Agreements in mail ("as agreed, the price is €4,200", "we spreken af dat …"):
 * sentences in the writer's own text that record a decision or something both
 * sides settled on. English and Dutch, strict like the promise finder: an
 * agreement phrase as whole words, never a question or a condition.
 * Port of `tern_calendar::agreements`.
 */

@Serializable
data class Agreement(
    /** The sentence as written (trimmed, at most 240 characters). */
    val text: String,
)

/** Phrases that mark an agreement (lower case, matched as whole words). */
private val AGREEMENT_PHRASES = listOf(
    "we agreed",
    "we have agreed",
    "we've agreed",
    "as agreed",
    "as discussed",
    "as we discussed",
    "agreed on",
    "agreed upon",
    "agreed that",
    "it's agreed",
    "it is agreed",
    "we decided",
    "we have decided",
    "we've decided",
    "the decision is",
    "decision:",
    "agreed:",
    "is approved",
    "has been approved",
    "have approved",
    "we approve",
    "i approve",
    "we confirm",
    "i confirm",
    "confirmed:",
    "it's a deal",
    "that's a deal",
    "deal!",
    "go ahead with",
    "you can go ahead",
    "green light",
    "we accept",
    "i accept",
    "we'll go with",
    "we will go with",
    "let's go with",
    "zoals afgesproken",
    "zoals besproken",
    "zoals overeengekomen",
    "afgesproken",
    "we spreken af",
    "we spraken af",
    "spreken we af",
    "hebben we afgesproken",
    "overeengekomen",
    "we hebben besloten",
    "hebben we besloten",
    "we besloten",
    "besluit:",
    "akkoord met",
    "akkoord voor",
    "gaan akkoord",
    "ga akkoord",
    "gaat akkoord",
    "zijn akkoord",
    "is akkoord",
    "akkoord!",
    "goedgekeurd",
    "keuren goed",
    "keur ik goed",
    "bevestig ik",
    "bevestigen we",
    "ik bevestig",
    "we bevestigen",
    "bij deze bevestigd",
    "we gaan voor",
    "we kiezen voor",
    "groen licht",
    "deal!",
)

/** Phrases that look like an agreement but aren't (asking, or not yet). */
private val NOT_AGREEMENT = listOf(
    "not agreed",
    "haven't agreed",
    "have not agreed",
    "didn't agree",
    "did not agree",
    "not approved",
    "not been approved",
    "niet akkoord",
    "geen akkoord",
    "niet goedgekeurd",
    "niet afgesproken",
    "nog niet",
    "not yet",
    "nog niet besloten",
    "can you confirm",
    "could you confirm",
    "please confirm",
    "kan je bevestigen",
    "kun je bevestigen",
    "kunt u bevestigen",
    "graag bevestiging",
    "if you agree",
    "als je akkoord",
    "als u akkoord",
    "indien akkoord",
    "unless",
    "tenzij",
)

private fun hasPhrase(lower: String, phrase: String): Boolean {
    var start = 0
    while (true) {
        val at = lower.indexOf(phrase, start)
        if (at < 0) return false
        val end = at + phrase.length
        val beforeOk = lower.getOrNull(at - 1)?.let { !NlpScan.isAlnum(it) && it != '\'' } ?: true
        // A phrase ending in punctuation already carries its own boundary.
        val afterOk = !NlpScan.isAlnum(phrase.last()) || (lower.getOrNull(end)?.let { !NlpScan.isAlnum(it) } ?: true)
        if (beforeOk && afterOk) return true
        start = end
    }
}

private fun isAgreement(sentence: String): Boolean {
    val lower = sentence.lowercase().replace('’', '\'')
    if (lower.endsWith('?') || NlpScan.byteLen(lower) < 14) return false
    if (listOf("if ", "als ", "indien ", "unless ", "tenzij ").any { lower.startsWith(it) } ||
        NOT_AGREEMENT.any { hasPhrase(lower, it) }
    ) {
        return false
    }
    return AGREEMENT_PHRASES.any { hasPhrase(lower, it) }
}

/** Agreements in `text` (an email's plain text); at most `max`. */
fun findAgreements(text: String, max: Int): List<Agreement> {
    val out = ArrayList<Agreement>()
    for (p in ownText(text)) {
        for (whole in sentences(p)) {
            if (out.size >= max) return out
            val s = withoutGreeting(whole)
            if (!isAgreement(s)) continue
            val first = if (s.isEmpty()) "" else NlpScan.capitalizeFirst(NlpScan.take(s, 1))
            val rest = if (s.isEmpty()) "" else NlpScan.take(s.substring(s.offsetByCodePoints(0, 1)), 239)
            val t = first + rest
            if (out.none { it.text == t }) out.add(Agreement(t))
        }
    }
    return out
}
