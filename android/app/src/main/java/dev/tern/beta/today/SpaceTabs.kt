package dev.tern.beta.today

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.Task
import dev.tern.core.jmap.attachmentsFrom
import dev.tern.core.model.Address
import dev.tern.core.settings.KeepInTouch
import dev.tern.core.settings.Space
import dev.tern.core.text.Flock
import dev.tern.core.text.FlockGroup
import dev.tern.core.text.FlockMail
import dev.tern.core.text.SpacePulse
import dev.tern.core.text.computeFlock
import dev.tern.core.text.findPromises
import dev.tern.core.text.flockHash
import dev.tern.core.text.flockLayout
import dev.tern.core.text.groupDocuments
import dev.tern.core.text.pulse
import dev.tern.core.text.weekStarts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

// The tabs of a space (SpacesView.svelte): Flock, Pulse, Documents, and the
// overview's Promises card. Cache only, except documents (asked from the server).

private const val DAY = 86_400L

/** An attachment of a space's mail: from the server, or from a cached body offline. */
data class DocRow(
    val account: String,
    val emailId: String,
    val threadId: String,
    val blobId: String,
    val name: String?,
    val size: Long,
    val at: Long,
    val from: Address?,
    val mediaType: String,
)

internal object SpaceTabsData {
    /** Mail with the space's people: theirs from them, mine to them. */
    private fun involved(s: Space, m: CacheMail): Boolean =
        if (m.mine) m.summary.to.any { s.matches(it.email) } else m.summary.from.any { s.matches(it.email) }

    suspend fun pulseOf(s: Space): SpacePulse {
        val now = nowSecs()
        val weeks = weekStarts(now, 52)
        val since = minOf(weeks.firstOrNull() ?: now, now - 182 * DAY)
        return pulse(MailScan.pulseItems(s, since, now), weeks, now)
    }

    /** `space_promises`: promises in mail with the space (120 days), newest first. */
    suspend fun promises(s: Space): List<FoundPromise> {
        val now = nowSecs()
        val own = Db.ownAddresses()
        val mails = MailScan.mail(now - 120 * DAY, now, s.domains + s.addresses, 3000).filter { involved(s, it) }.take(400)
        val out = ArrayList<FoundPromise>()
        for ((account, list) in mails.groupBy { it.account }) {
            val bodies = Db.bodies(account, list.map { it.summary.id })
            for (m in list) {
                val text = bodies[m.summary.id]?.let(::textOf) ?: m.summary.preview
                val found = findPromises(text, m.at, 3)
                if (found.isEmpty()) continue
                val later = TernApp.instance.db.mail().threadEmails(account, m.summary.threadId)
                    .map { TernApp.instance.accounts.store.summaryOf(it) }.filter { it.receivedAt > m.at }
                val followed = later.any { l -> l.from.any { (it.email.lowercase() in own) == m.mine } }
                val who = if (m.mine) m.summary.to.firstOrNull() else m.summary.from.firstOrNull()
                found.forEach { out += FoundPromise(Row(account, m.summary), it, m.mine, who, followed) }
            }
        }
        return out
    }

    /** Attachments from the space's people: the server per domain / address, else the cached bodies. */
    suspend fun documents(s: Space): List<DocRow> {
        val app = TernApp.instance
        val out = ArrayList<DocRow>()
        var online = false
        for (account in Db.ownAccounts()) {
            val engine = app.accounts.engine(account) ?: continue
            val roles = Db.roles()[account].orEmpty()
            for (term in s.domains + s.addresses) {
                val items = runCatching { engine.client.attachmentsFrom(term, listOfNotNull(roles["trash"], roles["junk"]), 200) }.getOrNull() ?: continue
                online = true
                out += items.filter { a -> a.from?.let { s.matches(it.email) } == true }
                    .map { DocRow(account, it.emailId, it.threadId, it.blobId, it.name, it.size, it.receivedAt, it.from, it.mediaType) }
            }
        }
        if (!online) {
            val mails = MailScan.mail(0, Long.MAX_VALUE / 2, s.domains + s.addresses, 3000)
                .filter { !it.mine && it.summary.from.any { a -> s.matches(a.email) } && it.summary.hasAttachment }
            for ((account, list) in mails.groupBy { it.account }) {
                val bodies = Db.bodies(account, list.map { it.summary.id })
                for (m in list) {
                    val b = bodies[m.summary.id] ?: continue
                    b.attachments.filter { it.cid == null || it.disposition == "attachment" }.forEach { a ->
                        out += DocRow(account, m.summary.id, m.summary.threadId, a.blobId, a.name, a.size, m.at, m.summary.from.firstOrNull(), a.mimeType)
                    }
                }
            }
        }
        val seen = HashSet<String>()
        return out.filter { seen.add(it.account + it.blobId) }.sortedByDescending { it.at }
    }

