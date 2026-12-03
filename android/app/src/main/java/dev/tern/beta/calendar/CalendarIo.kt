package dev.tern.beta.calendar

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.tern.beta.ui.*
import dev.tern.core.calendar.ImportSummary
import dev.tern.core.calendar.countEvents
import dev.tern.core.calendar.looksLikeIcalendar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Import (optionally into a given calendar), subscribe, unsubscribe. */
internal sealed class IoDialog {
    data class Import(val calendar: CalInfo?) : IoDialog()
    data object Subscribe : IoDialog()
    data class Unsubscribe(val calendar: CalInfo) : IoDialog()
}

private const val MAX_ICS = 10 * 1024 * 1024

internal fun summaryText(s: ImportSummary): String {
    val parts = mutableListOf(
        tn("{n} event added", "{n} events added", s.created),
        tn("{n} updated", "{n} updated", s.updated),
        tn("{n} already up to date", "{n} already up to date", s.unchanged),
    )
    if (s.deleted > 0) parts += tn("{n} removed", "{n} removed", s.deleted)
    if (s.skipped > 0) parts += tn("{n} skipped", "{n} skipped", s.skipped)
    if (s.failed > 0) parts += tn("{n} refused by the server", "{n} refused by the server", s.failed)
    return parts.joinToString(" · ")
}

/** Export a calendar to a document the user picks (hoisted: the menu closes before the picker answers). */
@Composable
internal fun rememberExporter(nav: Nav): (CalInfo) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var which by remember { mutableStateOf<CalInfo?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/calendar")) { uri: Uri? ->
        val c = which ?: return@rememberLauncherForActivityResult
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val events = CalendarData.snapshot.value.events.filter { it.account == c.account && it.calendarId == c.cal.id }.map { it.json }
                val text = withContext(Dispatchers.Default) { CalendarData.exportIcs(calName(c), events) }
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } }
                nav.toast(tn("{n} event exported", "{n} events exported", events.size))
            } catch (e: Exception) {
                nav.toast(translateMessage(e.message ?: "export failed"))
            }
        }
    }
    return { c -> which = c; export.launch(calName(c).replace(Regex("[/\\\\:*?\"<>|]"), "_") + ".ics") }
}

/** The "…" menu of a calendar in the list: export, import, refresh, unsubscribe. */
@Composable
internal fun CalMenu(c: CalInfo, nav: Nav, onDialog: (IoDialog) -> Unit, onExport: (CalInfo) -> Unit, close: () -> Unit) {
    DropdownMenuItem(text = { Text(tr("Export…")) }, leadingIcon = { TernIcon("download", null, size = 16.dp) }, onClick = {
        close(); onExport(c)
    })
    if (c.cal.mayWrite) {
        DropdownMenuItem(text = { Text(tr("Import events…")) }, leadingIcon = { TernIcon("upload", null, size = 16.dp) }, onClick = {
            close(); onDialog(IoDialog.Import(c))
        })
    }
    val url = c.cal.subscription
    if (url != null) {
        DropdownMenuItem(text = { Text(tr("Refresh now")) }, leadingIcon = { TernIcon("refresh", null, size = 16.dp) }, onClick = {
            close()
            dev.tern.beta.TernApp.instance.scope.launch {
                try {
                    val s = CalendarData.refreshFeed(c.account, c.cal.id, url)
                    nav.toast("${calName(c)}: ${summaryText(s)}")
                } catch (e: Exception) {
                    nav.toast(translateMessage(e.message ?: "refresh failed"))
                }
            }
        })
        DropdownMenuItem(text = { Text(tr("Unsubscribe…"), color = LocalTokens.current.danger) }, leadingIcon = { TernIcon("trash", null, size = 16.dp) }, onClick = {
            close(); onDialog(IoDialog.Unsubscribe(c))
        })
    }
}

@Composable
internal fun IoDialogs(d: IoDialog, snap: CalSnapshot, nav: Nav, onClose: () -> Unit) {
    when (d) {
        is IoDialog.Import -> ImportDialog(d.calendar, snap, onClose)
        IoDialog.Subscribe -> SubscribeDialog(snap, onClose)
        is IoDialog.Unsubscribe -> UnsubscribeDialog(d.calendar, nav, onClose)
    }
}

private class PickedFile(val name: String, val bytes: ByteArray, val events: Int)

