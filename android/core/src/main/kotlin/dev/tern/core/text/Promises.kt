package dev.tern.core.text

import kotlinx.serialization.Serializable

/*
 * Promises in mail ("I'll send the quote by Friday", "ik stuur je morgen de
 * offerte"): sentences in the writer's own text (no quotes, nothing after an
 * attribution or forward header) where they commit to doing something, with a
 * date when one is mentioned. English and Dutch, deliberately strict: a
 * commitment phrase plus an action verb, never a question.
 * Port of `tern_calendar::promises`.
 */

@Serializable
data class Promise(
    /** The sentence as written (trimmed, at most 220 characters). */
    val text: String,
    /** When it's due, if the sentence says (unix seconds; all-day = local midnight). */
    val due: Long? = null,
)

/**
 * "I'll …" / "ik stuur …": a phrase that is a commitment on its own when an
 * action verb follows within a few words.
 */
private val EN_PHRASES = listOf(
    "i'll",
    "i will",
    "we'll",
    "we will",
    "i'm going to",
    "we're going to",
    "i shall",
    "let me",
    "i can",
)
private val EN_VERBS = listOf(
    "send",
    "get back",
    "check",
    "call",
    "look into",
    "look at",
    "follow up",
    "prepare",
    "share",
    "forward",
    "update",
    "confirm",
    "deliver",
    "fix",
    "finish",
    "provide",
    "arrange",
    "book",
    "schedule",
    "review",
    "sign",
    "pay",
    "invoice",
    "mail",
    "email",
    "e-mail",
    "write",
    "draft",
    "transfer",
    "let you know",
    "come back",
    "ship",
    "set up",
    "contact",
    "reply",
    "answer",
    "ask",
    "organise",
    "organize",
    "make sure",
    "take care",
    "handle",
    "order",
    "draw up",
    "put together",
    "circle back",
    "send over",
    "upload",
    "complete",
    "bring",
    "join",
    "attend",
    "raise",
    "increase",
    "lower",
    "adjust",
    "change",
    "add",
    "remove",
    "test",
    "try",
    "install",
    "deploy",
    "release",
    "plan",
    "pick up",
    "drop off",
    "visit",
    "refund",
    "repair",
    "replace",
    "print",
    "post",
    "publish",
)
private val NL_PHRASES = listOf(
    "ik zal",
    "wij zullen",
    "we zullen",
    "ik ga",
    "we gaan",
    "wij gaan",
    "ik stuur",
    "we sturen",
    "wij sturen",
    "ik bezorg",
    "we bezorgen",
    "ik laat je",
    "ik laat u",
    "ik kom erop terug",
    "ik kom er nog op terug",
    "ik bel",
    "ik bekijk",
    "ik zorg",
    "we zorgen",
    "ik regel",
    "ik bevestig",
    "ik mail",
    "ik maak",
    "ik kijk",
    "ik check",
    "ik vraag",
    "ik plan",
    "ik doe",
    "ik breng",
    "ik geef",
    "ik pas",
)
private val NL_VERBS = listOf(
    "stuur",
    "sturen",
    "bezorg",
    "bezorgen",
    "bekijk",
    "bekijken",
    "nakijken",
    "kijk",
    "bel",
    "bellen",
    "regel",
    "regelen",
    "maak",
    "maken",
    "laat je weten",
    "laat u weten",
    "laten weten",
    "terug",
    "bevestig",
    "bevestigen",
    "opsturen",
    "doorsturen",
    "voorbereiden",
    "bereid",
    "plan",
    "plannen",
    "betaal",
    "betalen",
    "factureren",
    "controleer",
    "controleren",
    "check",
    "checken",
    "opvolgen",
    "volg",
    "afwerken",
    "lever",
    "leveren",
    "mail",
    "mailen",
    "vraag",
    "vragen",
    "aanpassen",
    "pas",
    "zorg",
    "zorgen",
    "geef",
    "geven",
    "breng",
    "brengen",
    "doe",
    "doen",
    "opmaken",
    "verhogen",
    "verlagen",
    "toevoegen",
    "testen",
    "installeren",
    "langskomen",
    "komen",
    "ophalen",
    "terugbetalen",
    "herstellen",
    "vervangen",
    "afdrukken",
    "publiceren",
)

/**
 * The writer's own text: up to an older message, without quoted lines;
 * paragraphs split on empty lines, wrapped lines joined.
 */
internal fun ownText(text: String): List<String> {
    val paragraphs = ArrayList<String>()
    val cur = StringBuilder()
    for (line in NlpScan.lines(text)) {
        if (olderStarts(line)) break
        val t = line.trim()
        if (t.startsWith('>')) continue
        if (t == "--" || t == "-- ") break
        if (t.isEmpty()) {
            if (cur.isNotEmpty()) {
                paragraphs.add(cur.toString())
                cur.setLength(0)
            }
        } else {
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(t)
        }
    }
    if (cur.isNotEmpty()) paragraphs.add(cur.toString())
    return paragraphs
}

