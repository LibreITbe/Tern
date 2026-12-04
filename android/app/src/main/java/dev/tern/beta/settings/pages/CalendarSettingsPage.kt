package dev.tern.beta.settings.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.tern.beta.calendar.BIRTHDAYS
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.calendar.DUE
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.settings.videoServer
import kotlinx.coroutines.launch
import java.time.ZoneId

private const val PUBLIC_VIDEO = "https://meet.jit.si"

/** Settings › Calendar: video calls, world clocks, birthdays and due items. */
@Composable
fun CalendarSettingsPage(nav: Nav) {
    val s by Prefs.value.collectAsState()
    val snap by CalendarData.snapshot.collectAsState()
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()

    Label(tr("Video calls"))
    var server by remember(s.videoServer) { mutableStateOf(s.videoServer) }
    var refused by remember { mutableStateOf(false) }
    // VideoCallSettings.svelte `save`: anything that isn't https falls back to the public server.
    fun save(value: String) {
        val typed = value.trim()
        val v = videoServer(typed.ifEmpty { PUBLIC_VIDEO })
        Prefs.update { it.copy(videoServer = v) }
        refused = typed.isNotEmpty() && v == PUBLIC_VIDEO && !Regex("^(https://)?meet\\.jit\\.si/?$", RegexOption.IGNORE_CASE).matches(typed)
        server = v
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
        Field(server, { server = it }, Modifier.weight(1f), placeholder = PUBLIC_VIDEO, keyboard = KeyboardType.Uri)
        Btn(tr("Save"), { save(server) }, enabled = server != s.videoServer)
    }
    if (s.videoServer != PUBLIC_VIDEO) {
        Btn(tr("Use the public server"), { save(PUBLIC_VIDEO) }, kind = Kind.SECONDARY, small = true, modifier = Modifier.padding(top = 0.4.rem))
    }
    if (refused) ErrorLine(tr("Tern only uses https addresses for video calls, so it kept the public server."))
    Hint(tr("New video calls get a room on this Jitsi Meet server."))
    if (s.videoServer == PUBLIC_VIDEO) {
        Hint(tr("On the public server (meet.jit.si), whoever starts a meeting signs in first. Guests don't need an account."))
    }

    Label(tr("World clock"))
    Hint(tr("See what time it is elsewhere."))
    s.worldClocks.forEach { z ->
        EntryLine(z, tr("Remove {label}", "label" to z)) { Prefs.update { it.copy(worldClocks = it.worldClocks - z) } }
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
        Spacer(Modifier.height(0.4.rem))
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            Field(zone, { zone = it }, Modifier.weight(1f), label = tr("Time zone"), placeholder = tr("e.g. America/New_York"))
            Btn(tr("Add"), { add(matches.firstOrNull { it.equals(zone.trim(), true) } ?: matches.firstOrNull() ?: zone.trim()) },
                kind = Kind.SECONDARY, enabled = matches.isNotEmpty())
        }
        matches.forEach { m ->
            Text(m, color = tk.fg, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(radiusSm())).clickable { add(m) }
                .padding(horizontal = 0.7.rem, vertical = 0.5.rem))
        }
    }

    Label(tr("Calendar"))
    SwitchLine(tr("Birthdays"), BIRTHDAYS !in snap.hidden, hint = tr("From your contacts (read-only)")) { v -> scope.launch { CalendarData.setHidden(BIRTHDAYS, !v) } }
    SwitchLine(tr("Due"), DUE !in snap.hidden, hint = tr("Promises, bills, renewals, follow-up reminders and tasks from your mail (read-only)")) { v -> scope.launch { CalendarData.setHidden(DUE, !v) } }
}
