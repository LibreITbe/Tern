package dev.tern.core.jmap

import dev.tern.core.model.Address
import kotlinx.serialization.json.*

/** Port of tern_jmap `compose.rs`: saving drafts and sending (with undo / send later holds). */

class OutgoingPart(
    val mimeType: String,
    val name: String? = null,
    /** Content-ID without `<>` (inline images). */
    val cid: String? = null,
    /** An existing blob, or bytes to upload. */
    val blobId: String? = null,
    val bytes: ByteArray? = null,
)

class OutgoingMessage(
    val from: Address,
    val to: List<Address>,
    val cc: List<Address> = emptyList(),
    val bcc: List<Address> = emptyList(),
    val replyTo: List<Address> = emptyList(),
    val subject: String,
    val html: String,
    val text: String,
    val inReplyTo: List<String> = emptyList(),
    val references: List<String> = emptyList(),
    val inline: List<OutgoingPart> = emptyList(),
    val attachments: List<OutgoingPart> = emptyList(),
    val requestReceipt: Boolean = false,
    val followUpAt: Long? = null,
    /** Extra raw headers for sent mail only (Autocrypt), never on drafts. */
    val sendHeaders: List<Pair<String, String>> = emptyList(),
)

sealed class Hold {
    data object Now : Hold()
    /** Undo send: held this many seconds. */
    data class For(val seconds: Long) : Hold()
    /** Send later. */
    data class Until(val unix: Long) : Hold()
}

data class Submitted(val emailId: String, val threadId: String, val submissionId: String)

private fun addr(a: Address) = jsonOf("name" to a.name, "email" to a.email)

/** Finds the mailbox with [role], creating it when missing. */
suspend fun JmapClient.roleMailbox(role: String, name: String, accountId: String = this.accountId): String {
    val (boxes, _) = mailboxes(accountId)
    boxes.firstOrNull { it.role == role }?.let { return it.id }
    return createRoleMailbox(role, name, accountId)
}

private suspend fun JmapClient.blobOf(p: OutgoingPart, accountId: String): String =
    p.blobId ?: upload(p.bytes ?: ByteArray(0), p.mimeType, accountId).blobId

/** multipart/mixed[ related[ alternative[text, html], images ], attachments ], outer layers only when needed. */
private suspend fun JmapClient.bodyStructure(m: OutgoingMessage, accountId: String): JsonObject {
    var body = jsonOf("type" to "multipart/alternative", "subParts" to listOf(
        jsonOf("partId" to "text", "type" to "text/plain"),
        jsonOf("partId" to "html", "type" to "text/html"),
    ))
    if (m.inline.isNotEmpty()) {
        val parts = mutableListOf<JsonObject>(body)
        for (p in m.inline) {
            val o = mutableMapOf<String, Any?>("blobId" to blobOf(p, accountId), "type" to p.mimeType, "disposition" to "inline")
            p.cid?.let { o["cid"] = it }
            parts += toJson(o).jsonObject
        }
        body = jsonOf("type" to "multipart/related", "subParts" to parts)
    }
    if (m.attachments.isNotEmpty()) {
        val parts = mutableListOf<JsonObject>(body)
        for (p in m.attachments) {
            val o = mutableMapOf<String, Any?>("blobId" to blobOf(p, accountId), "type" to p.mimeType, "disposition" to "attachment")
            p.name?.let { o["name"] = it }
            parts += toJson(o).jsonObject
        }
        body = jsonOf("type" to "multipart/mixed", "subParts" to parts)
    }
    return body
}

private fun emailCreate(m: OutgoingMessage, body: JsonObject, drafts: String, extraHeaders: Boolean): JsonObject {
    val o = mutableMapOf<String, Any?>(
        "mailboxIds" to mapOf(drafts to true),
        "keywords" to mapOf("\$draft" to true, "\$seen" to true),
        "from" to listOf(addr(m.from)),
        "subject" to m.subject,
        "bodyStructure" to body,
        "bodyValues" to mapOf("text" to mapOf("value" to m.text), "html" to mapOf("value" to m.html)),
    )
    if (m.to.isNotEmpty()) o["to"] = m.to.map(::addr)
    if (m.cc.isNotEmpty()) o["cc"] = m.cc.map(::addr)
    if (m.bcc.isNotEmpty()) o["bcc"] = m.bcc.map(::addr)
    if (m.replyTo.isNotEmpty()) o["replyTo"] = m.replyTo.map(::addr)
    if (m.inReplyTo.isNotEmpty()) o["inReplyTo"] = m.inReplyTo
    if (m.references.isNotEmpty()) o["references"] = m.references
    if (m.requestReceipt) o["header:Disposition-Notification-To:asAddresses"] = listOf(addr(m.from))
    // Raw header values are written after "Name: " as given (no leading space).
    if (extraHeaders) for ((name, value) in m.sendHeaders) o["header:$name:asRaw"] = value
    return toJson(o).jsonObject
}

