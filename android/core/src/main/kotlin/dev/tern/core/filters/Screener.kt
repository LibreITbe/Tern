package dev.tern.core.filters

import kotlinx.serialization.Serializable

/**
 * The screener (like Hey's): mail from senders who aren't approved waits in a
 * "Screener" folder until the user lets them in or blocks them.
 *
 * Sieve can't look at contacts, so the script carries the approved senders: the
 * user's allow-list (stored in the filters JSON) plus the "known people" Tern adds
 * when saving (contacts, people written to, own addresses; *not* stored in the
 * JSON, recomputed on every save). Blocked senders (also in the JSON) go to Trash,
 * marked read, even with the screener off.
 */

/** Name of the folder screened mail waits in (created on demand). */
const val SCREENER_FOLDER = "Screener"

/** Sieve variable set by rules that already filed (or forwarded away) the mail. */
internal const val FILED_VAR = "tern_filed"

@Serializable
data class Screener(
    val enabled: Boolean = false,
    /** Approved senders: addresses (`ann@example.com`) or whole domains (`example.com`). */
    val allowed: List<String> = emptyList(),
    /** Blocked senders, same forms: their mail goes to Trash. */
    val blocked: List<String> = emptyList(),
    /** The Screener folder (by id; the name is a fallback). Filled in when saving. */
    val mailboxId: String = "",
    val mailboxName: String = "",
) {
    /** Is a script needed for the screener (on, or someone blocked)? */
    fun needsScript(): Boolean {
        val (a, d) = splitEntries(blocked)
        return enabled || a.isNotEmpty() || d.isNotEmpty()
    }

    /** `entry` on the allow-list (or the block-list), taken off the other. */
    fun decide(entry: String, allow: Boolean): Screener {
        val norm = when (val e = senderEntry(entry) ?: return this) {
            is SenderEntry.Address -> e.value
            is SenderEntry.Domain -> e.value
        }
        val same = { s: String -> s.trim().lowercase().trimStart('@') == norm }
        val a = allowed.filterNot(same)
        val b = blocked.filterNot(same)
        return if (allow) copy(allowed = a + norm, blocked = b) else copy(allowed = a, blocked = b + norm)
    }
}

/** An allow/block entry: an address or a domain. */
sealed class SenderEntry {
    abstract val value: String
    data class Address(override val value: String) : SenderEntry()
    data class Domain(override val value: String) : SenderEntry()
}

/**
 * `ann@Example.com` → address, `example.com` / `@example.com` → domain
 * (lower-cased); anything else is not an entry.
 */
fun senderEntry(input: String): SenderEntry? {
    val s = input.trim().lowercase()
    val okDomain = { d: String ->
        d.contains('.') && !d.startsWith('.') && !d.endsWith('.') &&
            d.all { it.isLetterOrDigit() || it == '-' || it == '.' }
    }
    if (s.startsWith('@')) {
        val d = s.substring(1)
        return if (okDomain(d)) SenderEntry.Domain(d) else null
    }
    if (s.contains('@')) return if (isValidEmail(s)) SenderEntry.Address(s) else null
    return if (okDomain(s)) SenderEntry.Domain(s) else null
}

/** Addresses and domains of a list (invalid entries dropped, duplicates removed). */
private fun splitEntries(list: List<String>): Pair<List<String>, List<String>> {
    val addresses = mutableListOf<String>()
    val domains = mutableListOf<String>()
    for (e in list.mapNotNull(::senderEntry)) {
        when (e) {
            is SenderEntry.Address -> if (e.value !in addresses) addresses += e.value
            is SenderEntry.Domain -> if (e.value !in domains) domains += e.value
        }
    }
    return addresses to domains
}

/**
 * `address :all :is "from" [...]` / `address :domain :is "from" [...]`
 * (case-insensitive: the default comparator is i;ascii-casemap).
 */
private fun fromTests(addresses: List<String>, domains: List<String>): List<String> {
    val tests = mutableListOf<String>()
    if (addresses.isNotEmpty()) tests += "address :all :is \"from\" ${stringList(addresses)}"
    if (domains.isNotEmpty()) tests += "address :domain :is \"from\" ${stringList(domains)}"
    return tests
}

private fun anyOf(tests: List<String>): String =
    if (tests.size == 1) tests[0] else "anyof(${tests.joinToString(", ")})"

/** Blocked senders: Trash, marked read, nothing else runs. */
internal fun blockBlock(s: Screener, req: Requires): String? {
    val (addresses, domains) = splitEntries(s.blocked)
    val tests = fromTests(addresses, domains)
    if (tests.isEmpty()) return null
    req.fileinto = true
    req.specialUse = true
    req.flags = true
    return "# Blocked senders\nif ${anyOf(tests)} {\n    addflag \"\\\\Seen\";\n" +
        "    fileinto :specialuse \"\\\\Trash\" \"Trash\";\n    stop;\n}"
}

/**
 * Everyone not approved (and not filed by a rule, and not spam) waits in the
 * Screener folder. `known` and `ownAddresses` count as approved.
 */
internal fun screenBlock(s: Screener, known: List<String>, ownAddresses: List<String>, req: Requires): String? {
    if (!s.enabled || s.mailboxId.isEmpty()) return null
    val (addresses, domains) = splitEntries(s.allowed + ownAddresses + known)
    val tests = mutableListOf(
        "string :is \"\${$FILED_VAR}\" \"\"",
        // Spam keeps going to Junk (Stalwart's verdict headers; verified).
        "not header :is \"x-spam-status\" \"Yes\"",
        "not header :contains \"x-spam-score\" \"spam,\"",
    )
    val approved = fromTests(addresses, domains)
    if (approved.isNotEmpty()) tests += "not ${anyOf(approved)}"
    req.variables = true
    req.fileinto = true
    req.mailboxid = true
    val name = s.mailboxName.ifEmpty { SCREENER_FOLDER }
    return "# Screener: first-time senders wait in the Screener folder\nif allof(${tests.joinToString(", ")}) {\n" +
        "    fileinto :mailboxid ${quote(s.mailboxId)} ${quote(name)};\n    stop;\n}"
}
