package dev.tern.core.misc

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * Port of `tern_core::signature`. Contact details from a mail's signature:
 * phone numbers, job title and company, read from the lines after the
 * sender's name or a sign-off near the end of their own text (quotes and
 * forwarded parts left out). Offered to add to the sender's contact; nothing
 * is ever saved on its own.
 */

/**
 * Stand-in for `tern_core::Label` (contacts: work / home / mobile / other),
 * which the contacts port defines; replace with that one when merged.
 */
@Serializable
enum class PhoneLabel {
    @SerialName("work") WORK,
    @SerialName("home") HOME,
    @SerialName("mobile") MOBILE,
    @SerialName("other") OTHER,
}

/** A number as written with its label; JSON `["+32 …", "mobile"]` like Rust's tuple. */
@Serializable(with = SignaturePhoneSerializer::class)
data class SignaturePhone(val number: String, val label: PhoneLabel)

internal object SignaturePhoneSerializer : KSerializer<SignaturePhone> {
    override val descriptor: SerialDescriptor = JsonArray.serializer().descriptor

    override fun serialize(encoder: Encoder, value: SignaturePhone) {
        val json = encoder as JsonEncoder
        val label = json.json.encodeToJsonElement(PhoneLabel.serializer(), value.label)
        json.encodeJsonElement(JsonArray(listOf(JsonPrimitive(value.number), label)))
    }

    override fun deserialize(decoder: Decoder): SignaturePhone {
        val json = decoder as JsonDecoder
        val a = json.decodeJsonElement() as JsonArray
        return SignaturePhone(
            a[0].jsonPrimitive.content,
            json.json.decodeFromJsonElement(PhoneLabel.serializer(), a[1]),
        )
    }
}

@Serializable
data class SignatureDetails(
    /** Numbers as written, with work / mobile labels. */
    val phones: List<SignaturePhone> = emptyList(),
    val title: String? = null,
    val organization: String? = null,
) {
    fun isEmpty(): Boolean = phones.isEmpty() && title == null && organization == null
}

/** The start of an older message (a reply's attribution, a forwarded header). */
private fun olderStartsSig(line: String): Boolean {
    val lower = line.trim().lowercase()
    return lower.endsWith("wrote:") ||
        lower.endsWith("schreef:") ||
        lower.contains("original message") ||
        lower.contains("oorspronkelijk bericht") ||
        lower.contains("forwarded message") ||
        lower.contains("doorgestuurd bericht") ||
        listOf("from:", "van:", "sent:", "verzonden:").any { lower.startsWith(it) }
}

private val SIGN_OFFS = listOf(
    "kind regards",
    "best regards",
    "regards",
    "best",
    "cheers",
    "thanks",
    "thank you",
    "sincerely",
    "met vriendelijke groet",
    "met vriendelijke groeten",
    "vriendelijke groet",
    "vriendelijke groeten",
    "groeten",
    "groet",
    "mvg",
    "met hartelijke groet",
    "hartelijke groet",
    "bedankt",
    "alvast bedankt",
)

private fun signOff(line: String): Boolean {
    val l = line.trim().trimEnd(',', '.', '!').lowercase()
    return l in SIGN_OFFS
}

private fun isDigit(c: Char) = c in '0'..'9'

/**
 * A phone number in `line`, as written: + or 0 first, 8–15 digits, only
 * digits, spaces, dots, dashes, slashes and brackets (and "(0)").
 */
private fun phoneIn(line: String): String? {
    // Code points, like Rust's chars().
    val chars: IntArray = line.codePoints().toArray()
    fun isD(cp: Int) = cp in '0'.code..'9'.code
    var i = 0
    while (i < chars.size) {
        val c = chars[i]
        val starts = c == '+'.code || (c == '0'.code && (i == 0 || !isD(chars[i - 1])))
        if (starts) {
            var j = i + 1
            while (j < chars.size && (isD(chars[j]) || chars[j].toChar() in " .-/()" && chars[j] < 0x80)) j++
            val text = String(chars, i, j - i).trimEnd(' ', '.', '-', '/', '(')
            val digits = text.count(::isDigit)
            if (digits in 8..15 && !text.contains("  ")) return text
            i = maxOf(j, i + 1)
        } else {
            i++
        }
    }
    return null
}

private fun phoneLabel(line: String): PhoneLabel {
    val l = line.lowercase()
    val mobile = listOf("mobile", "mobiel", "gsm", "mob", "cell", "m:", "m.", "m ")
        .any { k -> l.trimStart().startsWith(k) || l.contains(" $k") } ||
        l.contains("mobile") ||
        l.contains("gsm")
    return if (mobile) PhoneLabel.MOBILE else PhoneLabel.WORK
}

