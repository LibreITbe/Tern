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
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.HorizontalDivider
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

private val HOUR = 48.dp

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

/** Birthdays and Due rows carry their full title ("{name} turns {age}", "Task: {title}", …). */
private fun title(o: Occ): String = o.o.title.ifBlank { tr("(no title)") }

/** A month cell's or all-day row's chip (`.chip`; `.chip.all` = tinted, no edge). */
@Composable
private fun Chip(o: Occ, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val c = parseColor(o.color)
    val pending = o.myStatus == ParticipationStatus.NEEDS_ACTION
    val all = o.o.allDay
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp))
            .background(if (all) c.copy(alpha = 0.22f) else Color.Transparent)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!all) Box(Modifier.width(3.dp).height(15.dp).background(if (pending) c.copy(alpha = 0.5f) else c))
        Text(
            buildAnnotatedString {
                if (!all) withStyle(SpanStyle(color = tk.muted)) { append(timeLabel(fromUnix(o.o.startUtc)) + " ") }
                append(title(o))
            },
            fontSize = 10.9.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false,
            color = tk.fg, modifier = Modifier.padding(horizontal = 0.4.rem, vertical = 0.1.rem),
        )
    }
}

@Composable
internal fun MonthView(anchor: LocalDate, days: List<LocalDate>, occs: List<Occ>, onDay: (LocalDate) -> Unit, onOpen: (Occ) -> Unit) {
    val tk = LocalTokens.current
    val today = LocalDate.now()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth()) {
            days.take(7).forEach { d ->
                Text(weekdayShort(d).uppercase(I18n.locale), fontSize = 10.9.sp, fontWeight = FontWeight.SemiBold, color = tk.faint, maxLines = 1,
                    modifier = Modifier.weight(1f).padding(horizontal = 0.6.rem, vertical = 0.4.rem))
            }
        }
        HorizontalDivider(color = tk.border)
        days.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth().weight(1f)) {
                week.forEach { d ->
                    val list = onDay(occs, d)
                    val other = d.month != anchor.month
                    Box(Modifier.weight(1f).fillMaxHeight().background(if (other) tk.surface2 else Color.Transparent)) {
                        Column(
                            Modifier.fillMaxSize().clipToBounds().padding(0.25.rem),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            val isToday = d == today
                            Box(
                                Modifier.widthIn(min = 1.6.rem).clip(RoundedCornerShape(999.dp)).background(if (isToday) tk.accent else Color.Transparent)
                                    .clickable { onDay(d) }.padding(horizontal = 0.35.rem, vertical = 0.1.rem),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("${d.dayOfMonth}", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
                                    color = if (isToday) Color.White else if (other) tk.faint else tk.fg)
                            }
                            list.take(3).forEach { o -> Chip(o) { onOpen(o) } }
                            if (list.size > 3) Text(tr("+{n} more", "n" to list.size - 3), fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = tk.muted,
                                modifier = Modifier.clickable { onDay(d) }.padding(horizontal = 0.4.rem))
                        }
                        // `.cell` borders: right and bottom.
                        Box(Modifier.align(Alignment.CenterEnd).width(1.dp).fillMaxHeight().background(tk.border))
                        Box(Modifier.align(Alignment.BottomCenter).height(1.dp).fillMaxWidth().background(tk.border))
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
        Text(tr("Nothing planned in the next 30 days."), color = tk.muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(2.rem))
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 1.rem, end = 1.rem, top = 0.5.rem, bottom = 1.rem)) {
        items(withItems, key = { it.first.toString() }) { (d, list) ->
            Column {
                Row(Modifier.fillMaxWidth().padding(vertical = 0.6.rem)) {
                    Column(Modifier.width(4.rem), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("${d.dayOfMonth}", fontSize = 17.9.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold, color = if (d == today) tk.accent else tk.fg)
                        Text(weekdayShort(d), fontSize = 11.2.sp, color = tk.muted)
                    }
                    Spacer(Modifier.width(0.8.rem))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        list.forEach { o ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { onOpen(o) }.padding(horizontal = 0.6.rem, vertical = 0.4.rem),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Swatch(o.color, 9)
                                Spacer(Modifier.width(0.7.rem))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        if (o.o.allDay) tr("All day") else "${timeLabel(fromUnix(o.o.startUtc))} – ${timeLabel(fromUnix(o.o.endUtc))}",
                                        fontSize = 12.3.sp, color = tk.muted,
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            buildAnnotatedString {
                                                append(title(o))
                                                if (o.o.location.isNotBlank()) withStyle(SpanStyle(color = tk.muted, fontSize = 11.9.sp)) { append(" · ${o.o.location}") }
                                            },
                                            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                                            textDecoration = if (o.o.status == "cancelled") TextDecoration.LineThrough else null,
                                        )
                                        if (o.o.meeting != null) { Spacer(Modifier.width(0.4.rem)); TernIcon("video", tr("Video call"), size = 13.dp, tint = tk.muted) }
                                    }
                                }
                                if (o.myStatus == ParticipationStatus.NEEDS_ACTION) {
                                    Spacer(Modifier.width(0.4.rem))
                                    Text(tr("Invitation"), fontSize = 10.5.sp, color = tk.fg, modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(tk.accentSoft).padding(horizontal = 0.5.rem, vertical = 1.dp))
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = tk.border)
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
    /** Long press + drag: may this event be moved / resized ([GridDrag]), and where it went. */
    canDrag: (Occ) -> Boolean = { false }, onMove: (Occ, Long, Long) -> Unit = { _, _, _ -> },
    /** Long press + drag on an empty slot: a new event over that range (minutes of the day). */
    onRange: (LocalDate, Int, Int) -> Unit = { d, a, _ -> onEmpty(d, a) },
) {
    val drag = remember { GridDrag() }
    drag.haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val tk = LocalTokens.current
    val today = LocalDate.now()
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val hourPx = with(density) { HOUR.toPx() }
    // Open where it matters: the current time (a third from the top) when today is shown, else
    // the first timed event of these days, else 7:00.
    val showsToday = today in days
    LaunchedEffect(showsToday, days.firstOrNull()) {
        snapshotFlow { scroll.maxValue }.first { it > 0 && it < Int.MAX_VALUE }
        val view = scroll.viewportSize.toFloat()
        val target = if (showsToday) {
            val now = java.time.LocalTime.now()
            (now.hour + now.minute / 60f) * hourPx - view / 3f
        } else {
            val first = days.flatMap { d -> onDay(occs, d).filter { !it.o.allDay } }
                .minOfOrNull { o -> java.time.Instant.ofEpochSecond(o.o.startUtc).atZone(java.time.ZoneId.systemDefault()).toLocalTime().let { it.hour + it.minute / 60f } }
            (minOf(first ?: 7f, 7f) * hourPx) - hourPx / 2f
        }
        scroll.scrollTo(target.toInt().coerceIn(0, scroll.maxValue))
    }
    val gutter = 3.5.rem
    val line = tk.border.copy(alpha = tk.border.alpha * 0.7f)
    Column(Modifier.fillMaxSize()) {
        // `.wk-head`: weekday over the day number (also for a single day).
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(gutter))
            days.forEach { d ->
                Column(Modifier.weight(1f).clickable { onDayHeader(d) }.padding(vertical = 0.35.rem), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(weekdayShort(d), fontSize = 11.2.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, color = tk.muted, maxLines = 1)
                    Text("${d.dayOfMonth}", fontSize = 15.1.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold, color = if (d == today) tk.accent else tk.fg)
                }
            }
        }
        HorizontalDivider(color = tk.border)
        // `.wk-allday`.
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).background(tk.surface2)) {
            Text(tr("all day"), fontSize = 9.8.sp, color = tk.faint, textAlign = TextAlign.End, maxLines = 1,
                modifier = Modifier.width(gutter).padding(horizontal = 0.4.rem, vertical = 0.3.rem))
            days.forEach { d ->
                Row(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.width(1.dp).fillMaxHeight().background(tk.border))
                    Column(
                        Modifier.weight(1f).heightIn(min = 1.6.rem).pointerInput(d) { detectTapGestures { onEmptyAllDay(d) } }.padding(2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        onDay(occs, d).filter { it.o.allDay }.forEach { o -> Chip(o) { onOpen(o) } }
                    }
                }
            }
        }
        HorizontalDivider(color = tk.border)
        Row(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)) {
            Column(Modifier.width(gutter)) {
                (0 until 24).forEach { h ->
                    Box(Modifier.height(HOUR).fillMaxWidth()) {
                        if (h > 0) Text(hourLabel(h), fontSize = 9.8.sp, color = tk.faint, softWrap = false, maxLines = 1, textAlign = TextAlign.End,
                            modifier = Modifier.fillMaxWidth().padding(end = 0.4.rem).offset(y = (-6).dp))
                    }
                }
            }
            days.forEach { d ->
                val placed = remember(occs, d) { layout(onDay(occs, d), d) }
                // Is a point (px, in a column [w] wide) on an event? Then its own gesture wins.
                val covers = remember(placed) {
                    { x: Float, y: Float, w: Float -> placed.any { p -> x >= w * p.col / p.cols && x <= w * (p.col + 1) / p.cols && y >= p.top * hourPx && y <= (p.top + p.height) * hourPx } }
                }
                BoxWithConstraints(
                    Modifier.weight(1f).height(HOUR * 24)
                        .pointerInput(d) {
                            detectTapGestures { p ->
                                if (drag.justEnded()) return@detectTapGestures
                                // Tap on an empty slot: a new event at that half hour.
                                val minutes = ((p.y / hourPx) * 60).toInt() / 30 * 30
                                onEmpty(d, minutes.coerceIn(0, 23 * 60 + 30))
                            }
                        }
                        .rangeGesture(d, covers, hourPx, drag, onRange),
                ) {
                    Box(Modifier.width(1.dp).fillMaxHeight().background(tk.border))
                    (0 until 24).forEach { h ->
                        Box(Modifier.offset(y = HOUR * h).fillMaxWidth().height(1.dp).background(line))
                    }
                    val w = maxWidth
                    drag.range?.takeIf { it.day == d }?.let { r -> RangePreview(r, w, HOUR) }
                    placed.forEach { p ->
                        val c = parseColor(p.o.color)
                        val declined = p.o.myStatus == ParticipationStatus.DECLINED
                        val pending = p.o.myStatus == ParticipationStatus.NEEDS_ACTION
                        val surface = tk.surface.copy(alpha = 1f)
                        val moving = drag.event?.takeIf { it.key == p.o.key }
                        val heightDp = HOUR * (p.height + (moving?.resizeHours() ?: 0f)).coerceAtLeast(0.25f) - 2.dp
                        Row(
                            // The gesture sits at the event's place; while dragging only what's drawn moves.
                            Modifier.offset(x = w * p.col / p.cols + 2.dp, y = HOUR * p.top)
                                .width(w / p.cols - 4.dp)
                                .eventDrag(p.o, d, canDrag(p.o), hourPx, with(density) { w.toPx() }, drag, onMove)
                                .offset(x = moving?.dxDp(density) ?: 0.dp, y = HOUR * (moving?.moveHours() ?: 0f))
                                .height(heightDp)
                                .alpha(if (declined) 0.5f else if (moving != null) 0.85f else 1f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(lerp(surface, c, if (pending) 0.14f else if (moving != null) 0.35f else 0.2f))
                                .clickable { onOpen(p.o) },
                        ) {
                            Box(Modifier.width(3.dp).fillMaxHeight().background(c))
                            Column(Modifier.padding(horizontal = 0.35.rem, vertical = 0.15.rem)) {
                                Text(title(p.o), fontSize = 10.6.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = tk.fg, textDecoration = if (declined || p.o.o.status == "cancelled") TextDecoration.LineThrough else null)
                                if (heightDp > 34.dp) {
                                    Text(timeLabel(fromUnix(moving?.let { dropped(p.o, it)?.first } ?: p.o.o.startUtc)) + if (p.o.o.location.isNotBlank()) " · ${p.o.o.location}" else "",
                                        fontSize = 10.6.sp, lineHeight = 14.sp, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (d == today) {
                        val now = java.time.LocalTime.now()
                        val y = HOUR * (now.hour + now.minute / 60f)
                        Box(Modifier.offset(y = y - 1.dp).fillMaxWidth().height(2.dp).background(tk.danger))
                        Box(Modifier.offset(x = (-4).dp, y = y - 5.dp).size(8.dp).clip(CircleShape).background(tk.danger))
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
