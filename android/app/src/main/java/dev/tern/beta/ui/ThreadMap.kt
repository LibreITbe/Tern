package dev.tern.beta.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.core.misc.conversationTree
import dev.tern.core.misc.ThreadMsg
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail

/*
 * Thread Map (ThreadMap.svelte, simplified for the phone): one lane per person (you first,
 * then writers by their first message, then people only addressed), messages left to right in
 * order; each message is a dot in its writer's lane with a line from the message it answers.
 * A dashed line is a fork (someone went back to an older message). Small marks show who a
 * message was addressed to. Tap a dot to open that message, hold it for its details.
 * Markers from the digest: open questions to you (amber dashed ring), promises (flags: green
 * once the promiser wrote again, red when overdue), dates mentioned (pins), attachments (clips,
 * "v" for a new version of a document sent earlier).
 */

private const val ME = "\u0000me"

private class Lane(val id: String, val name: String, val color: Color, var wrote: Boolean, var count: Int, var first: Int, var last: Int)

/** The window-wide map ("Bigger"). */
@Composable
fun ThreadMapDialog(oldestFirst: List<FullEmail>, own: Set<String>, openIds: Set<String>, onOpen: (String) -> Unit, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(16.dp)
        Box(Modifier.fillMaxWidth(0.96f).heightIn(max = 600.dp).clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(1.rem)) {
            ThreadMapPanel(oldestFirst, own, openIds, big = true, onOpen = onOpen, onExpand = null, onClose = onDismiss)
        }
    }
}

/** The map as a card above the conversation (the phone menu's "Thread map"), with Bigger and Close. */
@Composable
fun ThreadMapCard(oldestFirst: List<FullEmail>, own: Set<String>, openIds: Set<String>, onOpen: (String) -> Unit, onExpand: () -> Unit, onClose: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Box(Modifier.padding(start = 1.rem, end = 1.rem, top = 0.7.rem).fillMaxWidth().clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(0.7.rem)) {
        ThreadMapPanel(oldestFirst, own, openIds, big = false, onOpen = onOpen, onExpand = onExpand, onClose = onClose)
    }
}

