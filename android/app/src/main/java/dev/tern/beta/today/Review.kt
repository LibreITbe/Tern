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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.eventFromJson
import dev.tern.core.calendar.isTask
import dev.tern.core.calendar.occurrences
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.Address
import dev.tern.core.model.EmailSummary
import dev.tern.core.settings.Space
import dev.tern.core.text.PulseItem
import dev.tern.core.text.WeekItem
import dev.tern.core.text.WeekMail
import dev.tern.core.text.pulse
import dev.tern.core.text.weekStarts
import dev.tern.core.text.weekSummary
import kotlinx.serialization.json.Json
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One cached message as the space / flock / review readers need it. */
internal data class CacheMail(
    val account: String,
    val summary: EmailSummary,
    /** In the Sent folder (written by me). */
    val mine: Boolean,
) {
    val at get() = summary.receivedAt
    val thread get() = "$account/${summary.threadId}"
}

/** Scans of the cache (own accounts, outside Drafts / Trash / Junk). */
internal object MailScan {
    private const val KEPT = """EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
        WHERE m.account = e.account AND m.emailId = e.id AND (b.role IS NULL OR b.role NOT IN ('drafts', 'trash', 'junk')))"""
    private const val SENT = """EXISTS (SELECT 1 FROM email_mailbox s JOIN mailbox sb ON sb.account = s.account AND sb.id = s.mailboxId
        WHERE s.account = e.account AND s.emailId = e.id AND sb.role = 'sent')"""

    /**
     * Messages in [from, until], newest first. With [patterns] (domains, addresses) only
     * those whose sender or recipients contain one (a loose match; callers check exactly).
     */
    suspend fun mail(from: Long, until: Long, patterns: List<String>? = null, limit: Int = 20000): List<CacheMail> {
        if (patterns != null && patterns.isEmpty()) return emptyList()
        val cond = patterns?.joinToString(" OR ", "(", ")") { "instr(e.sender, ?) > 0 OR instr(e.recipients, ?) > 0" } ?: "1"
        val args = ArrayList<Any?>()
        args += from; args += until
        patterns?.forEach { args += it.lowercase(); args += it.lowercase() }
        return Db.query(
            """SELECT e.account, e.summary, $SENT FROM email e JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
               WHERE e.receivedAt >= ? AND e.receivedAt <= ? AND $cond AND $KEPT ORDER BY e.receivedAt DESC LIMIT $limit""",
            *args.toTypedArray(),
        ) { c -> Triple(c.getString(0), c.getString(1), c.getInt(2) != 0) }
            .mapNotNull { (a, s, mine) -> runCatching { CacheMail(a, TernJson.decodeFromString<EmailSummary>(s), mine) }.getOrNull() }
    }

    /** Inbox and Sent of own accounts in [from, until) (`week_mail`'s items). */
    suspend fun weekItems(from: Long, until: Long): List<WeekItem> = Db.query(
        """SELECT e.account, e.threadId, e.receivedAt, MAX(b.role = 'sent'), e.category
           FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
           JOIN email e ON e.account = m.account AND e.id = m.emailId
           JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
           WHERE b.role IN ('inbox', 'sent') AND e.receivedAt >= ? AND e.receivedAt < ?
           GROUP BY e.account, e.id""",
        from, until,
    ) { c -> WeekItem(c.getString(0) + "/" + c.getString(1), c.getLong(2), c.getInt(3) != 0, c.getString(4) ?: "people") }

    /** Pulse items of a space: theirs = sent by one of them, mine = sent to one of them. */
    suspend fun pulseItems(space: Space, since: Long, now: Long): List<PulseItem> =
        mail(since, now, space.domains + space.addresses).mapNotNull { m ->
            val involved = if (m.mine) m.summary.to.any { space.matches(it.email) } else m.summary.from.any { space.matches(it.email) }
            if (involved) PulseItem(m.thread, m.at, m.mine) else null
        }

    /** Newest message with any of these addresses (exact), or null. */
    suspend fun lastWith(addresses: Collection<String>): Long? {
        if (addresses.isEmpty()) return null
        val set = addresses.map { it.lowercase() }.toSet()
        return mail(0, Long.MAX_VALUE / 2, set.toList(), 200).firstOrNull { m ->
            (m.summary.from + m.summary.to).any { it.email.lowercase() in set }
        }?.at
    }
}

data class SpaceWeek(val space: Space, val received: Int, val sent: Int)

