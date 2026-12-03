package dev.tern.core.settings

import dev.tern.core.filters.parseAddressList
import dev.tern.core.filters.takeChars
import kotlinx.serialization.Serializable

/**
 * The value types inside [Settings] (ports of `tern_core::labels::LabelDef`,
 * `tern_core::spaces::{Space, SpaceFolder, KeepInTouch}` and
 * `tern_core::invoices::InvoiceCollector`), with their normalisation. Only what
 * the settings need: the logic that uses them lives with their own ports.
 */

/** A label's name and colour (synced preferences); the keyword is what the server stores. */
@Serializable
data class LabelDef(
    val keyword: String,
    val name: String,
    /** `#rrggbb`. */
    val color: String,
)

/** Thunderbird's default tags. */
fun defaultLabels(): List<LabelDef> = listOf(
    LabelDef("\$label1", "Important", "#e5484d"),
    LabelDef("\$label2", "Work", "#f59e0b"),
    LabelDef("\$label3", "Personal", "#16a34a"),
    LabelDef("\$label4", "To Do", "#2563eb"),
    LabelDef("\$label5", "Later", "#9333ea"),
)

/** JMAP keywords: 1–255 ASCII characters %x21–%x7E without `( ) { ] % * " \`. */
private fun validKeyword(k: String): Boolean =
    k.length <= 255 && k.all { it.code in 0x21..0x7e && it !in "(){]%*\"\\" }

/** Whether a keyword on an email is a label (`$label1`…`$label5`, or no `$`). */
fun isLabelKeyword(keyword: String): Boolean {
    val k = keyword.lowercase()
    return if (k.startsWith('$')) k.substring(1) in setOf("label1", "label2", "label3", "label4", "label5")
    else k.isNotEmpty() && validKeyword(k)
}

private fun isHexColour(c: String): Boolean =
    c.length == 7 && c.startsWith('#') && c.substring(1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** Valid definitions only (colour `#rrggbb`, a label keyword, a name; no duplicates), at most 50. */
fun normalizeLabels(defs: List<LabelDef>): List<LabelDef> {
    val out = mutableListOf<LabelDef>()
    for (raw in defs) {
        val d = raw.copy(name = raw.name.trim().takeChars(40), keyword = asciiLower(raw.keyword))
        if (d.name.isNotEmpty() && isHexColour(d.color) && isLabelKeyword(d.keyword) && out.none { it.keyword == d.keyword }) {
            out += d
        }
    }
    return out.take(50)
}

private fun asciiLower(s: String) = String(CharArray(s.length) { i -> s[i].let { if (it in 'A'..'Z') it + 32 else it } })

/** A linked folder in Files (the space's documents). */
@Serializable
data class SpaceFolder(
    val account: String = "",
    val id: String = "",
    /** Shown while the tree isn't loaded (the folder may also have been renamed). */
    val name: String = "",
)

/** A page per client or project, defined by the people in it. */
@Serializable
data class Space(
    val id: String = "",
    val name: String = "",
    /** `#rrggbb`, or empty for the default. */
    val color: String = "",
    /** Email domains ("libreit.be"), lower case, without "@". */
    val domains: List<String> = emptyList(),
    /** Single addresses (people at a free-mail domain), lower case. */
    val addresses: List<String> = emptyList(),
    val folder: SpaceFolder? = null,
    /** Unix seconds. */
    val created: Long = 0,
    /** Keep in touch: days without mail before Today says so (0 = off). */
    val cadenceDays: Int = 0,
) {
    /** Does this address belong to the space? */
    fun matches(address: String): Boolean {
        val a = address.trim().lowercase()
        if (a in addresses) return true
        val at = a.lastIndexOf('@')
        if (at < 0) return false
        val host = a.substring(at + 1)
        return domains.any { host == it || host.endsWith(".$it") }
    }

    /**
     * Cleaned: trimmed name, valid domains and addresses (deduplicated, at most 20
     * each), a valid colour. Null when nothing identifies it.
     */
    fun normalized(): Space? {
        val s = copy(
            id = id.trim().takeChars(64),
            name = name.trim().takeChars(80),
            cadenceDays = cadenceDays.coerceIn(0, 365),
            color = if (isHexColour(color)) color else "",
            domains = domains.mapNotNull(::cleanDomain).distinct().sorted().take(20),
            addresses = addresses
                .map { it.trim().removePrefixRepeated("mailto:").lowercase() }
                .filter { it.contains('@') && !it.startsWith('@') && it.toByteArray().size <= 254 && it.none(Char::isWhitespace) }
                .distinct().sorted().take(20),
            folder = folder?.takeIf { it.account.isNotEmpty() && it.id.isNotEmpty() },
        )
        return if (s.id.isNotEmpty() && s.name.isNotEmpty() && (s.domains.isNotEmpty() || s.addresses.isNotEmpty())) s else null
    }
}

private fun String.removePrefixRepeated(p: String): String {
    var s = this
    while (s.startsWith(p)) s = s.substring(p.length)
    return s
}

/** A domain as typed ("@LibreIT.be ", "https://www.libreit.be/") → "libreit.be". */
fun cleanDomain(input: String): String? {
    var d = input.trim().lowercase()
    for (prefix in listOf("https://", "http://", "mailto:", "@", "www.")) d = d.removePrefix(prefix)
    val at = d.lastIndexOf('@')
    if (at >= 0) d = d.substring(at + 1)
    d = d.split('/', '?', '#', ' ').first().trimEnd('.')
    val ok = d.contains('.') && d.length <= 253 &&
        d.split('.').all { l -> l.isNotEmpty() && l.length <= 63 && l.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } }
    return if (ok) d else null
}

/** Every space normalized (invalid ones dropped, ids unique), at most 60. */
fun normalizeSpaces(spaces: List<Space>): List<Space> {
    val out = mutableListOf<Space>()
    for (s in spaces.mapNotNull { it.normalized() }) if (out.none { it.id == s.id }) out += s
    return out.take(60)
}

/** Keep in touch with one person: Today says so after `days` without mail. */
@Serializable
data class KeepInTouch(
    /** Lower case. */
    val email: String = "",
    val name: String? = null,
    val days: Int = 0,
)

/** Valid entries (an address, 1–365 days), one per address, at most 100. */
fun normalizeKeepInTouch(list: List<KeepInTouch>): List<KeepInTouch> {
    val out = mutableListOf<KeepInTouch>()
    for (raw in list) {
        val k = raw.copy(
            email = raw.email.trim().lowercase(),
            name = raw.name?.trim()?.takeChars(80)?.ifEmpty { null },
        )
        if (!k.email.contains('@') || k.email.toByteArray().size > 254 || k.days == 0 || k.days > 365) continue
        if (out.none { it.email == k.email }) out += k
    }
    return out.take(100)
}

const val DEFAULT_INVOICE_FOLDER = "Invoices"

/** The invoice collector's preferences (synced). */
@Serializable
data class InvoiceCollector(
    val enabled: Boolean = false,
    /** Top-level folder in Files. */
    val folder: String = DEFAULT_INVOICE_FOLDER,
    /** Also forward each invoice here (an accountant or bookkeeping tool); "" = no. */
    val forwardTo: String = "",
) {
    fun normalized(): InvoiceCollector {
        val f = folder.trim().filter { !it.isISOControl() && it != '/' && it != '\\' }.takeChars(60)
        val list = parseAddressList(forwardTo.trim())
        return copy(
            folder = if (f.isEmpty() || f.startsWith('.')) DEFAULT_INVOICE_FOLDER else f,
            forwardTo = if (list != null && list.size == 1) list[0].email else "",
        )
    }
}
