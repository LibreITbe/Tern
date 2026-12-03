package dev.tern.beta.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.rem
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt

/*
 * Touch editing in the week / day grid (CalendarView.svelte `evDown/evMove/evUp` and
 * `touchGrid`): long press + drag moves an own event in a writable calendar (in the week
 * view also to another day), from its bottom edge it resizes; long press + drag on an
 * empty slot marks a range for a new event. Times snap to 15 minutes.
 */

private const val SNAP = 15

private fun snap(minutes: Float): Int = (minutes / SNAP).roundToInt() * SNAP

/** An event being moved or resized: the finger's travel so far. */
internal data class EventDragState(val key: String, val resize: Boolean, val dx: Float, val dy: Float, val hourPx: Float, val colPx: Float) {
    fun minutes(): Int = snap(dy / hourPx * 60f)
    fun days(): Int = if (resize || colPx <= 0f) 0 else (dx / colPx).roundToInt()
    fun moveHours(): Float = if (resize) 0f else minutes() / 60f
    fun resizeHours(): Float = if (resize) minutes() / 60f else 0f
    fun dxDp(density: Density): Dp = with(density) { (days() * colPx).toDp() }
}

/** A range being marked for a new event (minutes of the day). */
internal data class RangeState(val day: LocalDate, val start: Int, val end: Int)

/** What the grid is dragging now (one at a time). */
internal class GridDrag {
    var event by mutableStateOf<EventDragState?>(null)
    var range by mutableStateOf<RangeState?>(null)
    var haptic: HapticFeedback? = null
    private var endedAt = 0L

    fun ended() { endedAt = System.currentTimeMillis() }

    /** A drag just ended: the tap that may follow is not a new event. */
    fun justEnded() = System.currentTimeMillis() - endedAt < 600
}

/** Where a moved / resized occurrence ends up (unix seconds), or null when unchanged. */
internal fun dropped(o: Occ, st: EventDragState): Pair<Long, Long>? {
    val zone = ZoneId.systemDefault()
    val m = st.minutes().toLong()
    val days = st.days().toLong()
    if (m == 0L && days == 0L) return null
    return if (st.resize) {
        val end = Instant.ofEpochSecond(o.o.endUtc).atZone(zone).plusMinutes(m).toEpochSecond()
        o.o.startUtc to maxOf(end, o.o.startUtc + SNAP * 60L)
    } else {
        val start = Instant.ofEpochSecond(o.o.startUtc).atZone(zone).plusDays(days).plusMinutes(m).toEpochSecond()
        start to start + (o.o.endUtc - o.o.startUtc)
    }
}

/** Long press + drag on an event block (only when [enabled]). */
internal fun Modifier.eventDrag(
    o: Occ, day: LocalDate, enabled: Boolean, hourPx: Float, colPx: Float, drag: GridDrag, onMove: (Occ, Long, Long) -> Unit,
): Modifier = if (!enabled) this else pointerInput(o.key, day, o.o.startUtc, o.o.endUtc, colPx) {
    detectDragGesturesAfterLongPress(
        onDragStart = { off ->
            drag.haptic?.performHapticFeedback(HapticFeedbackType.LongPress)
            // The bottom edge resizes (bigger than the desktop's 7 px: fingers).
            drag.event = EventDragState(o.key, off.y > size.height - 14.dp.toPx() && size.height > 28.dp.toPx(), 0f, 0f, hourPx, colPx)
        },
        onDrag = { change, amount ->
            change.consume()
            drag.event = drag.event?.let { it.copy(dx = it.dx + amount.x, dy = it.dy + amount.y) }
        },
        onDragEnd = {
            val st = drag.event
            drag.event = null
            drag.ended()
            if (st != null) dropped(o, st)?.let { (s, e) -> onMove(o, s, e) }
        },
        onDragCancel = { drag.event = null },
    )
}

/**
 * Long press + drag on an empty part of a day column: a range for a new event. [covers]:
 * is (x, y) on an event (then the event's own gesture wins).
 */
internal fun Modifier.rangeGesture(
    day: LocalDate, covers: (Float, Float, Float) -> Boolean, hourPx: Float, drag: GridDrag, onRange: (LocalDate, Int, Int) -> Unit,
): Modifier = pointerInput(day, covers) {
    var skip = false
    var anchor = 0
    var y = 0f
    detectDragGesturesAfterLongPress(
        onDragStart = { off ->
            skip = covers(off.x, off.y, size.width.toFloat())
            if (skip) return@detectDragGesturesAfterLongPress
            drag.haptic?.performHapticFeedback(HapticFeedbackType.LongPress)
            y = off.y
            anchor = (snap(y / hourPx * 60f - SNAP / 2f)).coerceIn(0, 24 * 60 - 30)
            drag.range = RangeState(day, anchor, anchor + 30)
        },
        onDrag = { change, amount ->
            if (skip) return@detectDragGesturesAfterLongPress
            change.consume()
            y += amount.y
            val m = snap(y / hourPx * 60f).coerceIn(0, 24 * 60)
            drag.range = if (m >= anchor) RangeState(day, anchor, maxOf(m, anchor + SNAP)) else RangeState(day, m, anchor + 30)
        },
        onDragEnd = {
            val r = drag.range
            drag.range = null
            if (skip) return@detectDragGesturesAfterLongPress
            drag.ended()
            if (r != null) onRange(r.day, r.start, minOf(r.end, 24 * 60))
        },
        onDragCancel = { drag.range = null },
    )
}

/** The range being marked: a tinted box with its times. */
@Composable
internal fun RangePreview(r: RangeState, width: Dp, hour: Dp) {
    val tk = LocalTokens.current
    Box(
        Modifier.offset(x = 2.dp, y = hour * (r.start / 60f)).width(width - 4.dp).height(hour * ((r.end - r.start) / 60f))
            .background(tk.accent.copy(alpha = 0.22f), RoundedCornerShape(6.dp)).border(1.5.dp, tk.accent, RoundedCornerShape(6.dp))
            .padding(horizontal = 0.35.rem, vertical = 0.15.rem),
    ) {
        Text(
            "${timeLabel(LocalTime.of(r.start / 60 % 24, r.start % 60))} – ${timeLabel(LocalTime.of(r.end / 60 % 24, r.end % 60))}",
            fontSize = 10.6.sp, fontWeight = FontWeight.Bold, color = tk.fg,
        )
    }
}

/** Saves a moved / resized occurrence: the event's own zone, one instance of a repeating one. */
internal suspend fun moveOccurrence(snap: CalSnapshot, o: Occ, startUtc: Long, endUtc: Long) {
    val base = snap.event(o.account, o.o.eventId)?.json ?: return
    val rid = o.o.recurrenceId
    val inst = if (rid != null) CalendarData.instanceJson(base, rid) else base
    val ev = dev.tern.core.calendar.eventFromJson(inst).let { e ->
        if (rid != null) e.copy(recurrence = dev.tern.core.calendar.eventFromJson(base).recurrence) else e
    }
    val zone = ev.timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
    val start = Instant.ofEpochSecond(startUtc).atZone(zone).toLocalDateTime().format(LOCAL)
    val edited = ev.copy(start = start, durationSecs = endUtc - startUtc)
    CalendarData.updateEvent(o.account, base, edited, rid, notify = ev.participants.isNotEmpty())
}

/** Own timed events in writable calendars can be dragged (not invitations, birthdays, due tasks). */
internal fun draggable(snap: CalSnapshot, o: Occ): Boolean =
    o.kind == OccKind.EVENT && o.myStatus == null && !o.o.allDay && snap.calendar(o.account, o.calendarId)?.cal?.mayWrite == true
