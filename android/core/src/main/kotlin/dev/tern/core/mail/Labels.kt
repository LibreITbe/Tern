package dev.tern.core.mail

import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::labels`. Labels (tags): JMAP keywords shown as coloured labels.
 *
 * Stored on the server as keywords on the email, so every device and other clients see
 * them. Compatible with Thunderbird: its five default tags are `$label1`…`$label5`, and
 * its own tags are keywords without a `$` (the tag name, lower-cased). Keywords starting
 * with `$` are system or client keywords (`$seen`, `$followup-…`, Stalwart's
 * `$hasnoattachment`, Apple's `$MailFlagBit0`) and never labels, except `$label1`…`$label5`.
 */

/** A label's name and colour (synced preferences); the keyword is what the server stores. */
@Serializable
data class LabelDef(
    val keyword: String,
    val name: String,
    /** `#rrggbb`. */
    val color: String,
)

/** Thunderbird's default tags. */
fun defaultLabels(): List<LabelDef> = listOf(
    LabelDef("\$label1", "Important", "#e5484d"),
    LabelDef("\$label2", "Work", "#f59e0b"),
    LabelDef("\$label3", "Personal", "#16a34a"),
    LabelDef("\$label4", "To Do", "#2563eb"),
    LabelDef("\$label5", "Later", "#9333ea"),
)

/** Whether a keyword on an email is a label. */
fun isLabelKeyword(keyword: String): Boolean {
    val k = keyword.asciiLower()
    return if (k.startsWith('$')) {
        k.substring(1) in setOf("label1", "label2", "label3", "label4", "label5")
    } else {
        k.isNotEmpty() && validKeyword(k)
    }
}

/**
 * "Reply later": a conversation waiting for an answer (Tern's own keyword; cached and
 * filtered like labels, but not shown as one).
 */
const val REPLY_LATER = "\$replylater"

/** A muted conversation (RFC 8621 registered keyword): new mail in it is archived. */
const val MUTED = "\$muted"

/** Bills to pay: a bill (its conversation) marked as paid; any device sees it. */
const val PAID = "\$tern-paid"

/**
 * Team inbox: someone is writing a reply, `$tern-replying:<unix>:<address>` (set when they
 * start, removed when they send or stop; stale after 30 min).
 */
const val REPLYING_PREFIX = "\$tern-replying:"

/**
 * Team inbox: a conversation assigned to someone carries `$assigned:<address>` (seen by
 * everyone with access). One assignee at a time.
 */
const val ASSIGNED_PREFIX = "\$assigned:"

/** An internal team note: a message Tern imported into the conversation. */
const val TEAM_NOTE = "\$tern-note"

/** Keywords the cache keeps in `email.labels`: labels plus Tern's own cached keywords. */
fun isCachedKeyword(keyword: String): Boolean {
    val lower = keyword.asciiLower()
    return isLabelKeyword(keyword) ||
        keyword.eqIgnoreAsciiCase(REPLY_LATER) ||
        keyword.eqIgnoreAsciiCase(MUTED) ||
        keyword.eqIgnoreAsciiCase(TEAM_NOTE) ||
        lower.startsWith(ASSIGNED_PREFIX) ||
        keyword.eqIgnoreAsciiCase(PAID) ||
        lower.startsWith(REPLYING_PREFIX)
}

/** The keyword assigning to `address`, if it can be one. */
fun assignedKeyword(address: String): String? {
    val a = address.trim().lowercase()
    val k = "$ASSIGNED_PREFIX$a"
    return if (a.contains('@') && validKeyword(k)) k else null
}

/** Who a conversation is assigned to (from its cached keywords). */
fun assignee(keywords: List<String>): String? =
    keywords.firstNotNullOfOrNull { k ->
        val l = k.asciiLower()
        if (l.startsWith(ASSIGNED_PREFIX)) l.substring(ASSIGNED_PREFIX.length) else null
    }

/** JMAP keywords: 1–255 ASCII characters %x21–%x7E without `( ) { ] % * " \`. */
private fun validKeyword(k: String): Boolean =
    k.byteLen() <= 255 && k.all { it.code in 0x21..0x7e && it !in "(){]%*\"\\" }

/**
 * The keyword for a new label named `name` (like Thunderbird: lower-cased; characters a
 * keyword can't hold become `_`).
 */
fun keywordFor(name: String): String {
    val mapped = name.trim().lowercase().map { c ->
        if (c.isAsciiAlnum() || c == '-' || c == '_' || c == '.') c else '_'
    }.joinToString("")
    val k = mapped.trim('_')
    return if (k.isEmpty()) "label" else k.takeChars(64)
}

/** `label:Work` → the keyword: a known label by name or keyword, else the name as a keyword. */
fun resolveLabel(defs: List<LabelDef>, name: String): String {
    if (name.eqIgnoreAsciiCase(REPLY_LATER)) return REPLY_LATER
    // Tern's own keywords as typed (`label:$assigned:me@example.com`).
    if (name.asciiLower().startsWith(ASSIGNED_PREFIX) && validKeyword(name)) return name.asciiLower()
    return defs.firstOrNull { it.name.eqIgnoreAsciiCase(name) || it.keyword.eqIgnoreAsciiCase(name) }?.keyword
        ?: keywordFor(name)
}

/** Valid definitions only (colour `#rrggbb`, a label keyword, a name; no duplicates; ≤ 50). */
fun normalizeLabels(defs: List<LabelDef>): List<LabelDef> {
    val out = ArrayList<LabelDef>()
    for (def in defs) {
        val d = def.copy(name = def.name.trim().takeChars(40), keyword = def.keyword.asciiLower())
        val colourOk = d.color.length == 7 && d.color.startsWith('#') && d.color.substring(1).all { it.isAsciiHex() }
        if (d.name.isNotEmpty() && colourOk && isLabelKeyword(d.keyword) && out.none { it.keyword == d.keyword }) {
            out.add(d)
        }
    }
    return out.take(50)
}
