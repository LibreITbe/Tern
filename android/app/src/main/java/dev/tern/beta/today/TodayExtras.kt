package dev.tern.beta.today

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.beta.compose.Drafts
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.isTask
import dev.tern.core.calendar.occurrences
import dev.tern.core.jmap.JmapException
import dev.tern.core.mail.REPLY_LATER
import dev.tern.core.model.Address
import dev.tern.core.text.Bucket
import dev.tern.core.text.RadarKind
import dev.tern.core.text.radarUrgency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Helpers the Today module and the smart views share: replying from a view, the picture
// viewer of the Attachments view, and the Inbox radar (tablets).

/**
 * Starts a reply to an email in the composer (optionally with [intro] above the quote,
 * plain text: "\n" = a new line). Reading never waits for the account's sync lock.
 */
internal suspend fun startReply(nav: Nav, account: String, emailId: String, threadId: String, intro: String = "") {
    val engine = TernApp.instance.accounts.engine(account) ?: throw JmapException.Network("the account isn't connected")
    val list = engine.loadThread(threadId)
    val e = list.firstOrNull { it.id == emailId } ?: list.maxByOrNull { it.receivedAt } ?: throw JmapException.Rejected("notFound", "the message is gone")
    val d = Drafts.create(account, e, "reply", body = intro)
    nav.openDraft(d.account, d.draft.id)
}

/** A first name for a greeting: the name's first word, else the address's first part. */
internal fun firstName(a: Address?): String =
    a?.name?.trim()?.takeIf { it.isNotEmpty() && '@' !in it }?.split(Regex("\\s+"))?.first()
        ?: a?.email?.split(Regex("[.@_-]"))?.firstOrNull { it.isNotEmpty() } ?: ""

/** Decoded at most ~[max] px on the longer side; raster bytes only (sniffed). */
internal fun decodePicture(bytes: ByteArray, max: Int): Bitmap? {
    if (RemoteImages.sniff(bytes) == null) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > max) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

/** Images larger than this aren't shown in the viewer (ImageGallery's limit). */
private const val VIEW_MAX = 10L * 1024 * 1024

/** The Attachments view's image viewer (ImageViewer.svelte): swipe between pictures, Save, Close. */
@Composable
internal fun PictureViewer(items: List<AttachViewItem>, start: Int, onSave: (AttachViewItem) -> Unit, onClose: () -> Unit) {
    if (items.isEmpty()) { LaunchedEffect(Unit) { onClose() }; return }
    val pictures = remember { mutableStateMapOf<String, ImageBitmap?>() }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val pager = rememberPagerState(initialPage = start.coerceIn(0, items.lastIndex)) { items.size }
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.92f))) {
            HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                val item = items[page]
                val a = item.attachment
                LaunchedEffect(a.blobId) {
                    if (a.blobId in pictures || a.size > VIEW_MAX) return@LaunchedEffect
                    pictures[a.blobId] = runCatching {
                        val bytes = Attachments.bytes(item.account, a)
                        withContext(Dispatchers.Default) { decodePicture(bytes, 1600)?.asImageBitmap() }
                    }.getOrNull()
                }
                Box(Modifier.fillMaxSize().clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    val p = pictures[a.blobId]
                    if (p != null) Image(p, a.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(8.dp))
                    else if (a.blobId !in pictures) androidx.compose.material3.CircularProgressIndicator(color = Color.White)
                    else Text(tr("Couldn't show this image."), color = Color.White)
                }
            }
            val cur = items[pager.currentPage.coerceIn(0, items.lastIndex)]
            val a = cur.attachment
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("${a.name ?: tr("image")} · ${sizeText(a.size)}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (items.size > 1) Text("${pager.currentPage + 1} / ${items.size}", color = Color.White.copy(alpha = 0.8f))
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).clickable { onSave(cur) }, contentAlignment = Alignment.Center) {
                    TernIcon("download", tr("Save"), size = 20.dp, tint = Color.White)
                }
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    TernIcon("close", tr("Close"), size = 20.dp, tint = Color.White)
                }
            }
        }
    }
}

/** What [PictureViewer] needs of an item by default. */
internal interface AttachViewItem {
    val account: String
    val attachment: dev.tern.core.model.Attachment
}

// --- Inbox radar ---------------------------------------------------------------------

