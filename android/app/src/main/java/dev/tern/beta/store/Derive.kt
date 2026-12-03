package dev.tern.beta.store

import dev.tern.core.jmap.RawSummary
import dev.tern.core.model.EmailSummary
import dev.tern.core.model.MailCategory

/**
 * Fields computed from a list row (inbox tab, unsubscribe info, cached keywords, one-time
 * code, follow-up). Placeholder rules until the ported `dev.tern.core.mail` logic is merged.
 */
object Derive {
    fun isCachedKeyword(k: String): Boolean {
        val l = k.lowercase()
        return !l.startsWith("$") || l.matches(Regex("\\\$label[1-5]")) ||
            l in setOf("\$replylater", "\$muted", "\$followup", "\$tern-paid", "\$tern-note") ||
            l.startsWith("\$assigned:") || l.startsWith("\$tern-replying:")
    }

    fun summary(raw: RawSummary): EmailSummary {
        val s = raw.summary
        val h = raw.headers
        val category = when {
            h.autoSubmitted?.let { !it.trim().equals("no", true) } == true -> MailCategory.NOTIFICATIONS
            h.listId != null || h.listUnsubscribe.isNotEmpty() -> MailCategory.NEWSLETTERS
            else -> MailCategory.PEOPLE
        }
        val labels = s.keywords.filter(::isCachedKeyword).map { it.lowercase() }.distinct().sorted()
        return s.copy(
            category = category,
            labels = labels,
            followUp = s.keywords.any { it.equals("\$followup", true) },
            followUpAt = s.keywords.mapNotNull { it.lowercase().removePrefix("\$followup-").toLongOrNull() }.maxOrNull(),
            unsubscribe = if (h.listUnsubscribe.isEmpty()) null else dev.tern.core.model.Unsubscribe(
                h.listUnsubscribe, h.listUnsubscribePost?.contains("One-Click", true) == true,
            ),
        )
    }
}
