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
import dev.tern.beta.ui.*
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

    @Composable fun toggle(label: String, value: Boolean, hint: String? = null, on: (Boolean) -> Unit) = SwitchLine(label, value, hint = hint, onChange = on)
    @Composable fun heading(t: String) = Label(t)

    heading(tr("New mail"))
    toggle(tr("Notify me of new mail"), s.notifyNewMail) { v -> Prefs.update { it.copy(notifyNewMail = v) } }
    toggle(tr("Play a sound"), s.newMailSound) { v -> Prefs.update { it.copy(newMailSound = v) } }
    toggle(tr("Only for VIPs"), s.vipNotifyOnly) { v -> Prefs.update { it.copy(vipNotifyOnly = v) } }

    heading(tr("Do not disturb"))
    toggle(tr("Quiet hours"), s.quietHours, tr("From {from} to {to}", "from" to s.quietFrom, "to" to s.quietTo)) { v -> Prefs.update { it.copy(quietHours = v) } }
    if (s.quietHours) {
        Row(Modifier.padding(vertical = 0.4.rem), horizontalArrangement = Arrangement.spacedBy(0.75.rem)) {
            Field(s.quietFrom, { v -> Prefs.update { it.copy(quietFrom = v) } }, Modifier.weight(1f), label = tr("From"))
            Field(s.quietTo, { v -> Prefs.update { it.copy(quietTo = v) } }, Modifier.weight(1f), label = tr("Until"))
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
    Hint(tr("New mail arrives within seconds through a push relay, even when Tern is closed. The relay only learns that something changed in an account, never the mail itself."))
    Field(relay, { relay = it.trim() }, Modifier.fillMaxWidth(), label = tr("Push relay"),
        placeholder = "https://europe-west1-….cloudfunctions.net/relay", keyboard = androidx.compose.ui.text.input.KeyboardType.Uri)
    Row(Modifier.padding(top = 0.6.rem, bottom = 0.4.rem)) {
        Btn(if (busy) tr("Connecting…") else tr("Save"), {
            busy = true
            scope.launch {
                runCatching { Push.setRelay(relay) }
                states = accounts.associate { it.key to Push.status(it.key) }
                busy = false
            }
        }, enabled = !busy)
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
            fontSize = 0.88.remSp, color = if (st == "on") tk.ok else tk.muted, modifier = Modifier.padding(vertical = 0.2.rem),
        )
    }
    Spacer(Modifier.height(24.dp))
}