private fun created(set: JsonObject, id: String, what: String): JsonObject {
    set.o("created")?.o(id)?.let { return it }
    val err = set.o("notCreated")?.o(id)
    throw JmapException.Rejected(err?.s("type") ?: "notCreated", err?.s("description") ?: what)
}

/** Stores the message in Drafts, replacing [replace]. Returns the new email id. */
suspend fun JmapClient.saveDraft(m: OutgoingMessage, replace: String?, accountId: String = this.accountId): String {
    val drafts = roleMailbox("drafts", "Drafts", accountId)
    val body = bodyStructure(m, accountId)
    val args = mutableMapOf<String, Any?>("accountId" to accountId, "create" to mapOf("draft" to emailCreate(m, body, drafts, false)))
    replace?.let { args["destroy"] = listOf(it) }
    val set = call("Email/set", toJson(args).jsonObject, MAIL_USING)
    return created(set, "draft", "the draft couldn't be saved").s("id") ?: throw JmapException.Protocol("created draft has no id")
}

/** Creates and submits in one request; on success the server moves it to Sent (Scheduled when held). */
suspend fun JmapClient.send(m: OutgoingMessage, identityId: String, replace: String?, hold: Hold, accountId: String = this.accountId): Submitted {
    val drafts = roleMailbox("drafts", "Drafts", accountId)
    val sent = if (hold is Hold.Until) roleMailbox("scheduled", "Scheduled", accountId) else roleMailbox("sent", "Sent", accountId)
    val body = bodyStructure(m, accountId)
    lateinit var es: Call; lateinit var sub: Call
    val r = request(SUBMIT_USING) {
        val args = mutableMapOf<String, Any?>("accountId" to accountId, "create" to mapOf("msg" to emailCreate(m, body, drafts, true)))
        replace?.let { args["destroy"] = listOf(it) }
        es = call("Email/set", toJson(args).jsonObject)
        val create = mutableMapOf<String, Any?>("identityId" to identityId, "emailId" to "#msg")
        if (hold !is Hold.Now) {
            // A held submission needs an explicit envelope to carry the parameter.
            val (name, value) = when (hold) {
                is Hold.For -> "HOLDFOR" to hold.seconds.toString()
                is Hold.Until -> "HOLDUNTIL" to utcDate(hold.unix)
                Hold.Now -> error("unreachable")
            }
            val rcpt = (m.to + m.cc + m.bcc).map { it.email.trim().lowercase() }.distinct()
            create["envelope"] = mapOf(
                "mailFrom" to mapOf("email" to m.from.email, "parameters" to mapOf(name to value)),
                "rcptTo" to rcpt.map { mapOf("email" to it) },
            )
        }
        // One update per created submission (a second one would replace it).
        val update = mutableMapOf<String, Any?>("mailboxIds/$drafts" to null, "mailboxIds/$sent" to true, "keywords/\$draft" to null)
        m.followUpAt?.let { update["keywords/${dev.tern.core.mail.followUpKeyword(it)}"] = true }
        sub = call("EmailSubmission/set", toJson(mapOf(
            "accountId" to accountId,
            "create" to mapOf("send" to create),
            "onSuccessUpdateEmail" to mapOf("#send" to update),
        )).jsonObject)
    }
    val msg = created(r[es], "msg", "the message couldn't be created")
    val s = created(r[sub], "send", "the message couldn't be sent")
    return Submitted(msg.s("id") ?: "", msg.s("threadId") ?: "", s.s("id") ?: "")
}

/** Undo send: cancels a held submission (never delivered). */
suspend fun JmapClient.cancelSubmission(submissionId: String, accountId: String = this.accountId) {
    val set = call("EmailSubmission/set", jsonOf("accountId" to accountId, "update" to mapOf(submissionId to mapOf("undoStatus" to "canceled"))), SUBMIT_USING)
    set.o("notUpdated")?.o(submissionId)?.let { throw JmapException.Rejected(it.s("type") ?: "notUpdated", it.s("description") ?: "it was already sent") }
}
