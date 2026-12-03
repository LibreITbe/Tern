package dev.tern.core.jmap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::app_passwords`: app passwords (Stalwart's `x:AppPassword`,
 * `urn:stalwart:jmap`).
 *
 * Stalwart v1.2 (verified): a user may list, create and delete their *own* app
 * passwords. Create returns the secret once (`created.<id>.secret`, 40 chars);
 * `get` shows it as `****` afterwards.
 */
@Serializable
data class AppPassword(
    val id: String,
    val description: String,
    /** RFC 3339 UTC. */
    val createdAt: String?,
    val expiresAt: String?,
)

/** A new app password: the secret is shown to the user once (never logged or stored). */
class NewAppPassword(val id: String, val secret: CharArray) {
    override fun toString() = "NewAppPassword(id=$id, secret=<redacted>)"
}

internal fun parseAppPassword(v: JsonObject): AppPassword? = AppPassword(
    id = v.s("id") ?: return null,
    description = v.s("description") ?: "",
    createdAt = v.s("createdAt"),
    expiresAt = v.s("expiresAt"),
)

private val APP_PASSWORD_USING = listOf(Cap.STALWART)

suspend fun JmapClient.appPasswords(): List<AppPassword> {
    val r = JRaw.call(
        this, APP_PASSWORD_USING, "x:AppPassword/get",
        jsonOf("accountId" to JRaw.account(this), "properties" to listOf("id", "description", "createdAt", "expiresAt")),
    )
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseAppPassword) }
        .sortedWith(compareByDescending(nullsFirst()) { it.createdAt })
}

suspend fun JmapClient.createAppPassword(description: String): NewAppPassword {
    val r = JRaw.call(
        this, APP_PASSWORD_USING, "x:AppPassword/set",
        jsonOf("accountId" to JRaw.account(this), "create" to mapOf("p" to mapOf("description" to description))),
    )
    val created = r.o("created")?.o("p")
    val id = created?.s("id")
    val secret = created?.s("secret")
    if (id != null && secret != null) return NewAppPassword(id, secret.toCharArray())
    val e = r.o("notCreated")?.o("p")
    throw JRaw.refused(e?.s("type"), e?.s("description") ?: "the server didn't create the app password")
}

suspend fun JmapClient.deleteAppPassword(id: String) {
    val r = JRaw.call(
        this, APP_PASSWORD_USING, "x:AppPassword/set",
        jsonOf("accountId" to JRaw.account(this), "destroy" to listOf(id)),
    )
    if (!JRaw.done(r, "destroyed", id)) throw JRaw.refused(null, "the server didn't delete the app password")
}
