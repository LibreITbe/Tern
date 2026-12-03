package dev.tern.beta.settings.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.tern.beta.calendar.BIRTHDAYS
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.calendar.DUE
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.settings.videoServer
import kotlinx.coroutines.launch
import java.time.ZoneId

/** Settings › Calendar: video calls, world clocks, birthdays and due items. */
@Composable
fun CalendarSettingsPage(nav: Nav) {
    val s by Prefs.value.collectAsState()
    val snap by CalendarData.snapshot.collectAsState()
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()

    @Composable
    fun Section(title: String) {
        Text(tr(title), color = tk.accent, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp))
    }

    Section("Video calls")
    var server by remember(s.videoServer) { mutableStateOf(s.videoServer) }
    Text(tr("New video calls get a room on this Jitsi Meet server."), color = tk.muted, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp))
    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(server, { server = it }, singleLine = true, modifier = Modifier.weight(1f), placeholder = { Text("https://meet.jit.si") })
        Spacer(Modifier.width(8.dp))
        TextButton({ Prefs.update { it.copy(videoServer = videoServer(server)) }; server = videoServer(server) }, enabled = server != s.videoServer) { Text(tr("Save")) }
    }

    Section("World clock")
    Text(tr("See what time it is elsewhere."), color = tk.muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
    s.worldClocks.forEach { z ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(z, modifier = Modifier.weight(1f))
            IconButton({ Prefs.update { it.copy(worldClocks = it.worldClocks - z) } }) { TernIcon("close", tr("Remove {label}", "label" to z), size = 14.dp) }
        }
    }
    if (s.worldClocks.size < 6) {
        var zone by remember { mutableStateOf("") }
        val zones = remember { ZoneId.getAvailableZoneIds().filter { it.contains('/') && !it.startsWith("Etc") && !it.startsWith("SystemV") }.sorted() }
        val matches = remember(zone) {
            val q = zone.trim().lowercase().replace(' ', '_')
            if (q.length < 2) emptyList() else zones.filter { it.lowercase().contains(q) }.take(6)
        }
        fun add(z: String) {
            if (z in zones && z !in s.worldClocks) Prefs.update { it.copy(worldClocks = it.worldClocks + z) }
            zone = ""
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(zone, { zone = it }, singleLine = true, modifier = Modifier.weight(1f),
                label = { Text(tr("Time zone")) }, placeholder = { Text(tr("e.g. America/New_York")) })
            Spacer(Modifier.width(8.dp))
            TextButton({ add(matches.firstOrNull { it.equals(zone.trim(), true) } ?: matches.firstOrNull() ?: zone.trim()) }, enabled = matches.isNotEmpty()) { Text(tr("Add")) }
        }
        matches.forEach { m ->
            Text(m, modifier = Modifier.fillMaxWidth().clickable { add(m) }.padding(horizontal = 24.dp, vertical = 8.dp))
        }
    }

    Section("Calendar")
    Toggle(tr("Birthdays"), tr("From your contacts (read-only)"), BIRTHDAYS !in snap.hidden) { v -> scope.launch { CalendarData.setHidden(BIRTHDAYS, !v) } }
    Toggle(tr("Due"), tr("Tasks with a due date, as all-day items."), DUE !in snap.hidden) { v -> scope.launch { CalendarData.setHidden(DUE, !v) } }
}

@Composable
private fun Toggle(label: String, hint: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = LocalTokens.current.muted)
        }
        Switch(value, onChange)
    }
}
