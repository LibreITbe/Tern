package dev.tern.beta.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Quick times like the desktop's WhenMenu (snooze, send later), plus a date and time picker. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhenDialog(
    title: String, onPick: (Long) -> Unit, onDismiss: () -> Unit,
    /** One more choice on top (e.g. "Their morning"): label, unix time, note. */
    extra: Triple<String, Long, String>? = null,
) {
    val zone = ZoneId.systemDefault()
    val now = ZonedDateTime.now(zone)
    fun at(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(zone)
    val choices = buildList {
        if (now.hour < 17) add(tr("Later today") to at(now.toLocalDate(), 18))
        add(tr("Tomorrow") to at(now.toLocalDate().plusDays(1), 8))
        val sat = now.toLocalDate().with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.SATURDAY))
        if (now.dayOfWeek.value < 5) add(tr("This weekend") to at(sat, 8))
        add(tr("Next week") to at(now.toLocalDate().with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.MONDAY)), 8))
    }
    var picking by remember { mutableStateOf(false) }
    val dateState = rememberDatePickerState(initialSelectedDateMillis = now.plusDays(1).toInstant().toEpochMilli())
    val timeState = rememberTimePickerState(8, 0, true)
    var timeStep by remember { mutableStateOf(false) }
    if (!picking) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(title) },
            text = {
                Column {
                    extra?.let { (label, t, note) ->
                        Row(Modifier.fillMaxWidth().clickable { onPick(t) }.padding(vertical = 12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(label)
                                Text(note, color = LocalTokens.current.muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Text(Instant.ofEpochSecond(t).atZone(zone).format(DateTimeFormatter.ofPattern("EEE HH:mm", I18n.locale)), color = LocalTokens.current.muted)
                        }
                    }
                    choices.forEach { (label, t) ->
                        Row(Modifier.fillMaxWidth().clickable { onPick(t.toEpochSecond()) }.padding(vertical = 12.dp)) {
                            Text(label, Modifier.weight(1f))
                            Text(t.format(DateTimeFormatter.ofPattern("EEE HH:mm", I18n.locale)), color = LocalTokens.current.muted)
                        }
                    }
                    Row(Modifier.fillMaxWidth().clickable { picking = true }.padding(vertical = 12.dp)) { Text(tr("Pick a date and time…")) }
                }
            },
            confirmButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
        )
    } else if (!timeStep) {
        DatePickerDialog(onDismissRequest = onDismiss, confirmButton = { TextButton({ timeStep = true }) { Text(tr("Next")) } },
            dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } }) { DatePicker(dateState) }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            text = { TimePicker(timeState) },
            confirmButton = {
                TextButton({
                    val day = Instant.ofEpochMilli(dateState.selectedDateMillis ?: return@TextButton).atZone(ZoneOffset.UTC).toLocalDate()
                    val t = day.atTime(timeState.hour, timeState.minute).atZone(zone)
                    if (t.isAfter(now)) onPick(t.toEpochSecond())
                }) { Text(tr("Done")) }
            },
            dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
        )
    }
}

fun whenText(unix: Long): String = Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(I18n.locale))
