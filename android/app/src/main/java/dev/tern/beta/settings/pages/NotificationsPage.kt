@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.tern.beta.settings.pages

import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.tern.beta.TernApp
import dev.tern.beta.push.Push
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import kotlinx.coroutines.launch

/** Settings › Notifications (Settings.svelte `tab === "notifications"` + DeliverySettings.svelte), then push. */
@Composable
fun NotificationsPage(nav: Nav) {
    val tk = LocalTokens.current
    val s by Prefs.value.collectAsState()
    val ctx = LocalContext.current

    if (s.syncSettings) {
        SwitchLine(
            tr("Own notification settings on this device"), s.ownNotifications,
            hint = if (s.ownNotifications) tr("Everything on this page stays as set here; your other devices keep theirs.")
            else tr("The settings on this page are the same on all your devices (with settings shared). Turn this on to give this device its own, e.g. other quiet hours on your phone."),
        ) { v -> Prefs.update { it.copy(ownNotifications = v) } }
    }
    SwitchLine(tr("Notify me of new mail"), s.notifyNewMail,
        hint = tr("A notification for new unread mail in your inboxes, while Tern isn't on screen.")) { v -> Prefs.update { it.copy(notifyNewMail = v) } }
    SwitchLine(tr("Play a sound with it"), s.newMailSound, enabled = s.notifyNewMail) { v -> Prefs.update { it.copy(newMailSound = v) } }

    // What Android allows, read again when Tern comes back from the system's settings.
    var allowed by remember { mutableStateOf(true) }
    var exempt by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        allowed = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        exempt = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
        onPauseOrDispose {}
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (!ok) openAppNotificationSettings(ctx)
    }
    if (!allowed) {
        HintWithButton(tr("Android doesn't let Tern show notifications yet."), tr("Allow notifications")) {
            if (Build.VERSION.SDK_INT >= 33) ask.launch(android.Manifest.permission.POST_NOTIFICATIONS) else openAppNotificationSettings(ctx)
        }
    }
    var autoOff by remember { mutableStateOf(false) }
    LaunchedEffect(s.stayConnected) {
        autoOff = dev.tern.beta.TernApp.instance.db.settings().get(dev.tern.beta.push.Push.STAY_AUTO_KEY) == "1"
    }
    SwitchLine(
        tr("Stay connected in the background"), s.stayConnected,
        hint = tr("Keeps the connection to your server open while Tern isn't on screen, so new mail is announced at once. Android shows a small \"Tern is connected\" notification for this; you can hide it in Android's settings. Uses some battery."),
    ) { v ->
        Prefs.update { it.copy(stayConnected = v) }
        dev.tern.beta.push.ConnectionService.setEnabled(ctx, v)
        dev.tern.beta.TernApp.instance.scope.launch { dev.tern.beta.push.Push.stayConnectedChosen(v) }
        autoOff = false
    }
    if (autoOff && !s.stayConnected) {
        Hint(tr("Push is on for all your accounts, so Tern switched this off: new mail still arrives within seconds, without the permanent notification. Tern turns it back on if push stops working."))
    }
    if (s.stayConnected) {
        HintWithButton(tr("Some phones count that notification in the number on Tern's icon. Hiding it keeps Tern connected."), tr("Hide the connection notification")) {
            runCatching {
                ctx.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, "connection"))
            }
        }
    }
    if (s.stayConnected && !exempt) {
        HintWithButton(tr("Android may still cut the connection while the phone sleeps."), tr("Let Tern run in the background")) {
            runCatching {
                @Suppress("BatteryLife")
                ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
            }
        }
    }

    Label(tr("Morning briefing"))
    CheckLine(tr("One notification at a set time with today's meetings, tasks due and unread mail from people"), s.briefing.isNotEmpty()) { v ->
        Prefs.update { it.copy(briefing = if (v) "08:00" else "") }
    }
    if (s.briefing.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem), modifier = Modifier.padding(vertical = 0.3.rem)) {
            Text(tr("At"), color = tk.fg)
            TimeButton(s.briefing) { t -> Prefs.update { it.copy(briefing = t) } }
        }
    }

    DeliverySettings()

    Label(tr("Push"))
    PushSection()
    Spacer(Modifier.height(24.dp))
}

private fun openAppNotificationSettings(ctx: Context) {
    runCatching { ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) }
}

/** `p.hint` with a small secondary button after the text. */
@Composable
private fun HintWithButton(text: String, button: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 0.5.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
        Text(text, color = LocalTokens.current.muted, fontSize = 0.88.remSp)
        Btn(button, onClick, kind = Kind.SECONDARY, small = true)
    }
}