@Composable
private fun ThreadMapPanel(
    oldestFirst: List<FullEmail>, own: Set<String>, openIds: Set<String>, big: Boolean,
    onOpen: (String) -> Unit, onExpand: (() -> Unit)?, onClose: () -> Unit,
) {
    val tk = LocalTokens.current
    val you = tr("You")
    fun key(a: Address) = a.email.lowercase().let { if (it in own) ME else it }
    val lanes = remember(oldestFirst, own) {
        val map = LinkedHashMap<String, Lane>()
        fun add(a: Address, i: Int, wrote: Boolean) {
            val id = key(a)
            val l = map[id]
            if (l != null) {
                if (wrote) { l.count++; l.last = i; if (!l.wrote) l.first = i; l.wrote = true }
                return
            }
            map[id] = Lane(
                id, if (id == ME) you else a.display,
                if (id == ME) tk.accent else Color.hsl(avatarHue(id), 0.58f, 0.58f),
                wrote, if (wrote) 1 else 0, i, if (wrote) i else -1,
            )
        }
        oldestFirst.forEachIndexed { i, e -> e.from.firstOrNull()?.let { add(it, i, true) } }
        oldestFirst.forEachIndexed { i, e -> (e.to + e.cc).forEach { add(it, i, false) } }
        map.values.sortedWith(compareBy<Lane>({ it.id != ME }, { !it.wrote }, { it.first })).take(9)
    }
    val laneIndex = remember(lanes) { lanes.withIndex().associate { it.value.id to it.index } }
    val tree = remember(oldestFirst) { conversationTree(oldestFirst.map { ThreadMsg(it.id, it.messageId.firstOrNull(), it.references) }) }
    val indexOf = remember(oldestFirst) { oldestFirst.withIndex().associate { it.value.id to it.index } }

    var digest by remember(oldestFirst) { mutableStateOf<dev.tern.core.text.Digest?>(null) }
    LaunchedEffect(oldestFirst, own) {
        digest = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { digestOf(oldestFirst, own) }.getOrNull() }
    }
    val questionsBy = remember(digest) { digest?.questions.orEmpty().groupBy({ it.emailId }, { it.text }) }
    val promiseBy = remember(digest) { digest?.promises.orEmpty().associateBy { it.emailId } }
    val datesBy = remember(digest) { digest?.dates.orEmpty().map { it.emailId }.toSet() }
    /** Attachments that are a newer version of one sent earlier in the conversation. */
    val versions = remember(oldestFirst) {
        val seen = HashSet<String>()
        val out = HashSet<String>()
        oldestFirst.forEach { e ->
            for (a in e.attachments.filter(::isRealAttachment)) {
                val k = dev.tern.core.text.documentKey(a.name ?: continue)
                if (!seen.add(k)) out.add(e.id)
            }
        }
        out
    }
    var held by remember(oldestFirst) { mutableStateOf<FullEmail?>(null) }
    val nowSec = System.currentTimeMillis() / 1000

    val laneH = if (big) 40.dp else 34.dp
    val step = if (big) 56.dp else 46.dp
    val top = if (big) 28.dp else 22.dp
    val left = 24.dp
    val width = left * 2 + step * maxOf(0, oldestFirst.size - 1)
    val height = top + laneH * lanes.size + 10.dp
    val hScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val density = androidx.compose.ui.platform.LocalDensity.current
    var viewWidth by remember { mutableIntStateOf(0) }
    val forks = oldestFirst.count { it.id in tree.forks }

    Column {
        // ThreadMap.svelte `.head`: the title, a summary, Bigger and Close.
        Row(verticalAlignment = Alignment.CenterVertically) {
            TernIcon("branches", null, size = if (big) 16.dp else 15.dp, tint = tk.accent)
            Spacer(Modifier.width(0.45.rem))
            Text(tr("Thread map"), fontWeight = FontWeight.Bold, fontSize = (if (big) 1.1 else 0.92).remSp)
            Spacer(Modifier.width(0.5.rem))
            val summary = buildList {
                add(tn("{n} message", "{n} messages", oldestFirst.size))
                add(tn("{n} person", "{n} people", lanes.count { it.wrote }))
                if (forks > 0) add(tn("{n} fork", "{n} forks", forks))
            }.joinToString(" · ")
            Text(summary, color = tk.muted, fontSize = 0.8.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (onExpand != null) Box(Modifier.size(30.dp).clip(RoundedCornerShape(50)).clickable(onClick = onExpand), contentAlignment = Alignment.Center) {
                TernIcon("popOut", tr("Bigger"), size = 15.dp, tint = tk.muted)
            }
            Box(Modifier.size(30.dp).clip(RoundedCornerShape(50)).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                TernIcon("close", tr("Close"), size = if (big) 20.dp else 15.dp, tint = tk.muted)
            }
        }
        Spacer(Modifier.height(0.5.rem))
        Row(if (big) Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()) else Modifier) {
            // Lane labels.
            Column(Modifier.width(7.5.rem).padding(top = top)) {
                for (l in lanes) Row(Modifier.height(laneH), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(50)).background(l.color))
                    Spacer(Modifier.width(0.4.rem))
                    Column {
                        Text(l.name, fontSize = 0.82.remSp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val note = when {
                            !l.wrote -> tr("never wrote")
                            l.id != ME && oldestFirst.size >= 6 && l.last < oldestFirst.size * 0.5 ->
                                tr("quiet since {date}", "date" to shortDate(oldestFirst[l.last].receivedAt))
                            l.id != ME && l.first > 0 -> tr("joined {date}", "date" to shortDate(oldestFirst[l.first].receivedAt))
                            else -> null
                        }
                        if (note != null) Text(note, fontSize = 0.7.remSp, color = tk.muted, maxLines = 1)
                    }
                }
            }
            Box(Modifier.weight(1f).onSizeChanged { viewWidth = it.width }.horizontalScroll(hScroll)) {
                val faint = tk.faint
                val border = tk.border
                val accent = tk.accent
                val fg = tk.fg
                val muted = tk.muted
                Canvas(
                    Modifier.size(width, height).pointerInput(oldestFirst, lanes) {
                        fun hit(p: Offset): FullEmail? {
                            var best: FullEmail? = null
                            var bestD = Float.MAX_VALUE
                            oldestFirst.forEachIndexed { i, e ->
                                val lane = e.from.firstOrNull()?.let { laneIndex[key(it)] } ?: return@forEachIndexed
                                val c = Offset((left + step * i).toPx(), (top + laneH * lane + laneH / 2).toPx())
                                val d = (c - p).getDistance()
                                if (d < bestD) { bestD = d; best = e }
                            }
                            return best?.takeIf { bestD < 28.dp.toPx() }
                        }
                        detectTapGestures(
                            onTap = { p -> hit(p)?.let { onOpen(it.id) } },
                            onLongPress = { p -> held = hit(p) },
                        )
                    },
                ) {
                    fun x(i: Int) = (left + step * i).toPx()
                    fun y(lane: Int) = (top + laneH * lane + laneH / 2).toPx()
                    // Lane guides.
                    lanes.indices.forEach { li -> drawLine(border, Offset(0f, y(li)), Offset(size.width, y(li)), 1.dp.toPx()) }
                    // Who each message was addressed to (small marks).
                    oldestFirst.forEachIndexed { i, e ->
                        for (a in e.to) laneIndex[key(a)]?.let { drawCircle(faint, 3.dp.toPx(), Offset(x(i), y(it))) }
                        for (a in e.cc) laneIndex[key(a)]?.let { drawCircle(faint, 3.dp.toPx(), Offset(x(i), y(it)), style = Stroke(1.dp.toPx())) }
                    }
                    // Reply lines.
                    oldestFirst.forEachIndexed { i, e ->
                        val p = tree.parentOf[e.id]?.let { indexOf[it] } ?: return@forEachIndexed
                        val lc = oldestFirst[p].from.firstOrNull()?.let { laneIndex[key(it)] } ?: return@forEachIndexed
                        val l = e.from.firstOrNull()?.let { laneIndex[key(it)] } ?: return@forEachIndexed
                        val from = Offset(x(p), y(lc))
                        val to = Offset(x(i), y(l))
                        val path = Path().apply {
                            moveTo(from.x, from.y)
                            val mid = (from.x + to.x) / 2
                            cubicTo(mid, from.y, mid, to.y, to.x, to.y)
                        }
                        val fork = e.id in tree.forks
                        drawPath(path, if (fork) accent else faint, style = Stroke(1.5.dp.toPx(), pathEffect = if (fork) PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) else null))
                    }
                    // Dots.
                    oldestFirst.forEachIndexed { i, e ->
                        val lane = e.from.firstOrNull()?.let { laneIndex[key(it)] } ?: return@forEachIndexed
                        val c = Offset(x(i), y(lane))
                        val color = lanes[lane].color
                        if (e.id in questionsBy) drawCircle(AMBER, 12.dp.toPx(), c, style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 3.5f))))
                        if (e.id in openIds) drawCircle(fg, 9.dp.toPx(), c, style = Stroke(2.dp.toPx()))
                        drawCircle(color, 6.dp.toPx(), c)
                        if (e.attachments.any(::isRealAttachment)) {
                            // A paper clip right of the dot ("v" dot for a new version).
                            val cx = c.x + 10.dp.toPx(); val cy = c.y
                            val clip = Path().apply {
                                moveTo(cx, cy + 4.dp.toPx()); lineTo(cx, cy - 3.dp.toPx())
                                cubicTo(cx, cy - 6.5.dp.toPx(), cx + 4.dp.toPx(), cy - 6.5.dp.toPx(), cx + 4.dp.toPx(), cy - 3.dp.toPx())
                                lineTo(cx + 4.dp.toPx(), cy + 3.dp.toPx())
                            }
                            drawPath(clip, muted, style = Stroke(1.4.dp.toPx()))
                            if (e.id in versions) drawCircle(accent, 2.5.dp.toPx(), Offset(cx + 7.dp.toPx(), cy + 5.dp.toPx()))
                        }
                        promiseBy[e.id]?.let { pr ->
                            val fx = c.x + 5.dp.toPx(); val fy = c.y - 20.dp.toPx()
                            drawLine(muted, Offset(fx, fy), Offset(fx, fy + 12.dp.toPx()), 1.4.dp.toPx())
                            val fill = when {
                                pr.followed != null -> GREEN
                                pr.due != null && pr.due!! < nowSec - 86_400 -> RED
                                else -> AMBER
                            }
                            drawPath(Path().apply { moveTo(fx, fy); lineTo(fx + 9.dp.toPx(), fy + 3.dp.toPx()); lineTo(fx, fy + 6.dp.toPx()); close() }, fill)
                        }
                        if (e.id in datesBy) {
                            val px = c.x - 10.dp.toPx(); val py = c.y - 20.dp.toPx()
                            drawPath(Path().apply {
                                moveTo(px, py + 11.dp.toPx())
                                cubicTo(px - 4.dp.toPx(), py + 7.dp.toPx(), px - 4.dp.toPx(), py + 4.dp.toPx(), px - 4.dp.toPx(), py + 4.dp.toPx())
                                arcTo(androidx.compose.ui.geometry.Rect(px - 4.dp.toPx(), py, px + 4.dp.toPx(), py + 8.dp.toPx()), 180f, 180f, false)
                                cubicTo(px + 4.dp.toPx(), py + 7.dp.toPx(), px, py + 11.dp.toPx(), px, py + 11.dp.toPx())
                                close()
                            }, accent.copy(alpha = 0.8f))
                        }
                    }
                }
            }
        }
        // The mini-map: the whole conversation in a strip, the part in view marked; tap to jump.
        val totalPx = with(density) { width.toPx() }
        if (hScroll.maxValue > 0 && totalPx > 0f) {
            val accent = tk.accent
            val heightPx = with(density) { height.toPx() }
            Canvas(
                Modifier.padding(top = 0.4.rem).fillMaxWidth().height(26.dp).clip(RoundedCornerShape(tk.radius * 0.4f)).background(tk.surface2)
                    .pointerInput(totalPx, viewWidth) {
                        detectTapGestures { p ->
                            val f = p.x / size.width
                            scope.launch { hScroll.animateScrollTo((f * totalPx - viewWidth / 2f).toInt().coerceIn(0, hScroll.maxValue)) }
                        }
                    },
            ) {
                val sx = size.width / totalPx
                val sy = size.height / heightPx
                oldestFirst.forEachIndexed { i, e ->
                    val lane = e.from.firstOrNull()?.let { laneIndex[key(it)] } ?: return@forEachIndexed
                    val c = Offset((left + step * i).toPx() * sx, (top + laneH * lane + laneH / 2).toPx() * sy)
                    drawCircle(lanes[lane].color, maxOf(2.dp.toPx(), laneH.toPx() / 3 * sy), c)
                }
                val vx = hScroll.value * sx
                val vw = viewWidth * sx
                drawRect(accent.copy(alpha = 0.12f), Offset(vx, 0f), androidx.compose.ui.geometry.Size(vw, size.height))
                drawRect(accent, Offset(vx, 0f), androidx.compose.ui.geometry.Size(vw, size.height), style = Stroke(1.dp.toPx()))
            }
        }
        held?.let { h -> HeldDetails(h, questionsBy[h.id].orEmpty(), promiseBy[h.id], h.id in versions) { held = null } }
        // Legend (ThreadMap.svelte's), wrapped; the card on the phone leaves it to the big map.
        if (big) FlowRow(Modifier.padding(top = 0.5.rem), horizontalArrangement = Arrangement.spacedBy(0.8.rem), verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
            LegendItem(tr("Answers an older message (a fork)")) { drawLine(tk.accent, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))) }
            LegendItem(tr("Addressed (hollow: Cc)")) { drawCircle(tk.faint, 3.dp.toPx()) }
            LegendItem(tr("Open question to you")) { drawCircle(AMBER, 5.5.dp.toPx(), style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))) }
            LegendItem(tr("Promise (green: they wrote again)")) {
                drawPath(Path().apply { moveTo(size.width * 0.3f, size.height * 0.2f); lineTo(size.width * 0.9f, size.height * 0.4f); lineTo(size.width * 0.3f, size.height * 0.6f); close() }, AMBER)
            }
        }
    }
}

