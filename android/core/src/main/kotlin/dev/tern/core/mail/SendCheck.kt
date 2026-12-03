package dev.tern.core.mail

import dev.tern.core.model.Address
import dev.tern.core.text.Ask
import dev.tern.core.text.AskKind
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.text.Normalizer

/*
 * Port of the desktop's `sendcheck.ts` and `coachmatch.ts`. Checks before sending: a
 * mentioned attachment that isn't there, a greeting to someone who isn't among the
 * recipients, reply all to many people, people outside the organisation. Only the text
 * the user wrote counts: quotes, the signature and a forwarded message are left out.
 * The reply coach decides which asks of the original a reply covers.
 */

sealed class SendWarning {
    data object Attachment : SendWarning()
    data class Name(val name: String) : SendWarning()
    data class Asks(val asks: List<String>) : SendWarning()
    /** A likely typo in an address ("gmial.com"). */
    data class Typo(val address: String, val fix: String) : SendWarning()
    /** Reply all to many people. */
    data class Big(val count: Int) : SendWarning()
    /** People outside your organisation in a conversation that was internal so far. */
    data class External(val addresses: List<String>) : SendWarning()
}

/** Replying to all of this many people (To + Cc) asks first. */
const val BIG_REPLY_ALL = 10

/** Mail services everyone uses: their domain says nothing about an organisation. */
private val SHARED_DOMAIN = Regex(
    "^(gmail|googlemail|outlook|hotmail|live|msn|yahoo|icloud|me|mac|proton|protonmail|pm|gmx|web|aol|mail|zoho|telenet|skynet|proximus|scarlet|ziggo|kpnmail|planet|home|xs4all|orange|free|laposte|tutanota|tuta|fastmail|hey)\\.",
)

private fun domainOf(address: String) = address.trim().lowercase().substringAfterLast('@')

/**
 * Recipients outside your organisation (the domains of your sending addresses, not shared
 * mail services) when everyone in the conversation so far was inside it.
 */
fun outsiders(recipients: List<Address>, conversation: List<Address>, own: List<String>): List<String> {
    val ours = own.map(::domainOf).filter { it.isNotEmpty() && !SHARED_DOMAIN.containsMatchIn(it) }.toSet()
    if (ours.isEmpty() || conversation.isEmpty()) return emptyList()
    if (!conversation.all { domainOf(it.email) in ours }) return emptyList()
    return recipients.map { it.email.trim().lowercase() }.filter { domainOf(it) !in ours }.distinct()
}

private val ATTACHMENT = Regex(
    "\\b(attach(ed|ment|ments|ing)?|enclosed|bijlagen?|bijgevoegd|meegestuurd|toegevoegd als bijlage|anbei|im anhang|ci-joint|en pièce jointe)\\b",
    setOf(RegexOption.IGNORE_CASE),
)
private val GREETING = Regex(
    "^\\s*(hi|hello|hey|dear|morning|good (?:morning|afternoon|evening)|hallo|hoi|beste|dag|goedemorgen|goedemiddag|goedenavond|lieve)[,\\s]+(\\p{L}[\\p{L}'’-]*)",
)

/** Greetings to a group, not a person. */
private val GROUP = setOf(
    "all", "everyone", "everybody", "team", "there", "folks", "guys", "allemaal", "iedereen", "allen", "collega",
    "collega's", "collegas", "sir", "madam", "heer", "mevrouw", "klant", "i", "ik", "we", "wij", "just", "thanks",
    "bedankt", "even", "nogmaals",
)

private val FORWARD_LINE = Regex("^-{5,}.*-{5,}\\s*$", RegexOption.MULTILINE)

/** The user's own words of an HTML draft, as text. */
fun ownText(html: String): String {
    val body = Jsoup.parse(html).body()
    body.select("blockquote, .tern-signature").remove()
    // Block elements end lines.
    for (e in body.select("p, div, br, li, h1, h2, h3, tr")) {
        if (e.tagName() == "br") e.after(TextNode("\n")) else e.appendText("\n")
    }
    val text = body.wholeText()
    // A forwarded message starts with a dashed header line.
    val cut = FORWARD_LINE.find(text)?.range?.first
    return if (cut != null) text.substring(0, cut) else text
}

/** Lower case without accents. */
private fun plain(s: String): String =
    Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")

