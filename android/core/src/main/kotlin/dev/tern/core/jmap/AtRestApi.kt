package dev.tern.core.jmap

import kotlinx.serialization.Serializable

/**
 * Port of `tern_jmap` pgp.rs `at_rest` / `enable_at_rest` / `disable_at_rest`:
 * Stalwart's encryption at rest (v1.2, verified). `x:AccountSettings` (singleton)
 * `encryptionAtRest: {"@type": "Enabled", "publicKey": <x:PublicKey id>}` or
 * `{"@type": "Disabled"}`; the key itself is an `x:PublicKey` (`key`, `description`
 * required; reports `fingerprints`). Only for accounts with `urn:stalwart:jmap`.
 */
@Serializable
data class AtRest(
    val enabled: Boolean,
    /** Fingerprint of the key mail is encrypted to (upper-case hex). */
    val fingerprint: String?,
)

private val AT_REST_USING = listOf(Cap.CORE, Cap.STALWART)

private suspend fun JmapClient.hasStalwartObjects(): Boolean =
    sharedAccount == null && (session ?: connect()).has(Cap.STALWART)

/** On (with which key) or off; null when the server doesn't offer it. */
suspend fun JmapClient.atRest(): AtRest? {
    if (!hasStalwartObjects()) return null
    val account = JRaw.account(this)
    val r = try {
        JRaw.call(this, AT_REST_USING, "x:AccountSettings/get", jsonOf("accountId" to account, "ids" to listOf("singleton")))
    } catch (_: JmapException.Rejected) {
        return null
    }
    val setting = r.a("list")?.firstOrNull()?.obj()?.o("encryptionAtRest")
    if (setting?.s("@type") != "Enabled") return AtRest(false, null)
    val fingerprint = setting.s("publicKey")?.let { id ->
        val k = JRaw.call(this, AT_REST_USING, "x:PublicKey/get", jsonOf("accountId" to account, "ids" to listOf(id)))
        k.a("list")?.firstOrNull()?.obj()?.a("fingerprints")?.firstOrNull()?.str()?.uppercase()
    }
    return AtRest(true, fingerprint)
}

private suspend fun JmapClient.atRestKeyId(account: String): String? {
    val r = JRaw.call(this, AT_REST_USING, "x:AccountSettings/get", jsonOf("accountId" to account, "ids" to listOf("singleton")))
    return r.a("list")?.firstOrNull()?.obj()?.o("encryptionAtRest")?.s("publicKey")
}

/** Store `publicKey` (armored OpenPGP) and encrypt incoming mail to it; replaces an earlier key. */
suspend fun JmapClient.enableAtRest(publicKey: String) {
    if (!hasStalwartObjects()) throw JRaw.refused(null, "your mail server doesn't offer encryption at rest")
    val account = JRaw.account(this)
    val old = atRestKeyId(account)
    val calls = mutableListOf(
        "x:PublicKey/set" to jsonOf(
            "accountId" to account,
            "create" to mapOf("k" to mapOf("key" to publicKey, "description" to "Tern: encryption at rest")),
        ),
        "x:AccountSettings/set" to jsonOf(
            "accountId" to account,
            "update" to mapOf("singleton" to mapOf("encryptionAtRest" to mapOf("@type" to "Enabled", "publicKey" to "#k"))),
        ),
    )
    if (old != null) calls += "x:PublicKey/set" to jsonOf("accountId" to account, "destroy" to listOf(old))
    val out = JRaw.calls(this, AT_REST_USING, *calls.toTypedArray())
    if (out[0].o("created")?.o("k")?.s("id") == null) {
        val e = out[0].o("notCreated")?.o("k")
        throw JRaw.refused(e?.s("type"), "the server refused the key: ${e?.s("description") ?: "refused"}")
    }
    out[1].o("notUpdated")?.o("singleton")?.let { e ->
        throw JRaw.refused(e.s("type"), "the server refused to switch encryption at rest on: ${e.s("description") ?: "refused"}")
    }
}

/** Switch encryption at rest off (stored mail stays encrypted) and remove the key from the server. */
suspend fun JmapClient.disableAtRest() {
    if (!hasStalwartObjects()) return
    val account = JRaw.account(this)
    val old = atRestKeyId(account)
    val calls = mutableListOf(
        "x:AccountSettings/set" to jsonOf(
            "accountId" to account,
            "update" to mapOf("singleton" to mapOf("encryptionAtRest" to mapOf("@type" to "Disabled"))),
        ),
    )
    if (old != null) calls += "x:PublicKey/set" to jsonOf("accountId" to account, "destroy" to listOf(old))
    val out = JRaw.calls(this, AT_REST_USING, *calls.toTypedArray())
    out[0].o("notUpdated")?.o("singleton")?.let { e ->
        throw JRaw.refused(e.s("type"), "the server refused to switch encryption at rest off: ${e.s("description") ?: "refused"}")
    }
}
