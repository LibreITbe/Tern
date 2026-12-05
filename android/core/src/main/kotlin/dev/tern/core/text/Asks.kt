package dev.tern.core.text

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Reply coach: what a message asks of you (questions and requests), so the
 * composer can tick them off as your reply covers them. Pure: the app passes the
 * message's plain text; only the writer's own text counts (quotes, the signature
 * and older messages are left out). English and Dutch.
 * Port of `tern_calendar::asks`.
 */

@Serializable
enum class AskKind {
    @SerialName("question") QUESTION,
    @SerialName("request") REQUEST,
}

@Serializable
data class Ask(
    val kind: AskKind,
    /** The sentence, as written (at most 220 characters). */
    val text: String,
    /**
     * Its telling words (lower case, at most 5, most telling first): a reply
     * that uses them probably covers it.
     */
    val keywords: List<String>,
)

/** Small talk: questions nobody expects an answer to (lower case, apostrophes '). */
private val SMALL_TALK = listOf(
    "how are you",
    "how's it going",
    "how is it going",
    "how was your weekend",
    "how have you been",
    "hope you're well",
    "hoe gaat het",
    "hoe is het",
    "alles goed",
    "hoe was je weekend",
    "how are things",
)

/** Closing courtesies that look like requests but aren't (lower case). */
private val COURTESY = listOf(
    "if you have any question",
    "if you have questions",
    "if there are any question",
    "don't hesitate",
    "do not hesitate",
    "feel free",
    "please find",
    "find attached",
    "please see attached",
    "aarzel niet",
    "als je nog vragen hebt",
    "als u nog vragen heeft",
    "als je vragen hebt",
    "bij vragen",
    "zie bijlage",
    "in de bijlage vind",
    "have a nice",
    "have a great",
    "fijne dag",
    "fijn weekend",
    "let me know if you need anything",
    "laat maar weten als je nog iets nodig hebt",
)

/** Words that make a sentence a request (lower case, matched at word starts). */
private val REQUEST = listOf(
    "please",
    "pls",
    "could you",
    "can you",
    "would you",
    "will you",
    "let me know",
    "make sure",
    "don't forget",
    "do not forget",
    "i need you to",
    "i'd like you to",
    "we need you to",
    "need your",
    "kun je",
    "kan je",
    "kunt u",
    "zou je",
    "zou u",
    "wil je",
    "wilt u",
    "graag",
    "gelieve",
    "laat me weten",
    "laat mij weten",
    "laat even weten",
    "laat het weten",
    "vergeet niet",
    "zorg dat",
    "zorg ervoor",
)

/** Words that tell nothing about the subject (lower case, English and Dutch). */
private val STOP = setOf(
    "about",
    "after",
    "again",
    "also",
    "been",
    "before",
    "being",
    "below",
    "between",
    "both",
    "came",
    "come",
    "could",
    "does",
    "doing",
    "done",
    "down",
    "each",
    "even",
    "ever",
    "from",
    "further",
    "have",
    "having",
    "here",
    "into",
    "just",
    "know",
    "know,",
    "last",
    "like",
    "make",
    "many",
    "maybe",
    "more",
    "most",
    "much",
    "must",
    "need",
    "next",
    "only",
    "other",
    "over",
    "please",
    "really",
    "same",
    "send",
    "should",
    "some",
    "such",
    "sure",
    "take",
    "than",
    "that",
    "their",
    "them",
    "then",
    "there",
    "these",
    "they",
    "thing",
    "things",
    "this",
    "those",
    "through",
    "time",
    "today",
    "tomorrow",
    "very",
    "want",
    "week",
    "were",
    "what",
    "when",
    "where",
    "which",
    "while",
    "will",
    "with",
    "would",
    "your",
    "yours",
    "thanks",
    "thank",
    "hello",
    "dear",
    "think",
    "still",
    "already",
    "anything",
    "something",
    "able",
    "confirm",
    "whether",
    "around",
    "give",
    "look",
    "okay",
    "soon",
    // Dutch
    "aan",
    "alle",
    "alles",
    "almaar",
    "ander",
    "andere",
    "anders",
    "bent",
    "best",
    "bijv",
    "binnen",
    "daar",
    "daarna",
    "dank",
    "dat",
    "deze",
    "dezelfde",
    "dicht",
    "door",
    "even",
    "geen",
    "graag",
    "heel",
    "hebben",
    "hebt",
    "heeft",
    "hier",
    "hoe",
    "hun",
    "iets",
    "jij",
    "jouw",
    "jullie",
    "kan",
    "kun",
    "kunnen",
    "kunt",
    "laat",
    "laten",
    "maar",
    "maken",
    "meer",
    "met",
    "moet",
    "moeten",
    "morgen",
    "naar",
    "niet",
    "niets",
    "nodig",
    "nog",
    "nogmaals",
    "omdat",
    "onder",
    "ons",
    "onze",
    "ook",
    "over",
    "sturen",
    "stuur",
    "tegen",
    "toch",
    "tot",
    "vandaag",
    "veel",
    "voor",
    "vragen",
    "waar",
    "wanneer",
    "want",
    "was",
    "wat",
    "weet",
    "weten",
    "wel",
    "welke",
    "werd",
    "wordt",
    "worden",
    "wil",
    "willen",
    "zijn",
    "zou",
    "zouden",
    "zoals",
    "zodat",
    "zelf",
    "even",
    "eens",
    "eigenlijk",
)

private fun plain(s: String): String = s.lowercase().replace('’', '\'').replace('‘', '\'')

