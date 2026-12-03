package dev.tern.beta.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import dev.tern.core.calendar.ParticipationStatus
import java.time.LocalDate
import java.time.LocalTime

private val HOUR = 52.dp

/** Things on a day (all-day ones by date, others by overlap). */
internal fun onDay(list: List<Occ>, d: LocalDate): List<Occ> {
    val s = dayStart(d)
    val e = dayStart(d.plusDays(1))
    val key = d.toString()
    return list.filter { o ->
        if (o.o.allDay) {
            val a = o.o.startDate ?: fromUnix(o.o.startUtc).toLocalDate().toString()
            val b = o.o.endDate ?: a
            a <= key && (key < b || a == b && a == key)
        } else o.o.startUtc < e && (o.o.endUtc > s || o.o.startUtc == o.o.endUtc && o.o.startUtc >= s)
    }
}

private fun title(o: Occ): String = when (o.kind) {
    OccKind.BIRTHDAY -> if (o.age != null) tr("{name} ({age})", "name" to o.o.title, "age" to o.age) else o.o.title
    else -> o.o.title.ifBlank { tr("(no title)") }
}

@Composable
private fun Chip(o: Occ, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = parseColor(o.color)
    val pending = o.myStatus == ParticipationStatus.NEEDS_ACTION
    Row(
        modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(4.dp))
            .background(if (o.o.allDay) c.copy(alpha = 0.85f) else c.copy(alpha = 0.14f))
            .then(if (pending) Modifier.border(1.dp, c, RoundedCornerShape(4.dp)) else Modifier)
            .clickable(onClick = onClick).padding(horizontal = 3.dp, vertical = 1.dp),
    ) {
        Text(
            title(o), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Clip,
            color = if (o.o.allDay) Color.White else LocalTokens.current.fg,
        )
    }
}

@Composable
internal fun MonthView(anchor: LocalDate, days: List<LocalDate>, occs: List<Occ>, onDay: (LocalDate) -> Unit, onOpen: (Occ) -> Unit) {
    val tk = LocalTokens.current
    val today = LocalDate.now()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth()) {
            days.take(7).forEach { d -> Text(weekdayShort(d), fontSize = 11.sp, color = tk.muted, modifier = Modifier.weight(1f).padding(4.dp)) }
        }
        days.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth().weight(1f)) {
                week.forEach { d ->
                    val list = onDay(occs, d)
                    Column(
                        Modifier.weight(1f).fillMaxHeight().border(0.5.dp, tk.border)
                            .background(if (d.month != anchor.month) tk.surface2.copy(alpha = 0.5f) else Color.Transparent)
                            .clickable { onDay(d) }.padding(2.dp),
                    ) {
                        val isToday = d == today
                        Box(
                            Modifier.size(22.dp).clip(CircleShape).background(if (isToday) tk.accent else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("${d.dayOfMonth}", fontSize = 12.sp, fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                                color = if (isToday) Color.White else if (d.month != anchor.month) tk.faint else tk.fg)
                        }
                        list.take(3).forEach { o -> Chip(o) { onOpen(o) } }
                        if (list.size > 3) Text(tr("+{n} more", "n" to list.size - 3), fontSize = 10.sp, color = tk.muted)
                    }
                }
            }
        }
    }
}

