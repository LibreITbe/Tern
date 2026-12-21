package dev.tern.beta.store

import androidx.room.withTransaction
import dev.tern.core.jmap.RawSummary
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.*
import kotlinx.serialization.encodeToString

/** Conversions between the cache rows and the model, plus multi-table writes. */
class Store(val db: TernDb) {
    private val mail = db.mail()

    fun row(account: String, raw: RawSummary, known: Set<String> = emptySet()): EmailRow {
        var s = Derive.summary(raw)
        if (s.category != MailCategory.PEOPLE && s.from.any { it.email.lowercase() in known }) s = s.copy(category = MailCategory.PEOPLE)
        return EmailRow(
            account = account,
            id = s.id,
            threadId = s.threadId,
            receivedAt = s.receivedAt,
            seen = s.seen,
            flagged = s.flagged,
            summary = TernJson.encodeToString(s),
            category = s.category.key,
            labels = s.labels.joinToString(",", ",", ","),
            sender = s.from.joinToString(" ") { "${it.name ?: ""} ${it.email}" }.lowercase(),
            recipients = s.to.joinToString(" ") { "${it.name ?: ""} ${it.email}" }.lowercase(),
            subject = s.subject,
            preview = s.preview,
            followUpAt = s.followUpAt,
            size = raw.size,
        )
    }

    fun summaryOf(row: EmailRow): EmailSummary = TernJson.decodeFromString(row.summary)
    fun summaryOf(item: ListItem): EmailSummary = TernJson.decodeFromString(item.summary)

    /** Writes list rows with their folder memberships and search rows. */
    suspend fun putEmails(account: String, raws: List<RawSummary>, known: Set<String> = emptySet()) {
        if (raws.isEmpty()) return
        db.withTransaction {
            val ids = raws.map { it.summary.id }
            // Search rows keep the body text found earlier; brand logos need the cached body too.
            val bodies = ids.chunked(500).flatMap { mail.bodies(account, it) }.associate { it.emailId to it }
            val rows = raws.map { r ->
                val row = row(account, r, known)
                val brand = bodies[row.id]?.let { brandOf(it) } ?: return@map row
                row.copy(summary = TernJson.encodeToString(summaryOf(row).copy(brand = brand)))
            }
            mail.upsertEmails(rows)
            ids.chunked(500).forEach { mail.clearMemberships(account, it) }
            mail.addMemberships(raws.flatMap { r -> r.summary.mailboxIds.map { EmailMailboxRow(account, r.summary.id, it) } })
            ids.chunked(500).forEach { mail.deleteFts(account, it) }
            mail.putFts(rows.map {
                EmailFts(account, it.id, it.subject, it.sender, it.recipients, it.preview,
                    bodies[it.id]?.let { b -> bodyText(b) } ?: "")
            })
        }
    }

    private fun brandOf(b: BodyRow): String? = runCatching {
        brandOf(TernJson.decodeFromString<FullEmail>(b.data))
    }.getOrNull()

    private fun brandOf(full: FullEmail): String? =
        dev.tern.core.mail.senderCheck(full.authResults, full.from.firstOrNull()?.email)?.brandDomain()

    private fun bodyText(b: BodyRow): String = runCatching {
        val full = TernJson.decodeFromString<FullEmail>(b.data)
        full.body.joinToString("\n") { p ->
            when (p) {
                is BodyPart.Text -> p.text
                is BodyPart.Html -> org.jsoup.Jsoup.parse(p.html).text()
                is BodyPart.Image -> ""
            }
        }
    }.getOrDefault("")

    suspend fun deleteEmails(account: String, ids: List<String>) = db.withTransaction {
        ids.chunked(500).forEach {
            mail.deleteEmails(account, it)
            mail.clearMemberships(account, it)
            mail.deleteBodies(account, it)
            mail.deleteFts(account, it)
        }
    }

    suspend fun putBody(account: String, full: FullEmail) {
        val row = BodyRow(account, full.id, TernJson.encodeToString(full), System.currentTimeMillis() / 1000)
        mail.putBody(row)
        mail.setFtsBody(account, full.id, bodyText(row))
        // The list learns from the body whether a brand logo may show.
        mail.email(account, full.id)?.let { e ->
            val s = summaryOf(e)
            val brand = brandOf(full)
            if (s.brand != brand) mail.upsertEmails(listOf(e.copy(summary = TernJson.encodeToString(s.copy(brand = brand)))))
        }
    }

    suspend fun bodies(account: String, ids: List<String>): Map<String, FullEmail> =
        ids.chunked(500).flatMap { mail.bodies(account, it) }
            .associate { it.emailId to TernJson.decodeFromString<FullEmail>(it.data) }

    fun mailbox(r: MailboxRow) = Mailbox(
        r.id, r.name, r.parentId, r.role, r.sortOrder, r.totalEmails, r.unreadEmails, r.totalThreads, r.unreadThreads,
        r.rights?.let { TernJson.decodeFromString<MailboxRights>(it) },
    )

    fun mailboxRow(account: String, m: Mailbox) = MailboxRow(
        account, m.id, m.name, m.parentId, m.role, m.sortOrder, m.totalEmails, m.unreadEmails, m.totalThreads,
        m.unreadThreads, m.rights?.let { TernJson.encodeToString(it) },
    )

    suspend fun setting(key: String): String? = db.settings().get(key)
    suspend fun setSetting(key: String, value: String) = db.settings().put(SettingRow(key, value))
}
