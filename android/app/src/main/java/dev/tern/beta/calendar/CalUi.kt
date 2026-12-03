package dev.tern.beta.calendar

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

// Small shared pieces of the calendar screens: dates as the desktop writes them,
// a select, swatches and buttons in the app's look.

internal val zone: ZoneId get() = ZoneId.systemDefault()
internal fun dayStart(d: LocalDate): Long = d.atStartOfDay(zone).toEpochSecond()
internal fun fromUnix(t: Long): ZonedDateTime = Instant.ofEpochSecond(t).atZone(zone)
internal fun weekStart(d: LocalDate): LocalDate = d.minusDays((d.dayOfWeek.value - 1).toLong())

internal fun fmt(pattern: String) = DateTimeFormatter.ofPattern(pattern, I18n.locale)
internal fun timeLabel(t: ZonedDateTime): String = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(I18n.locale).format(t)
internal fun timeLabel(t: LocalTime): String = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(I18n.locale).format(t)
internal fun monthTitle(d: LocalDate): String = fmt("LLLL yyyy").format(d).replaceFirstChar { it.titlecase(I18n.locale) }
internal fun dayTitle(d: LocalDate): String = fmt("EEEE d MMMM").format(d).replaceFirstChar { it.titlecase(I18n.locale) }
internal fun shortDay(d: LocalDate): String = fmt("EEE d MMM yyyy").format(d)
internal fun weekdayShort(d: LocalDate): String = fmt("EEE").format(d)
internal fun dateLabel(d: LocalDate): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(I18n.locale).format(d)

/** "Thursday 3 December · 10:00 – 11:00", as the desktop's detail line. */
internal fun whenText(o: Occ): String {
    val r = o.o
    if (r.allDay) {
        val s = r.startDate?.let { LocalDate.parse(it) } ?: fromUnix(r.startUtc).toLocalDate()
        val e = r.endDate?.let { LocalDate.parse(it).minusDays(1) } ?: s
        return if (e <= s) "${dayTitle(s)} · ${tr("All day")}" else "${dayTitle(s)} – ${dayTitle(e)}"
    }
    val s = fromUnix(r.startUtc)
    val e = fromUnix(r.endUtc)
    return if (s.toLocalDate() == e.toLocalDate()) "${dayTitle(s.toLocalDate())} · ${timeLabel(s)} – ${timeLabel(e)}"
    else "${dayTitle(s.toLocalDate())} ${timeLabel(s)} – ${dayTitle(e.toLocalDate())} ${timeLabel(e)}"
}

internal fun openLink(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** A calendar's colour dot. */
@Composable
internal fun Swatch(color: String, size: Int = 10) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(parseColor(color)))
}

/** A plain button in the desktop's "ghost" style. */
@Composable
internal fun Ghost(label: String, icon: String? = null, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val tk = LocalTokens.current
    TextButton(onClick, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = if (danger) tk.danger else tk.fg)) {
        if (icon != null) { TernIcon(icon, null, size = 16.dp); Spacer(Modifier.width(6.dp)) }
        Text(label)
    }
}

/** The desktop's primary button (accent gradient). */
@Composable
internal fun Primary(label: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Box(
        modifier.clip(RoundedCornerShape(tk.radius)).background(if (enabled) primaryBrush() else androidx.compose.ui.graphics.SolidColor(tk.border))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontWeight = FontWeight.SemiBold) }
}

/** The desktop's secondary button (outlined). */
@Composable
internal fun Secondary(label: String, selected: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Box(
        modifier.clip(RoundedCornerShape(tk.radius))
            .background(if (selected) tk.accent else tk.surface)
            .border(1.dp, if (selected) tk.accent else tk.border, RoundedCornerShape(tk.radius))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (selected) Color.White else tk.fg, fontWeight = FontWeight.Medium, maxLines = 1) }
}

/** A `<select>`: the chosen label, a menu of options. */
@Composable
internal fun <T> Select(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, enabled: Boolean = true, onPick: (T) -> Unit) {
    val tk = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier.clip(RoundedCornerShape(tk.radius)).border(1.dp, tk.border, RoundedCornerShape(tk.radius)).background(tk.surface)
                .clickable(enabled = enabled) { open = true }.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(options.firstOrNull { it.first == selected }?.second ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(6.dp))
            TernIcon("chevron", null, size = 14.dp, tint = tk.muted)
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { (v, l) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; onPick(v) }) }
        }
    }
}

/** A muted hint line. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, color = LocalTokens.current.muted, fontSize = 13.sp, modifier = modifier)
}

/** A row with a leading icon, as the editor's rows. */
@Composable
internal fun IconRow(icon: String, top: Boolean = false, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = if (top) Alignment.Top else Alignment.CenterVertically) {
        TernIcon(icon, null, size = 18.dp, tint = LocalTokens.current.muted, modifier = Modifier.padding(top = if (top) 10.dp else 0.dp))
        Spacer(Modifier.width(12.dp))
        content()
    }
}

internal val STATUS_LABEL = mapOf(
    "accepted" to "Going", "tentative" to "Maybe", "declined" to "Not going", "needs-action" to "Not answered", "delegated" to "Delegated",
)

internal fun statusColor(s: String): Color = when (s) {
    "accepted" -> Color(0xFF16A34A)
    "tentative" -> Color(0xFFD97706)
    "declined" -> Color(0xFFDC2626)
    else -> Color(0xFF94A3B8)
}
