package dev.tern.core.mail

import kotlinx.serialization.Serializable

/*
 * The parts of `tern_core::spaces` that search and typos need: a space's people
 * (domains + addresses) and the shared mail domains. The rest of Spaces (folder,
 * colour, keep-in-touch, normalising) is not ported here.
 */

/** A space: a client or project, defined by its people. */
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
    /** Unix seconds. */
    val created: Long = 0,
    /** Keep in touch after this many days without mail (0 = off). */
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
    val ok = d.contains('.') &&
        d.length <= 253 &&
        d.split('.').all { l -> l.isNotEmpty() && l.length <= 63 && l.all { it.isAsciiAlnum() || it == '-' } }
    return if (ok) d else null
}