private val AMBER = Color(0xFFF59E0B)
private val GREEN = Color(0xFF16A34A)
private val RED = Color(0xFFEF4444)

private fun isRealAttachment(a: dev.tern.core.model.Attachment) = a.cid == null || a.disposition == "attachment"

@Composable
private fun LegendItem(text: String, draw: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit) {
    val tk = LocalTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(14.dp), onDraw = draw)
        Spacer(Modifier.width(0.3.rem))
        Text(text, fontSize = 0.72.remSp, color = tk.muted)
    }
}

/** What a held dot stands for (the desktop's hover tip). */
@Composable
private fun HeldDetails(e: FullEmail, questions: List<String>, promise: dev.tern.core.text.DigestLine?, newVersion: Boolean, onClose: () -> Unit) {
    val tk = LocalTokens.current
    Column(
        Modifier.padding(top = 0.5.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radius / 2)).background(tk.surface2)
            .border(1.dp, tk.border, RoundedCornerShape(tk.radius / 2)).clickable(onClick = onClose).padding(0.6.rem),
        verticalArrangement = Arrangement.spacedBy(0.2.rem),
    ) {
        Text("${e.from.joinToString(", ") { it.display }} · ${shortDate(e.receivedAt)}", fontWeight = FontWeight.SemiBold, fontSize = 0.85.remSp)
        if (e.preview.isNotBlank()) Text(e.preview, color = tk.muted, fontSize = 0.8.remSp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        for (q in questions) Text("? $q", color = Color(0xFFD97706), fontSize = 0.8.remSp)
        promise?.let { p ->
            val text = "⚑ “${p.text}”" + (p.followed?.let { " · " + tr("wrote again {date}", "date" to shortDate(it)) } ?: "")
            Text(text, color = if (p.followed != null) GREEN else Color(0xFFD97706), fontSize = 0.8.remSp)
        }
        val names = e.attachments.filter(::isRealAttachment).mapNotNull { it.name }
        if (names.isNotEmpty()) Text("📎 " + names.joinToString(", ") + (if (newVersion) " · " + tr("a new version") else ""), color = tk.muted, fontSize = 0.8.remSp)
    }
}