data class EndedMeeting(val account: String, val occ: dev.tern.core.calendar.Occurrence, val others: List<String>)

data class WeekReviewData(
    val from: Long,
    val until: Long,
    val mail: WeekMail,
    val spaces: List<SpaceWeek>,
    val withoutFollowUp: List<EndedMeeting>,
    val meetings: Int,
    val waiting: List<Row>,
)

/** Port of `week_review` (cache only, own accounts). */
internal object WeekReviewData0 {
    private const val DAY = 86_400L

    suspend fun load(weeksBack: Int): WeekReviewData {
        val now = nowSecs()
        val monday = weekStarts(now, 1).firstOrNull() ?: now
        val from = monday - weeksBack.coerceAtMost(52) * 7 * DAY
        val until = minOf(from + 7 * DAY, now)
        val mail = weekSummary(MailScan.weekItems(from - 84 * DAY, until), from, until)
        val spaces = Prefs.current.spaces.mapNotNull { s ->
            val p = pulse(MailScan.pulseItems(s, from, until), listOf(from), now)
            p.weeks.firstOrNull()?.takeIf { it.received + it.sent > 0 }?.let { SpaceWeek(s, it.received, it.sent) }
        }.sortedByDescending { it.received + it.sent }
        val waiting = TodayData.nudges(minDays = 1).let { it.waiting + it.frequent.map { f -> f.latest } }
            .filter { it.summary.receivedAt in from until until }.sortedByDescending { it.summary.receivedAt }.take(8)

        // Meetings with others in the period (ended), and whether mail with them came after.
        val own = Db.ownAddresses()
        val owned = Db.ownAccounts().toSet()
        val ended = ArrayList<EndedMeeting>()
        for (r in TernApp.instance.db.objects().listAll("event")) {
            if (r.account !in owned) continue
            val json = r.data?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: continue
            if (isTask(json)) continue
            val e = runCatching { eventFromJson(json) }.getOrNull() ?: continue
            val others = e.participants.map { it.email.lowercase() }.filter { it.contains('@') && it !in own }
            val declined = e.participants.any { it.email.lowercase() in own && it.status == ParticipationStatus.DECLINED }
            if (others.isEmpty() || declined) continue
            for (o in runCatching { occurrences(json, from, until) }.getOrDefault(emptyList())) {
                if (o.allDay || o.status == "cancelled" || o.endUtc > now) continue
                ended += EndedMeeting(r.account, o, others)
            }
        }
        val without = ended.filter { m -> (MailScan.lastWith(m.others) ?: 0) < m.occ.endUtc }.sortedBy { it.occ.startUtc }
        return WeekReviewData(from, until, mail, spaces, without, ended.size, waiting)
    }
}

private fun span(min: Int?): String = when {
    min == null -> "—"
    min < 60 -> tn("{n} minute", "{n} minutes", maxOf(1, min))
    min < 48 * 60 -> tn("{n} hour", "{n} hours", Math.round(min / 60.0).toInt())
    else -> tn("{n} day", "{n} days", Math.round(min / 1440.0).toInt())
}

/** "faster than usual" etc., only when clearly so. */
private fun compare(now: Int?, usual: Int?): String? {
    if (now == null || usual == null || kotlin.math.abs(now - usual) < 30) return null
    return when {
        now < usual / 1.3 -> tr("faster than usual ({usual})", "usual" to span(usual))
        now > usual * 1.3 -> tr("slower than usual ({usual})", "usual" to span(usual))
        else -> null
    }
}

private fun fmt(unix: Long, pattern: String): String =
    Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pattern, I18n.locale))

/** Friday afternoon and the weekend: the week is worth looking back on (TodayView `reviewTime`). */
internal fun reviewTime(): Boolean {
    val n = java.time.LocalDateTime.now()
    return n.dayOfWeek == java.time.DayOfWeek.SATURDAY || n.dayOfWeek == java.time.DayOfWeek.SUNDAY ||
        (n.dayOfWeek == java.time.DayOfWeek.FRIDAY && n.hour >= 14)
}

