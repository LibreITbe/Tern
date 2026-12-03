package dev.tern.core.jmap

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::masked_email`: Stalwart's masked addresses (`x:MaskedEmail`,
 * the account's own objects; v1.2 verified): the server makes a real address
 * (`<prefix>.<random>@<domain>`, or a longer random one without a prefix); mail to
 * it arrives as usual. Switched off (`enable: false`), mail to it isn't delivered
 * at all; destroy removes it; `expiresAt` can only be set on create.
 */
@Serializable
data class MaskedEmail(
    val id: String,
    val email: String,
    val description: String,
    val forDomain: String?,
    val enabled: Boolean,
    val createdAt: String?,
    val expiresAt: String?,
)

private fun trimmedText(v: JsonObject, k: String): String? = v.s(k)?.trim()?.ifEmpty { null }

internal fun parseMaskedEmail(v: JsonObject): MaskedEmail? = MaskedEmail(
    id = v.s("id") ?: return null,
    email = (v.s("email") ?: return null).lowercase(),
    description = trimmedText(v, "description") ?: "",
    forDomain = trimmedText(v, "forDomain"),
    enabled = v.b("enable") ?: true,
    createdAt = trimmedText(v, "createdAt"),
    expiresAt = trimmedText(v, "expiresAt"),
)

/**
 * A readable start for the address from its description ("My Webshop!" →
 * "mywebshop"): ASCII letters and digits only, at most 16; null when nothing is
 * left (the server then makes a fully random address).
 */
fun maskedPrefix(description: String): String? {
    val p = description.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.lowercase().take(16)
    return p.ifEmpty { null }
}

private val MASKED_USING = listOf(Cap.STALWART)

suspend fun JmapClient.maskedEmails(): List<MaskedEmail> {
    val r = JRaw.call(this, MASKED_USING, "x:MaskedEmail/get", jsonOf("accountId" to JRaw.account(this)))
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseMaskedEmail) }
        .sortedWith(compareByDescending(nullsFirst()) { it.createdAt })
}

/** Make a new masked address; returns it (with the server-made address). */
suspend fun JmapClient.createMaskedEmail(description: String, forDomain: String?, expiresAt: String?): MaskedEmail {
    val create = linkedMapOf<String, Any?>("description" to description.trim())
    maskedPrefix(description)?.let { create["emailPrefix"] = it }
    forDomain?.trim()?.takeIf { it.isNotEmpty() }?.let { create["forDomain"] = it }
    expiresAt?.let { create["expiresAt"] = it }
    val account = JRaw.account(this)
    val r = JRaw.calls(
        this, MASKED_USING,
        "x:MaskedEmail/set" to jsonOf("accountId" to account, "create" to mapOf("m" to create)),
        "x:MaskedEmail/get" to jsonOf("accountId" to account, "#ids" to resultOf("c0", "x:MaskedEmail/set", "/created/m/id")),
    )
    r[0].o("notCreated")?.o("m")?.let { e ->
        throw JRaw.refused(e.s("type") ?: "error", e.s("description") ?: "refused")
    }
    return r[1].a("list")?.firstOrNull()?.obj()?.let(::parseMaskedEmail)
        ?: throw JmapException.Protocol("the new masked address wasn't returned")
}

suspend fun JmapClient.setMaskedEnabled(id: String, enabled: Boolean) =
    maskedSet(mapOf("update" to mapOf(id to mapOf("enable" to enabled))), id, "updated")

suspend fun JmapClient.deleteMaskedEmail(id: String) = maskedSet(mapOf("destroy" to listOf(id)), id, "destroyed")

private suspend fun JmapClient.maskedSet(args: Map<String, Any?>, id: String, done: String) {
    val r = JRaw.call(this, MASKED_USING, "x:MaskedEmail/set", toJson(mapOf("accountId" to JRaw.account(this)) + args) as JsonObject)
    if (JRaw.done(r, done, id)) return
    val e = listOf("notUpdated", "notDestroyed").firstNotNullOfOrNull { r.o(it)?.o(id) }
    throw JRaw.refused(e?.s("type"), e?.s("description") ?: "the server didn't confirm the change")
}