fun checkBeforeSend(html: String, subject: String, attachments: Int, recipients: List<Address>): List<SendWarning> {
    val warnings = mutableListOf<SendWarning>()
    val text = ownText(html)
    if (attachments == 0 && (ATTACHMENT.containsMatchIn(text) || ATTACHMENT.containsMatchIn(subject))) warnings += SendWarning.Attachment
    val firstLine = text.split("\n").firstOrNull { it.isNotBlank() } ?: ""
    // The greeting in any case; the name must start with a capital ("Hoi, hoe gaat het"
    // greets nobody). The lower-cased line keeps the offsets (ASCII greeting words).
    val m = GREETING.find(firstLine.lowercase())
    val name = m?.groups?.get(2)?.let { g -> firstLine.substring(g.range.first, g.range.last + 1) }
    if (name != null && name.first().isUpperCase() && recipients.isNotEmpty() && name.lowercase() !in GROUP) {
        val n = plain(name)
        val parts = n.split(Regex("['’-]")).filter { it.isNotEmpty() }
        val known = recipients.any { r ->
            val words = plain(r.name ?: "").split(Regex("[\\s.,'’-]+"))
            val local = plain(r.email.substringBefore('@'))
            val localParts = local.split(Regex("[._+-]"))
            parts.all { it in words } || parts.all { it in localParts } || local.startsWith(parts.firstOrNull() ?: n)
        }
        if (!known) warnings += SendWarning.Name(name)
    }
    return warnings
}

// --- reply coach (coachmatch.ts) ---

private val WORD_SPLIT = Regex("[^\\p{L}\\p{N}]+")
private fun words(s: String) = plain(s).split(WORD_SPLIT).filter { it.isNotEmpty() }

/** A keyword matches words starting with its first six letters ("budget" ~ "budgets"). */
private fun stem(w: String) = if (w.length > 6) w.take(6) else w

private val SHORT_ANSWER = Regex(
    "^(yes|yep|yeah|no|nope|sure|of course|absolutely|definitely|sounds good|fine|ok|okay|done|ja|nee|prima|zeker|akkoord|klopt|natuurlijk|graag|goed|in orde|komt in orde)\\b",
)
private val GREETING_LINE = Regex(
    "^\\s*(hi|hello|hey|dear|morning|hallo|hoi|beste|dag|goedemorgen|goedemiddag|goedenavond)\\b[^\\n]{0,40}$",
    RegexOption.IGNORE_CASE,
)

/** The reply's words and its first real sentence, computed once per draft change. */
class ReplyText(val tokens: List<String>, val opening: String, val html: String)

fun readReply(html: String): ReplyText {
    val text = ownText(html)
    val lines = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    val opening = plain(lines.firstOrNull { !GREETING_LINE.containsMatchIn(it) } ?: "")
    return ReplyText(words(text), opening, html)
}

/** The ask was quoted in the reply with the user's answer right under it. */
private fun answeredInline(ask: Ask, html: String): Boolean {
    if (!html.contains("<blockquote")) return false
    val body = Jsoup.parse(html).body()
    val probe = plain(ask.text).take(40)
    for (q in body.children().filter { it.tagName() == "blockquote" }) {
        if (!plain(q.text()).contains(probe)) continue
        var n: Element? = q.nextElementSibling()
        while (n != null && n.tagName() != "blockquote") {
            if (n.hasClass("tern-signature")) break
            if (n.text().trim().length >= 2) return true
            n = n.nextElementSibling()
        }
    }
    return false
}

fun covered(ask: Ask, reply: ReplyText, onlyOne: Boolean): Boolean {
    if (answeredInline(ask, reply.html)) return true
    if (onlyOne && ask.kind == AskKind.QUESTION && SHORT_ANSWER.containsMatchIn(reply.opening)) return true
    val keys = ask.keywords
    if (keys.isEmpty()) return false
    val hits = keys.count { k ->
        val s = stem(plain(k))
        reply.tokens.any { t -> if (s.length < 4) t == s else t.startsWith(s) }
    }
    return hits >= (if (keys.size <= 2) 1 else 2)
}

/** A template's text shortcut: `;name` (RichEditor / Composer `shortcutName`). */
fun shortcutName(name: String): String =
    name.trim().lowercase().replace(Regex("\\s+"), "-").replace(Regex("[^\\p{L}\\p{N}_-]"), "")