@Composable
internal fun AgendaView(days: List<LocalDate>, occs: List<Occ>, onOpen: (Occ) -> Unit) {
    val tk = LocalTokens.current
    val today = LocalDate.now()
    val withItems = days.map { it to onDay(occs, it) }.filter { it.second.isNotEmpty() }
    if (withItems.isEmpty()) {
        Hint(tr("Nothing planned in the next 30 days."), Modifier.padding(24.dp))
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
        items(withItems, key = { it.first.toString() }) { (d, list) ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                Column(Modifier.width(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${d.dayOfMonth}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (d == today) tk.accent else tk.fg)
                    Text(weekdayShort(d), fontSize = 12.sp, color = if (d == today) tk.accent else tk.muted)
                }
                Column(Modifier.weight(1f)) {
                    list.forEach { o ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { onOpen(o) }.padding(vertical = 7.dp, horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Swatch(o.color)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (o.o.allDay) tr("All day") else "${timeLabel(fromUnix(o.o.startUtc))} – ${timeLabel(fromUnix(o.o.endUtc))}",
                                    fontSize = 12.sp, color = tk.muted,
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        title(o) + if (o.o.location.isNotBlank()) " · ${o.o.location}" else "",
                                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                                        textDecoration = if (o.o.status == "cancelled") TextDecoration.LineThrough else null,
                                    )
                                    if (o.o.meeting != null) { Spacer(Modifier.width(6.dp)); TernIcon("video", tr("Video call"), size = 13.dp, tint = tk.muted) }
                                }
                            }
                            if (o.myStatus == ParticipationStatus.NEEDS_ACTION) {
                                Text(tr("Invitation"), fontSize = 11.sp, color = tk.accent, modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(tk.accentSoft).padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A placed timed event in a day column. */
private data class Placed(val o: Occ, val top: Float, val height: Float, val col: Int, val cols: Int)

/** Side-by-side columns for overlapping events (greedy, per cluster). */
private fun layout(list: List<Occ>, d: LocalDate): List<Placed> {
    val s = dayStart(d)
    val e = dayStart(d.plusDays(1))
    val timed = list.filter { !it.o.allDay }.sortedWith(compareBy({ it.o.startUtc }, { -it.o.endUtc }))
    val out = mutableListOf<Placed>()
    var cluster = mutableListOf<Pair<Occ, Int>>()
    var colsEnd = mutableListOf<Long>()
    var clusterEnd = Long.MIN_VALUE
    fun flush() {
        val n = colsEnd.size.coerceAtLeast(1)
        for ((o, c) in cluster) {
            val a = maxOf(o.o.startUtc, s)
            val b = minOf(maxOf(o.o.endUtc, o.o.startUtc + 15 * 60), e)
            out += Placed(o, (a - s) / 3600f, ((b - a) / 3600f).coerceAtLeast(0.4f), c, n)
        }
        cluster = mutableListOf(); colsEnd = mutableListOf()
    }
    for (o in timed) {
        val end = maxOf(o.o.endUtc, o.o.startUtc + 15 * 60)
        if (o.o.startUtc >= clusterEnd && cluster.isNotEmpty()) flush()
        val free = colsEnd.indexOfFirst { it <= o.o.startUtc }
        val col = if (free >= 0) free.also { colsEnd[it] = end } else colsEnd.size.also { colsEnd += end }
        cluster += o to col
        clusterEnd = if (cluster.size == 1) end else maxOf(clusterEnd, end)
    }
    if (cluster.isNotEmpty()) flush()
    return out
}

@Composable
internal fun TimeGrid(
    days: List<LocalDate>, occs: List<Occ>, onOpen: (Occ) -> Unit, onDayHeader: (LocalDate) -> Unit,
    onEmpty: (LocalDate, Int) -> Unit, onEmptyAllDay: (LocalDate) -> Unit,
) {
    val tk = LocalTokens.current
    val today = LocalDate.now()
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val hourPx = with(density) { HOUR.toPx() }
    LaunchedEffect(Unit) { scroll.scrollTo((hourPx * 7.5f).toInt()) }
    val gutter = 44.dp
    Column(Modifier.fillMaxSize()) {
        if (days.size > 1) {
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(gutter))
                days.forEach { d ->
                    Column(Modifier.weight(1f).clickable { onDayHeader(d) }.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(weekdayShort(d), fontSize = 11.sp, color = if (d == today) tk.accent else tk.muted)
                        Text("${d.dayOfMonth}", fontWeight = FontWeight.SemiBold, color = if (d == today) tk.accent else tk.fg)
                    }
                }
            }
        }
        // All-day row.
        Row(Modifier.fillMaxWidth().border(0.5.dp, tk.border)) {
            Box(Modifier.width(gutter).padding(4.dp)) { Text(tr("all day"), fontSize = 10.sp, color = tk.muted) }
            days.forEach { d ->
                Column(Modifier.weight(1f).heightIn(min = 26.dp).pointerInput(d) { detectTapGestures { onEmptyAllDay(d) } }.padding(1.dp)) {
                    onDay(occs, d).filter { it.o.allDay }.forEach { o -> Chip(o) { onOpen(o) } }
                }
            }
        }
        Row(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)) {
            Column(Modifier.width(gutter)) {
                (0 until 24).forEach { h ->
                    Box(Modifier.height(HOUR).fillMaxWidth()) {
                        if (h > 0) Text(hourLabel(h), fontSize = 10.sp, color = tk.muted, softWrap = false, maxLines = 1, modifier = Modifier.padding(start = 4.dp).offset(y = (-7).dp))
                    }
                }
            }
            days.forEach { d ->
                val placed = remember(occs, d) { layout(onDay(occs, d), d) }
                BoxWithConstraints(
                    Modifier.weight(1f).height(HOUR * 24).border(0.25.dp, tk.border)
                        .pointerInput(d) {
                            detectTapGestures { p ->
                                // Tap on an empty slot: a new event at that half hour.
                                val minutes = ((p.y / hourPx) * 60).toInt() / 30 * 30
                                onEmpty(d, minutes.coerceIn(0, 23 * 60 + 30))
                            }
                        },
                ) {
                    (1 until 24).forEach { h ->
                        Box(Modifier.offset(y = HOUR * h).fillMaxWidth().height(0.5.dp).background(tk.border))
                    }
                    if (d == today) {
                        val now = java.time.LocalTime.now()
                        Box(Modifier.offset(y = HOUR * (now.hour + now.minute / 60f)).fillMaxWidth().height(2.dp).background(tk.danger))
                    }
                    val w = maxWidth
                    placed.forEach { p ->
                        val c = parseColor(p.o.color)
                        val declined = p.o.myStatus == ParticipationStatus.DECLINED
                        Column(
                            Modifier.offset(x = w * p.col / p.cols + 1.dp, y = HOUR * p.top)
                                .width(w / p.cols - 2.dp).height(HOUR * p.height - 2.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (declined) Color.Transparent else c.copy(alpha = if (p.o.myStatus == ParticipationStatus.NEEDS_ACTION) 0.12f else 0.22f))
                                .border(1.dp, c.copy(alpha = if (declined) 0.6f else 0f), RoundedCornerShape(6.dp))
                                .clickable { onOpen(p.o) },
                        ) {
                            Row {
                                Box(Modifier.width(3.dp).fillMaxHeight().background(c))
                                Column(Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
                                    Text(title(p.o), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        textDecoration = if (declined || p.o.o.status == "cancelled") TextDecoration.LineThrough else null)
                                    if (p.height > 0.65f) {
                                        Text(timeLabel(fromUnix(p.o.o.startUtc)) + if (p.o.o.location.isNotBlank()) " · ${p.o.o.location}" else "",
                                            fontSize = 11.sp, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Hour labels in the gutter: "8 AM" or "08:00", never wrapped. */
private fun hourLabel(h: Int): String {
    val twelve = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, dev.tern.beta.ui.I18n.locale).let { it is java.text.SimpleDateFormat && it.toPattern().contains('a') }
    return if (twelve) java.time.LocalTime.of(h, 0).format(java.time.format.DateTimeFormatter.ofPattern("h a", dev.tern.beta.ui.I18n.locale))
    else "%02d:00".format(h)
}