/** A short line of words: a job title or a company name, not an address, link, number or sentence. */
private fun wordy(line: String): Boolean {
    val l = line.trim()
    val lower = l.lowercase()
    return l.isNotEmpty() &&
        txCharCount(l) <= 60 &&
        txWords(l).size <= 7 &&
        !l.contains('@') &&
        !lower.contains("http") &&
        !lower.contains("www.") &&
        !(l.endsWith('.') || l.endsWith('?') || l.endsWith('!') || l.endsWith(':')) &&
        l.count(::isDigit) <= 2 &&
        Character.isAlphabetic(l.codePointAt(0)) &&
        !signOff(l)
}

/** "Title | Company", "Title - Company", "Title at Company", "Title bij Company". */
private fun splitPair(line: String): Pair<String, String>? {
    for (sep in listOf(" | ", " - ", " – ", " · ", ", ", " at ", " bij ", " @ ")) {
        val p = line.indexOf(sep)
        if (p >= 0) {
            val a = line.substring(0, p).trim()
            val b = line.substring(p + sep.length).trim()
            if (wordy(a) && wordy(b)) return a to b
        }
    }
    return null
}

/** The details in a mail's text from `senderName` / `senderEmail`. */
fun signatureDetails(text: String, senderName: String?, senderEmail: String): SignatureDetails {
    val lines = txLines(text)
        .takeWhile { !olderStartsSig(it) }
        .filter { !it.trimStart().startsWith('>') }
    if (lines.isEmpty()) return SignatureDetails()
    val name = (senderName ?: "").trim().lowercase()
    val first = txWords(name).firstOrNull() ?: ""
    fun isName(l0: String): Boolean {
        val l = l0.trim().trimEnd(',').lowercase()
        return l.isNotEmpty() && (l == name || (txUtf8Len(first) >= 2 && l == first))
    }
    // Where the signature starts: "-- ", the sender's name on its own line,
    // or a sign-off, in the last 25 lines; the last such line wins.
    val from = maxOf(lines.size - 25, 0)
    var start: Int? = null
    var nameLine: Int? = null
    for (i in from until lines.size) {
        val l = lines[i]
        if (l.trimEnd() == "--" || l.startsWith("-- ")) {
            start = i + 1
            nameLine = null
        } else if (isName(l)) {
            start = i + 1
            nameLine = i
        } else if (signOff(l)) {
            start = i + 1
            nameLine = null
        }
    }
    if (start == null) return SignatureDetails()
    val block = lines.subList(start, lines.size).map { it.trim() }.filter { it.isNotEmpty() }.take(12)
    // After a sign-off or "--", the name comes first: skip it.
    var rest: List<String> = block
    if (nameLine == null && rest.firstOrNull()?.let(::isName) == true) rest = rest.drop(1)
    val phones = ArrayList<SignaturePhone>()
    for (l in rest) {
        if (phones.size < 3 && !l.lowercase().contains("fax")) {
            val p = phoneIn(l) ?: continue
            val digits = p.filter(::isDigit)
            if (phones.none { it.number.filter(::isDigit) == digits }) {
                phones.add(SignaturePhone(p, phoneLabel(l)))
            }
        }
    }
    var title: String? = null
    var organization: String? = null
    // Title and company: the first wordy lines right after the name.
    val words = rest.take(3).takeWhile { wordy(it) || splitPair(it) != null }
    words.firstOrNull()?.let { l ->
        val pair = splitPair(l)
        if (pair != null) {
            title = pair.first
            organization = pair.second
        } else {
            title = l
            words.getOrNull(1)?.let { organization = it }
        }
    }
    // A line that is the sender's domain name ("LibreIT" for libreit.be) is the company.
    val at = senderEmail.lastIndexOf('@')
    val domain = if (at < 0) "" else senderEmail.substring(at + 1).split('.').first().lowercase()
    fun squash(s: String): String {
        val b = StringBuilder()
        s.codePoints().forEach { if (Character.isAlphabetic(it) || Character.isDigit(it)) b.appendCodePoint(it) }
        return b.toString().lowercase()
    }
    if (txUtf8Len(domain) >= 3) {
        val org = rest.firstOrNull { wordy(it) && squash(it) == domain }
        if (org != null) {
            if (title?.let { squash(it) == domain } == true) title = null
            organization = org
        }
    }
    if (title == organization) title = null
    return SignatureDetails(phones, title, organization)
}
