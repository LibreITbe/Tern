package dev.tern.beta.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.tern.beta.BuildConfig
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.settings.SWIPE_ACTIONS
import dev.tern.core.settings.Theme
import kotlinx.coroutines.launch

private enum class Page(val key: String, val title: String, val icon: ImageVector) {
    APPEARANCE("appearance", "Appearance", Icons.Outlined.Palette),
    READING("reading", "Reading", Icons.Outlined.ChromeReaderMode),
    WRITING("writing", "Writing", Icons.Outlined.Edit),
    SENDERS("senders", "Sender addresses", Icons.Outlined.Badge),
    CALENDAR("calendar", "Calendar", Icons.Outlined.CalendarMonth),
    NOTIFICATIONS("notifications", "Notifications", Icons.Outlined.Notifications),
    OUT_OF_OFFICE("vacation", "Out of office", Icons.Outlined.BeachAccess),
    FILTERS("filters", "Filters", Icons.Outlined.FilterAlt),
    SHARING("sharing", "Sharing", Icons.Outlined.Share),
    ENCRYPTION("encryption", "Encryption", Icons.Outlined.Lock),
    SERVER("server", "Server", Icons.Outlined.Dns),
    LOCK("lock", "App lock", Icons.Outlined.Fingerprint),
    ACCOUNTS("accounts", "Accounts", Icons.Outlined.ManageAccounts),
    SECURITY("security", "Sign-in and security", Icons.Outlined.Security),
    ABOUT("about", "About", Icons.Outlined.Info),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(nav: Nav, initial: String? = null, onBack: () -> Unit, onAddAccount: () -> Unit = {}) {
    var page by remember { mutableStateOf(Page.entries.firstOrNull { it.key == initial }) }
    androidx.activity.compose.BackHandler(page != null) { page = null }
    val tk = LocalTokens.current
    Canvas(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = { Text(tr(page?.title ?: "Settings"), fontSize = tk.titleSize, fontWeight = FontWeight.SemiBold) },
                    navigationIcon = { IconButton({ if (page != null) page = null else onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) } },
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().background(tk.paneBg).verticalScroll(rememberScrollState())) {
                when (page) {
                    null -> Page.entries.forEach { p ->
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = { Icon(p.icon, null, tint = tk.accent) },
                            headlineContent = { Text(tr(p.title)) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                            modifier = Modifier.clickable { page = p },
                        )
                    }
                    Page.APPEARANCE -> Appearance()
                    Page.READING -> Reading()
                    Page.WRITING -> Writing()
                    Page.ACCOUNTS -> Accounts(onAddAccount)
                    Page.ABOUT -> About()
                    Page.LOCK -> LockPage()
                    Page.SENDERS -> dev.tern.beta.settings.pages.SendersPage(nav)
                    Page.CALENDAR -> dev.tern.beta.settings.pages.CalendarSettingsPage(nav)
                    Page.NOTIFICATIONS -> dev.tern.beta.settings.pages.NotificationsPage(nav)
                    Page.OUT_OF_OFFICE -> dev.tern.beta.settings.pages.OutOfOfficePage(nav)
                    Page.FILTERS -> dev.tern.beta.settings.pages.FiltersPage(nav)
                    Page.SHARING -> dev.tern.beta.settings.pages.SharingPage(nav)
                    Page.ENCRYPTION -> dev.tern.beta.settings.pages.EncryptionPage(nav)
                    Page.SERVER -> dev.tern.beta.settings.pages.ServerPage(nav)
                    Page.SECURITY -> dev.tern.beta.settings.pages.SecurityPage(nav)
                }
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(tr(title), color = LocalTokens.current.accent, fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp))
}

@Composable
private fun <T> Choices(options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    Column {
        options.forEach { (v, label) ->
            Row(Modifier.fillMaxWidth().clickable { onPick(v) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(v == selected, { onPick(v) })
                Spacer(Modifier.width(8.dp))
                Text(label)
            }
        }
    }
}

@Composable
private fun Toggle(label: String, hint: String? = null, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalTokens.current.muted) }
        }
        Switch(value, onChange)
    }
}