    /** `Store::flock`: own accounts' mail in [from − len, until]; with a space only its conversations. */
    suspend fun flock(from: Long, until: Long, space: Space?): Flock {
        val before = from - (until - from).coerceAtLeast(0)
        var mails = MailScan.mail(before, until, null, 40000).map { m ->
            FlockMail(m.account, m.summary.threadId, m.at, m.summary.from, m.summary.to, m.summary.category.key, m.mine)
        }
        if (space != null) {
            val threads = mails.filter { m -> (m.from + m.to).any { space.matches(it.email) } }.map { it.account + "/" + it.thread }.toSet()
            mails = mails.filter { it.account + "/" + it.thread in threads }
        }
        return computeFlock(mails, Db.ownAddresses(), from, 80)
    }
}

// --- Pulse -------------------------------------------------------------------------

private fun span(min: Int?): String = when {
    min == null -> "—"
    min < 60 -> tn("{n} minute", "{n} minutes", maxOf(1, min))
    min < 48 * 60 -> tn("{n} hour", "{n} hours", Math.round(min / 60.0).toInt())
    else -> tn("{n} day", "{n} days", Math.round(min / 1440.0).toInt())
}

private fun trend(now: Int?, before: Int?): String? {
    if (now == null || before == null || kotlin.math.abs(now - before) < 30) return null
    return if (now < before / 1.5) "faster" else if (now > before * 1.5) "slower" else null
}

