package dev.tern.core.jmap

import kotlinx.serialization.Serializable

/**
 * Port of `tern_jmap::mdn`: read receipts (JMAP MDN, RFC 9007).
 *
 * Stalwart (verified): `MDN/send` builds and sends the report (it requires
 * `onSuccessUpdateEmail` setting `$mdnsent`); `MDN/parse` needs the blob of the
 * whole report message (not of its message/disposition-notification part).
 */

private val MDN_USING = listOf(Cap.MAIL, Cap.MDN)

/** A read receipt someone sent back. */
@Serializable
data class Receipt(
    /** Who read it (the receipt's Final-Recipient address). */
    val reader: String,
    /** "displayed", "deleted", … */
    val kind: String,
    /** Message-ID (without `<>`) of the message it is about. */
    val originalMessageId: String?,
    val subject: String?,
)

fun JmapClient.supportsMdn(): Boolean = session?.capabilities?.containsKey(Cap.MDN) == true

/** Send a "displayed" receipt for `emailId` and mark it `$mdnsent`. */
suspend fun JmapClient.sendReceipt(emailId: String, identityId: String, subject: String) {
    val r = JRaw.call(
        this, MDN_USING, "MDN/send",
        jsonOf(
            "accountId" to JRaw.account(this),
            "identityId" to identityId,
            "send" to mapOf(
                "r" to mapOf(
                    "forEmailId" to emailId,
                    "subject" to "Read: $subject",
                    "textBody" to "Your message was displayed. This doesn't guarantee that it was read or understood.",
                    "includeOriginalMessage" to false,
                    "disposition" to mapOf(
                        "actionMode" to "manual-action",
                        "sendingMode" to "mdn-sent-manually",
                        "type" to "displayed",
                    ),
                ),
            ),
            "onSuccessUpdateEmail" to mapOf("#r" to mapOf("keywords/\$mdnsent" to true)),
        ),
    )
    r.o("notSent")?.values?.firstOrNull()?.obj()?.let { e ->
        throw JRaw.refused(e.s("type"), e.s("description") ?: e.s("type") ?: "refused")
    }
}

/** Don't send a receipt, and don't ask again (`$mdnsent`, as RFC 3503 says). */
suspend fun JmapClient.declineReceipt(emailId: String) {
    JRaw.call(
        this, MDN_USING, "Email/set",
        jsonOf("accountId" to JRaw.account(this), "update" to mapOf(emailId to mapOf("keywords/\$mdnsent" to true))),
    )
}

/** Read a receipt from the report message's blob. */
suspend fun JmapClient.parseReceipt(blobId: String): Receipt? {
    val r = JRaw.call(this, MDN_USING, "MDN/parse", jsonOf("accountId" to JRaw.account(this), "blobIds" to listOf(blobId)))
    val p = r.o("parsed")?.o(blobId) ?: return null
    // "rfc822; alice@example.com"
    val reader = p.s("finalRecipient")?.let { it.substringAfterLast(';').trim() } ?: ""
    return Receipt(
        reader = reader,
        kind = p.o("disposition")?.s("type") ?: "displayed",
        originalMessageId = p.s("originalMessageId")?.trim()?.trimStart('<')?.trimEnd('>'),
        subject = p.s("subject"),
    )
}
