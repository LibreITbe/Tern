package dev.tern.beta.today

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.Address
import dev.tern.core.model.EmailSummary
import dev.tern.core.text.weekStarts
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle

data class MailStats(
    val weeks: List<Triple<Long, Int, Int>>,
    val hours: IntArray,
    val weekdays: IntArray,
    val top: List<Pair<Address, Int>>,
    val received30: Int,
    val sent30: Int,
    val medianReply: Long?,
    val replies: Int,
    val since: Long?,
)

/** Port of `stats::compute` over own accounts' cached Inbox + Sent. */
internal suspend fun mailStats(): MailStats {
    val now = nowSecs()
    val weeks = weekStarts(now, 12)
    val from = minOf(weeks.first(), now - 90 * 86_400)
    val own = Db.ownAddresses()
    data class M(val account: String, val role: String, val s: EmailSummary)
    val rows = Db.query(
        """SELECT e.account, b.role, e.summary FROM email e
           JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
           JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role IN ('inbox', 'sent')
           JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
           WHERE e.receivedAt >= ?""",
        from,
    ) { M(it.getString(0), it.getString(1), TernJson.decodeFromString(it.getString(2))) }.distinctBy { it.account + it.s.id }
    val received = rows.filter { it.role == "inbox" && it.s.from.none { a -> a.email.lowercase() in own } }
    val sent = rows.filter { it.role == "sent" }
    val zone = ZoneId.systemDefault()
    val weekRows = weeks.mapIndexed { i, w ->
        val end = weeks.getOrNull(i + 1) ?: Long.MAX_VALUE
        Triple(w, received.count { it.s.receivedAt in w until end }, sent.count { it.s.receivedAt in w until end })
    }
    val hours = IntArray(24)
    val days = IntArray(7)
    for (r in received.filter { it.s.receivedAt >= now - 90 * 86_400 }) {
        val t = Instant.ofEpochSecond(r.s.receivedAt).atZone(zone)
        hours[t.hour]++
        days[t.dayOfWeek.value - 1]++
    }
    val top = received.filter { it.s.receivedAt >= now - 90 * 86_400 && it.s.category.key == "people" }
        .mapNotNull { it.s.from.firstOrNull() }.groupBy { it.email.lowercase() }
        .map { (_, l) -> l.first() to l.size }.sortedByDescending { it.second }.take(8)
    // Reply time: received → my next sent message in the same conversation, within 14 days.
    val delays = ArrayList<Long>()
    val sentByThread = sent.groupBy { it.account + it.s.threadId }
    for (r in received) {
        val mine = sentByThread[r.account + r.s.threadId] ?: continue
        val next = mine.map { it.s.receivedAt }.filter { it > r.s.receivedAt }.minOrNull() ?: continue
        if (next - r.s.receivedAt <= 14 * 86_400) delays += next - r.s.receivedAt
    }
    delays.sort()
    return MailStats(
        weekRows, hours, days, top,
        received.count { it.s.receivedAt >= now - 30 * 86_400 }, sent.count { it.s.receivedAt >= now - 30 * 86_400 },
        delays.getOrNull(delays.size / 2), delays.size, rows.minOfOrNull { it.s.receivedAt },
    )
}

private fun duration(secs: Long): String = when {
    secs < 3600 -> tn("{n} minute", "{n} minutes", (secs / 60).toInt().coerceAtLeast(1))
    secs < 86_400 -> tn("{n} hour", "{n} hours", (secs / 3600).toInt())
    else -> tn("{n} day", "{n} days", (secs / 86_400).toInt())
}