/** One thing on the radar (port of the desktop's `Blip`). */
internal data class Blip(
    val kind: RadarKind,
    val key: String,
    val row: Row? = null,
    val promise: FoundPromise? = null,
    val meeting: Meeting? = null,
    val who: Address? = null,
    val subject: String = "",
    val detail: String? = null,
    val at: Long,
    val due: Long? = null,
    val vip: Boolean = false,
    val parked: Boolean = false,
    val urgency: Float = 0f,
)

private const val DAY = 86_400L

/**
 * Port of the `radar` command: questions and mail to you alone (from people you wrote to,
 * contacts or VIPs) of the last 21 days, sent mail nobody answered, promises (yours due
 * −14…+7 days, theirs overdue ≤ 30 days) and unanswered invitations of the next 14 days.
 */
internal suspend fun radarBlips(): List<Blip> {
    val app = TernApp.instance
    val now = nowSecs()
    val vips = Prefs.current.vips.map { it.lowercase() }.toSet()
    val own = Db.ownAddresses()
    val known = HashSet<String>()
    for (a in Db.ownAccounts()) known += dev.tern.beta.settings.pages.knownPeople(a)
    fun parked(r: Row) = r.summary.labels.any { it.equals(REPLY_LATER, true) }
    val out = ArrayList<Blip>()
    for ((r, v) in TodayData.catchUp(now - 21 * DAY)) {
        if (v.bucket != Bucket.NEEDS) continue
        val from = r.summary.from.firstOrNull()
        val vip = from?.email?.lowercase() in vips
        val kind = when (v.reason) {
            "question" -> RadarKind.QUESTION
            "onlyYou" -> if (vip || from?.email?.lowercase() in known) RadarKind.FOR_YOU else continue
            else -> continue
        }
        out += Blip(kind, "${kind.name}|${r.account}|${r.summary.id}", row = r, who = from, subject = r.summary.subject,
            detail = v.detail, at = r.summary.receivedAt, vip = vip, parked = parked(r))
    }
    for (r in Db.inboxRows("instr(e.summary, '\"followUp\":true') > 0", 40)) {
        val to = r.summary.to.firstOrNull()
        out += Blip(RadarKind.NO_REPLY, "noReply|${r.account}|${r.summary.id}", row = r, who = to, subject = r.summary.subject,
            at = r.summary.receivedAt, vip = to?.email?.lowercase() in vips, parked = parked(r))
    }
    val kept = Db.strings(PROMISES_DONE).toSet()
    for (p in runCatching { TodayData.promises() }.getOrDefault(emptyList())) {
        val due = p.promise.due ?: continue
        if (p.followed || p.key in kept) continue
        val ok = if (p.mine) due in (now - 14 * DAY)..(now + 7 * DAY) else due < now && due > now - 30 * DAY
        if (!ok) continue
        val kind = if (p.mine) RadarKind.MY_PROMISE else RadarKind.THEIR_PROMISE
        out += Blip(kind, "${kind.name}|${p.key}", promise = p, who = p.who, subject = p.row.summary.subject, detail = p.promise.text,
            at = p.row.summary.receivedAt, due = due, vip = p.who?.email?.lowercase() in vips)
    }
    val owned = Db.ownAccounts().toSet()
    for (o in app.db.objects().listAll("event")) {
        if (o.account !in owned) continue
        val json = o.data?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: continue
        if (isTask(json)) continue
        if (dev.tern.beta.calendar.CalendarData.myStatus(json, own) != ParticipationStatus.NEEDS_ACTION) continue
        val occ = runCatching { occurrences(json, now, now + 14 * DAY) }.getOrDefault(emptyList()).firstOrNull { it.status != "cancelled" } ?: continue
        val organizer = runCatching { dev.tern.core.calendar.eventFromJson(json).organizer }.getOrNull()
        out += Blip(RadarKind.INVITE, "invite|${o.account}|${occ.eventId}|${occ.recurrenceId ?: ""}", meeting = Meeting(o.account, occ),
            who = organizer?.let { Address(null, it) }, subject = occ.title, at = now, due = occ.startUtc, vip = organizer?.lowercase() in vips)
    }
    return out.map { it.copy(urgency = radarUrgency(it.kind, now, it.at, it.due, it.vip, it.parked)) }
        .distinctBy { it.key }.sortedByDescending { it.urgency }.take(40)
}

private class Sector(val kind: RadarKind, val label: String, val color: Color)

