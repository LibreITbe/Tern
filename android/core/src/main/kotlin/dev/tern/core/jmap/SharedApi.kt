package dev.tern.core.jmap

/**
 * Port of the shared-account parts of `tern_jmap` (`shared_accounts`,
 * `current_shared_accounts`, `probe_shared`, `missing_emails`).
 *
 * A folder or calendar shared with a user appears in their session as an extra,
 * non-personal account (`isPersonal: false`) with the mail capability. Stalwart lists
 * *every* capability on such an account but answers `accountNotSupportedByMethod` for
 * kinds with nothing shared, so what's really there is found by asking.
 */

/** An account others shared with this user. */
data class SharedAccount(
    val id: String,
    val name: String,
    val readOnly: Boolean,
    /** Mail folders are shared through it ([probeShared]). */
    val mail: Boolean = false,
    /** Calendars are shared through it. */
    val calendars: Boolean = false,
)

/** The shared accounts a session lists (sorted by name). */
fun sharedAccountsOf(s: Session): List<SharedAccount> =
    s.accounts.values
        .filter { !it.isPersonal && it.capabilities.containsKey(Cap.MAIL) }
        .map { SharedAccount(it.id, it.name, it.isReadOnly) }
        .sortedBy { it.name }

/**
 * Shared accounts as the server lists them *now*: the session read at connecting goes
 * stale when someone shares or stops sharing, so the session document is read again.
 */
suspend fun JmapClient.currentSharedAccounts(): List<SharedAccount> = sharedAccountsOf(connect())

/**
 * What is really shared through a shared account: (mail folders, calendars). A refusal
 * means "nothing of that kind"; network errors are thrown.
 */
suspend fun JmapClient.probeShared(accountId: String): Pair<Boolean, Boolean> {
    suspend fun has(obj: String, cap: String): Boolean = try {
        val r = JRaw.call(this, listOf(cap), "$obj/get", jsonOf("accountId" to accountId, "properties" to listOf("id")))
        !r.a("list").isNullOrEmpty()
    } catch (_: JmapException.Rejected) {
        false
    }
    return has("Mailbox", Cap.MAIL) to has("Calendar", Cap.CALENDARS)
}

/**
 * The ids (of those given) the server no longer has. Stalwart v1.2 never lists
 * destroyed emails in a shared account's `Email/changes`, so the cache asks.
 */
suspend fun JmapClient.missingEmails(ids: List<String>, accountId: String = this.accountId): List<String> {
    val gone = mutableListOf<String>()
    for (chunk in ids.chunked(500)) {
        val r = JRaw.call(this, listOf(Cap.MAIL), "Email/get", jsonOf("accountId" to accountId, "ids" to chunk, "properties" to listOf("id")))
        gone += JRaw.strings(r["notFound"])
    }
    return gone
}

/** The cache key of a shared account (`AccountKey::shared`): `parent#accountId`. */
fun sharedAccountKey(parent: String, accountId: String) = "$parent#$accountId"
