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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.Dp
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

/** `--radius-sm` of the current look (app.css). */
internal val Tokens.radiusSm: androidx.compose.ui.unit.Dp
    get() = when (Looks.style.value) { Style.GLASS -> 10.dp; Style.AURORA -> 12.dp; else -> 8.dp }

/** app.css `button.ghost`: transparent, muted, weight 500 (optionally an icon, or red for deleting). */
@Composable
internal fun Ghost(label: String, icon: String? = null, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val color = (if (danger) tk.danger else tk.muted).let { if (enabled) it else it.copy(alpha = it.alpha * 0.55f) }
    Row(
        Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 0.55.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 16.dp, tint = color); Spacer(Modifier.width(0.4.rem)) }
        Text(label, color = color, fontWeight = FontWeight.Medium)
    }
}

/** An icon-only `button.ghost` (toolbar arrows, the menu button). */
@Composable
internal fun GhostIcon(icon: String, label: String, modifier: Modifier = Modifier, size: Dp = 18.dp, tint: Color = LocalTokens.current.muted, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(LocalTokens.current.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.55.rem, vertical = 0.4.rem),
        contentAlignment = Alignment.Center,
    ) { TernIcon(icon, label, size = size, tint = tint) }
}

/** app.css `button`: the primary gradient, white, weight 600. */
@Composable
internal fun Primary(label: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Box(
        modifier.alpha(if (enabled) 1f else 0.55f).clip(RoundedCornerShape(tk.radiusSm)).background(primaryBrush())
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 1.rem, vertical = 0.5.rem),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

/** app.css `button.secondary` (surface, border, weight 500); [selected] = a pressed choice in the primary look. */
@Composable
internal fun Secondary(label: String, selected: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    Box(
        modifier.alpha(if (enabled) 1f else 0.55f).clip(shape)
            .then(if (selected) Modifier.background(primaryBrush()) else Modifier.background(tk.surface).border(1.dp, tk.border, shape))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 1.rem, vertical = 0.5.rem),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (selected) Color.White else tk.fg, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1) }
}

/** app.css `.segmented`: a well with equal buttons; the chosen one is a raised surface. */
@Composable
internal fun <T> Segmented(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, onPick: (T) -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier.clip(shape).background(tk.surface2).border(1.dp, tk.border, shape).padding(0.2.rem),
        horizontalArrangement = Arrangement.spacedBy(0.2.rem),
    ) {
        options.forEach { (v, l) ->
            val on = v == selected
            val inner = RoundedCornerShape(tk.radiusSm)
            Box(
                Modifier.weight(1f)
                    .then(if (on) Modifier.shadow(1.5.dp, inner) else Modifier)
                    .clip(inner).background(if (on) tk.surface else Color.Transparent)
                    .clickable { onPick(v) }.padding(horizontal = 0.4.rem, vertical = 0.3.rem + 1.dp),
                contentAlignment = Alignment.Center,
            ) { Text(l, color = if (on) tk.fg else tk.muted, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/** A `<select>`: the chosen label, a menu of options. */
@Composable
internal fun <T> Select(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, enabled: Boolean = true, onPick: (T) -> Unit) {
    val tk = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier.clip(RoundedCornerShape(tk.radiusSm)).border(1.dp, tk.border, RoundedCornerShape(tk.radiusSm)).background(tk.surface)
                .clickable(enabled = enabled) { open = true }.padding(horizontal = 0.7.rem, vertical = 0.5.rem),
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

/** An app.css `input` / `textarea`: surface, 1px border (accent when focused), radius-sm, padding .5rem .7rem. */
@Composable
internal fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: androidx.compose.ui.text.TextStyle = androidx.compose.ui.text.TextStyle(),
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    keyboardOptions: androidx.compose.foundation.text.KeyboardOptions = androidx.compose.foundation.text.KeyboardOptions.Default,
    keyboardActions: androidx.compose.foundation.text.KeyboardActions = androidx.compose.foundation.text.KeyboardActions.Default,
) {
    val tk = LocalTokens.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(tk.radiusSm)
    Column(modifier) {
        if (label != null) {
            Box(Modifier.padding(bottom = 0.25.rem)) {
                CompositionLocalProvider(LocalContentColor provides tk.muted, LocalTextStyle provides LocalTextStyle.current.copy(fontSize = 0.85.remSp)) { label() }
            }
        }
        androidx.compose.foundation.text.BasicTextField(
            value, onValueChange, enabled = enabled, singleLine = singleLine, minLines = minLines,
            textStyle = androidx.compose.ui.text.TextStyle(color = tk.fg, fontSize = 14.sp, lineHeight = 20.sp).merge(textStyle),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(tk.accent),
            keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth()
                        .then(if (focused) Modifier.border(3.dp, tk.accentSoft, shape) else Modifier)
                        .clip(shape).background(tk.surface).border(1.dp, if (focused) tk.accent else tk.border, shape)
                        .padding(horizontal = 0.7.rem, vertical = 0.5.rem + 1.dp),
                ) {
                    if (value.isEmpty() && placeholder != null) {
                        CompositionLocalProvider(
                            LocalContentColor provides tk.faint,
                            LocalTextStyle provides androidx.compose.ui.text.TextStyle(fontSize = 14.sp).merge(textStyle).copy(color = tk.faint),
                        ) { placeholder() }
                    }
                    inner()
                }
            },
        )
    }
}

/** A native checkbox (`accent-color: var(--accent)`), 16px in a 32dp touch target. */
@Composable
internal fun Check(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, color: Color = LocalTokens.current.accent) {
    val tk = LocalTokens.current
    Box(
        Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)).then(if (onCheckedChange != null) Modifier.clickable { onCheckedChange(!checked) } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(16.dp).clip(RoundedCornerShape(3.dp)).background(if (checked) color else tk.surface)
                .border(1.5.dp, if (checked) color else tk.muted.copy(alpha = 0.7f), RoundedCornerShape(3.dp)),
            contentAlignment = Alignment.Center,
        ) { if (checked) TernIcon("check", null, size = 12.dp, tint = Color.White) }
    }
}