private fun sectors() = listOf(
    Sector(RadarKind.QUESTION, "Questions", Color(0xFFD97706)),
    Sector(RadarKind.FOR_YOU, "For you", Color(0xFF2563EB)),
    Sector(RadarKind.INVITE, "Invitations", Color(0xFF7C3AED)),
    Sector(RadarKind.MY_PROMISE, "Your promises", Color(0xFFE11D48)),
    Sector(RadarKind.THEIR_PROMISE, "Promised to you", Color(0xFF0D9488)),
    Sector(RadarKind.NO_REPLY, "No reply", Color(0xFF64748B)),
)

private const val R = 170f
private const val R0 = 28f
private fun radiusOf(u: Float) = R0 + (1 - u) * (R - R0)
private fun point(r: Float, deg: Float): Offset {
    val a = deg * PI.toFloat() / 180f
    return Offset(r * sin(a), -r * cos(a))
}

private class Placed(val b: Blip, var angle: Float, var r: Float, val lo: Float, val hi: Float, val size: Float, val color: Color) {
    val at get() = point(r, angle)
}

/** Each sector's blips over its angle (oldest first), then overlapping ones pushed apart along the ring. */
private fun place(shown: List<Blip>): List<Placed> {
    val secs = sectors()
    val span = 360f / secs.size
    val out = ArrayList<Placed>()
    secs.forEachIndexed { i, s ->
        val items = shown.filter { it.kind == s.kind }.sortedBy { it.at }
        val lo = i * span + 6
        val hi = (i + 1) * span - 6
        items.forEachIndexed { j, b ->
            val angle = if (items.size == 1) (lo + hi) / 2 else lo + (hi - lo) * j / (items.size - 1)
            out += Placed(b, angle, radiusOf(b.urgency), lo, hi, if (b.vip) 13f else 11f, s.color)
        }
    }
    for (round in 0 until 40) {
        var moved = false
        for (i in out.indices) for (j in i + 1 until out.size) {
            val a = out[i]; val c = out[j]
            val pa = a.at; val pc = c.at
            val need = a.size + c.size + 3
            val d = hypot(pa.x - pc.x, pa.y - pc.y)
            if (d >= need) continue
            moved = true
            val step = ((need - d) / 2 / max(max(a.r, c.r), 40f)) * (180f / PI.toFloat()) + 0.5f
            val dir = if (a.angle <= c.angle) -1 else 1
            a.angle = min(a.hi, max(a.lo, a.angle + dir * step))
            c.angle = min(c.hi, max(c.lo, c.angle - dir * step))
            val rdir = if (a.r <= c.r) -1 else 1
            a.r = min(R, max(R0 + a.size, a.r + rdir * 1.5f))
            c.r = min(R, max(R0 + c.size, c.r - rdir * 1.5f))
        }
        if (!moved) break
    }
    return out
}

private fun initials(b: Blip): String {
    val a = b.who ?: return "?"
    val name = a.name?.takeIf { '@' !in it && it.isNotBlank() } ?: a.email.substringBefore('@')
    val parts = name.split(Regex("[\\s._-]+")).filter { p -> p.any { it.isLetterOrDigit() } }
    if (parts.isEmpty()) return "?"
    return (if (parts.size > 1) "${parts.first()[0]}${parts.last()[0]}" else "${parts[0][0]}").uppercase()
}

private fun dayNum(unix: Long): Long = java.time.Instant.ofEpochSecond(unix).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()

private fun relative(unix: Long): String {
    val diff = (dayNum(unix) - dayNum(nowSecs())).toInt()
    return when {
        diff == 0 -> tr("today")
        diff == 1 -> tr("tomorrow")
        diff == -1 -> tr("yesterday")
        diff > 1 -> tn("in {n} day", "in {n} days", diff)
        else -> tn("{n} day late", "{n} days late", -diff)
    }
}

private fun age(unix: Long) = ((nowSecs() - unix) / DAY).toInt().coerceAtLeast(0)
private fun whoOf(b: Blip) = b.who?.display ?: tr("(no sender)")

private fun why(b: Blip): String = when (b.kind) {
    RadarKind.QUESTION -> b.detail?.let { tr("Asked you: “{question}”", "question" to it) } ?: tr("Asked you a question")
    RadarKind.FOR_YOU -> if (age(b.at) > 0) tn("Waiting for your answer for {n} day", "Waiting for your answer for {n} days", age(b.at)) else tr("Waiting for your answer since today")
    RadarKind.NO_REPLY -> tn("Nobody replied to your mail in {n} day", "Nobody replied to your mail in {n} days", age(b.at).coerceAtLeast(1))
    RadarKind.MY_PROMISE -> tr("You promised: “{promise}”", "promise" to (b.detail ?: ""))
    RadarKind.THEIR_PROMISE -> tr("{name} promised: “{promise}”", "name" to whoOf(b), "promise" to (b.detail ?: ""))
    RadarKind.INVITE -> tr("You haven't answered this invitation")
}

