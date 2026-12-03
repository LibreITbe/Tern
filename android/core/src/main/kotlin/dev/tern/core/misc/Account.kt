package dev.tern.core.misc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/* Port of `tern_core::account`. */

/** Stable local identifier for an account: `username@host[:port]`. Also used as the
 *  keyring entry name. Serialized as the plain string. */
@Serializable
@JvmInline
value class AccountKey(val value: String) {
    fun asStr(): String = value

    override fun toString(): String = value

    companion object {
        fun new(server: ServerUrl, username: String): AccountKey {
            val s = server.asStr()
            val i = s.indexOf("://")
            val authority = if (i >= 0) s.substring(i + 3) else s
            return AccountKey("$username@$authority")
        }

        /** A mail account someone shared with `parent`'s user (`parent#accountId`). */
        fun shared(parent: AccountKey, accountId: String): AccountKey = AccountKey("${parent.value}#$accountId")

        /** Keyring entry for part `part` of an OpenPGP secret key of `account`:
         *  `pgp:<account>:<fingerprint>` (part 0), then `…:<fingerprint>:<part>`
         *  (Windows' Credential Manager holds at most 2.5 KB per entry). */
        fun pgpSecret(account: String, fingerprint: String, part: Int): AccountKey =
            if (part == 0) AccountKey("pgp:$account:$fingerprint") else AccountKey("pgp:$account:$fingerprint:$part")

        /** Keyring entry of an own S/MIME private key (PKCS#8, base64, split like OpenPGP's
         *  for Windows' 2.5 KB limit). */
        fun smimeSecret(account: String, fingerprint: String, part: Int): AccountKey =
            if (part == 0) AccountKey("smime:$account:$fingerprint") else AccountKey("smime:$account:$fingerprint:$part")
    }
}

/** How an account signs in. The secret itself (password or OAuth refresh token) lives in
 *  the OS keyring, never here. Serialized with a `type` field ("basic" / "oAuth"). */
@Serializable
sealed class AuthMethod {
    /** Username + password (or app password); keyring holds the password. The default. */
    @Serializable @SerialName("basic")
    data object Basic : AuthMethod()

    /** OAuth 2.0 / OpenID Connect; keyring holds the refresh token. */
    @Serializable @SerialName("oAuth")
    data class OAuth(
        val issuer: String,
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        /** RFC 7009 endpoint, used to revoke the refresh token on sign-out. */
        val revocationEndpoint: String? = null,
        val clientId: String,
        val scopes: List<String>,
    ) : AuthMethod()
}

/** A configured mail account. Holds no secrets; those live in the OS keyring. */
@Serializable
data class Account(
    val key: AccountKey,
    val server: ServerUrl,
    /** Login name as typed by the user. */
    val username: String,
    /** Name the server reports for the account (often the email address). */
    val displayName: String,
    /** JMAP `accountId` of the primary mail account. */
    val jmapAccountId: String,
    /** Session resource URL after discovery. */
    val sessionUrl: String,
    val apiUrl: String,
    val eventSourceUrl: String,
    val uploadUrl: String,
    val downloadUrl: String,
    /** Capabilities the server advertises, e.g. `urn:ietf:params:jmap:mail`. */
    val capabilities: List<String>,
    /** Accounts stored before OAuth support default to password sign-in. */
    val auth: AuthMethod = AuthMethod.Basic,
    /** Someone else's mail shared with the user of this account: it signs in as that
     *  account (no secret of its own) and holds mail only. */
    val sharedFrom: AccountKey? = null,
)