@Composable
private fun ImportDialog(initial: CalInfo?, snap: CalSnapshot, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val targets = snap.calendars.filter { it.cal.mayWrite }
    var target by remember { mutableStateOf((initial ?: defaultCalendar(snap))?.key ?: "") }
    var file by remember { mutableStateOf<PickedFile?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf<ImportSummary?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            error = null
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = input.readNBytesCompat(MAX_ICS + 1)
                        buf
                    } ?: ByteArray(0)
                    val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } ?: "calendar.ics"
                    name to bytes
                }
            }
            r.onSuccess { (name, bytes) ->
                when {
                    bytes.size > MAX_ICS -> error = tr("that file is too big to import (more than 10 MB)")
                    !looksLikeIcalendar(bytes) -> error = tr("that isn't a calendar file (iCalendar, .ics)")
                    else -> file = PickedFile(name, bytes, countEvents(bytes))
                }
            }.onFailure { error = translateMessage(it.message ?: "") }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(tr("Import events")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val dn = done
                if (dn != null) {
                    Text(summaryText(dn))
                    dn.errors.forEach { Hint(it) }
                } else {
                    Hint(tr("Events from an iCalendar file (.ics). Events that are already in your calendar (the same event ID) are updated, not added twice."))
                    Text(tr("Into calendar"))
                    Select(targets.map { it.key to (calName(it) + if (snap.several) " (${snap.accountNames[it.account] ?: it.account})" else "") }, target, enabled = !busy) { target = it }
                    Secondary(if (file != null) tr("Choose another file…") else tr("Choose file…"), enabled = !busy) {
                        pick.launch(arrayOf("text/calendar", "application/ics", "text/x-vcalendar", "application/octet-stream", "*/*"))
                    }
                    file?.let { Text("${it.name} · ${tn("{n} event", "{n} events", it.events)}") }
                    error?.let { Text(it, color = LocalTokens.current.danger) }
                }
            }
        },
        confirmButton = {
            if (done != null) TextButton(onClose) { Text(tr("Done")) }
            else TextButton({
                val f = file ?: return@TextButton
                busy = true; error = null
                scope.launch {
                    try {
                        done = CalendarData.importIcs(target.substringBefore('|'), target.substringAfter('|'), f.bytes)
                    } catch (e: Exception) {
                        error = translateMessage(e.message ?: "")
                    }
                    busy = false
                }
            }, enabled = file != null && !busy && target.isNotEmpty()) { Text(if (busy) tr("Importing…") else tr("Import")) }
        },
        dismissButton = { if (done == null) TextButton(onClose, enabled = !busy) { Text(tr("Cancel")) } },
    )
}

private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (out.size() <= max) {
        val n = read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

@Composable
private fun SubscribeDialog(snap: CalSnapshot, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val own = snap.calendars.map { it.account }.distinct()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var account by remember { mutableStateOf(own.firstOrNull() ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf<ImportSummary?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(tr("Subscribe to a calendar")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val dn = done
                if (dn != null) {
                    Text(summaryText(dn))
                    Hint(tr("Tern checks it for changes every 12 hours. It's kept on your mail server, so your other devices see it too."))
                } else {
                    Hint(tr("Holidays, sports fixtures, someone's public calendar: paste its address (https:// or webcal://). The events are read-only."))
                    OutlinedTextField(url, { url = it }, label = { Text(tr("Calendar address")) }, placeholder = { Text("webcal://…") }, singleLine = true, enabled = !busy)
                    OutlinedTextField(name, { name = it }, label = { Text(tr("Name (optional)")) }, placeholder = { Text(tr("The calendar's own name")) }, singleLine = true, enabled = !busy)
                    if (own.size > 1) {
                        Text(tr("Account"))
                        Select(own.map { it to (snap.accountNames[it] ?: it) }, account, enabled = !busy) { account = it }
                    }
                    error?.let { Text(it, color = LocalTokens.current.danger) }
                }
            }
        },
        confirmButton = {
            if (done != null) TextButton(onClose) { Text(tr("Done")) }
            else TextButton({
                busy = true; error = null
                scope.launch {
                    try { done = CalendarData.subscribe(account, url, name) } catch (e: Exception) { error = translateMessage(e.message ?: "") }
                    busy = false
                }
            }, enabled = url.isNotBlank() && !busy && account.isNotEmpty()) { Text(if (busy) tr("Subscribing…") else tr("Subscribe")) }
        },
        dismissButton = { if (done == null) TextButton(onClose, enabled = !busy) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun UnsubscribeDialog(c: CalInfo, nav: Nav, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(tr("Unsubscribe from {name}?", "name" to calName(c))) },
        text = { Text(tr("The calendar and its events are removed from your mail server, on all your devices.")) },
        confirmButton = {
            TextButton({
                busy = true
                scope.launch {
                    try { CalendarData.unsubscribe(c.account, c.cal.id) } catch (e: Exception) { nav.toast(translateMessage(e.message ?: "")) }
                    busy = false
                    onClose()
                }
            }, enabled = !busy) { Text(tr("Unsubscribe"), color = LocalTokens.current.danger) }
        },
        dismissButton = { TextButton(onClose, enabled = !busy) { Text(tr("Cancel")) } },
    )
}
