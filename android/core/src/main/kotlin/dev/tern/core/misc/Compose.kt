package dev.tern.core.misc

import dev.tern.core.model.Address
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::compose`: writing mail: drafts and address parsing.
 * The sending identity (`tern_core::Identity`) is `dev.tern.core.model.Identity`.
 */

/** A file attached to a draft. Its bytes live in the local store until they are uploaded;
 *  attachments forwarded from an existing email only have a `blobId`. */
@Serializable
data class DraftAttachment(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val blobId: String? = null,
)

/** A message being written. Saved locally on every change; synced to the server's Drafts
 *  mailbox when online. */
@Serializable
data class Draft(
    val id: String,
    val identityId: String? = null,
    val to: List<Address>,
    val cc: List<Address>,
    val bcc: List<Address>,
    val subject: String,
    /** Sanitized HTML; inline images as `data:` URLs. */
    val html: String,
    /** Message-IDs (without `<>`) for replies. */
    val inReplyTo: List<String>,
    val references: List<String>,
    val attachments: List<DraftAttachment>,
    /** The draft's copy on the server, replaced on every sync. */
    val serverEmailId: String? = null,
    val updatedAt: Long,
    /** Ask the recipients for a read receipt (Disposition-Notification-To). */
    val requestReceipt: Boolean = false,
    /** Remind me if nobody replies by then (unix seconds): the sent message gets
     *  `$followup-<time>` and comes back to the Inbox if still unanswered. */
    val followUpAt: Long? = null,
    /** Sign with the sender's OpenPGP key (PGP/MIME). */
    val pgpSign: Boolean = false,
    /** Encrypt to every recipient and the sender (PGP/MIME). Such a draft stays on this
     *  device: it is never stored on the server in plain text. */
    val pgpEncrypt: Boolean = false,
    /** Sign / encrypt with S/MIME (the sender's certificate) instead of OpenPGP. */
    val smime: Boolean = false,
    /** Mail merge: every To recipient gets their own copy, with `{first name}` etc. filled
     *  in (Cc/Bcc aren't used then). */
    val merge: Boolean = false,
)

/** A reusable message body ("quick reply"), stored on the server as an email in the
 *  "Templates" folder: subject = name, HTML body. */
@Serializable
data class Template(
    /** The template's email id on the server. */
    val id: String,
    val name: String,
    /** The body as stored (sanitized again before it reaches the composer). */
    val html: String,
)

/** What a reply or forward starts from. */
@Serializable
enum class ComposeKind {
    @SerialName("reply") REPLY,
    @SerialName("replyAll") REPLY_ALL,
    @SerialName("forward") FORWARD,
}

/** Prefilled fields for a reply/forward; the UI adds the attribution line. */
@Serializable
data class ComposeContext(
    val to: List<Address>,
    val cc: List<Address>,
    val subject: String,
    /** Sanitized HTML of the original message, ready to put in a blockquote. */
    val quotedHtml: String,
    val originalFrom: List<Address>,
    val originalTo: List<Address>,
    val originalDate: Long,
    val originalSubject: String,
    val inReplyTo: List<String>,
    val references: List<String>,
    /** Forward: the original's attachments, by blob id. */
    val attachments: List<DraftAttachment>,
)

class AddressError(val input: String) : Exception("not a valid email address: $input")

/** Parse a recipient field like `Alice <a@x.org>, "Doe, John" <j@d.org>, b@y.org`. */
fun parseAddresses(input: String): Result<List<Address>> {
    val out = ArrayList<Address>()
    for (raw in splitOutsideQuotes(input)) {
        val item = raw.trim()
        if (item.isEmpty()) continue
        val lt = item.lastIndexOf('<')
        val name: String?
        val email: String
        if (lt >= 0 && item.endsWith('>')) {
            val n = item.substring(0, lt).trim().trim('"').trim()
            name = n.ifEmpty { null }
            // The last character is `>`, so `<` comes before it.
            email = item.substring(lt + 1, item.length - 1).trim()
        } else {
            name = null
            email = item
        }
        if (!isValidEmail(email)) return Result.failure(AddressError(item))
        out.add(Address(name = name, email = email))
    }
    return Result.success(out)
}

internal fun splitOutsideQuotes(input: String): List<String> {
    val parts = ArrayList<String>()
    var start = 0
    var quoted = false
    var angle = false
    for ((i, c) in input.withIndex()) {
        when {
            c == '"' -> quoted = !quoted
            c == '<' && !quoted -> angle = true
            c == '>' && !quoted -> angle = false
            (c == ',' || c == ';') && !quoted && !angle -> {
                parts.add(input.substring(start, i))
                start = i + 1
            }
        }
    }
    parts.add(input.substring(start))
    return parts
}

/** Pragmatic check: one `@`, non-empty local part, a dotted domain, no spaces or brackets. */
fun isValidEmail(email: String): Boolean {
    val at = email.indexOf('@')
    if (at < 0) return false
    val local = email.substring(0, at)
    val domain = email.substring(at + 1)
    return local.isNotEmpty() &&
        domain.isNotEmpty() &&
        !domain.contains('@') &&
        domain.contains('.') &&
        !domain.startsWith('.') &&
        !domain.endsWith('.') &&
        email.none { it.isWhitespace() || it in "<>,;\"()" }
}

/** `Re: ` / `Fwd: ` prefix unless already present (case-insensitive). */
fun prefixedSubject(prefix: String, subject: String): String {
    val trimmed = subject.trim()
    val lower = trimmed.lowercase()
    val p = prefix.lowercase()
    return if (lower.startsWith("$p:") || (p == "fwd" && lower.startsWith("fw:"))) {
        trimmed
    } else {
        "$prefix: $trimmed"
    }
}