/** A space's Pulse (SpacePulse.svelte): a year per week, reply times, plain sentences. */
internal fun LazyListScope.pulseTab(p: SpacePulse?, failed: Boolean, meetings: List<Meeting>) {
    if (failed) { item { Muted(tr("Couldn't read the mail on this device.")) }; return }
    if (p == null) { item { Loading(tr("Loading…")) }; return }
    val last = p.last
    if (last == null) { item { Muted(tr("No mail with them in the mail saved on this device yet."), Modifier.padding(6.dp)) }; return }
    val now = nowSecs()
    val weeks = p.weeks
    val activeShare = if (weeks.isEmpty()) 0.0 else weeks.count { it.received + it.sent > 0 }.toDouble() / weeks.size
    val quietDays = ((now - last) / DAY).toInt()
    val lines = ArrayList<Pair<String, String>>()
    if (quietDays >= 21 && activeShare >= 0.35) lines += "warn" to tn("Quiet for {n} week — unusual for them.", "Quiet for {n} weeks — unusual for them.", quietDays / 7)
    val (cn, cb) = p.conversationsNow to p.conversationsBefore
    if (cb >= 2 && cn >= cb * 1.4) lines += "good" to tr("Busier than usual: {now} conversations in the last three months, {before} in the three before.", "now" to cn, "before" to cb)
    else if (cb >= 2 && cn <= cb * 0.6) lines += "warn" to tr("Cooling down: {now} conversations in the last three months, {before} in the three before.", "now" to cn, "before" to cb)
    else if (cn > 0) lines += "plain" to tr("Steady: {now} conversations in the last three months.", "now" to cn)
    val (y, t) = p.youReply to p.theyReply
    if (y != null && t != null) {
        if (y > t * 2 && y - t > 120) lines += "warn" to tr("They usually wait longer for you than you wait for them.")
        else if (t > y * 2 && t - y > 120) lines += "plain" to tr("You usually wait longer for them than they wait for you.")
    }
    if (trend(p.youReply, p.youReplyBefore) == "slower") lines += "warn" to tr("You answer them more slowly than in the three months before.")
    if (lines.isNotEmpty()) item {
        val tk = LocalTokens.current
        Column(Modifier.padding(bottom = 1.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
            for ((tone, text) in lines) Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
                    .background(when (tone) { "warn" -> lerp(tk.surface, tk.amber, 0.12f); "good" -> lerp(tk.surface, tk.ok, 0.12f); else -> tk.surface2 })
                    .padding(horizontal = 0.8.rem, vertical = 0.55.rem),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TernIcon(if (tone == "warn") "bell" else if (tone == "good") "sparkle" else "chart", null, size = 15.dp, tint = if (tone == "warn") tk.amber else if (tone == "good") tk.ok else tk.muted)
                Spacer(Modifier.width(0.5.rem))
                Text(text, fontSize = 13.sp)
            }
        }
    }
    item {
        val tk = LocalTokens.current
        val max = maxOf(1, weeks.maxOfOrNull { maxOf(it.received, it.sent) } ?: 1)
        val meetingWeeks = meetings.mapNotNull { m -> weeks.indexOfFirst { m.occ.startUtc >= it.start && m.occ.startUtc < it.start + 7 * DAY }.takeIf { it >= 0 } }.toSet()
        TodayCard(tr("A year of mail with them"), "chart") {
            val up = tk.accent
            val down = tk.muted.copy(alpha = 0.6f)
            val meet = tk.amber
            Canvas(Modifier.fillMaxWidth().height(110.dp)) {
                if (weeks.isEmpty()) return@Canvas
                val w = size.width / weeks.size
                val mid = size.height / 2
                weeks.forEachIndexed { i, wk ->
                    val x = i * w
                    val hu = wk.received.toFloat() / max * (mid - 4)
                    val hd = wk.sent.toFloat() / max * (mid - 4)
                    if (hu > 0) drawRect(up, Offset(x + w * 0.15f, mid - hu), Size(w * 0.7f, hu))
                    if (hd > 0) drawRect(down, Offset(x + w * 0.15f, mid), Size(w * 0.7f, hd))
                    if (i in meetingWeeks) drawCircle(meet, radius = minOf(w * 0.35f, 3.dp.toPx()), center = Offset(x + w / 2, size.height - 3.dp.toPx()))
                }
                drawLine(tk.border, Offset(0f, mid), Offset(size.width, mid), strokeWidth = 1f)
            }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Key(up, tr("From them")); Key(down, tr("From you")); Key(meet, tr("Meeting"))
            }
        }
    }
    item {
        Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
            ReplyStat(tr("You answer them in"), "reply", p.youReply, p.youReplyBefore, Modifier.weight(1f))
            ReplyStat(tr("They answer you in"), "mail", p.theyReply, p.theyReplyBefore, Modifier.weight(1f))
        }
    }
    val reach = bestTime(p.theirs)
    if (reach != null) item {
        val tk = LocalTokens.current
        Spacer(Modifier.height(0.6.rem))
        TodayCard(tr("Best time to reach them"), "clock") {
            val days = when (reach.topDays.size) {
                2 -> " " + tr("on {day1} and {day2}", "day1" to dayName(reach.topDays[0]), "day2" to dayName(reach.topDays[1]))
                1 -> " " + tr("on {day}", "day" to dayName(reach.topDays[0]))
                else -> ""
            }
            val answer = p.theyReply?.let { " " + tr("They usually answer within {time}.", "time" to span(it)) } ?: ""
            Text(tr("Their mail mostly comes in between {from} and {to}", "from" to hourLabel(reach.start), "to" to hourLabel(reach.start + 2)) + days + "." + answer, fontSize = 14.sp)
            val peak = tk.accent
            val rest = tk.accent.copy(alpha = 0.35f)
            Canvas(Modifier.fillMaxWidth().padding(top = 10.dp).height(48.dp)) {
                val w = size.width / 24
                reach.hours.forEachIndexed { h, n ->
                    val hh = maxOf(2f, n.toFloat() / reach.max * size.height)
                    val isPeak = h == reach.start || h == (reach.start + 1) % 24
                    drawRect(if (isPeak) peak else rest, Offset(h * w + w * 0.12f, size.height - hh), Size(w * 0.76f, hh))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 3.dp)) {
                for (h in listOf(0, 6, 12, 18)) Muted(hourLabel(h), Modifier.weight(1f))
            }
        }
    }
}

