package dev.tern.core.jmap

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Port of tern_jmap `pgp.rs` `send_raw`: sending a message Tern built itself (PGP/MIME,
 * S/MIME), which the server can't build from a body structure.
 *
 * Upload as `message/rfc822`, `Email/import` into Drafts (`$draft`, `$seen`), then
 * `EmailSubmission/set` with an explicit envelope (the message has no Bcc header, so the
 * envelope names every recipient) and `onSuccessUpdateEmail` moving it to Sent (Scheduled
 * when held until a time), in one request. Stalwart (verified on the desktop) delivers the
 * imported body byte for byte, also when held.
 */
suspend fun JmapClient.sendRaw(
    raw: ByteArray,
    from: String,
    rcpt: List<String>,
    identityId: String,
    replace: String?,
    hold: Hold,
    followUpAt: Long? = null,
    accountId: String = this.accountId,
): Submitted {
    if (rcpt.isEmpty()) throw JmapException.Rejected("invalidArguments", "add at least one recipient")
    val drafts = roleMailbox("drafts", "Drafts", accountId)
    val sent = if (hold is Hold.Until) roleMailbox("scheduled", "Scheduled", accountId) else roleMailbox("sent", "Sent", accountId)
    val blob = upload(raw, "message/rfc822", accountId).blobId
    val parameters: Map<String, String>? = when (hold) {
        Hold.Now -> null
        is Hold.For -> mapOf("HOLDFOR" to hold.seconds.toString())
        is Hold.Until -> mapOf("HOLDUNTIL" to utcDate(hold.unix))
    }
    val update = mutableMapOf<String, Any?>("mailboxIds/$drafts" to null, "mailboxIds/$sent" to true, "keywords/\$draft" to null)
    followUpAt?.let { update["keywords/${dev.tern.core.mail.followUpKeyword(it)}"] = true }
    lateinit var imp: Call
    lateinit var sub: Call
    val r = request(SUBMIT_USING) {
        imp = call("Email/import", toJson(mapOf(
            "accountId" to accountId,
            "emails" to mapOf("msg" to mapOf(
                "blobId" to blob,
                "mailboxIds" to mapOf(drafts to true),
                "keywords" to mapOf("\$draft" to true, "\$seen" to true),
            )),
        )).jsonObject)
        sub = call("EmailSubmission/set", toJson(mapOf(
            "accountId" to accountId,
            "create" to mapOf("send" to mapOf(
                "identityId" to identityId,
                "emailId" to "#msg",
                "envelope" to mapOf(
                    "mailFrom" to mapOf("email" to from, "parameters" to parameters),
                    "rcptTo" to rcpt.map { mapOf("email" to it) },
                ),
            )),
            "onSuccessUpdateEmail" to mapOf("#send" to update),
        )).jsonObject)
        if (replace != null) call("Email/set", jsonOf("accountId" to accountId, "destroy" to listOf(replace)))
    }
    val imported: JsonObject = r[imp].o("created")?.o("msg") ?: run {
        val e = r[imp].o("notCreated")?.o("msg")
        throw JmapException.Rejected(e?.s("type") ?: "notCreated", e?.s("description") ?: "the message couldn't be stored")
    }
    val submission = r[sub].o("created")?.o("send") ?: run {
        val e = r[sub].o("notCreated")?.o("send")
        throw JmapException.Rejected(e?.s("type") ?: "notCreated", e?.s("description") ?: "the message couldn't be sent")
    }
    return Submitted(imported.s("id") ?: "", imported.s("threadId") ?: "", submission.s("id") ?: "")
}
