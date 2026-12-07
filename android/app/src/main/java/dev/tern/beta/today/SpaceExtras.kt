package dev.tern.beta.today

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import dev.tern.core.settings.Space
import dev.tern.core.text.Agreement
import dev.tern.core.text.findAgreements
import java.time.LocalDate

// A space's Agreements and Money with them (SpaceAgreements.svelte, SpaceMoney.svelte).

private const val DAY = 86_400L

data class FoundAgreement(val row: Row, val agreement: Agreement, val mine: Boolean, val who: dev.tern.core.model.Address?)

internal object SpaceExtrasData {
    /** `space_agreements`: agreements in the last year of mail with the space (cached text), newest first, ≤ 60. */
    suspend fun agreements(s: Space): List<FoundAgreement> {
        val now = nowSecs()
        val mails = MailScan.mail(now - 365 * DAY, now, s.domains + s.addresses, 4000)
            .filter { m -> if (m.mine) m.summary.to.any { s.matches(it.email) } else m.summary.from.any { s.matches(it.email) } }
            .take(600)
        val out = ArrayList<FoundAgreement>()
        for ((account, list) in mails.groupBy { it.account }) {
            val bodies = Db.bodies(account, list.map { it.summary.id })
            for (m in list) {
                val text = bodies[m.summary.id]?.let(::textOf) ?: continue
                val who = if (m.mine) null else m.summary.from.firstOrNull()
                findAgreements(text, 3).forEach { out += FoundAgreement(Row(account, m.summary), it, m.mine, who) }
            }
        }
        return out.sortedByDescending { it.row.summary.receivedAt }.take(60)
    }
}

/** Agreements: "As agreed, …" sentences; the newest five, then all. Hidden when none. */
@Composable
internal fun SpaceAgreementsCard(list: List<FoundAgreement>?, nav: Nav) {
    val tk = LocalTokens.current
    var all by remember(list) { mutableStateOf(false) }
    if (list != null && list.isEmpty()) return
    TodayCard(
        tr("Agreements"), "handshake",
        link = if ((list?.size ?: 0) > 5) (if (all) tr("Show fewer") else tr("Show all {n}", "n" to list!!.size)) else null,
        onLink = { all = !all }, quietLink = true,
    ) {
        if (list == null) { Muted(tr("Loading…")); return@TodayCard }
        for (a in if (all) list else list.take(5)) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
                    .clickable { nav.openMail(a.row.account, a.row.summary.id, a.row.summary.threadId) }
                    .padding(horizontal = 0.4.rem, vertical = 0.35.rem),
            ) {
                Text(
                    (if (a.mine) tr("You") else a.who?.display ?: tr("They")) + " · " + shortDate(a.row.summary.receivedAt),
                    fontSize = 11.9.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text("“${a.agreement.text}”", fontStyle = FontStyle.Italic, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Money with them: their bills (this year's total, what's open) and renewals. Hidden when none. */
@Composable
internal fun SpaceMoneyCard(s: Space, data: Money?, nav: Nav) {
    val tk = LocalTokens.current
    data ?: return
    val theirs = { r: Row -> r.summary.from.any { s.matches(it.email) } }
    val bills = data.bills.filter { theirs(it.row) }.sortedByDescending { it.row.summary.receivedAt }
    val renewals = data.renewals.filter { theirs(it.row) }
    if (bills.isEmpty() && renewals.isEmpty()) return
    val year = LocalDate.now().year
    val thisYear = bills.filter { java.time.Instant.ofEpochSecond(it.row.summary.receivedAt).atZone(java.time.ZoneId.systemDefault()).year == year }
    val open = bills.filter { !it.paid && it.bill.amount != null }
    fun sum(list: List<BillItem>): String =
        list.filter { it.bill.amount != null }.groupBy { it.bill.currency }.map { (c, l) -> money(l.sumOf { it.bill.amount!! }, c) }.joinToString(" · ")
    val today = LocalDate.now().toString()
    fun day(s: String) = runCatching { dayLabel(LocalDate.parse(s).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()) }.getOrDefault(s)
    TodayCard(tr("Money with them"), "wallet") {
        Text(
            if (thisYear.isNotEmpty()) tn("{n} bill this year", "{n} bills this year", thisYear.size) + sum(thisYear).let { if (it.isNotEmpty()) " · $it" else "" }
            else tn("{n} bill", "{n} bills", bills.size),
            fontWeight = FontWeight.SemiBold,
        )
        if (open.isNotEmpty()) Text(tn("{n} still open", "{n} still open", open.size) + " · " + sum(open), color = tk.amber, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        for (b in open.take(4)) Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.openMail(b.row.account, b.row.summary.id, b.row.summary.threadId) }
                .padding(horizontal = 0.4.rem, vertical = 0.35.rem),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(b.bill.invoiceNumber ?: b.row.summary.subject, maxLines = 1, overflow = TextOverflow.Ellipsis)
                b.bill.due?.let { d ->
                    val late = d < today
                    Text(if (late) tr("was due {date}", "date" to day(d)) else tr("due {date}", "date" to day(d)), color = if (late) tk.danger else tk.muted, fontSize = 12.sp)
                }
            }
            Text(money(b.bill.amount, b.bill.currency), fontWeight = FontWeight.SemiBold)
        }
        for (r in renewals.take(3)) Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.openMail(r.row.account, r.row.summary.id, r.row.summary.threadId) }
                .padding(horizontal = 0.4.rem, vertical = 0.35.rem),
        ) {
            Text(r.row.summary.subject, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val rn = r.renewal
            Muted(
                rn.cancelBy?.let { tr("Cancel by {date}", "date" to day(it)) }
                    ?: if (rn.automatic) tr("renews {date}", "date" to day(rn.date)) else tr("ends {date}", "date" to day(rn.date)),
            )
        }
    }
}