/** `<input type=time>`: the time in a bordered box; tapping opens Android's time picker. */
@Composable
internal fun TimeButton(value: String, onPick: (String) -> Unit) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val (h, m) = value.split(':').let { (it.getOrNull(0)?.toIntOrNull() ?: 8) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
    val rs = radiusSm()
    Text(
        value, color = tk.fg,
        modifier = Modifier.clip(RoundedCornerShape(rs)).background(tk.surface).border(1.dp, tk.border, RoundedCornerShape(rs))
            .clickable {
                TimePickerDialog(ctx, { _, hh, mm -> onPick("%02d:%02d".format(hh, mm)) }, h, m, android.text.format.DateFormat.is24HourFormat(ctx)).show()
            }
            .padding(horizontal = 0.8.rem, vertical = 0.45.rem),
    )
}

/** DeliverySettings.svelte: delivery times, do not disturb, VIPs. */
@Composable
private fun DeliverySettings() {
    val s by Prefs.value.collectAsState()
    val tk = LocalTokens.current
    Label(tr("Delivery times"))
    SwitchLine(
        tr("Deliver new mail only at set times"), s.deliveryTimes.isNotEmpty(),
        hint = tr("New mail appears (and notifies) at these times, so it doesn't interrupt you in between. Mail from VIPs always comes through at once."),
    ) { v -> Prefs.update { it.copy(deliveryTimes = if (v) listOf("09:00", "13:00", "17:00") else emptyList()) } }
    if (s.deliveryTimes.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem), modifier = Modifier.padding(vertical = 0.3.rem)) {
            s.deliveryTimes.forEach { time ->
                Row(
                    Modifier.clip(RoundedCornerShape(50)).background(tk.surface2).border(1.dp, tk.border, RoundedCornerShape(50)).padding(start = 0.7.rem),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(time, color = tk.fg)
                    IconBtn("close", tr("Remove {label}", "label" to time), { Prefs.update { it.copy(deliveryTimes = it.deliveryTimes - time) } }, size = 12)
                }
            }
            var adding by remember { mutableStateOf(false) }
            val ctx = LocalContext.current
            Btn(tr("Add"), {
                if (!adding) {
                    adding = true
                    TimePickerDialog(ctx, { _, hh, mm ->
                        val t = "%02d:%02d".format(hh, mm)
                        Prefs.update { it.copy(deliveryTimes = (it.deliveryTimes + t).distinct()) }
                    }, 12, 0, android.text.format.DateFormat.is24HourFormat(ctx)).apply { setOnDismissListener { adding = false } }.show()
                }
            }, kind = Kind.SECONDARY, icon = "plus", small = true)
        }
    }

    Label(tr("Do not disturb"))
    SwitchLine(tr("No new-mail notifications during quiet hours"), s.quietHours) { v -> Prefs.update { it.copy(quietHours = v) } }
    if (s.quietHours) {
        Row(Modifier.padding(vertical = 0.4.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
            Text(tr("From"), color = tk.fg)
            TimeButton(s.quietFrom) { t -> Prefs.update { it.copy(quietFrom = t) } }
            Text(tr("until"), color = tk.fg)
            TimeButton(s.quietTo) { t -> Prefs.update { it.copy(quietTo = t) } }
        }
        CheckLine(tr("Quiet all weekend"), s.quietWeekends) { v -> Prefs.update { it.copy(quietWeekends = v) } }
        CheckLine(tr("VIPs still come through"), s.quietVips) { v -> Prefs.update { it.copy(quietVips = v) } }
        Hint(tr("Mail still arrives; only the notifications stay quiet. Calendar reminders still show."))
    }

    Label(tr("VIPs"))
    Hint(tr("Important people: a VIP badge, their own view in the sidebar, and their mail never waits for a delivery time."))
    CheckLine(tr("Notify me only for mail from VIPs"), s.vipNotifyOnly) { v -> Prefs.update { it.copy(vipNotifyOnly = v) } }
    if (s.vips.isNotEmpty()) {
        Column(Modifier.padding(vertical = 0.3.rem), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            s.vips.forEach { v -> EntryLine(v, tr("Remove")) { Prefs.update { it.copy(vips = it.vips - v) } } }
        }
    }
    var newVip by remember { mutableStateOf("") }
    Row(Modifier.padding(top = 0.4.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
        Field(newVip, { newVip = it.trim() }, Modifier.weight(1f), placeholder = tr("name@example.com"), keyboard = KeyboardType.Email)
        Btn(tr("Add"), {
            val a = newVip.trim().lowercase()
            if ('@' in a) { Prefs.update { it.copy(vips = it.vips + a) }; newVip = "" }
        }, kind = Kind.SECONDARY, icon = "plus", enabled = '@' in newVip)
    }
}

/** Tern Beta only: push through the relay (Firebase). */
@Composable
private fun PushSection() {
    val tk = LocalTokens.current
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
    Hint(tr("New mail arrives within seconds through a push relay, even when Tern is closed. The relay only learns that something changed in an account, never the mail itself."))
    Field(relay, { relay = it.trim() }, Modifier.fillMaxWidth(), label = tr("Push relay"),
        placeholder = "https://europe-west1-….cloudfunctions.net/relay", keyboard = KeyboardType.Uri)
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
}
