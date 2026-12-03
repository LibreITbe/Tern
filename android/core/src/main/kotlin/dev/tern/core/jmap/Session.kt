package dev.tern.core.jmap

import kotlinx.serialization.json.JsonObject

object Cap {
    const val CORE = "urn:ietf:params:jmap:core"
    const val MAIL = "urn:ietf:params:jmap:mail"
    const val SUBMISSION = "urn:ietf:params:jmap:submission"
    const val VACATION = "urn:ietf:params:jmap:vacationresponse"
    const val CONTACTS = "urn:ietf:params:jmap:contacts"
    const val CONTACTS_PARSE = "urn:ietf:params:jmap:contacts:parse"
    const val CALENDARS = "urn:ietf:params:jmap:calendars"
    const val CALENDARS_PARSE = "urn:ietf:params:jmap:calendars:parse"
    const val PRINCIPALS = "urn:ietf:params:jmap:principals"
    const val AVAILABILITY = "urn:ietf:params:jmap:principals:availability"
    const val FILENODE = "urn:ietf:params:jmap:filenode"
    const val SIEVE = "urn:ietf:params:jmap:sieve"
    const val QUOTA = "urn:ietf:params:jmap:quota"
    const val MDN = "urn:ietf:params:jmap:mdn"
    const val SHARE = "urn:ietf:params:jmap:mail:share"
    const val BLOB = "urn:ietf:params:jmap:blob"
    const val STALWART = "urn:stalwart:jmap"
}

data class JmapAccount(
    val id: String,
    val name: String,
    val isPersonal: Boolean,
    val isReadOnly: Boolean,
    /** Capability → its account-level object. */
    val capabilities: Map<String, JsonObject>,
)

data class Session(
    val username: String,
    val apiUrl: String,
    val downloadUrl: String,
    val uploadUrl: String,
    val eventSourceUrl: String,
    val state: String,
    val capabilities: Map<String, JsonObject>,
    val accounts: Map<String, JmapAccount>,
    val primaryAccounts: Map<String, String>,
    val raw: JsonObject,
) {
    val mailAccountId: String?
        get() = primaryAccounts[Cap.MAIL] ?: accounts.values.firstOrNull { it.isPersonal }?.id

    fun primary(cap: String): String? = primaryAccounts[cap]

    val maxSizeUpload: Long get() = capabilities[Cap.CORE]?.l("maxSizeUpload") ?: 50_000_000
    val maxObjectsInSet: Int get() = (capabilities[Cap.CORE]?.l("maxObjectsInSet") ?: 500).toInt()
    val maxObjectsInGet: Int get() = (capabilities[Cap.CORE]?.l("maxObjectsInGet") ?: 500).toInt()
    val maxConcurrentRequests: Int get() = (capabilities[Cap.CORE]?.l("maxConcurrentRequests") ?: 4).toInt()

    fun has(cap: String, accountId: String? = mailAccountId): Boolean =
        accounts[accountId]?.capabilities?.containsKey(cap) == true || capabilities.containsKey(cap)

    companion object {
        fun parse(o: JsonObject): Session {
            val caps = o.o("capabilities")?.mapValues { it.value.obj() ?: JsonObject(emptyMap()) } ?: emptyMap()
            val accounts = o.o("accounts")?.mapValues { (id, v) ->
                val a = v.obj() ?: JsonObject(emptyMap())
                JmapAccount(
                    id = id,
                    name = a.s("name") ?: id,
                    isPersonal = a.b("isPersonal") ?: true,
                    isReadOnly = a.b("isReadOnly") ?: false,
                    capabilities = a.o("accountCapabilities")?.mapValues { it.value.obj() ?: JsonObject(emptyMap()) } ?: emptyMap(),
                )
            } ?: emptyMap()
            return Session(
                username = o.s("username") ?: "",
                apiUrl = o.s("apiUrl") ?: throw JmapException.Protocol("the session has no apiUrl"),
                downloadUrl = o.s("downloadUrl") ?: "",
                uploadUrl = o.s("uploadUrl") ?: "",
                eventSourceUrl = o.s("eventSourceUrl") ?: "",
                state = o.s("state") ?: "",
                capabilities = caps,
                accounts = accounts,
                primaryAccounts = o.o("primaryAccounts")?.mapValues { it.value.str() ?: "" } ?: emptyMap(),
                raw = o,
            )
        }
    }
}
