package dev.tern.core.jmap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::account_security`: the user's own sign-in settings on
 * Stalwart (`urn:stalwart:jmap`; v1.2, verified with a temporary user):
 *
 * - `x:AccountPassword` (singleton): `secret`, `currentSecret` (required to change
 *   the password: wrong = `forbidden` "Current secret is incorrect.", shorter than 8
 *   characters = `invalidProperties`), `otpAuth` (`{}` when off). Two-step
 *   verification is changed on the server's own page, not here: Stalwart doesn't
 *   check the first code when it's switched on.
 * - `x:OAuthGrant`: apps signed in through the browser; destroying one signs it out.
 * - `x:Passkey`: description, createdAt; creating needs WebAuthn (server page).
 */

/** What the account page shows. */
@Serializable
data class SecurityOverview(
    /** Two-step verification is on (null: the server didn't say). */
    val twoFactor: Boolean?,
    val grants: List<OAuthGrant>,
    val passkeys: List<Passkey>,
)

@Serializable
data class OAuthGrant(
    val id: String,
    val clientName: String,
    val clientId: String,
    /** "registered" | "dynamic" | "metadataDocument" | "firstParty". */
    val clientKind: String,
    val createdAt: String?,
    val lastUsedAt: String?,
    val remoteIp: String?,
)

@Serializable
data class Passkey(val id: String, val description: String, val createdAt: String?)

private fun secText(v: JsonObject, k: String): String? = v.s(k)?.trim()?.ifEmpty { null }

internal fun parseGrant(v: JsonObject): OAuthGrant? = OAuthGrant(
    id = v.s("id") ?: return null,
    clientName = secText(v, "clientName") ?: "",
    clientId = secText(v, "clientId") ?: "",
    clientKind = secText(v, "clientKind") ?: "",
    createdAt = secText(v, "createdAt"),
    lastUsedAt = secText(v, "lastUsedAt"),
    remoteIp = secText(v, "remoteIp"),
)

internal fun parsePasskey(v: JsonObject): Passkey? =
    Passkey(v.s("id") ?: return null, secText(v, "description") ?: "", secText(v, "createdAt"))

/** `otpAuth` is `{}` when two-step verification is off. */
internal fun twoFactor(password: JsonObject): Boolean? {
    val otp = password["otpAuth"] ?: return null
    return otp.obj()?.values?.any { it.str()?.isNotEmpty() == true || it is JsonObject } == true
}

/** A `/set` response: done, or the server's reason (type: description). */
internal fun securitySetResult(r: JsonObject, id: String, done: String) {
    if (JRaw.done(r, done, id)) return
    val e = listOf("notUpdated", "notDestroyed", "notCreated").firstNotNullOfOrNull { r.o(it)?.o(id) }
        ?: throw JRaw.refused(null, "the server didn't confirm the change")
    throw JmapException.Rejected(e.s("type") ?: "error", e.s("description"))
}

private val SECURITY_USING = listOf(Cap.STALWART)

/** Two-step verification status, browser sign-ins and passkeys. */
suspend fun JmapClient.securityOverview(): SecurityOverview {
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, SECURITY_USING,
        "x:AccountPassword/get" to jsonOf("accountId" to account, "properties" to listOf("otpAuth")),
        "x:OAuthGrant/get" to jsonOf("accountId" to account),
        "x:Passkey/get" to jsonOf("accountId" to account),
    )
    val list = { o: JsonObject -> o.a("list").orEmpty().mapNotNull { it.obj() } }
    return SecurityOverview(
        twoFactor = list(r[0]).firstOrNull()?.let(::twoFactor),
        grants = list(r[1]).mapNotNull(::parseGrant).sortedWith(compareByDescending(nullsFirst()) { it.lastUsedAt }),
        passkeys = list(r[2]).mapNotNull(::parsePasskey),
    )
}

/** Change the account password (the current one is required). Neither is kept. */
suspend fun JmapClient.changePassword(current: CharArray, new: CharArray) {
    val r = JRaw.call(
        this, SECURITY_USING, "x:AccountPassword/set",
        jsonOf(
            "accountId" to JRaw.account(this),
            "update" to mapOf("singleton" to mapOf("currentSecret" to String(current), "secret" to String(new))),
        ),
    )
    securitySetResult(r, "singleton", "updated")
}

/** Sign an app out (its refresh tokens stop working). */
suspend fun JmapClient.revokeGrant(id: String) = destroyOwn("x:OAuthGrant/set", id)

suspend fun JmapClient.deletePasskey(id: String) = destroyOwn("x:Passkey/set", id)

private suspend fun JmapClient.destroyOwn(method: String, id: String) {
    val r = JRaw.call(this, SECURITY_USING, method, jsonOf("accountId" to JRaw.account(this), "destroy" to listOf(id)))
    securitySetResult(r, id, "destroyed")
}
