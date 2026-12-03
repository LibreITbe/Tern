package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.jmap.Archive
import dev.tern.core.jmap.ArchivedItem
import dev.tern.core.jmap.archivedItems
import dev.tern.core.jmap.restoreArchived
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * "Recover deleted items" (RecoverDialog.svelte): what the server kept after deleting for good
 * (Stalwart Enterprise, `x:ArchivedItem`, only when the admin keeps deleted items). Restoring
 * asks the server to put an item back; it shows up after the next sync.
 */
@Composable
fun RecoverDialog(account: String, onClose: () -> Unit) {
    val tk = LocalTokens.current
    var items by remember { mutableStateOf<List<ArchivedItem>?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var restored by remember { mutableStateOf(listOf<String>()) }
    var back by remember { mutableStateOf(listOf<ArchivedItem>()) }
    var filter by remember { mutableStateOf("") }

    LaunchedEffect(account) {
        runCatching { online(account) { it.client.archivedItems() } }
            .onSuccess { r -> if (r is Archive.Items) items = r.items else unavailable = true }
            .onFailure { error = errorText(it) }
    }
    val scope = rememberCoroutineScope()
    var polling by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    /** The server restores in the background: look again until the asked-for items have left the archive (every 3 s, ≤ 1 min). */
    fun watch() {
        polling?.cancel()
        polling = scope.launch {
            repeat(20) {
                if (restored.isEmpty()) return@launch
                delay(3000)
                val r = runCatching { online(account) { it.client.archivedItems() } }.getOrNull()
                if (r is Archive.Items) {
                    val still = r.items.map { it.id }.toSet()
                    val done = (items ?: emptyList()).filter { it.id in restored && it.id !in still }
                    back = back + done
                    restored = restored.filter { it in still }
                    items = r.items.filter { i -> back.none { it.id == i.id } }
                }
            }
        }
    }
    fun restore(item: ArchivedItem) {
        busy = item.id
        error = null
        scope.launch {
            runCatching { online(account) { it.client.restoreArchived(item.id) } }
                .onSuccess { restored = restored + item.id; watch() }
                .onFailure { error = errorText(it) }
            busy = null
        }
    }

    val kinds = mapOf("Email" to "Message", "FileNode" to "File", "CalendarEvent" to "Event", "ContactCard" to "Contact", "SieveScript" to "Filter script")
    val icons = mapOf("Email" to "mail", "FileNode" to "cloud", "CalendarEvent" to "calendar", "ContactCard" to "contacts")

    AlertDialog(
        onDismissRequest = onClose,
        containerColor = tk.surface,
        shape = RoundedCornerShape(16.dp),
        title = { Text(tr("Recover deleted items"), fontWeight = FontWeight.SemiBold, color = tk.fg) },
        confirmButton = { Btn(tr("Close"), onClose, kind = Kind.GHOST) },
        text = {
            Column(Modifier.heightIn(max = 30.rem).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                ErrorLine(error)
                val list = items
                when {
                    unavailable -> Hint(tr("Your mail server doesn't keep deleted items for you to recover. Stalwart can, in its Enterprise edition, when the administrator turns it on."))
                    list == null && error == null -> Hint(tr("Loading…"))
                    list != null -> {
                        Hint(tr("Items deleted for good that your mail server still keeps for a while."))
                        if (list.size > 8) Field(filter, { filter = it }, Modifier.fillMaxWidth(), placeholder = tr("Search by subject, name or sender"))
                        back.forEach { item ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                                TernIcon("check", null, size = 16.dp, tint = tk.ok)
                                Text(item.title.ifBlank { tr("(no title)") }, color = tk.fg, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(tr("Restored"), color = tk.ok)
                            }
                        }
                        val q = filter.trim().lowercase()
                        val shown = list.filter { q.isEmpty() || it.title.lowercase().contains(q) || (it.from ?: "").lowercase().contains(q) }
                        if (shown.isEmpty()) {
                            if (list.isNotEmpty() || back.isEmpty()) Hint(if (list.isNotEmpty()) tr("Nothing matches.") else tr("Nothing to recover. If you expected something, ask your administrator whether deleted items are kept (Stalwart needs a restart after switching that on)."))
                        }
                        shown.forEach { item ->
                            val done = item.id in restored || item.restoring
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                                TernIcon(icons[item.kind] ?: "trash", null, size = 16.dp, tint = tk.muted)
                                Column(Modifier.weight(1f)) {
                                    Text(item.title.ifBlank { tr("(no title)") }, color = tk.fg, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val parts = buildList {
                                        add(tr(kinds[item.kind] ?: "Item"))
                                        item.from?.let { add(it) }
                                        item.archivedAt?.let { add(tr("deleted {date}", "date" to fmtDate(it))) }
                                        item.archivedUntil?.let { add(tr("kept until {date}", "date" to fmtDate(it))) }
                                    }
                                    Text(parts.joinToString(" · "), color = tk.muted, fontSize = 0.82.remSp)
                                }
                                if (done) Text(tr("Restoring…"), color = tk.ok, fontSize = 0.85.remSp)
                                else Btn(tr("Restore"), { restore(item) }, kind = Kind.SECONDARY, small = true, enabled = busy == null)
                            }
                        }
                        if (restored.isNotEmpty() || back.isNotEmpty()) Hint(tr("Restored items come back where they were, or in the Inbox, within a minute."))
                    }
                }
            }
        },
    )
}
