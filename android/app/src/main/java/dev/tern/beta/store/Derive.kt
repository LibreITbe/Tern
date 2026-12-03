package dev.tern.beta.store

import dev.tern.core.jmap.RawSummary
import dev.tern.core.mail.FOLLOW_UP
import dev.tern.core.mail.classify
import dev.tern.core.mail.followUpDue
import dev.tern.core.mail.oneTimeCode
import dev.tern.core.mail.unsubscribeInfo
import dev.tern.core.model.EmailSummary

/** Fields computed from a list row: inbox tab, unsubscribe info, cached keywords, code, follow-up. */
object Derive {
    fun isCachedKeyword(k: String): Boolean = dev.tern.core.mail.isCachedKeyword(k)

    fun summary(raw: RawSummary): EmailSummary {
        val s = raw.summary
        return s.copy(
            category = classify(raw.headers, s.from.firstOrNull()?.email),
            unsubscribe = unsubscribeInfo(raw.headers),
            labels = s.keywords.filter(::isCachedKeyword).map { it.lowercase() }.distinct().sorted(),
            followUp = s.keywords.any { it.equals(FOLLOW_UP, true) },
            followUpAt = s.keywords.mapNotNull { followUpDue(it) }.maxOrNull(),
            code = oneTimeCode(s.subject, s.preview),
        )
    }
}
