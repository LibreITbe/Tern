package dev.tern.core.jmap

import dev.tern.core.model.Address
import dev.tern.core.model.Identity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::identities`: sending identities (list with reply-to and BCC,
 * create, change, delete).
 *
 * Stalwart v1.2 (verified with a temporary user): a user may create identities for
 * their own address and aliases (another address: `invalidProperties` "E-mail
 * address not configured for this account."), change name / replyTo / bcc, and
 * delete them; every identity reports `mayDelete: true`.
 */

/** What the user edits (name, address for new ones, reply-to, BCC). */
@Serializable
data class IdentityEdit(
    /** null: a new identity. */
    val id: String? = null,
    val name: String,
    val email: String,
    val replyTo: List<Address> = emptyList(),
    val bcc: List<Address> = emptyList(),
)

private val IDENTITY_USING = listOf(Cap.MAIL, Cap.SUBMISSION)

internal fun identityAddresses(v: JsonElement?): List<Address> =
    v.arr().orEmpty().mapNotNull { it.obj() }.mapNotNull { a ->
        Address(name = a.s("name")?.ifEmpty { null }, email = a.s("email") ?: return@mapNotNull null)
    }

internal fun identityAddressJson(list: List<Address>): JsonElement =
    if (list.isEmpty()) JsonNull else toJson(list.map { mapOf("name" to it.name, "email" to it.email) })

internal fun parseIdentityOrNull(v: JsonObject): Identity? = Identity(
    id = v.s("id") ?: return null,
    name = v.s("name") ?: "",
    email = v.s("email") ?: "",
    textSignature = v.s("textSignature") ?: "",
    htmlSignature = v.s("htmlSignature") ?: "",
    replyTo = identityAddresses(v["replyTo"]),
    bcc = identityAddresses(v["bcc"]),
    mayDelete = v.b("mayDelete") ?: true,
)

private fun identityRefused(e: JsonObject?, what: String): JmapException.Rejected {
    val d = e?.s("description") ?: e?.s("type")
    return JRaw.refused(e?.s("type"), if (d == null) what else "$what: $d")
}

/** The account's identities. */
suspend fun JmapClient.identities(): List<Identity> {
    val r = JRaw.call(this, IDENTITY_USING, "Identity/get", jsonOf("accountId" to JRaw.account(this)))
    return r.a("list").orEmpty().mapNotNull { it.obj()?.let(::parseIdentityOrNull) }
}

/** Create or change an identity; returns its id. */
suspend fun JmapClient.saveIdentity(edit: IdentityEdit): String {
    val account = JRaw.account(this)
    val fields = linkedMapOf<String, Any?>(
        "name" to edit.name.trim(),
        "replyTo" to identityAddressJson(edit.replyTo),
        "bcc" to identityAddressJson(edit.bcc),
    )
    val id = edit.id
    val args = if (id != null) {
        jsonOf("accountId" to account, "update" to mapOf(id to fields))
    } else {
        fields["email"] = edit.email.trim()
        jsonOf("accountId" to account, "create" to mapOf("i" to fields))
    }
    val r = JRaw.call(this, IDENTITY_USING, "Identity/set", args)
    return if (id != null) {
        if (r.o("updated")?.containsKey(id) == true) id
        else throw identityRefused(r.o("notUpdated")?.o(id), "the identity couldn't be saved")
    } else {
        r.o("created")?.o("i")?.s("id")
            ?: throw identityRefused(r.o("notCreated")?.o("i"), "the identity couldn't be created")
    }
}

suspend fun JmapClient.deleteIdentity(id: String) {
    val r = JRaw.call(this, IDENTITY_USING, "Identity/set", jsonOf("accountId" to JRaw.account(this), "destroy" to listOf(id)))
    if (!JRaw.done(r, "destroyed", id)) {
        throw identityRefused(r.o("notDestroyed")?.o(id), "the identity couldn't be deleted")
    }
}