@Composable
private fun Appearance() {
    val s by Prefs.value.collectAsState()
    Section("Look")
    // A small preview tile per look.
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Style.entries.forEach { st ->
            val t = tokens(st, LocalTokens.current.dark, LocalTokens.current.accent)
            val on = Style.of(s.style) == st
            Column(Modifier.weight(1f).clickable { Prefs.update { it.copy(style = st.key) } }, horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(0.7f).clip(RoundedCornerShape(12.dp))
                        .background(Brush.linearGradient(listOf(t.canvasTop, t.glows.firstOrNull()?.color?.copy(alpha = 0.6f) ?: t.canvasBottom, t.canvasBottom)))
                        .border(if (on) 2.dp else 1.dp, if (on) t.accent else t.border, RoundedCornerShape(12.dp)),
                ) {
                    Column(Modifier.fillMaxSize().padding(6.dp).clip(RoundedCornerShape(8.dp)).background(t.paneBg).padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        repeat(3) { Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(t.muted.copy(alpha = 0.35f))) }
                        Spacer(Modifier.weight(1f))
                        Box(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(Brush.linearGradient(listOf(t.primaryFrom, t.primaryTo))))
                    }
                }
                Text(tr(st.name.lowercase().replaceFirstChar { it.uppercase() }), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
    Section("Theme")
    Choices(listOf(Theme.SYSTEM to tr("Like the phone"), Theme.LIGHT to tr("Light"), Theme.DARK to tr("Dark")), s.theme) { v -> Prefs.update { it.copy(theme = v) } }
    Section("Accent colour")
    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        (ACCENTS + "auto").forEach { a ->
            val color = if (a == "auto") null else hex(a)
            Box(
                Modifier.size(36.dp).clip(CircleShape)
                    .background(color?.let { Brush.linearGradient(listOf(it, it)) } ?: Brush.sweepGradient(listOf(Color(0xFFE11D48), Color(0xFFD97706), Color(0xFF16A34A), Color(0xFF2563EB), Color(0xFF9333EA), Color(0xFFE11D48))))
                    .clickable { Prefs.update { it.copy(accent = a) } },
                contentAlignment = Alignment.Center,
            ) { if (s.accent == a) Icon(Icons.Default.Check, null, tint = Color.White) }
        }
    }
    Text(tr("The multicoloured one follows your phone's colours."), style = MaterialTheme.typography.bodySmall, color = LocalTokens.current.muted, modifier = Modifier.padding(16.dp, 8.dp))
    Section("Language")
    Choices(listOf("system" to tr("Like the phone"), "en" to "English", "nl" to "Nederlands"), s.language) { v -> Prefs.update { it.copy(language = v) } }
}

@Composable
private fun Reading() {
    val s by Prefs.value.collectAsState()
    Section("Message list")
    Toggle(tr("Group messages into conversations"), value = s.threaded) { v -> Prefs.update { it.copy(threaded = v) } }
    Toggle(tr("Split the inbox into People, Newsletters and Notifications"), value = s.splitInbox) { v -> Prefs.update { it.copy(splitInbox = v) } }
    Section("Swipe")
    val names = mapOf("archive" to "Archive", "delete" to "Delete", "read" to "Mark read or unread", "flag" to "Flag or unflag",
        "snooze" to "Snooze", "later" to "Reply later", "none" to "Nothing")
    var which by remember { mutableStateOf<String?>(null) }
    ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent), headlineContent = { Text(tr("Swipe left")) },
        supportingContent = { Text(tr(names[s.swipeLeft] ?: s.swipeLeft)) }, modifier = Modifier.clickable { which = "left" })
    ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent), headlineContent = { Text(tr("Swipe right")) },
        supportingContent = { Text(tr(names[s.swipeRight] ?: s.swipeRight)) }, modifier = Modifier.clickable { which = "right" })
    which?.let { w ->
        AlertDialog(
            onDismissRequest = { which = null },
            title = { Text(tr(if (w == "left") "Swipe left" else "Swipe right")) },
            text = {
                Choices(SWIPE_ACTIONS.map { it to tr(names[it] ?: it) }, if (w == "left") s.swipeLeft else s.swipeRight) { v ->
                    Prefs.update { if (w == "left") it.copy(swipeLeft = v) else it.copy(swipeRight = v) }
                    which = null
                }
            },
            confirmButton = { TextButton({ which = null }) { Text(tr("Close")) } },
        )
    }
}

