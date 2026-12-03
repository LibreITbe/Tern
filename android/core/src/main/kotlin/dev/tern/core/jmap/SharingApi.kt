package dev.tern.core.jmap

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::sharing`: sharing a mail folder or calendar with other users
 * (JMAP Sharing, RFC 9670 + mail:share).
 *
 * Stalwart (verified): `shareWith` is keyed by the other user's principal id (=
 * their account id); finding that id by address (`Principal/query`) is refused
 * ("forbidden") unless the admin allows directory queries.
 */

private val SHARING_USING = listOf(Cap.MAIL, Cap.PRINCIPALS, Cap.SHARE, Cap.CALENDARS)

/** What is shared: a mail folder or a calendar. */
@Serializable
enum class ShareKind(val objectName: String) {
    @SerialName("mailbox") MAILBOX("Mailbox"),
    @SerialName("calendar") CALENDAR("Calendar"),
}

/** What someone may do with a shared folder. */
@Serializable
enum class Access {
    /** Read and mark as read. */
    @SerialName("read") READ,

    /** Also add, remove, flag and file messages. */
    @SerialName("organize") ORGANIZE;

    fun rights(kind: ShareKind): JsonObject {
        val organize = this == ORGANIZE
        if (kind == ShareKind.CALENDAR) {
            // "Organise" = may add and change events.
            return jsonOf(
                "mayReadFreeBusy" to true, "mayReadItems" to true, "mayWriteAll" to organize,
                "mayWriteOwn" to organize, "mayUpdatePrivate" to false, "mayRSVP" to organize,
                "mayShare" to false, "mayDelete" to false,
            )
        }
        return jsonOf(
            "mayReadItems" to true, "maySetSeen" to true, "mayAddItems" to organize,
            "mayRemoveItems" to organize, "maySetKeywords" to organize, "mayCreateChild" to false,
            "mayRename" to false, "mayDelete" to false, "maySubmit" to false, "mayShare" to false,
        )
    }

    companion object {
        fun fromRights(r: JsonObject?): Access =
            if (r?.b("mayAddItems") == true || r?.b("mayRemoveItems") == true || r?.b("mayWriteAll") == true) ORGANIZE else READ
    }
}

/** One person a folder is shared with. */
@Serializable
data class Share(
    val principalId: String,
    /** Their name or address, when the server tells (else the id). */
    val name: String,
    val access: Access,
)

/** The other user's principal id for an address. Rejected when the server doesn't allow looking people up. */
suspend fun JmapClient.findPrincipal(email: String): String? {
    val r = try {
        JRaw.call(
            this, SHARING_USING, "Principal/query",
            jsonOf("accountId" to JRaw.account(this), "filter" to mapOf("email" to email.trim())),
        )
    } catch (e: JmapException.Rejected) {
        if (e.type == "forbidden") {
            throw JRaw.refused(
                "forbidden",
                "Your mail server doesn't allow looking people up, so folders can't be shared from here. " +
                    "An administrator can allow principal queries.",
            )
        }
        throw e
    }
    return r.a("ids")?.firstOrNull().str()
}

/** Who a folder is shared with. */
suspend fun JmapClient.mailboxShares(mailboxId: String): List<Share> = shares(ShareKind.MAILBOX, mailboxId)

/** Who a folder or calendar is shared with. */
suspend fun JmapClient.shares(kind: ShareKind, id: String): List<Share> {
    val account = JRaw.account(this)
    val r = JRaw.call(
        this, SHARING_USING, "${kind.objectName}/get",
        jsonOf("accountId" to account, "ids" to listOf(id), "properties" to listOf("shareWith")),
    )
    val with = r.a("list")?.firstOrNull()?.obj()?.o("shareWith") ?: return emptyList()
    // Names if the server lets us see them (it may not).
    val names = runCatching {
        JRaw.call(
            this, SHARING_USING, "Principal/get",
            jsonOf("accountId" to account, "ids" to with.keys.toList(), "properties" to listOf("name", "email")),
        ).a("list").orEmpty().mapNotNull { it.obj() }
    }.getOrElse { if (it is JmapException) emptyList() else throw it }
    return with.map { (pid, rights) ->
        val p = names.firstOrNull { it.s("id") == pid }
        Share(pid, p?.s("email") ?: p?.s("name") ?: pid, Access.fromRights(rights.obj()))
    }.sortedBy { it.name }
}

/** Share a folder with someone (`access`), or stop sharing (null). */
suspend fun JmapClient.setMailboxShare(mailboxId: String, principalId: String, access: Access?) =
    setShare(ShareKind.MAILBOX, mailboxId, principalId, access)

/** Share a folder or calendar with someone (`access`), or stop (null). */
suspend fun JmapClient.setShare(kind: ShareKind, id: String, principalId: String, access: Access?) {
    val rights: JsonElement = access?.rights(kind) ?: JsonNull
    val r = JRaw.call(
        this, SHARING_USING, "${kind.objectName}/set",
        jsonOf("accountId" to JRaw.account(this), "update" to mapOf(id to mapOf("shareWith/$principalId" to rights))),
    )
    r.o("notUpdated")?.values?.firstOrNull()?.obj()?.let { e ->
        throw JRaw.refused(e.s("type"), e.s("description") ?: e.s("type") ?: "refused")
    }
}
