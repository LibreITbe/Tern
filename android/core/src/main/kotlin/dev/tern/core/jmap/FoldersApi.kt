package dev.tern.core.jmap

import kotlinx.serialization.json.JsonObject

/**
 * Port of `tern_jmap::folders`: mail folder management (`Mailbox/set`) and "mark
 * all as read". Online only: the sync engine refreshes the cache afterwards.
 * Stalwart (verified): a folder with mail needs `onDestroyRemoveEmails`, a parent
 * before its children gives `mailboxHasChild`, same-name siblings are refused.
 */

/** Emails per `Email/set` (below Stalwart's maxObjectsInSet). */
private const val SET_PAGE = 500

/** Upper bound for "mark all as read" rounds (SET_PAGE emails each). */
private const val MAX_ROUNDS = 200

/** Why a Mailbox change failed. */
internal fun folderSetError(e: JsonObject): JmapException.Rejected {
    val kind = e.s("type") ?: "error"
    val description = when (kind) {
        "mailboxHasEmail" -> "the folder isn't empty"
        "mailboxHasChild" -> "the folder has subfolders"
        "forbidden" -> "you aren't allowed to change this folder"
        "alreadyExists" -> "a folder with that name already exists here"
        else -> "could not change the folder: $kind" + (e.s("description")?.let { ": $it" } ?: "")
    }
    return JmapException.Rejected(kind, description)
}

private suspend fun JmapClient.mailboxSet(args: Map<String, Any?>): JsonObject {
    val r = JRaw.call(this, listOf(Cap.MAIL), "Mailbox/set", toJson(mapOf("accountId" to JRaw.account(this)) + args) as JsonObject)
    JRaw.firstSetError(r)?.let { throw folderSetError(it) }
    return r
}

/** New mail folder (`parent`: null = top level); returns its id. */
suspend fun JmapClient.createMailbox(parent: String?, name: String): String {
    val r = mailboxSet(mapOf("create" to mapOf("n" to mapOf("name" to name, "parentId" to parent))))
    return r.o("created")?.o("n")?.s("id") ?: throw JmapException.Protocol("created mailbox has no id")
}

suspend fun JmapClient.renameMailbox(id: String, name: String) {
    mailboxSet(mapOf("update" to mapOf(id to mapOf("name" to name))))
}

/**
 * Delete folders, in the order given (children before their parents).
 * `removeEmails`: also delete mail that is only in these folders.
 */
suspend fun JmapClient.destroyMailboxes(ids: List<String>, removeEmails: Boolean) {
    mailboxSet(mapOf("destroy" to ids, "onDestroyRemoveEmails" to removeEmails))
}

/**
 * Mark every unread email in a folder as read on the server (including mail that
 * isn't cached). Returns how many were changed.
 */
suspend fun JmapClient.markMailboxRead(mailboxId: String): Int {
    val account = JRaw.account(this)
    var done = 0
    repeat(MAX_ROUNDS) {
        val q = JRaw.call(
            this, listOf(Cap.MAIL), "Email/query",
            jsonOf(
                "accountId" to account,
                "filter" to mapOf("inMailbox" to mailboxId, "notKeyword" to "\$seen"),
                "limit" to SET_PAGE,
            ),
        )
        val ids = JRaw.strings(q["ids"])
        if (ids.isEmpty()) return done
        val update = ids.associateWith { mapOf("keywords/\$seen" to true) }
        val r = JRaw.call(this, listOf(Cap.MAIL), "Email/set", jsonOf("accountId" to account, "update" to update))
        val updated = r.o("updated")?.size ?: 0
        done += updated
        if (updated == 0) {
            // Every one refused (e.g. no right to change "seen"): stop instead of
            // asking for the same emails again.
            r.o("notUpdated")?.values?.firstOrNull()?.obj()?.let { e ->
                throw JRaw.refused(
                    e.s("type"),
                    "could not mark the mail as read: ${e.s("description") ?: e.s("type") ?: "refused"}",
                )
            }
            return done
        }
    }
    return done
}