/** When their mail comes in: per local hour, the busiest two-hour window, the top weekdays (≥ 20 %). */
private class BestTime(val hours: IntArray, val max: Int, val start: Int, val topDays: List<Int>)

private fun bestTime(times: List<Long>): BestTime? {
    if (times.size < 8) return null
    val zone = java.time.ZoneId.systemDefault()
    val hours = IntArray(24)
    val days = IntArray(7) // 0 = Monday
    for (at in times) {
        val t = java.time.Instant.ofEpochSecond(at).atZone(zone)
        hours[t.hour]++
        days[t.dayOfWeek.value - 1]++
    }
    var start = 0
    for (h in 0 until 24) if (hours[h] + hours[(h + 1) % 24] > hours[start] + hours[(start + 1) % 24]) start = h
    val top = days.indices.filter { days[it] > 0 }.sortedByDescending { days[it] }.take(2).filter { days[it] >= times.size * 0.2 }
    return BestTime(hours, hours.max(), start, top)
}

private fun hourLabel(h: Int): String =
    java.time.LocalTime.of(h % 24, 0).format(java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT).withLocale(dev.tern.beta.ui.I18n.locale))

private fun dayName(i: Int): String =
    java.time.DayOfWeek.of(i + 1).getDisplayName(java.time.format.TextStyle.FULL, dev.tern.beta.ui.I18n.locale)

@Composable
private fun Key(c: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(RoundedCornerShape(2.dp)).background(c))
        Spacer(Modifier.width(4.dp))
        Muted(label)
    }
}

@Composable
private fun ReplyStat(title: String, icon: String, now: Int?, before: Int?, modifier: Modifier) {
    val tk = LocalTokens.current
    TodayCard(title, icon, modifier) {
        Text(span(now), fontSize = 1.4.remSp, fontWeight = FontWeight.Bold)
        when (trend(now, before)) {
            "faster" -> Text(tr("faster than before ({was})", "was" to span(before)), color = tk.ok, fontSize = 12.sp)
            "slower" -> Text(tr("slower than before ({was})", "was" to span(before)), color = tk.amber, fontSize = 12.sp)
            else -> Muted(tr("median, last three months"))
        }
    }
}

// --- Documents ---------------------------------------------------------------------

