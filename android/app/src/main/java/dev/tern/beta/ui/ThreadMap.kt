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
 * message was addressed to. Tap a dot to open that message.
 */

private const val ME = "\u0000me"

private class Lane(val id: String, val name: String, val color: Color, var wrote: Boolean, var count: Int, var first: Int, var last: Int)

@Composable
fun ThreadMapDialog(oldestFirst: List<FullEmail>, own: Set<String>, openIds: Set<String>, onOpen: (String) -> Unit, onDismiss: () -> Unit) {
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

    val laneH = 40.dp
    val step = 56.dp
    val top = 28.dp
    val left = 24.dp
    val width = left * 2 + step * maxOf(0, oldestFirst.size - 1)
    val height = top + laneH * lanes.size + 10.dp

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(16.dp)
        Column(Modifier.fillMaxWidth(0.96f).heightIn(max = 600.dp).clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(1.rem)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TernIcon("branches", null, size = 16.dp, tint = tk.accent)
                Spacer(Modifier.width(0.5.rem))
                Text(tr("Thread map"), fontWeight = FontWeight.Bold, fontSize = 1.1.remSp, modifier = Modifier.weight(1f))
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(50)).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                    TernIcon("close", tr("Close"), tint = tk.muted)
                }
            }
            Text(tn("{n} message", "{n} messages", oldestFirst.size), color = tk.muted, fontSize = 0.82.remSp)
            Spacer(Modifier.height(0.6.rem))
            Row(Modifier.verticalScroll(rememberScrollState())) {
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
                Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                    val faint = tk.faint
                    val border = tk.border
                    val accent = tk.accent
                    val fg = tk.fg
                    Canvas(
                        Modifier.size(width, height).pointerInput(oldestFirst, lanes) {
                            detectTapGestures { p ->
                                var best: String? = null
                                var bestD = Float.MAX_VALUE
                                oldestFirst.forEachIndexed { i, e ->
                                    val lane = e.from.firstOrNull()?.let { laneIndex[key(it)] } ?: return@forEachIndexed
                                    val c = Offset((left + step * i).toPx(), (top + laneH * lane + laneH / 2).toPx())
                                    val d = (c - p).getDistance()
                                    if (d < bestD) { bestD = d; best = e.id }
                                }
                                if (best != null && bestD < 28.dp.toPx()) onOpen(best!!)
                            }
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
                            if (e.id in openIds) drawCircle(fg, 9.dp.toPx(), c, style = Stroke(2.dp.toPx()))
                            drawCircle(color, 6.dp.toPx(), c)
                            if (e.attachments.any { it.cid == null || it.disposition == "attachment" }) drawCircle(color, 2.dp.toPx(), Offset(c.x + 9.dp.toPx(), c.y - 9.dp.toPx()))
                        }
                    }
                }
            }
        }
    }
}
