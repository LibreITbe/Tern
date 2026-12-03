package dev.tern.core.mail

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::bounce`. Bounces (RFC 3464 delivery status notifications): which
 * recipients the server couldn't reach, why (a reason code the UI words), and which
 * message it was. Stalwart (verified, v1.2) sends `multipart/report` with a text part
 * ("<addr> (failed to lookup 'x': no MX record found.)"), a `message/delivery-status`
 * part (Final-Recipient, Action, Status; no Diagnostic-Code for DNS failures) and the
 * original as `message/rfc822`.
 */

/** Why a recipient wasn't reached. */
@Serializable
enum class BounceReason {
    /** The address doesn't exist there. */
    @SerialName("noSuchUser") NO_SUCH_USER,

    /** The domain has no mail server (doesn't exist, or a typo). */
    @SerialName("noSuchDomain") NO_SUCH_DOMAIN,

    /** Their mailbox is full. */
    @SerialName("mailboxFull") MAILBOX_FULL,

    /** The message is too big for them. */
    @SerialName("tooBig") TOO_BIG,

    /** Refused: spam filter or policy. */
    @SerialName("refused") REFUSED,

    /** Not delivered yet; the server keeps trying. */
    @SerialName("delayed") DELAYED,

    @SerialName("other") OTHER,
}

@Serializable
data class BouncedRecipient(
    val address: String,
    val reason: BounceReason,
    /** The server's own words (diagnostic or the report's line), ≤ 300 chars. */
    val detail: String,
    /** The address with a likely typo fixed ([fixAddress]). */
    val suggestion: String? = null,
)

@Serializable
data class Bounce(
    val recipients: List<BouncedRecipient> = emptyList(),
    /** The returned message's Message-ID (without <>) and subject. */
    val originalMessageId: String? = null,
    val originalSubject: String? = null,
    /** The original in this account, when the server found it. */
    val originalEmailId: String? = null,
    val originalThreadId: String? = null,
)

/** Rust `str::lines`: split on `\n`, dropping a `\r` before it. */
private fun rustLines(s: String): List<String> = s.split('\n').map { it.removeSuffix("\r") }

private fun field(block: String, name: String): String? =
    rustLines(block).firstNotNullOfOrNull { l ->
        val colon = l.indexOf(':')
        if (colon >= 0 && l.substring(0, colon).trim().eqIgnoreAsciiCase(name)) l.substring(colon + 1).trim() else null
    }

/** "rfc822;bob@x" → "bob@x". */
private fun addressOf(v: String): String {
    val semi = v.indexOf(';')
    val a = if (semi >= 0) v.substring(semi + 1) else v
    return a.trim().trim('<', '>').lowercase()
}

/** The reason from the status code first, then the words. */
fun bounceReason(action: String, status: String, words: String): BounceReason {
    val w = words.lowercase()
    fun has(xs: List<String>) = xs.any { w.contains(it) }
    if (action.eqIgnoreAsciiCase("delayed")) return BounceReason.DELAYED
    when (status.trim()) {
        "5.1.1", "5.1.0", "5.1.6" -> return BounceReason.NO_SUCH_USER
        "5.1.2", "5.4.4", "5.1.10" -> return BounceReason.NO_SUCH_DOMAIN
        "5.2.2", "4.2.2" -> return BounceReason.MAILBOX_FULL
        "5.3.4", "5.2.3" -> return BounceReason.TOO_BIG
    }
    return when {
        has(
            listOf(
                "no mx",
                "nxdomain",
                "domain not found",
                "host not found",
                "failed to lookup",
                "name or service not known",
                "no such domain",
            ),
        ) -> BounceReason.NO_SUCH_DOMAIN
        has(
            listOf(
                "user unknown",
                "unknown user",
                "no such user",
                "does not exist",
                "doesn't exist",
                "mailbox not found",
                "mailbox unavailable",
                "invalid recipient",
                "recipient address rejected",
                "address rejected",
                "no mailbox",
                "not found",
            ),
        ) -> BounceReason.NO_SUCH_USER
        has(listOf("quota", "mailbox full", "mailbox is full", "insufficient storage")) -> BounceReason.MAILBOX_FULL
        has(listOf("too large", "too big", "size limit", "exceeds")) -> BounceReason.TOO_BIG
        status.startsWith("5.7") ||
            has(listOf("spam", "blocked", "blacklist", "blocklist", "policy", "denied", "rejected")) -> BounceReason.REFUSED
        else -> BounceReason.OTHER
    }
}

/**
 * The recipients of a `message/delivery-status` part. `text` is the report's
 * human-readable part: its line naming an address explains it when the status part has
 * no Diagnostic-Code.
 */
fun parseBounce(deliveryStatus: String, text: String): List<BouncedRecipient> {
    // Continuation lines belong to the field above.
    val status = deliveryStatus.replace("\r\n", "\n").replace("\n ", " ").replace("\n\t", " ")
    val plain = text.replace("=\r\n", "").replace("=\n", "")
    val out = ArrayList<BouncedRecipient>()
    // The first block is about the message; each next one is a recipient.
    for (block in status.split("\n\n").drop(1)) {
        val rcpt = field(block, "Final-Recipient") ?: field(block, "Original-Recipient") ?: continue
        val address = addressOf(rcpt)
        val action = field(block, "Action") ?: "failed"
        if (action.eqIgnoreAsciiCase("delivered") || action.eqIgnoreAsciiCase("relayed") ||
            action.eqIgnoreAsciiCase("expanded")
        ) {
            continue
        }
        val code = (field(block, "Status") ?: "").splitWhitespace().firstOrNull() ?: ""
        val diagnostic = field(block, "Diagnostic-Code")?.let { d ->
            val semi = d.indexOf(';')
            (if (semi >= 0) d.substring(semi + 1) else d).trim()
        }
        // "<bob@x> (failed to lookup 'x': no MX record found.)"
        val line = plain.split("\n\n")
            .map { it.splitWhitespace().joinToString(" ") }
            .firstOrNull { it.lowercase().contains(address) }
        val detail = (diagnostic ?: line ?: "").takeChars(300)
        val words = "${diagnostic ?: ""} ${line ?: ""}"
        if (out.any { it.address == address }) continue
        out.add(
            BouncedRecipient(
                address = address,
                reason = bounceReason(action, code, words),
                detail = detail,
                suggestion = fixAddress(address),
            ),
        )
    }
    return out
}

/**
 * Message-ID (without <>) and Subject of the returned message (its headers, from
 * `message/rfc822` or `text/rfc822-headers`).
 */
fun returnedHeaders(raw: String): Pair<String?, String?> {
    val head = raw.replace("\r\n", "\n").split("\n\n").first().replace("\n ", " ").replace("\n\t", " ")
    val id = field(head, "Message-ID")
        ?.let { it.splitWhitespace().joinToString("").trim('<', '>') }
        ?.takeIf { it.isNotEmpty() }
    val subject = field(head, "Subject")?.takeIf { it.isNotEmpty() }
    return id to subject
}