/** A space's documents (SpaceDocuments.svelte): versions of one document together. */
internal fun LazyListScope.documentsTab(rows: List<DocRow>?, nav: Nav, space: Space) {
    if (rows == null) { item { Loading(tr("Loading…")) }; return }
    val groups = groupDocuments(rows, { it.name }, { it.size }, { it.at })
    if (groups.isEmpty()) { item { Muted(tr("No attachments from them yet."), Modifier.padding(6.dp)) }; return }
    item(key = "documents:" + space.id) {
        val tk = LocalTokens.current
        val scope = rememberCoroutineScope()
        var filter by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var notice by remember { mutableStateOf<String?>(null) }
        val folder = space.folder?.takeIf { it.account.isNotEmpty() && it.id.isNotEmpty() }
        val needle = filter.trim().lowercase()
        val shown = if (needle.isEmpty()) groups else groups.filter { g -> g.versions.any { (it.name ?: "").lowercase().contains(needle) } }

        /** The newest version of every document into the space's folder (same account only: the blob is reused). */
        fun saveAll(f: dev.tern.core.settings.SpaceFolder) {
            busy = true
            notice = null
            scope.launch {
                var saved = 0
                var skipped = 0
                for (g in groups) {
                    val d = g.versions.first()
                    if (d.account != f.account) { skipped++; continue }
                    try {
                        dev.tern.beta.files.saveBlobToFiles(d.account, d.blobId, d.name ?: "document", d.mediaType, f.id)
                        saved++
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        skipped++
                    }
                }
                busy = false
                notice = if (skipped > 0) tr("{saved} saved to {folder}; {skipped} couldn't be (another account, or offline).", "saved" to saved, "folder" to f.name, "skipped" to skipped)
                else tn("{n} document saved to {folder}.", "{n} documents saved to {folder}.", saved, "folder" to f.name)
            }
        }

        Column(Modifier.fillMaxWidth().padding(bottom = 0.5.rem)) {
            Field(
                filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(tr("Find a document")) }, leadingIcon = { TernIcon("search", null, size = 16.dp, tint = tk.faint) },
            )
            if (folder != null) Box(Modifier.padding(top = 0.4.rem)) {
                SecondaryButton(tr("Save the newest versions to {folder}", "folder" to folder.name), "cloud") { if (!busy) saveAll(folder) }
            }
            if (busy) Muted(tr("Saving…"), Modifier.padding(top = 0.3.rem))
            notice?.let { Text(it, color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 0.3.rem)) }
        }
        Pane {
            if (shown.isEmpty()) Muted(tr("No documents match."), Modifier.padding(12.dp))
            for (g in shown.take(80)) {
                val d = g.versions.first()
                Row(
                    Modifier.fillMaxWidth().clickable { nav.openMail(d.account, d.emailId, d.threadId) }.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val ext = d.name?.substringAfterLast('.', "")?.take(4)?.uppercase().orEmpty().ifEmpty { "?" }
                    Box(Modifier.size(38.dp).clip(RoundedCornerShape(8.dp)).background(tk.accentSoft), contentAlignment = Alignment.Center) {
                        Text(ext, color = tk.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(d.name ?: tr("(no name)"), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Muted(listOfNotNull(d.from?.display, shortDate(d.at), sizeText(d.size)).joinToString(" · "), maxLines = 1)
                    }
                    if (g.versions.size > 1) Text(
                        tn("{n} version", "{n} versions", g.versions.size), color = tk.muted, fontSize = 11.sp,
                        modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(tk.surface2).padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

// --- Promises ----------------------------------------------------------------------

/** A space's promises (SpacePromises.svelte): tick off, or make a task. */
@Composable
internal fun SpacePromisesCard(space: Space, promises: List<FoundPromise>?, taskAccount: String?, nav: Nav, onTaskAdded: () -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var kept by remember { mutableStateOf(emptyList<String>()) }
    var showDone by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { kept = Db.strings(PROMISES_DONE) }
    fun mark(p: FoundPromise, done: Boolean) {
        kept = if (done) kept + p.key else kept - p.key
        scope.launch { Db.putStrings(PROMISES_DONE, kept.takeLast(500)) }
    }
    val now = nowSecs()
    val list = promises.orEmpty()
    val isKept = { p: FoundPromise -> p.key in kept }
    val open = list.filter { !isKept(it) }
    val closed = list.filter(isKept)
    TodayCard(tr("Promises"), "pin", link = if (closed.isNotEmpty()) (if (showDone) tr("Hide kept") else tr("{n} kept", "n" to closed.size)) else null, onLink = { showDone = !showDone }, quietLink = true) {
        error?.let { Text(it, color = tk.danger, fontSize = 13.sp) }
        when {
            promises == null -> Muted(tr("Loading…"))
            list.isEmpty() -> Muted(tr("No promises found. Tern reads sentences like “I'll send the quote by Friday” in the mail on this device (last four months)."))
            open.isEmpty() -> Muted(tr("Every promise is kept."))
        }
        for (p in open + if (showDone) closed else emptyList()) {
            val done = isKept(p)
            val due = p.promise.due
            val late = !done && due != null && due < now - DAY && !p.followed
            Row(Modifier.fillMaxWidth().padding(vertical = 0.2.rem), verticalAlignment = Alignment.Top) {
                TickBox(done, tr("Kept")) { mark(p, it) }
                Column(Modifier.weight(1f).padding(top = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            (if (p.mine) tr("You promised") else tr("{name} promised", "name" to (p.who?.display ?: tr("They")))) + " · " + shortDate(p.row.summary.receivedAt),
                            fontSize = 11.9.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                        )
                        if (due != null) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (late) tr("was due {date}", "date" to dayLabel(due)) else tr("due {date}", "date" to dayLabel(due)),
                                color = if (late) tk.danger else tk.muted, fontSize = 11.sp, fontWeight = if (late) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                    Text(
                        "“${p.promise.text}”", fontStyle = FontStyle.Italic, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = if (done) tk.muted else tk.fg,
                        modifier = Modifier.clickable { nav.openMail(p.row.account, p.row.summary.id, p.row.summary.threadId) },
                    )
                    if (p.followed && !done) Muted(if (p.mine) tr("You wrote again") else tr("They wrote again"))
                }
                if (!done && p.mine && taskAccount != null) IconAction("check", tr("Make it a task")) {
                    scope.launch {
                        error = null
                        val who = tr("You promised")
                        val dueDay = due?.let { java.time.Instant.ofEpochSecond(it).atZone(java.time.ZoneId.systemDefault()).toLocalDate().atStartOfDay().toString() + ":00" }
                        runCatching {
                            CalendarData.saveTask(taskAccount, Task(
                                title = if (p.promise.text.length > 120) p.promise.text.take(117) + "…" else p.promise.text,
                                due = dueDay,
                                description = "$who: \"${p.promise.text}\"\nEmail: \"${p.row.summary.subject}\"\nSpace: ${space.name}",
                            ))
                        }.onSuccess { mark(p, true); onTaskAdded() }.onFailure { error = translateMessage(it.message ?: "") }
                    }
                }
            }
        }
    }
}

// --- Flock -------------------------------------------------------------------------

/**
 * Flock (FlockView.svelte): everyone you mail with as a sky, you in the middle; the more
 * (and more recently) you talk, the closer. Spaces (or a space's domains) are sectors in
 * their colour, lines join people who share conversations, drifting people sit at the
 * edge. A slider looks back up to a year (each view is three months). Tap a person.
 */
@Composable
internal fun FlockView(nav: Nav, space: Space?, onOpenSpace: (String) -> Unit, onAddToSpace: ((String) -> Unit)? = null) {
    val tk = LocalTokens.current
    val settings by Prefs.value.collectAsState()
    val window = 91 * DAY
    var weeksBack by remember { mutableIntStateOf(0) }
    var data by remember(space?.id) { mutableStateOf<Flock?>(null) }
    var waiting by remember { mutableStateOf(emptyMap<String, Int>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    val until = remember(weeksBack) { nowSecs() - weeksBack * 7 * DAY }
    val from = until - window
    LaunchedEffect(from, space) {
        if (data != null) kotlinx.coroutines.delay(150)
        data = withContext(Dispatchers.Default) { runCatching { SpaceTabsData.flock(from, until, space) }.getOrDefault(Flock()) }
        waiting = if (weeksBack == 0) runCatching { TodayData.nudges(minDays = 1).waiting }.getOrDefault(emptyList())
            .flatMap { r -> r.summary.from.map { it.email.lowercase() } }.groupingBy { it }.eachCount() else emptyMap()
    }
    val spaces = settings.spaces
    fun hueColor(s: String, sat: Float, light: Float) = Color.hsl((flockHash(s) * 360).toFloat(), sat, light)
    fun groupOf(email: String): FlockGroup? {
        if (space != null) {
            if (!space.matches(email)) return null
            val host = email.substringAfterLast('@')
            val d = space.domains.firstOrNull { host == it || host.endsWith(".$it") } ?: host
            val several = space.domains.size + (if (space.addresses.isNotEmpty()) 1 else 0) > 1
            return FlockGroup("d:$d", d, if (several) "hue:$d" else space.color)
        }
        return spaces.firstOrNull { it.matches(email) }?.let { FlockGroup(it.id, it.name, it.color) }
    }
    val layout = remember(data, spaces, space) {
        data?.let { flockLayout(it.people, ::groupOf, if (space == null) spaces.map { s -> s.id } else emptyList(), until, window) }
    }
    fun colorOf(g: FlockGroup?, email: String): Color = when {
        g == null -> if (space != null) Color.hsl(220f, 0.08f, 0.62f) else hueColor(email, 0.22f, 0.56f)
        g.color.startsWith("hue:") -> hueColor(g.color.removePrefix("hue:"), 0.55f, 0.5f)
        g.color.isNotEmpty() -> parseColor(g.color)
        else -> tk.accent
    }
    val measurer = rememberTextMeasurer()
    val labelled = remember(layout) { layout?.nodes?.filter { !it.drifting }?.sortedByDescending { it.person.conversations }?.take(14)?.map { it.person.email }?.toSet().orEmpty() }
    val neighbours = remember(selected, data) {
        val s = selected ?: return@remember emptySet<String>()
        data?.links.orEmpty().mapNotNull { l -> if (l.a == s) l.b else if (l.b == s) l.a else null }.toSet()
    }

    Column {
        val l = layout
        if (l == null) { Loading(tr("Loading…")); return@Column }
        if (l.nodes.isEmpty()) Muted(tr("No mail with people in this period on this device."), Modifier.padding(6.dp))
        val labelStyle = TextStyle(color = tk.fg, fontSize = 10.sp)
        val maxWeight = maxOf(1, data?.links?.maxOfOrNull { it.weight } ?: 1)
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Canvas(
                Modifier.fillMaxSize().pointerInput(l) {
                    detectTapGestures { pos ->
                        val side = size.width.toFloat()
                        val hit = l.nodes.minByOrNull { hypot((it.x * side - pos.x).toDouble(), (it.y * side - pos.y).toDouble()) }
                        selected = if (hit != null && hypot((hit.x * side - pos.x).toDouble(), (hit.y * side - pos.y).toDouble()) < maxOf(hit.r * side, 22.dp.toPx()).toDouble()) {
                            hit.person.email.takeIf { it != selected }
                        } else null
                    }
                },
            ) {
                val side = size.width
                val c = Offset(side / 2, side / 2)
                for (f in listOf(0f, 0.5f, 1f)) drawCircle(tk.border, radius = (l.inner + f * (l.outer - l.inner)) * side, center = c, style = Stroke(1f))
                drawCircle(tk.border.copy(alpha = 0.5f), radius = (l.outer + 0.025f) * side, center = c, style = Stroke(1f))
                drawCircle(tk.accent.copy(alpha = 0.18f), radius = l.inner * 0.9f * side, center = c)
                // Constellations: an arc in the group's colour along the edge of its sector.
                for (s in l.sectors) {
                    val g = s.group ?: continue
                    val r = (l.outer + 0.012f) * side
                    drawArc(
                        colorOf(g, ""), startAngle = Math.toDegrees(s.start + 0.02).toFloat(), sweepAngle = Math.toDegrees(s.end - s.start - 0.04).toFloat(),
                        useCenter = false, topLeft = Offset(c.x - r, c.y - r), size = Size(r * 2, r * 2), style = Stroke(3.dp.toPx()),
                    )
                    val mid = (s.start + s.end) / 2
                    val lr = (l.outer + 0.045f) * side
                    val text = measurer.measure(g.name, TextStyle(color = colorOf(g, ""), fontSize = 10.sp, fontWeight = FontWeight.Bold))
                    val tx = (c.x + cos(mid) * lr).toFloat() - text.size.width / 2
                    val ty = (c.y + sin(mid) * lr).toFloat() - text.size.height / 2
                    drawText(text, topLeft = Offset(tx.coerceIn(0f, side - text.size.width), ty.coerceIn(0f, side - text.size.height)))
                }
                val byEmail = l.nodes.associateBy { it.person.email }
                for (link in data?.links.orEmpty()) {
                    val a = byEmail[link.a] ?: continue
                    val b = byEmail[link.b] ?: continue
                    val focus = selected != null && (link.a == selected || link.b == selected)
                    val alpha = if (focus) 0.7f else if (selected != null) 0.05f else 0.08f + 0.25f * link.weight / maxWeight
                    drawLine(if (focus) tk.accent else tk.fg, Offset(a.x * side, a.y * side), Offset(b.x * side, b.y * side), strokeWidth = if (focus) 2f else 1f, alpha = alpha)
                }
                for (n in l.nodes) {
                    val col = colorOf(n.group, n.person.email)
                    val dim = selected != null && n.person.email != selected && n.person.email !in neighbours
                    val p = Offset(n.x * side, n.y * side)
                    val r = n.r * side
                    if ((waiting[n.person.email] ?: 0) > 0) drawCircle(tk.amber.copy(alpha = 0.35f), radius = r + 5.dp.toPx(), center = p)
                    drawCircle(if (n.drifting) col.copy(alpha = 0.45f) else col, radius = r, center = p, alpha = if (dim) 0.3f else 1f)
                    if (n.person.email == selected) drawCircle(tk.fg, radius = r + 3.dp.toPx(), center = p, style = Stroke(2f))
                    if (n.person.email in labelled || n.person.email == selected) {
                        val name = (n.person.name ?: n.person.email.substringBefore('@')).split(Regex("\\s+")).first()
                        val t = measurer.measure(name, labelStyle)
                        drawText(t, topLeft = Offset((p.x - t.size.width / 2).coerceIn(0f, side - t.size.width), (p.y + r + 2).coerceAtMost(side - t.size.height)), alpha = if (dim) 0.35f else 1f)
                    }
                }
                val you = measurer.measure(tr("You"), TextStyle(color = tk.fg, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                drawText(you, topLeft = Offset(c.x - you.size.width / 2, c.y - you.size.height / 2))
            }
        }
        // The slider: the period ends this many weeks ago (three months each).
        Text(
            if (weeksBack == 0) tr("The last three months") else "${dayLabel(from)} – ${dayLabel(until)}",
            color = tk.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
        )
        Slider(
            value = (52 - weeksBack).toFloat(), onValueChange = { weeksBack = 52 - it.toInt() }, valueRange = 0f..52f, steps = 51,
            colors = SliderDefaults.colors(thumbColor = tk.accent, activeTrackColor = tk.accent),
        )
        val person = l.nodes.firstOrNull { it.person.email == selected }
        if (person != null) PersonCard(person.person, person.group, waiting[person.person.email] ?: 0, nav, space, settings.keepInTouch, onOpenSpace, onAddToSpace)
        val drifting = l.nodes.filter { it.drifting }
        if (drifting.isNotEmpty()) {
            SectionTitle(tr("Drifting away"))
            Pane {
                for (n in drifting) Row(
                    Modifier.fillMaxWidth().clickable { selected = n.person.email }.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(n.person.name, n.person.email, 26)
                    Spacer(Modifier.width(8.dp))
                    Text(n.person.name ?: n.person.email, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Muted(tn("{n} conversation before", "{n} conversations before", n.person.previous))
                }
            }
        }
    }
}

@Composable
private fun PersonCard(
    p: dev.tern.core.text.FlockPerson, group: FlockGroup?, waiting: Int, nav: Nav, space: Space?,
    touch: List<KeepInTouch>, onOpenSpace: (String) -> Unit, onAddToSpace: ((String) -> Unit)?,
) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(tk.radius)
    val days = touch.firstOrNull { it.email == p.email }?.days ?: 0
    Column(
        Modifier.fillMaxWidth().padding(vertical = 0.6.rem).clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(0.9.rem),
        verticalArrangement = Arrangement.spacedBy(0.3.rem),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(p.name, p.email, 36)
            Spacer(Modifier.width(0.6.rem))
            Column(Modifier.weight(1f)) {
                Text(p.name ?: p.email, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (p.name != null) Muted(p.email, maxLines = 1)
            }
        }
        Muted(
            listOf(
                tn("{n} conversation", "{n} conversations", p.conversations),
                tr("{received} from them, {sent} from you", "received" to p.received, "sent" to p.sent),
                tr("Last contact {when}", "when" to shortDate(p.last)),
            ).joinToString(" · "),
        )
        if (waiting > 0) Text(tn("{n} waits for your answer", "{n} wait for your answer", waiting), color = tk.amber, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
        if (group != null && space == null) Row(
            Modifier.clip(RoundedCornerShape(999.dp)).background(tk.surface2).clickable { onOpenSpace(group.id) }.padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TernIcon("compass", null, size = 12.dp, tint = tk.muted)
            Spacer(Modifier.width(4.dp))
            Text(group.name, fontSize = 12.sp)
        }
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PrimaryButton(tr("Write"), "compose") {
                scope.launch {
                    val account = Db.ownAccounts().firstOrNull()
                    nav.compose(account, listOf(Address(p.name, p.email)))
                }
            }
            SecondaryButton(tr("Their mail"), "search") { nav.openPlace(Place.Search("from:${p.email}", null, p.name ?: p.email)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Muted(tr("Keep in touch"))
            Spacer(Modifier.width(4.dp))
            for (d in listOf(0, 14, 30, 90)) Chip(if (d == 0) tr("Off") else tn("{n} day", "{n} days", d), days == d) {
                Prefs.update { s ->
                    val rest = s.keepInTouch.filter { it.email != p.email }
                    s.copy(keepInTouch = if (d == 0) rest else rest + KeepInTouch(p.email, p.name, d))
                }
            }
        }
        if (space != null && group == null && onAddToSpace != null) Ghost(tr("Add to {space}", "space" to space.name), "plus") { onAddToSpace(p.email) }
    }
}