/** `phrase` occurs in `text` as whole words. */
private fun hasPhrase(text: String, phrase: String): Boolean {
    if (phrase.isEmpty()) return true
    var from = 0
    while (true) {
        val i = text.indexOf(phrase, from)
        if (i < 0) return false
        val before = text.getOrNull(i - 1)
        val after = text.getOrNull(i + phrase.length)
        if ((before == null || !NlpScan.isAlnum(before)) && (after == null || !NlpScan.isAlnum(after))) return true
        from = i + phrase.length
    }
}

private fun cps(s: String): List<Int> = s.codePoints().toArray().toList()

/**
 * The telling words of a sentence: numbers and names (capitals inside the
 * sentence) first, then the longest other words.
 */
private fun keywords(sentence: String): List<String> {
    data class Scored(val score: Int, val index: Int, val word: String)
    val scored = ArrayList<Scored>()
    val words = sentence
        .splitWhere { !(NlpScan.isAlnum(it) || it == '-' || it == '\'') }
        .filter { it.isNotEmpty() }
    for ((i, raw) in words.withIndex()) {
        val w = raw.trim { it == '-' || it == '\'' }
        val lower = w.lowercase()
        val chars = cps(w)
        val digits = w.any { it in '0'..'9' }
        // Short words count only as acronyms ("NDA", "PR").
        val acronym = chars.size >= 2 && chars.all { Character.isUpperCase(it) }
        if (!digits && chars.size < 4 && !acronym) continue
        if (digits && chars.size < 2) continue
        if (lower in STOP) continue
        if (scored.any { it.word == lower }) continue
        val capital = i > 0 && chars.firstOrNull()?.let { Character.isUpperCase(it) } == true
        val score = (if (digits || capital) 100 else 0) + chars.size
        scored.add(Scored(score, i, lower))
    }
    return scored.sortedWith(compareByDescending<Scored> { it.score }.thenBy { it.index })
        .take(5)
        .map { it.word }
}

private inline fun String.splitWhere(crossinline isSep: (Char) -> Boolean): List<String> {
    val out = ArrayList<String>()
    var start = 0
    for (i in indices) {
        if (isSep(this[i])) {
            out.add(substring(start, i))
            start = i + 1
        }
    }
    out.add(substring(start))
    return out
}

/**
 * Without a lead-in that ends in a colon ("A few things before I book
 * everything: Can you send …" → "Can you send …"). Times ("at 14:00?") stay.
 */
private fun afterLeadIn(s: String): String {
    val i = s.lastIndexOf(':')
    if (i < 0) return s
    val rest = s.substring(i + 1).trimStart()
    val first = cps(rest).firstOrNull()
    return if (first != null && Character.isUpperCase(first) && NlpScan.charCount(rest) >= 8) rest else s
}

/** Questions and requests in the writer's own text, in order, at most `max`. */
fun findAsks(text: String, max: Int): List<Ask> {
    val out = ArrayList<Ask>()
    for (paragraph in ownText(text)) {
        for (sentence in sentences(paragraph)) {
            val s = afterLeadIn(withoutGreeting(sentence).trim())
            if (NlpScan.charCount(s) < 8) continue
            val p = plain(s)
            if (SMALL_TALK.any { p.contains(it) } || COURTESY.any { p.contains(it) }) continue
            val kind = when {
                s.endsWith('?') -> AskKind.QUESTION
                REQUEST.any { hasPhrase(p, it) } -> AskKind.REQUEST
                else -> continue
            }
            // "Hi Alice, please confirm…" → "Please confirm…".
            val t = NlpScan.take(NlpScan.capitalizeFirst(s), 220)
            val ask = Ask(kind, t, keywords(t))
            if (out.any { sameAsk(it, ask) }) continue
            out.add(ask)
            if (out.size >= max) return out
        }
    }
    return out
}

/**
 * Like [findAsks], with the subject first: "Can you review my PR before
 * 3pm?" is often the whole question ("Re:"/"Fwd:" prefixes dropped).
 */
fun findAsksIn(subject: String, text: String, max: Int): List<Ask> {
    var subj = subject.trim()
    while (true) {
        val lower = subj.lowercase()
        val p = listOf("re:", "fw:", "fwd:", "aw:", "antw:", "doorst:").firstOrNull { lower.startsWith(it) } ?: break
        subj = subj.substring(p.length).trimStart()
    }
    val out = if (subj.isEmpty()) ArrayList() else ArrayList(findAsks(subj, 1))
    for (a in findAsks(text, max)) {
        if (out.size >= max) break
        if (out.none { sameAsk(it, a) }) out.add(a)
    }
    return out
}

/**
 * What a reply should answer (tern_calendar::asks_to_answer): the text's asks, with the
 * subject's question first unless the text asks it again in its own words ("Workshop on
 * Thursday?" + "Could we move the workshop to Thursday at 10:00?"): one answer, not two,
 * and the question quoted as the sender wrote it in the message.
 */
fun asksToAnswer(subject: String, text: String, max: Int): List<Ask> {
    val asks = findAsksIn("", text, max).toMutableList()
    val s = findAsksIn(subject, "", 1).firstOrNull() ?: return asks
    if (asks.none { a -> a.keywords.any { it in s.keywords } }) {
        asks.add(0, s)
        while (asks.size > max) asks.removeAt(asks.size - 1)
    }
    return asks
}

private fun asciiLower(s: String): String = buildString {
    for (c in s) append(if (c in 'A'..'Z') c + 32 else c)
}

/**
 * The same thing asked twice ("Please confirm you received the NDA" in the
 * subject, "please confirm you got the NDA" in the text): mostly the same
 * telling words.
 */
fun sameAsk(a: Ask, b: Ask): Boolean {
    if (a.text.length == b.text.length && asciiLower(a.text) == asciiLower(b.text)) return true
    val shared = a.keywords.count { it in b.keywords }
    val fewest = minOf(a.keywords.size, b.keywords.size)
    return fewest > 0 && shared >= minOf(fewest, 2)
}