private fun whenOf(b: Blip): String = when {
    b.kind == RadarKind.INVITE && b.due != null -> java.time.Instant.ofEpochSecond(b.due).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM HH:mm", I18n.locale))
    (b.kind == RadarKind.MY_PROMISE || b.kind == RadarKind.THEIR_PROMISE) && b.due != null -> tr("due {when}", "when" to relative(b.due))
    age(b.at) > 0 -> tn("{n} day", "{n} days", age(b.at))
    else -> tr("today")
}

private fun late(b: Blip) = (b.kind == RadarKind.MY_PROMISE || b.kind == RadarKind.THEIR_PROMISE) && b.due != null && dayNum(b.due) < dayNum(nowSecs())

/** Whether this screen is wide enough for the radar (the desktop hides it on phones). */
@Composable
internal fun radarFits(): Boolean = LocalConfiguration.current.screenWidthDp >= 600

/**
 * Inbox radar (InboxRadar.svelte): everything that needs you on one round screen, the
 * closer to the centre the more urgent; the list beside it in order of urgency. Static
 * (no sweep animation): Tern is open all day.
 */
@Composable
internal fun InboxRadarCard(nav: Nav, onMeeting: (String, dev.tern.core.calendar.Occurrence) -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var blips by remember { mutableStateOf<List<Blip>?>(null) }
    var dismissed by remember { mutableStateOf(emptyList<String>()) }
    var all by remember { mutableStateOf(false) }
    var hot by remember { mutableStateOf<String?>(null) }
    var lastLoad by remember { mutableLongStateOf(0L) }
    suspend fun load() {
        lastLoad = System.currentTimeMillis()
        dismissed = Db.strings(DISMISSED)
        blips = runCatching { withContext(Dispatchers.Default) { radarBlips() } }.getOrDefault(emptyList())
    }
    LaunchedEffect(Unit) { load() }
    // Scoring reads whole conversations: after a sync at most once a minute.
    OnSynced { if (System.currentTimeMillis() - lastLoad > 60_000) load() }

    val kept = blips.orEmpty()
    val shown = kept.filter { it.key !in dismissed }
    if (shown.isEmpty()) return
    fun open(b: Blip) {
        when {
            b.row != null -> nav.openMail(b.row.account, b.row.summary.id, b.row.summary.threadId)
            b.promise != null -> nav.openMail(b.promise.row.account, b.promise.row.summary.id, b.promise.row.summary.threadId)
            b.meeting != null -> onMeeting(b.meeting.account, b.meeting.occ)
        }
    }
    fun dismiss(b: Blip) {
        dismissed = (dismissed + b.key).takeLast(300)
        scope.launch { Db.putStrings(DISMISSED, dismissed) }
    }
    val placed = remember(shown) { place(shown) }
    val secs = sectors()
    val span = 360f / secs.size
    val measurer = rememberTextMeasurer()
    val nowCount = shown.count { it.urgency >= 0.8f }

    TodayCard(tr("Inbox radar"), "radar") {
        Muted(tr("The closer to the centre, the sooner it needs you"), Modifier.padding(bottom = 0.5.rem))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            BoxWithConstraints(Modifier.weight(1.2f)) {
                val w = maxWidth
                val h = w * (436f / 550f)
                val labelStyle = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                Canvas(
                    Modifier.width(w).height(h).pointerInput(placed) {
                        detectTapGestures { pos ->
                            val s = size.width / 550f
                            val x = pos.x / s - 275f
                            val y = pos.y / s - 218f
                            val hit = placed.minByOrNull { p -> hypot(p.at.x - x, p.at.y - y) }
                            if (hit != null && hypot(hit.at.x - x, hit.at.y - y) <= hit.size + 10) {
                                if (hot == hit.b.key) open(hit.b) else hot = hit.b.key
                            } else hot = null
                        }
                    },
                ) {
                    val s = size.width / 550f
                    val c = Offset(275f * s, 218f * s)
                    fun p(o: Offset) = c + o * s
                    secs.forEachIndexed { i, sec ->
                        val has = shown.any { it.kind == sec.kind }
                        val path = Path().apply {
                            moveTo(c.x, c.y)
                            arcTo(Rect(c, R * s), -90f + i * span, span, false)
                            close()
                        }
                        drawPath(path, sec.color.copy(alpha = if (has) 0.07f else 0.025f))
                        val mid = point(R + 24, (i + 0.5f) * span)
                        val t = measurer.measure(tr(sec.label), labelStyle.copy(color = if (has) sec.color else tk.faint))
                        val x = when {
                            abs(mid.x) < 20 -> p(mid).x - t.size.width / 2
                            mid.x > 0 -> p(mid).x
                            else -> p(mid).x - t.size.width
                        }
                        drawText(t, topLeft = Offset(x, p(mid).y - t.size.height / 2))
                    }
                    for ((u, label) in listOf(0.8f to tr("Now"), 0.55f to tr("Soon"), 0f to tr("Later"))) {
                        val r = radiusOf(u) * s
                        drawCircle(tk.border, r, c, style = Stroke(1f))
                        val t = measurer.measure(label, TextStyle(fontSize = 9.sp, color = tk.faint))
                        drawText(t, topLeft = Offset(c.x + 4 * s, c.y - r + 2 * s))
                    }
                    for (i in secs.indices) drawLine(tk.border, c, p(point(R, i * span)), 1f)
                    drawCircle(Brush.radialGradient(listOf(tk.accent.copy(alpha = 0.22f), Color.Transparent), c, (R0 + 30) * s), (R0 + 30) * s, c)
                    drawCircle(tk.accent, (R0 - 6) * s, c)
                    if (nowCount > 0) {
                        val t = measurer.measure("$nowCount", TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White))
                        drawText(t, topLeft = c - Offset(t.size.width / 2f, t.size.height / 2f))
                    }
                    for (pl in placed) {
                        val at = p(pl.at)
                        val alpha = if (pl.b.parked) 0.45f else 1f
                        if (pl.b.urgency >= 0.8f) drawCircle(pl.color.copy(alpha = 0.3f * alpha), (pl.size + 6) * s, at, style = Stroke(2f))
                        drawCircle(pl.color.copy(alpha = alpha), pl.size * s, at)
                        if (hot == pl.b.key) drawCircle(tk.fg, (pl.size + 2) * s, at, style = Stroke(2f))
                        if (pl.b.vip) drawCircle(Color(0xFFF59E0B), (pl.size + 2.5f) * s, at, style = Stroke(2f))
                        val t = measurer.measure(initials(pl.b), TextStyle(fontSize = (pl.size * 0.85f * s).toSp(), fontWeight = FontWeight.Bold, color = Color.White.copy(alpha = alpha)))
                        drawText(t, topLeft = at - Offset(t.size.width / 2f, t.size.height / 2f))
                    }
                }
            }
            Spacer(Modifier.width(0.8.rem))
            Column(Modifier.weight(1f)) {
                val listed = if (all) shown else shown.take(8)
                for (b in listed) {
                    val color = secs.first { it.kind == b.kind }.color
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
                            .background(if (hot == b.key) tk.accentSoft else Color.Transparent),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(Modifier.weight(1f).clickable { open(b) }.padding(horizontal = 0.4.rem, vertical = 0.35.rem), verticalAlignment = Alignment.Top) {
                            Box(Modifier.padding(top = 5.dp).size(8.dp).clip(RoundedCornerShape(50)).background(color))
                            Spacer(Modifier.width(0.5.rem))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (b.kind == RadarKind.MY_PROMISE) b.subject.ifBlank { tr("(no subject)") } else whoOf(b),
                                        fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (b.vip) { Spacer(Modifier.width(3.dp)); TernIcon("star", null, size = 12.dp, tint = Color(0xFFF59E0B)) }
                                    Spacer(Modifier.weight(1f).widthIn(min = 6.dp))
                                    Text(whenOf(b), fontSize = 11.sp, color = if (late(b)) tk.danger else tk.muted, fontWeight = if (late(b)) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                                }
                                Text(why(b), color = tk.muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        IconAction("close", tr("Not needed"), tint = tk.muted.copy(alpha = 0.6f)) { dismiss(b) }
                    }
                }
                if (shown.size > 8) Ghost(if (all) tr("Show fewer") else tr("Show all {n}", "n" to shown.size)) { all = !all }
            }
        }
    }
}

private const val DISMISSED = "today:radarDismissed"