@Composable
private fun Writing() {
    val s by Prefs.value.collectAsState()
    Section("Undo send")
    Choices(listOf(0 to tr("Off"), 5 to tr("5 seconds"), 10 to tr("10 seconds"), 20 to tr("20 seconds"), 30 to tr("30 seconds")), s.undoSendSecs) { v ->
        Prefs.update { it.copy(undoSendSecs = v) }
    }
}

@Composable
private fun Accounts(onAddAccount: () -> Unit) {
    val app = TernApp.instance
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf<String?>(null) }
    Section("Accounts")
    accounts.filter { it.sharedFrom == null }.forEach { a ->
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Avatar(a.displayName.ifBlank { null }, a.username, 36) },
            headlineContent = { Text(a.displayName.ifBlank { a.username }) },
            supportingContent = { Text(a.server) },
            trailingContent = { TextButton({ removing = a.key }) { Text(tr("Remove")) } },
        )
    }
    TextButton(onAddAccount, Modifier.padding(horizontal = 8.dp)) { Text(tr("Add account")) }
    removing?.let { key ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(tr("Remove this account?")) },
            text = { Text(tr("Tern forgets the account and its saved mail on this phone. Nothing is deleted on the server.")) },
            confirmButton = { TextButton({ scope.launch { app.accounts.removeAccount(key) }; removing = null }) { Text(tr("Remove")) } },
            dismissButton = { TextButton({ removing = null }) { Text(tr("Cancel")) } },
        )
    }
}

@Composable
private fun About() {
    Section("Tern Beta")
    Text(tr("Version {v}", "v" to BuildConfig.VERSION_NAME), modifier = Modifier.padding(horizontal = 16.dp))
    Text(tr("The native Android version of Tern, a mail client for Stalwart."), color = LocalTokens.current.muted, modifier = Modifier.padding(16.dp))
}

@Composable
private fun LockPage() {
    val s by Prefs.value.collectAsState()
    val activity = androidx.compose.ui.platform.LocalContext.current as? androidx.fragment.app.FragmentActivity
    var error by remember { mutableStateOf<String?>(null) }
    Section("App lock")
    Toggle(tr("Lock Tern"), tr("Unlock with your fingerprint, face or the phone's screen lock. Screenshots are blocked while it's on."), s.appLock) { v ->
        if (!v) { Prefs.update { it.copy(appLock = false) }; return@Toggle }
        val a = activity ?: return@Toggle
        if (!dev.tern.beta.ui.AppLock.available(a)) { error = tr("Set a screen lock on this phone first."); return@Toggle }
        // Asks once, so it's known to work before it's on.
        dev.tern.beta.ui.AppLock.unlock(a) { ok -> if (ok) Prefs.update { it.copy(appLock = true) } }
    }
    error?.let { Text(it, color = LocalTokens.current.danger, modifier = Modifier.padding(horizontal = 16.dp)) }
    if (s.appLock) {
        Section("Lock after")
        Choices(listOf(0 to tr("Immediately"), 60 to tr("1 minute"), 300 to tr("5 minutes")), s.lockAfter) { v -> Prefs.update { it.copy(lockAfter = v) } }
    }
}
