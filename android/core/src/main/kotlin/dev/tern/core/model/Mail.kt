package dev.tern.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Port of `tern_core::mail`: mail domain types. */

@Serializable
data class MailboxRights(
    val maySetSeen: Boolean = true,
    val mayCreateChild: Boolean = true,
    val mayRename: Boolean = true,
    val mayDelete: Boolean = true,
)

@Serializable
data class Mailbox(
    val id: String,
    val name: String,
    val parentId: String? = null,
    /** JMAP role in lower case (`inbox`, `sent`, `trash`, ...). */
    val role: String? = null,
    val sortOrder: Int = 0,
    val totalEmails: Int = 0,
    val unreadEmails: Int = 0,
    val totalThreads: Int = 0,
    val unreadThreads: Int = 0,
    val rights: MailboxRights? = null,
)

/** A folder name as typed, trimmed and checked (`/` is refused: IMAP shows it as a separator). */
fun checkMailboxName(name: String): Result<String> {
    val n = name.trim()
    if (n.isEmpty()) return Result.failure(IllegalArgumentException("give it a name"))
    n.firstOrNull { it == '/' || it.isISOControl() }?.let {
        return Result.failure(IllegalArgumentException("names can't contain this character: $it"))
    }
    if (n.codePointCount(0, n.length) > 255) return Result.failure(IllegalArgumentException("that name is too long"))
    return Result.success(n)
}

@Serializable
data class Address(val name: String? = null, val email: String) {
    /** Name if any, else the address. */
    val display: String get() = name?.takeIf { it.isNotBlank() } ?: email
}

@Serializable
enum class MailCategory {
    @SerialName("people") PEOPLE,
    @SerialName("newsletters") NEWSLETTERS,
    @SerialName("notifications") NOTIFICATIONS;

    val key: String get() = name.lowercase()

    companion object {
        fun of(s: String?): MailCategory = entries.firstOrNull { it.key == s } ?: PEOPLE
    }
}

/** How a list says to leave it (`List-Unsubscribe` + `List-Unsubscribe-Post`). */
@Serializable
data class Unsubscribe(
    val urls: List<String> = emptyList(),
    val oneClick: Boolean = false,
)

/** One message-list row: the newest email of a thread in the mailbox. */
@Serializable
data class EmailSummary(
    val id: String,
    val threadId: String,
    val mailboxIds: List<String> = emptyList(),
    val from: List<Address> = emptyList(),
    val to: List<Address> = emptyList(),
    val subject: String = "",
    val preview: String = "",
    /** Unix seconds. */
    val receivedAt: Long = 0,
    val seen: Boolean = false,
    val flagged: Boolean = false,
    val answered: Boolean = false,
    val hasAttachment: Boolean = false,
    /** Emails in the whole thread (all mailboxes). */
    val threadSize: Int = 1,
    val followUp: Boolean = false,
    val followUpAt: Long? = null,
    val category: MailCategory = MailCategory.PEOPLE,
    val unsubscribe: Unsubscribe? = null,
    /** Cached keywords (labels, `$replylater`, `$muted`, `$assigned:…`), lower case, sorted. */
    val labels: List<String> = emptyList(),
    /** A one-time code in the subject or preview. */
    val code: String? = null,
    /** Keywords as the server has them (kept for patches and local filters). */
    val keywords: List<String> = emptyList(),
    /**
     * The From domain when the server's DMARC check passed for it (`SenderCheck.brandDomain`):
     * only then may a brand logo show. Known once the body is cached (`Store.putBody`).
     */
    val brand: String? = null,
)

/** List headers fetched with every row (absent = null). */
@Serializable
data class ListHeaders(
    val listUnsubscribe: List<String> = emptyList(),
    val listUnsubscribePost: String? = null,
    val listId: String? = null,
    val precedence: String? = null,
    val autoSubmitted: String? = null,
    val xAutoResponseSuppress: String? = null,
    val feedbackId: String? = null,
)

@Serializable
data class Attachment(
    val blobId: String,
    val name: String? = null,
    val mimeType: String = "application/octet-stream",
    val size: Long = 0,
    /** Content-ID without `<>` (inline images referenced as `cid:`). */
    val cid: String? = null,
    val disposition: String? = null,
)

@Serializable
sealed class BodyPart {
    @Serializable @SerialName("html") data class Html(val html: String) : BodyPart()
    @Serializable @SerialName("text") data class Text(val text: String) : BodyPart()
    @Serializable @SerialName("image") data class Image(val blobId: String, val mimeType: String, val size: Long) : BodyPart()
}

/** An email with everything the reader needs, before sanitizing (cached as JSON). */
@Serializable
data class FullEmail(
    val id: String,
    val threadId: String,
    val mailboxIds: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val messageId: List<String> = emptyList(),
    val references: List<String> = emptyList(),
    val inReplyTo: List<String> = emptyList(),
    val from: List<Address> = emptyList(),
    val to: List<Address> = emptyList(),
    val cc: List<Address> = emptyList(),
    val bcc: List<Address> = emptyList(),
    val replyTo: List<Address> = emptyList(),
    val subject: String = "",
    val preview: String = "",
    val receivedAt: Long = 0,
    val sentAt: Long? = null,
    /** The Date header's UTC offset in minutes (their time zone). */
    val sentOffsetMinutes: Int? = null,
    val body: List<BodyPart> = emptyList(),
    /** Every non-body part, including inline ones. */
    val attachments: List<Attachment> = emptyList(),
    val truncated: Boolean = false,
    /** Every `Authentication-Results` header, topmost first. */
    val authResults: List<String> = emptyList(),
    val spamStatus: String? = null,
    val spamScore: String? = null,
    val spamResult: String? = null,
    val receiptTo: List<Address> = emptyList(),
    /** The whole message's blob (raw RFC 5322). */
    val blobId: String? = null,
    val autocrypt: String? = null,
    val listHeaders: ListHeaders = ListHeaders(),
    val size: Long = 0,
) {
    fun has(keyword: String) = keywords.any { it.equals(keyword, ignoreCase = true) }
    val seen get() = has("\$seen")
    val flagged get() = has("\$flagged")
    val mdnSent get() = has("\$mdnsent")
    val isReceipt get() = attachments.any { it.mimeType == "message/disposition-notification" }
}

@Serializable
data class Identity(
    val id: String,
    val name: String = "",
    val email: String,
    val replyTo: List<Address> = emptyList(),
    val bcc: List<Address> = emptyList(),
    val textSignature: String = "",
    val htmlSignature: String = "",
    val mayDelete: Boolean = true,
)
