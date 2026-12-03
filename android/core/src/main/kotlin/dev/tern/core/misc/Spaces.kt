package dev.tern.core.misc

import kotlinx.serialization.Serializable

/**
 * Port of `tern_core::spaces`. Spaces: a page per client or project. A space is
 * defined by the people in it (email domains and/or single addresses); Tern
 * gathers everything about them from the cache. The definitions are a synced
 * setting (`Settings::spaces`), so every device has the same spaces.
 */

/** A linked folder in Files (the space's documents). */
@Serializable
data class SpaceFolder(
    val account: String = "",
    val id: String = "",
    /** Shown while the tree isn't loaded (the folder may also have been renamed). */
    val name: String = "",
)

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
    /** Keep in touch: Today says so when there's been no mail with them for this many days (0 = off). */
    val cadenceDays: Int = 0,
) {
    /** Does this address belong to the space? */
    fun matches(address: String): Boolean {
        val a = address.trim().lowercase()
        if (a in addresses) return true
        val at = a.lastIndexOf('@')
        if (at < 0) return false
        val host = a.substring(at + 1)
        return domains.any { d -> host == d || host.endsWith(".$d") }
    }

    /**
     * Cleaned: trimmed name, valid domains and addresses (deduplicated, at most 20
     * each), a valid colour. `null` when nothing identifies it.
     */
    fun normalized(): Space? {
        val id = txTake(id.trim(), 64)
        val name = txTake(name.trim(), 80)
        val cadence = cadenceDays.coerceIn(0, 365)
        val color = if (isHexColour(color)) color else ""
        val domains = domains.mapNotNull { cleanDomain(it) }.sorted().distinct().take(20)
        val addresses = addresses
            .map { a ->
                var s = a.trim()
                while (s.startsWith("mailto:")) s = s.removePrefix("mailto:")
                s.lowercase()
            }
            .filter { a ->
                a.contains('@') && !a.startsWith('@') && txUtf8Len(a) <= 254 &&
                    a.codePoints().noneMatch { txIsWhitespace(it) }
            }
            .sorted().distinct().take(20)
        val folder = folder?.takeIf { it.account.isNotEmpty() && it.id.isNotEmpty() }
        val s = copy(
            id = id, name = name, cadenceDays = cadence, color = color,
            domains = domains, addresses = addresses, folder = folder,
        )
        return if (id.isNotEmpty() && name.isNotEmpty() && (domains.isNotEmpty() || addresses.isNotEmpty())) s else null
    }
}

/**
 * Domains that are never a client's own (many unrelated people use them):
 * suggested spaces skip them, and the editor asks for addresses instead.
 */
val SHARED_MAIL_DOMAINS: List<String> = listOf(
    "gmail.com",
    "googlemail.com",
    "outlook.com",
    "hotmail.com",
    "hotmail.be",
    "hotmail.nl",
    "live.com",
    "live.be",
    "live.nl",
    "msn.com",
    "yahoo.com",
    "yahoo.fr",
    "icloud.com",
    "me.com",
    "mac.com",
    "proton.me",
    "protonmail.com",
    "pm.me",
    "gmx.com",
    "gmx.de",
    "gmx.net",
    "web.de",
    "aol.com",
    "mail.com",
    "zoho.com",
    "telenet.be",
    "skynet.be",
    "proximus.be",
    "scarlet.be",
    "ziggo.nl",
    "kpnmail.nl",
    "planet.nl",
    "home.nl",
    "xs4all.nl",
    "orange.fr",
    "free.fr",
    "laposte.net",
    "tutanota.com",
    "tuta.io",
    "fastmail.com",
    "hey.com",
)

/** A domain as typed ("@LibreIT.be ", "https://www.libreit.be/") → "libreit.be". */
fun cleanDomain(input: String): String? {
    var d = input.trim().lowercase()
    for (prefix in listOf("https://", "http://", "mailto:", "@", "www.")) {
        if (d.startsWith(prefix)) d = d.substring(prefix.length)
    }
    val at = d.lastIndexOf('@')
    if (at >= 0) d = d.substring(at + 1)
    d = d.split('/', '?', '#', ' ').first().trimEnd('.')
    val ok = d.contains('.') && txUtf8Len(d) <= 253 &&
        d.split('.').all { l ->
            l.isNotEmpty() && l.length <= 63 &&
                l.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' }
        }
    return if (ok) d else null
}

private fun isHexColour(c: String): Boolean =
    c.length == 7 && c.startsWith('#') &&
        c.substring(1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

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
    val out = ArrayList<KeepInTouch>()
    for (k0 in list) {
        val k = k0.copy(
            email = k0.email.trim().lowercase(),
            name = k0.name?.let { txTake(it.trim(), 80) }?.takeIf { it.isNotEmpty() },
        )
        if (!k.email.contains('@') || txUtf8Len(k.email) > 254 || k.days <= 0 || k.days > 365) continue
        if (out.none { it.email == k.email }) out.add(k)
    }
    return out.take(100)
}

/** Every space normalized (invalid ones dropped, ids unique), at most 60. */
fun normalizeSpaces(spaces: List<Space>): List<Space> {
    val out = ArrayList<Space>()
    for (s in spaces.mapNotNull { it.normalized() }) {
        if (out.none { it.id == s.id }) out.add(s)
    }
    return out.take(60)
}