/** Today's banner on Friday afternoon / in the weekend. */
@Composable
internal fun ReviewBanner(onOpen: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Row(
        Modifier.fillMaxWidth().padding(bottom = 1.rem).clip(shape)
            .background(lerp(tk.surface, tk.accent, 0.1f)).border(1.dp, lerp(tk.border, tk.accent, 0.4f), shape)
            .clickable(onClick = onOpen).padding(horizontal = 1.rem, vertical = 0.8.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon("chart", null, size = 18.dp, tint = tk.fg)
        Spacer(Modifier.width(0.8.rem))
        Column(Modifier.weight(1f)) {
            Text(tr("Your week in review is ready"), fontWeight = FontWeight.Bold)
            Text(tr("What happened, what's still open, and how you did compared to usual."), color = tk.muted, fontSize = 12.3.sp)
        }
        TernIcon("right", null, size = 16.dp, tint = tk.muted)
    }
}

/** Week in review (WeekReview.svelte, phone layout): tiles, spaces, promises, waiting, meetings. */
@Composable
internal fun WeekReviewScreen(nav: Nav, onMeeting: (String, dev.tern.core.calendar.Occurrence) -> Unit, onOpenSpace: (String) -> Unit) {
    val tk = LocalTokens.current
    var weeksBack by remember { mutableIntStateOf(0) }
    var review by remember { mutableStateOf<WeekReviewData?>(null) }
    var failed by remember { mutableStateOf(false) }
    var promises by remember { mutableStateOf(emptyList<FoundPromise>()) }
    var kept by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(weeksBack) {
        review = null; failed = false
        review = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { WeekReviewData0.load(weeksBack) } }
            .onFailure { failed = true; dev.tern.beta.sync.SyncEngine.log("week review: ${it.message}") }.getOrNull()
    }
    LaunchedEffect(Unit) {
        kept = Db.strings(PROMISES_DONE)
        promises = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { TodayData.promises() } }.getOrDefault(emptyList())
    }
    val day = 86_400L
    val now = nowSecs()
    val r = review
    val range = if (r == null) "" else "${fmt(r.from, "d MMMM")} – ${fmt(r.from + 6 * day, "d MMMM")}"
    val inWeek = if (r == null) emptyList() else promises.filter { p -> p.promise.due?.let { it >= r.from && it < r.from + 7 * day } == true }
    val keptList = inWeek.filter { it.followed || it.key in kept }
    val missed = inWeek.filter { !it.followed && it.key !in kept && (it.promise.due ?: now) < now - day }
    val made = if (r == null) 0 else promises.count { it.mine && it.row.summary.receivedAt in r.from until r.until }

    fun mailMe() {
        val rv = review ?: return
        TernApp.instance.scope.launch {
            val me = TernApp.instance.db.accounts().list().firstOrNull { it.sharedFrom == null } ?: return@launch
            val b = StringBuilder()
            b.append(tr("Week in review: {range}", "range" to range)).append("\n\n")
            b.append("- ").append(tr("{n} messages from people ({all} in all)", "n" to rv.mail.receivedPeople, "all" to rv.mail.received)).append('\n')
            b.append("- ").append(tr("You sent {n} (usually {usual})", "n" to rv.mail.sent, "usual" to rv.mail.usualSent)).append('\n')
            b.append("- ").append(tr("Your reply time: {time}", "time" to span(rv.mail.replyMinutes))).append('\n')
            if (rv.spaces.isNotEmpty()) {
                b.append('\n').append(tr("Spaces")).append('\n')
                rv.spaces.forEach { b.append("- ").append(it.space.name).append(": ").append(tr("{received} from them, {sent} from you", "received" to it.received, "sent" to it.sent)).append('\n') }
            }
            if (missed.isNotEmpty()) {
                b.append('\n').append(tr("Promises not kept yet")).append('\n')
                missed.forEach { p -> b.append("- ").append(if (p.mine) tr("You") else p.who?.display ?: tr("They")).append(": “").append(p.promise.text).append("”\n") }
            }
            if (rv.waiting.isNotEmpty()) {
                b.append('\n').append(tr("Waiting for your answer")).append('\n')
                rv.waiting.forEach { w -> b.append("- ").append(w.summary.from.joinToString(", ") { it.display }).append(" — ").append(w.summary.subject).append('\n') }
            }
            if (rv.withoutFollowUp.isNotEmpty()) {
                b.append('\n').append(tr("Meetings without follow-up")).append('\n')
                rv.withoutFollowUp.forEach { m -> b.append("- ").append(fmt(m.occ.startUtc, "EEEE d MMM")).append(": ").append(m.occ.title).append('\n') }
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                nav.compose(me.key, listOf(Address(null, me.username)), tr("Week in review: {range}", "range" to range), b.toString())
            }
        }
    }

    ViewScaffold(tr("Week in review"), nav, subtitle = if (r == null) null else range + if (weeksBack == 0) " · " + tr("so far") else "", actions = {
        IconAction("left", tr("Previous week")) { if (weeksBack < 52) weeksBack++ }
        IconAction("right", tr("Next week"), tint = if (weeksBack == 0) tk.faint else tk.muted) { if (weeksBack > 0) weeksBack-- }
    }) {
        if (failed) { item { Muted(tr("Couldn't read the mail on this device.")) }; return@ViewScaffold }
        if (r == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
        item { Row(Modifier.padding(bottom = 0.8.rem)) { SecondaryButton(tr("Mail it to me"), "mail") { mailMe() } } }
        item {
            Column(Modifier.padding(bottom = 1.rem), verticalArrangement = Arrangement.spacedBy(0.6.rem)) {
                Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                    Tile(tr("From people"), r.mail.receivedPeople.toString(), tr("{n} messages in all", "n" to r.mail.received), Modifier.weight(1f))
                    Tile(tr("You sent"), r.mail.sent.toString(), tr("usually {n} a week", "n" to r.mail.usualSent), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                    Tile(tr("Your reply time"), span(r.mail.replyMinutes), compare(r.mail.replyMinutes, r.mail.usualReplyMinutes) ?: tr("median this week"), Modifier.weight(1f))
                    Tile(tr("Promises"), "${keptList.size}/${inWeek.size}", tr("kept this week · {n} new from you", "n" to made), Modifier.weight(1f))
                }
            }
        }
        if (r.spaces.isNotEmpty()) item {
            val max = maxOf(1, r.spaces.maxOf { it.received + it.sent })
            TodayCard(tr("Your spaces this week"), "compass") {
                for (w in r.spaces) {
                    val c = if (w.space.color.isNotEmpty()) parseColor(w.space.color) else tk.accent
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { onOpenSpace(w.space.id) }.padding(horizontal = 0.4.rem, vertical = 0.35.rem)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(w.space.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Muted(tr("{received} in · {sent} out", "received" to w.received, "sent" to w.sent))
                        }
                        Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(tk.surface2)) {
                            Box(Modifier.fillMaxWidth((w.received + w.sent).toFloat() / max).fillMaxHeight().background(c))
                        }
                    }
                }
            }
        }
        if (missed.isNotEmpty()) item {
            TodayCard(tr("Promises not kept yet"), "pin", border = lerp(tk.border, Color(0xFFF59E0B), 0.45f)) {
                for (p in missed) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.openMail(p.row.account, p.row.summary.id, p.row.summary.threadId) }.padding(0.4.rem)) {
                    Text(if (p.mine) tr("You promised") else tr("{name} promised", "name" to (p.who?.display ?: tr("They"))), fontWeight = FontWeight.Bold, fontSize = 12.3.sp)
                    Text("“${p.promise.text}”", fontStyle = FontStyle.Italic, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (r.waiting.isNotEmpty()) item {
            TodayCard(tr("Still waiting for your answer"), "reply") {
                for (w in r.waiting) MailLine(w) { nav.openMail(w.account, w.summary.id, w.summary.threadId) }
            }
        }
        if (r.meetings > 0) item {
            TodayCard(tr("Meetings"), "calendar") {
                Muted(tn("{n} meeting with others", "{n} meetings with others", r.meetings))
                if (r.withoutFollowUp.isEmpty()) Muted(tr("Every meeting had mail afterwards."), Modifier.padding(top = 4.dp))
                else {
                    Text(tr("No mail with them afterwards:"), fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                    for (m in r.withoutFollowUp) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { onMeeting(m.account, m.occ) }.padding(0.4.rem)) {
                        Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.SemiBold)
                        Muted(fmt(m.occ.startUtc, "EEEE d MMM") + " · " + tr("send a summary"))
                    }
                }
            }
        }
        item { Muted(tr("Made from the mail on this device; nothing leaves your computer."), Modifier.padding(4.dp)) }
    }
}

@Composable
private fun Tile(label: String, value: String, sub: String, modifier: Modifier) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Column(
        modifier.clip(shape).background(tk.surface.copy(alpha = tk.surface.alpha * 0.7f)).border(1.dp, tk.border, shape).padding(0.8.rem),
    ) {
        Text(label.uppercase(I18n.locale), color = tk.muted, fontSize = 0.74.remSp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
        Text(value, fontSize = 1.5.remSp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 2.dp))
        Text(sub, color = tk.muted, fontSize = 11.5.sp, lineHeight = 15.sp)
    }
}
