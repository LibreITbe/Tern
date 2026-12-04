package dev.tern.beta.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * WhenMenu.svelte: quick times (send later, snooze, reminders) plus "Pick a date and time".
 * [pickLabel] names the custom choice's button ("Schedule", "Set reminder", "Snooze").
 * Rows show weekday, day, month and time; a custom moment must be over a minute ahead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhenDialog(
    title: String, onPick: (Long) -> Unit, onDismiss: () -> Unit,
    /** One more choice on top (e.g. "Their morning"): label, unix time, note. */
    extra: Triple<String, Long, String>? = null,
    pickLabel: String = tr("Snooze"),
) {
    val tk = LocalTokens.current
    val zone = ZoneId.systemDefault()
    val now = remember { ZonedDateTime.now(zone) }
    val today = now.toLocalDate()
    fun at(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(zone)
    val choices = buildList {
        if (now.hour < 17) add(tr("This evening") to at(today, 18))
        else if (now.hour < 21) add(tr("Later tonight") to at(today, now.hour + 2))
        add(tr("Tomorrow morning") to at(today.plusDays(1), 8))
        add(tr("Tomorrow afternoon") to at(today.plusDays(1), 13))
        // Monday to Thursday: Saturday morning.
        val dow = now.dayOfWeek.value // 1 = Monday
        if (dow in 1..4) add(tr("This weekend") to at(today.plusDays((6 - dow).toLong()), 9))
        add(tr("Next week") to at(today.with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.MONDAY)), 8))
    }
    val fmt = remember(I18n.locale) {
        DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, "EEEdMMMjmm"), I18n.locale)
    }
    var picking by remember { mutableStateOf(false) }
    val todayUtc = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val dateState = rememberDatePickerState(
        initialSelectedDateMillis = today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= todayUtc
        },
    )
    val timeState = rememberTimePickerState(8, 0, true)
    var timeStep by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    @Composable
    fun Choice(label: String, t: ZonedDateTime, note: String? = null) {
        Row(Modifier.fillMaxWidth().clickable { onPick(t.toEpochSecond()) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, color = tk.fg)
                note?.let { Text(it, color = tk.muted, style = MaterialTheme.typography.bodySmall) }
            }
            Text(t.format(fmt), color = tk.muted, style = MaterialTheme.typography.bodySmall)
        }
    }

    if (!picking) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(title) },
            text = {
                Column {
                    extra?.let { (label, t, note) -> Choice(label, Instant.ofEpochSecond(t).atZone(zone), note) }
                    choices.forEach { (label, t) -> Choice(label, t) }
                    HorizontalDivider(color = tk.border)
                    Row(Modifier.fillMaxWidth().clickable { picking = true }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        TernIcon("calendar", null, size = 16.dp, tint = tk.muted)
                        Spacer(Modifier.width(10.dp))
                        Text(tr("Pick a date and time"), color = tk.fg)
                    }
                }
            },
            confirmButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
        )
    } else if (!timeStep) {
        DatePickerDialog(onDismissRequest = onDismiss, confirmButton = { TextButton({ error = null; timeStep = true }) { Text(tr("Next")) } },
            dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } }) { DatePicker(dateState) }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(tr("Pick a date and time")) },
            text = {
                Column {
                    TimePicker(timeState)
                    error?.let { Text(it, color = tk.danger, style = MaterialTheme.typography.bodyMedium) }
                }
            },
            confirmButton = {
                TextButton({
                    val millis = dateState.selectedDateMillis
                    if (millis == null) { error = tr("Choose a date and time."); return@TextButton }
                    val day = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                    val t = day.atTime(timeState.hour, timeState.minute).atZone(zone).toEpochSecond()
                    if (t <= System.currentTimeMillis() / 1000 + 60) error = tr("Choose a moment in the future.") else onPick(t)
                }) { Text(pickLabel) }
            },
            dismissButton = { TextButton({ error = null; timeStep = false }) { Text(tr("Back")) } },
        )
    }
}

fun whenText(unix: Long): String = Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(I18n.locale))