private val ABBREVIATIONS = setOf("e.g.", "i.e.", "bv.", "bijv.", "o.a.", "ca.", "nr.")

internal fun sentences(paragraph: String): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    for (i in paragraph.indices) {
        val c = paragraph[i]
        cur.append(c)
        if (c != '.' && c != '!' && c != '?') continue
        val n = paragraph.getOrNull(i + 1)
        if (n != null && !n.isWhitespace()) continue
        val last = NlpScan.words(cur.toString()).lastOrNull()
        // "e.g." / "bv." / a number "3." don't end a sentence ("Q3." does).
        val number = last?.trimEnd('.', '!', '?')
            ?.let { w -> w.isNotEmpty() && w.all { it in '0'..'9' || it == '.' } } == true
        if (number) continue
        if (last?.lowercase() in ABBREVIATIONS) continue
        out.add(cur.toString().trim())
        cur.setLength(0)
    }
    if (cur.toString().trim().isNotEmpty()) out.add(cur.toString().trim())
    return out
}

private val GREETINGS = listOf(
    "hi",
    "hello",
    "hey",
    "dear",
    "dag",
    "hallo",
    "beste",
    "hoi",
    "goedemorgen",
    "goedemiddag",
    "good morning",
    "good afternoon",
)

/** Without a leading greeting ("Hi Frank, we will …" → "we will …"). */
internal fun withoutGreeting(sentence: String): String {
    val lower = sentence.lowercase()
    val comma = sentence.indexOf(',')
    if (comma >= 0 && NlpScan.byteLen(sentence.substring(0, comma)) <= 40 &&
        GREETINGS.any { lower.startsWith(it) }
    ) {
        val rest = sentence.substring(comma + 1).trimStart()
        if (rest.isNotEmpty()) return rest
    }
    return sentence
}

/** The position right after a whole-word `phrase` in `lower`, if it occurs. */
private fun afterPhrase(lower: String, phrase: String): Int? {
    var start = 0
    while (true) {
        val at = lower.indexOf(phrase, start)
        if (at < 0) return null
        val end = at + phrase.length
        val beforeOk = lower.getOrNull(at - 1)?.let { !NlpScan.isAlnum(it) && it != '\'' } ?: true
        val afterOk = lower.getOrNull(end)?.let { !NlpScan.isAlnum(it) } ?: true
        if (beforeOk && afterOk) return end
        start = end
    }
}

private fun hasWord(hay: String, word: String): Boolean = afterPhrase(hay, word) != null

private fun isPromise(sentence: String): Boolean {
    val lower = sentence.lowercase().replace('’', '\'')
    if (lower.endsWith('?') || NlpScan.byteLen(lower) < 12) return false
    // Conditions and out-of-office replies aren't promises.
    if (listOf("if ", "als ", "indien ", "out of office", "afwezig", "unless ")
            .any { lower.startsWith(it) || lower.contains(", $it") } ||
        lower.contains("out of the office")
    ) {
        return false
    }
    for (phrase in EN_PHRASES) {
        val end = afterPhrase(lower, phrase) ?: continue
        // The verb within the next four words.
        val next = NlpScan.words(lower.substring(end)).take(4).joinToString(" ")
        if (EN_VERBS.any { hasWord(next, it) }) return true
    }
    for (phrase in NL_PHRASES) {
        val end = afterPhrase(lower, phrase) ?: continue
        // Dutch puts the verb late: anywhere in the rest of the sentence, and the
        // phrase may itself hold it ("ik stuur").
        val rest = lower.substring(end)
        if (NL_VERBS.any { hasWord(rest, it) || hasWord(phrase, it) }) return true
    }
    return false
}

/** Promises in `text` (an email's plain text), sent at `sent`; at most `max`. */
fun findPromises(text: String, sent: Long, max: Int): List<Promise> {
    val out = ArrayList<Promise>()
    for (p in ownText(text)) {
        for (whole in sentences(p)) {
            if (out.size >= max) return out
            val s = withoutGreeting(whole)
            if (!isPromise(s)) continue
            val due = findDatesWith(s, sent, sent, 1, true).firstOrNull()?.startUtc
            // Capitalised again when a greeting was cut off.
            val first = if (s.isEmpty()) "" else NlpScan.capitalizeFirst(NlpScan.take(s, 1))
            val rest = if (s.isEmpty()) "" else NlpScan.take(s.substring(s.offsetByCodePoints(0, 1)), 219)
            out.add(Promise(first + rest, due))
        }
    }
    return out
}