/** Statistics: the desktop's StatsView, phone layout. */
@Composable
fun StatsScreen(nav: Nav) {
    val tk = LocalTokens.current
    var st by remember { mutableStateOf<MailStats?>(null) }
    LaunchedEffect(Unit) { st = mailStats() }
    ViewScaffold(tr("Statistics"), nav, subtitle = tr("Your inboxes and sent mail, computed on this phone from the mail it keeps. Nothing is sent anywhere.")) {
        val s = st
        if (s == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
        item {
            s.since?.let { Muted(tr("Mail since {date} is counted.", "date" to dayLabel(it)), Modifier.padding(start = 4.dp, bottom = 10.dp)) }
            val busiestHour = if (s.hours.any { it > 0 }) s.hours.indices.maxBy { s.hours[it] } else null
            val busiestDay = if (s.weekdays.any { it > 0 }) s.weekdays.indices.maxBy { s.weekdays[it] } else null
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Figure(s.received30.toString(), tr("received in 30 days"), Modifier.weight(1f).fillMaxHeight())
                Figure(s.sent30.toString(), tr("sent in 30 days"), Modifier.weight(1f).fillMaxHeight())
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Figure(s.medianReply?.let(::duration) ?: "–", tr("your usual reply time"), Modifier.weight(1f).fillMaxHeight())
                // StatsView's busiest-day tile.
                Figure(
                    busiestDay?.let { DayOfWeek.of(it + 1).getDisplayName(TextStyle.FULL, I18n.locale).replaceFirstChar { c -> c.titlecase(I18n.locale) } } ?: "–",
                    if (busiestHour != null) tr("busiest day · most mail around {hour}:00", "hour" to busiestHour) else tr("busiest day"),
                    Modifier.weight(1f).fillMaxHeight(),
                )
            }
            Spacer(Modifier.height(12.dp))
        }
        item {
            TodayCard(tr("Mail per week"), "chart") {
                val max = s.weeks.maxOf { maxOf(it.second, it.third) }.coerceAtLeast(1)
                Row(Modifier.fillMaxWidth().height(120.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for ((_, r, sn) in s.weeks) Row(Modifier.weight(1f).fillMaxHeight(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                        Bar(r.toFloat() / max, tk.accent, Modifier.weight(1f))
                        Bar(sn.toFloat() / max, tk.accent.copy(alpha = 0.4f), Modifier.weight(1f))
                    }
                }
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(tk.accent)); Spacer(Modifier.width(4.dp)); Muted(tr("Received"))
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.size(10.dp).background(tk.accent.copy(alpha = 0.4f))); Spacer(Modifier.width(4.dp)); Muted(tr("Sent"))
                }
            }
        }
        item {
            TodayCard(tr("Time of day"), "clock") {
                Muted(tr("Mail received per hour (last 90 days)"))
                val max = s.hours.max().coerceAtLeast(1)
                Row(Modifier.fillMaxWidth().height(80.dp).padding(top = 6.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (h in 0 until 24) Bar(s.hours[h].toFloat() / max, tk.accent, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) { for (h in listOf(0, 6, 12, 18)) Text("$h:00", Modifier.weight(1f), color = tk.muted, fontSize = 11.sp) }
            }
        }
        item {
            TodayCard(tr("Day of the week"), "calendar") {
                val max = s.weekdays.max().coerceAtLeast(1)
                for (d in 0 until 7) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                    Text(DayOfWeek.of(d + 1).getDisplayName(TextStyle.SHORT, I18n.locale), Modifier.width(44.dp), color = tk.muted, fontSize = 13.sp)
                    Box(Modifier.weight(1f).height(10.dp)) {
                        Box(Modifier.fillMaxWidth(s.weekdays[d].toFloat() / max).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(tk.accent))
                    }
                    Text(s.weekdays[d].toString(), Modifier.width(40.dp).padding(start = 6.dp), fontSize = 13.sp)
                }
            }
        }
        if (s.top.isNotEmpty()) item {
            TodayCard(tr("Who writes to you most (last 90 days)"), "user") {
                for ((a, n) in s.top) Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
                        .clickable { nav.openPlace(Place.Search("from:${a.email}", null, a.name ?: a.email)) }
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Avatar(a.name, a.email, 28)
                    Spacer(Modifier.width(10.dp))
                    Text(a.display, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(n.toString(), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun Figure(value: String, label: String, modifier: Modifier) {
    val tk = LocalTokens.current
    Column(modifier.clip(RoundedCornerShape(tk.radius)).background(tk.surface.copy(alpha = tk.surface.alpha * 0.7f)).border(1.dp, tk.border, RoundedCornerShape(tk.radius)).padding(10.dp)) {
        Text(value, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = tk.muted, fontSize = 12.sp, maxLines = 2)
    }
}

@Composable
private fun Bar(fraction: Float, color: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Box(modifier.fillMaxHeight(fraction.coerceIn(0.01f, 1f)).clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)).background(color))
}
