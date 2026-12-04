package dev.tern.beta.calendar

import dev.tern.beta.today.Db
import dev.tern.beta.today.MoneyData
import dev.tern.beta.today.PROMISES_DONE
import dev.tern.beta.today.TodayData
import dev.tern.beta.today.money
import dev.tern.beta.ui.tr
import dev.tern.core.model.Address
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The mail a Due item comes from: clicking it opens the conversation. */
data class DueMail(val account: String, val emailId: String, val threadId: String)

/** One all-day row of the computed "Due" calendar (CalendarView.svelte `DueItem`). */
data class DueItem(val key: String, val account: String, val date: LocalDate, val title: String, val mail: DueMail?)

/**
 * The Due calendar's mail-derived rows (port of CalendarView.svelte `loadDue`): promises
 * (not followed or ticked, with a due date), follow-up reminders of sent mail, unpaid bills
 * with a due date, renewals (last day to cancel, or the end). Tasks come from the cache with
 * the events ([CalendarData.occurrencesIn]). Everything from the cache.
 */
internal object DueData {
    private fun short(text: String) = if (text.length > 70) text.take(68).trimEnd() + "…" else text
    private fun name(a: Address) = a.name?.takeIf { it.isNotBlank() } ?: a.email
    private fun day(unix: Long): LocalDate = Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()).toLocalDate()
    private fun ymd(s: String?): LocalDate? = s?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }

    /** Items whose day is in [first, last] (inclusive). Each source on its own: one failing doesn't hide the others. */
    suspend fun load(first: LocalDate, last: LocalDate): List<DueItem> {
        val zone = ZoneId.systemDefault()
        val items = ArrayList<DueItem>()

        runCatching {
            val kept = Db.strings(PROMISES_DONE).toSet()
            for (p in TodayData.promises()) {
                val due = p.promise.due ?: continue
                if (p.followed || p.key in kept) continue
                val title = if (p.mine) tr("Promised: {text}", "text" to short(p.promise.text))
                else tr("{name} promised: {text}", "name" to (p.who?.let(::name) ?: tr("They")), "text" to short(p.promise.text))
                items += DueItem("promise:${p.key}", p.row.account, day(due), title,
                    DueMail(p.row.account, p.row.summary.id, p.row.summary.threadId))
            }
        }

        runCatching {
            val from = first.atStartOfDay(zone).toEpochSecond()
            val until = last.plusDays(1).atStartOfDay(zone).toEpochSecond()
            val rows = Db.rows(
                """SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email e
                   JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
                   WHERE e.followUpAt IS NOT NULL AND e.followUpAt >= ? AND e.followUpAt < ? AND EXISTS (
                     SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
                     WHERE m.account = e.account AND m.emailId = e.id AND b.role = 'sent')
                   ORDER BY e.followUpAt LIMIT 500""",
                from, until,
            )
            for (r in rows) {
                val s = r.summary
                val at = s.followUpAt ?: continue
                val who = s.to.firstOrNull()?.let(::name)
                val title = if (who != null) tr("Reply from {name} due: {subject}", "name" to who, "subject" to short(s.subject))
                else tr("Reply due: {subject}", "subject" to short(s.subject))
                items += DueItem("followup:${r.account}:${s.id}", r.account, day(at), title, DueMail(r.account, s.id, s.threadId))
            }
        }

        runCatching {
            val hidden = Db.strings(MoneyData.HIDDEN).toSet()
            val m = MoneyData.load()
            for (b in m.bills) {
                val due = ymd(b.bill.due) ?: continue
                if (b.paid || b.key in hidden) continue
                val s = b.row.summary
                val who = s.from.firstOrNull()?.let(::name) ?: short(s.subject)
                val title = if (b.bill.amount != null) tr("Pay {name}: {amount}", "name" to who, "amount" to money(b.bill.amount, b.bill.currency))
                else tr("Pay {name}", "name" to who)
                items += DueItem("bill:${b.row.account}:${s.id}", b.row.account, due, title, DueMail(b.row.account, s.id, s.threadId))
            }
            for (r in m.renewals) {
                val s = r.row.summary
                if (r.key in hidden || "${r.row.account}|${s.id}" in hidden) continue
                val date = ymd(r.renewal.cancelBy ?: r.renewal.date) ?: continue
                val what = s.from.firstOrNull()?.let(::name) ?: short(s.subject)
                val title = if (r.renewal.cancelBy != null) tr("Last day to cancel: {name}", "name" to what) else tr("{name} ends", "name" to what)
                items += DueItem("renewal:${r.row.account}:${s.id}", r.row.account, date, title, DueMail(r.row.account, s.id, s.threadId))
            }
        }

        return items.filter { !it.date.isBefore(first) && !it.date.isAfter(last) }.distinctBy { it.key }
    }
}
