package dev.tern.beta.settings.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.push.Push
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.Nav
import dev.tern.beta.ui.tr
import kotlinx.coroutines.launch

/** Settings › Notifications: new mail, sound, do not disturb, VIPs, and push through the relay. */
@Composable
fun NotificationsPage(nav: Nav) {
    val tk = LocalTokens.current
    val s by Prefs.value.collectAsState()
    val scope = rememberCoroutineScope()
    val app = TernApp.instance
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    var relay by remember { mutableStateOf("") }
    var states by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(accounts) {
        relay = Push.relay()
        states = accounts.associate { it.key to Push.status(it.key) }
    }

    @Composable fun toggle(label: String, value: Boolean, hint: String? = null, on: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().clickable { on(!value) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label)
                hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = tk.muted) }
            }
            Switch(value, on)
        }
    }
    @Composable fun heading(t: String) = Text(t.uppercase(), style = MaterialTheme.typography.labelMedium, color = tk.muted,
        modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 6.dp))

    heading(tr("New mail"))
    toggle(tr("Notify me of new mail"), s.notifyNewMail) { v -> Prefs.update { it.copy(notifyNewMail = v) } }
    toggle(tr("Play a sound"), s.newMailSound) { v -> Prefs.update { it.copy(newMailSound = v) } }
    toggle(tr("Only for VIPs"), s.vipNotifyOnly) { v -> Prefs.update { it.copy(vipNotifyOnly = v) } }

    heading(tr("Do not disturb"))
    toggle(tr("Quiet hours"), s.quietHours, tr("From {from} to {to}", "from" to s.quietFrom, "to" to s.quietTo)) { v -> Prefs.update { it.copy(quietHours = v) } }
    if (s.quietHours) {
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(s.quietFrom, { v -> Prefs.update { it.copy(quietFrom = v) } }, label = { Text(tr("From")) }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(s.quietTo, { v -> Prefs.update { it.copy(quietTo = v) } }, label = { Text(tr("Until")) }, singleLine = true, modifier = Modifier.weight(1f))
        }
        toggle(tr("All day in the weekend"), s.quietWeekends) { v -> Prefs.update { it.copy(quietWeekends = v) } }
        toggle(tr("VIPs may still notify"), s.quietVips) { v -> Prefs.update { it.copy(quietVips = v) } }
    }

    heading(tr("Stay connected"))
    val ctx = androidx.compose.ui.platform.LocalContext.current
    toggle(tr("Stay connected"), s.stayConnected, tr("Keeps the connection open so new mail is announced at once, with a quiet notification. Uses a little more battery.")) { v ->
        Prefs.update { it.copy(stayConnected = v) }
        dev.tern.beta.push.ConnectionService.setEnabled(ctx, v)
    }

    heading(tr("Push"))
    Text(
        tr("New mail arrives within seconds through a push relay, even when Tern is closed. The relay only learns that something changed in an account, never the mail itself."),
        style = MaterialTheme.typography.bodySmall, color = tk.muted, modifier = Modifier.padding(horizontal = 16.dp),
    )
    OutlinedTextField(relay, { relay = it.trim() }, label = { Text(tr("Push relay")) }, singleLine = true,
        placeholder = { Text("https://europe-west1-….cloudfunctions.net/relay") }, modifier = Modifier.fillMaxWidth().padding(16.dp))
    Row(Modifier.padding(horizontal = 16.dp)) {
        Button(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                runCatching { Push.setRelay(relay) }
                states = accounts.associate { it.key to Push.status(it.key) }
                busy = false
            }
        }) { Text(if (busy) tr("Connecting…") else tr("Save")) }
    }
    accounts.filter { it.sharedFrom == null }.forEach { a ->
        val st = states[a.key]
        Text(
            "${a.username}: " + when (st) {
                "on" -> tr("push is on")
                "waiting" -> tr("waiting for the server to confirm")
                "no relay" -> tr("no push relay set")
                "no firebase" -> tr("this build has no push (Firebase)")
                else -> tr("not registered yet")
            },
            style = MaterialTheme.typography.bodySmall, color = if (st == "on") tk.ok else tk.muted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    Spacer(Modifier.height(24.dp))
}
