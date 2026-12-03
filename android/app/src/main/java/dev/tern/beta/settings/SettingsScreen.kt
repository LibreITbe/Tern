package dev.tern.beta.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.BuildConfig
import dev.tern.beta.TernApp
import dev.tern.beta.settings.pages.*
import dev.tern.beta.ui.*
import dev.tern.core.settings.SWIPE_ACTIONS
import dev.tern.core.settings.Theme
import kotlinx.coroutines.launch

/**
 * Settings.svelte's TABS as on a phone. Older page keys (from before the tab row) still
 * open the tab that now holds them.
 */
private enum class Tab(val key: String, val title: String, val icon: String, val aliases: Set<String> = emptySet()) {
    APPEARANCE("appearance", "Appearance", "palette"),
    READING("reading", "Reading", "mail"),
    WRITING("writing", "Writing", "compose", setOf("senders")),
    CALENDAR("calendar", "Calendar", "calendar"),
    NOTIFICATIONS("notifications", "Notifications", "bell"),
    VACATION("vacation", "Out of office", "clock"),
    RULES("rules", "Filters", "filter", setOf("filters")),
    SHARING("sharing", "Sharing", "contacts"),
    SECURITY("encryption", "Security", "lock", setOf("lock")),
    SERVER("server", "Server", "shieldCheck"),
    ACCOUNTS("accounts", "Accounts", "user", setOf("security")),
    // The desktop's System tab; on Android it holds only updates (here: the version).
    UPDATES("system", "Updates", "download", setOf("about")),
    ;
    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key || key in it.aliases }
    }
}

private const val CALENDARS_CAPABILITY = "urn:ietf:params:jmap:calendars"

@Composable
fun SettingsScreen(nav: Nav, initial: String? = null, onBack: () -> Unit, onAddAccount: () -> Unit = {}) {
    val tk = LocalTokens.current
    var tab by remember { mutableStateOf(Tab.of(initial) ?: Tab.APPEARANCE) }
    val all by TernApp.instance.db.accounts().all().collectAsState(emptyList())
    val own = all.filter { it.sharedFrom == null }
    // Calendar only with a calendar account (like the desktop), unless asked for directly.
    val hasCalendar = all.any { CALENDARS_CAPABILITY in it.capabilities } || tab == Tab.CALENDAR
    val tabs = Tab.entries.filter { it != Tab.CALENDAR || hasCalendar }
    fun title(t: Tab) = if (t == Tab.ACCOUNTS && own.size <= 1) tr("Account") else tr(t.title)

    // The dialog: opaque surface with a faint accent wash at the top (Settings.svelte `.dialog`).
    Box(
        Modifier.fillMaxSize().background(tk.surface)
            .background(Brush.verticalGradient(0f to tk.accent.copy(alpha = 0.05f), 0.4f to Color.Transparent)),
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            // `.phone-title`: back arrow + "Settings".
            Row(
                Modifier.fillMaxWidth().padding(start = 0.6.rem, end = 0.6.rem, top = 0.5.rem, bottom = 0.1.rem),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.4.rem),
            ) {
                Box(
                    Modifier.size(2.6.rem).clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) { TernIcon("left", tr("Close settings"), size = 20.dp, tint = tk.fg) }
                Text(tr("Settings"), fontSize = 1.2.remSp, fontWeight = FontWeight(750), color = tk.fg)
            }
            TabRow(tabs, tab, ::title) { tab = it }
            // The topic title (`.content > h3`), on a frosted strip that stays while the page scrolls.
            Column(Modifier.fillMaxWidth().background(tk.surface.copy(alpha = 0.82f))) {
                Text(
                    title(tab), fontSize = 1.45.remSp, fontWeight = FontWeight(750), letterSpacing = (-0.02 * 1.45 * 14).sp,
                    color = tk.fg, modifier = Modifier.padding(start = 1.rem, end = 1.rem, top = 1.6.rem, bottom = 0.9.rem),
                )
                HorizontalDivider(color = tk.border.copy(alpha = tk.border.alpha * 0.6f))
            }
            key(tab) {
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 1.rem).padding(top = 0.6.rem, bottom = 1.5.rem).navigationBarsPadding(),
                ) {
                    when (tab) {
                        Tab.APPEARANCE -> Appearance()
                        Tab.READING -> Reading()
                        Tab.WRITING -> { Writing(); Label(tr("Sender addresses")); SendersPage(nav) }
                        Tab.CALENDAR -> CalendarSettingsPage(nav)
                        Tab.NOTIFICATIONS -> NotificationsPage(nav)
                        Tab.VACATION -> OutOfOfficePage(nav)
                        Tab.RULES -> FiltersPage(nav)
                        Tab.SHARING -> SharingPage(nav)
                        Tab.SECURITY -> { LockPage(); EncryptionPage(nav) }
                        Tab.SERVER -> ServerPage(nav)
                        Tab.ACCOUNTS -> { Accounts(onAddAccount); Label(tr("Sign-in and security")); SecurityPage(nav) }
                        Tab.UPDATES -> About()
                    }
                }
            }
        }
    }
}

/** The section row: pills with icons that scroll sideways (Settings.svelte `nav` on phones). */
@Composable
private fun TabRow(tabs: List<Tab>, current: Tab, title: (Tab) -> String, onPick: (Tab) -> Unit) {
    val tk = LocalTokens.current
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val starts = remember { mutableStateMapOf<Tab, Int>() }
    // Bring the chosen tab into view (e.g. opened on "Server").
    LaunchedEffect(current, starts[current]) {
        val x = starts[current] ?: return@LaunchedEffect
        val margin = with(density) { 0.6.rem.roundToPx() }
        if (x < scroll.value || x > scroll.value + scroll.viewportSize - margin * 6) scroll.animateScrollTo((x - margin).coerceAtLeast(0))
    }
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    val lifted = !tk.dark && (Looks.style.value == Style.GLASS || Looks.style.value == Style.AURORA)
    Column(Modifier.fillMaxWidth().background(tk.fg.copy(alpha = 0.03f))) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(scroll).padding(start = 0.6.rem, end = 0.6.rem, top = 0.4.rem, bottom = 0.6.rem),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            tabs.forEach { t ->
                val on = t == current
                val fg = if (on) tk.navSelectedFg else tk.muted
                Row(
                    Modifier.onGloballyPositioned { starts[t] = it.positionInParent().x.toInt() }
                        .then(if (on && lifted) Modifier.shadow(4.dp, shape, clip = false, ambientColor = Color(0x22101828), spotColor = Color(0x22101828)) else Modifier)
                        .clip(shape).background(if (on) tk.navSelectedBg else Color.Transparent)
                        .selectable(on, role = Role.Tab) { onPick(t) }
                        .padding(horizontal = 0.75.rem, vertical = 0.55.rem),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(0.65.rem),
                ) {
                    TernIcon(t.icon, null, size = 17.dp, tint = fg)
                    Text(title(t), color = fg, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, softWrap = false)
                }
            }
        }
        HorizontalDivider(color = tk.border)
    }
}

@Composable
private fun Appearance() {
    val s by Prefs.value.collectAsState()
    val tk = LocalTokens.current
    SettingRow(tr("Text size")) {
        Segmented(listOf(90, 100, 110, 125, 150).map { it to "$it%" }, s.textScale, { v -> Prefs.update { it.copy(textScale = v) } })
    }
    SettingRow(tr("Language")) {
        Segmented(listOf("system" to tr("Like the phone"), "en" to "English", "nl" to "Nederlands"), s.language, { v -> Prefs.update { it.copy(language = v) } })
    }
    if (s.syncSettings) {
        SwitchLine(
            tr("Own look and layout on this device"), s.ownLook,
            hint = if (s.ownLook) tr("Look, theme, accent colour, density, text size, \"Show mail as\", preview lines, reading pane and side panel stay as set here; your other devices keep theirs. Everything else is still shared.")
            else tr("Look, theme, accent colour, density, text size, \"Show mail as\", preview lines, reading pane and side panel are the same on all your devices (with settings shared). Turn this on to give this device its own."),
        ) { v -> Prefs.update { it.copy(ownLook = v) } }
    }
    SettingRow(tr("Look")) { Looks(Style.of(s.style)) { st -> Prefs.update { it.copy(style = st.key) } } }
    SettingRow(tr("Theme")) {
        Segmented(listOf(Theme.SYSTEM to tr("System"), Theme.LIGHT to tr("Light"), Theme.DARK to tr("Dark")), s.theme, { v -> Prefs.update { it.copy(theme = v) } })
    }
    SettingRow(tr("Accent colour")) { Swatches(s.accent) { a -> Prefs.update { it.copy(accent = a) } } }
    SettingRow(tr("Density")) {
        Segmented(listOf(dev.tern.core.settings.Density.COMFORTABLE to tr("Comfortable"), dev.tern.core.settings.Density.COMPACT to tr("Compact")), s.density, { v -> Prefs.update { it.copy(density = v) } })
    }
    SettingRow(tr("Message preview")) {
        Segmented(listOf(0 to tr("None"), 1 to tr("1 line"), 2 to tr("2 lines")), s.previewLines, { v -> Prefs.update { it.copy(previewLines = v) } })
    }
    SettingRow(tr("Messages in the dark theme"), divider = false) {
        CheckLine(tr("Show simple messages and the editor dark too (designed mail keeps its own colours)"), s.darkMessages) { v ->
            Prefs.update { it.copy(darkMessages = v) }
        }
    }
}

/** `.looks`: five cards with a tiny three-pane sketch in each look's spirit. */
@Composable
private fun Looks(current: Style, onPick: (Style) -> Unit) {
    val tk = LocalTokens.current
    val order = listOf(Style.AURORA to "Aurora", Style.GLASS to "Glass", Style.BUSINESS to "Business", Style.CLASSIC to "Classic", Style.MINIMAL to "Minimal")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
        order.forEach { (st, name) ->
            val on = st == current
            val shape = RoundedCornerShape(12.dp)
            Column(
                Modifier.weight(1f)
                    .then(if (on) Modifier.border(3.dp, tk.accentSoft, RoundedCornerShape(14.dp)).padding(2.dp) else Modifier.padding(2.dp))
                    .clip(shape).background(tk.surface).border(1.dp, if (on) tk.accent else tk.border, shape)
                    .selectable(on, role = Role.RadioButton) { onPick(st) }.padding(0.45.rem),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(0.4.rem),
            ) {
                MiniLook(st, tk.accent)
                Text(tr(name), color = tk.fg, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
                    fontSize = if (name.length > 7) 0.9.remSp else 1.remSp)
            }
        }
    }
}

/** Settings.svelte `.mini` per look (side 1 : list 1.4 : reader 2). */
@Composable
private fun MiniLook(st: Style, accent: Color) {
    val outer = RoundedCornerShape(8.dp)
    val bg: Brush = when (st) {
        Style.GLASS -> Brush.linearGradient(listOf(lerpC(accent, hex("#eef0f7"), 0.35f), hex("#d9f3f8")))
        Style.BUSINESS -> Brush.verticalGradient(listOf(hex("#121a2b"), hex("#0b111d")))
        Style.AURORA -> Brush.linearGradient(listOf(accent.copy(alpha = 0.85f), hex("#0b0c16"), hex("#22d3ee").copy(alpha = 0.7f)))
        Style.CLASSIC -> Brush.linearGradient(listOf(hex("#eceef2"), hex("#eceef2")))
        Style.MINIMAL -> Brush.linearGradient(listOf(Color.White, Color.White))
    }
    val gap = if (st == Style.CLASSIC || st == Style.MINIMAL) 0.dp else 3.dp
    Row(
        Modifier.fillMaxWidth().height(3.4.rem).clip(outer).background(bg)
            .then(if (st == Style.MINIMAL) Modifier.border(1.dp, hex("#e5e7eb"), outer) else Modifier).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        val r = RoundedCornerShape(4.dp)
        @Composable fun pane(w: Float, m: Modifier) = Box(Modifier.weight(w).fillMaxHeight().then(m))
        when (st) {
            Style.GLASS -> {
                pane(1f, Modifier)
                pane(1.4f, Modifier.shadow(2.dp, r).clip(r).background(Color.White.copy(alpha = 0.85f)))
                pane(2f, Modifier.shadow(2.dp, r).clip(r).background(Color.White.copy(alpha = 0.85f)))
            }
            Style.BUSINESS -> {
                pane(1f, Modifier.padding(top = 2.dp).height(3.dp).clip(r).background(Color.White.copy(alpha = 0.35f)).wrapContentHeight(Alignment.Top))
                Row(Modifier.weight(3.4f).fillMaxHeight().clip(RoundedCornerShape(3.dp))) {
                    Box(Modifier.weight(1.4f).fillMaxHeight().background(hex("#f6f7f9"))) {
                        Box(Modifier.fillMaxWidth().height(4.dp).padding(start = 2.dp).background(hex("#2563eb")))
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(hex("#e6e8ec")))
                    Box(Modifier.weight(2f).fillMaxHeight().background(Color.White))
                }
            }
            Style.AURORA -> {
                pane(1f, Modifier.clip(RoundedCornerShape(6.dp)).background(Color.White.copy(alpha = 0.14f)))
                pane(1.4f, Modifier.clip(r).background(hex("#141624").copy(alpha = 0.6f)).border(1.dp, Color.White.copy(alpha = 0.22f), r))
                pane(2f, Modifier.clip(r).background(hex("#141624").copy(alpha = 0.6f)).border(1.dp, Color.White.copy(alpha = 0.22f), r))
            }
            Style.CLASSIC -> {
                pane(1f, Modifier)
                val l = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp)
                val rr = RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)
                pane(1.4f, Modifier.clip(l).background(Color.White).border(1.dp, hex("#dfe2e8"), l))
                pane(2f, Modifier.clip(rr).background(hex("#f6f7f9")).border(1.dp, hex("#dfe2e8"), rr))
            }
            Style.MINIMAL -> {
                pane(1f, Modifier)
                Box(Modifier.width(1.dp).fillMaxHeight().background(hex("#e5e7eb")))
                pane(1.4f, Modifier)
                Box(Modifier.width(1.dp).fillMaxHeight().background(hex("#e5e7eb")))
                pane(2f, Modifier)
            }
        }
    }
}

private fun lerpC(a: Color, b: Color, amountOfA: Float) = androidx.compose.ui.graphics.lerp(b, a, amountOfA)

/** `.swatches`: the accents, a custom colour (+) and "auto" (A: the phone's colours). */
@Composable
private fun Swatches(accent: String, onPick: (String) -> Unit) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val system = if (Build.VERSION.SDK_INT >= 31) Color(ctx.getColor(android.R.color.system_accent1_600)) else hex(ACCENTS[0])
    var custom by remember { mutableStateOf(false) }
    @Composable fun swatch(fill: Brush, ring: Color, on: Boolean, desc: String, click: () -> Unit, content: @Composable () -> Unit) {
        val size = 1.9.rem
        Box(
            Modifier.size(size + 8.dp).then(if (on) Modifier.border(2.dp, ring, CircleShape) else Modifier).padding(4.dp)
                .clip(CircleShape).background(fill).selectable(on, role = Role.RadioButton, onClick = click)
                .semantics { contentDescription = desc },
            contentAlignment = Alignment.Center,
        ) { content() }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(0.5.rem - 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ACCENTS.forEach { c ->
            val col = hex(c)
            val on = accent.lowercase() == c
            swatch(Brush.linearGradient(listOf(col, col)), col, on, c, { onPick(c) }) {
                if (on) TernIcon("check", null, size = 14.dp, tint = Color.White)
            }
        }
        val customColor = if (accent == "auto") system else hex(accent.takeIf { it.startsWith("#") } ?: ACCENTS[0])
        val isCustom = accent != "auto" && accent.lowercase() !in ACCENTS
        swatch(
            Brush.sweepGradient(listOf(hex("#ef4444"), hex("#f59e0b"), hex("#22c55e"), hex("#06b6d4"), hex("#6366f1"), hex("#d946ef"), hex("#ef4444"))),
            customColor, isCustom, tr("Custom colour"), { custom = true },
        ) { Text("+", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 1.15.remSp) }
        swatch(Brush.linearGradient(listOf(system, system)), system, accent == "auto", tr("Automatic: the system's accent colour"), { onPick("auto") }) {
            if (accent == "auto") TernIcon("check", null, size = 14.dp, tint = Color.White)
            else Text("A", color = Color.White, fontWeight = FontWeight.Bold)
        }
    }
    if (custom) CustomColour(if (accent.startsWith("#")) accent else ACCENTS[0], { custom = false }) { onPick(it); custom = false }
}

/** The desktop's `<input type=color>`: here a hex field with a preview. */
@Composable
private fun CustomColour(start: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val tk = LocalTokens.current
    var text by remember { mutableStateOf(start) }
    val valid = Regex("^#[0-9a-fA-F]{6}$").matches(text.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tk.surface,
        shape = RoundedCornerShape(tk.radius),
        title = { Text(tr("Custom colour"), fontWeight = FontWeight.SemiBold, color = tk.fg) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.7.rem)) {
                Box(Modifier.size(1.9.rem).clip(CircleShape).background(if (valid) hex(text.trim()) else tk.surface2).border(1.dp, tk.border, CircleShape))
                Field(text, { text = it }, Modifier.weight(1f), placeholder = "#4f46e5", mono = true)
            }
        },
        confirmButton = { Btn(tr("Save"), { onPick(text.trim().lowercase()) }, enabled = valid) },
        dismissButton = { Btn(tr("Cancel"), onDismiss, kind = Kind.GHOST) },
    )
}

@Composable
private fun Reading() {
    val s by Prefs.value.collectAsState()
    SettingRow(tr("Show mail as")) {
        Segmented(listOf(true to tr("Conversations"), false to tr("Separate messages")), s.threaded, { v -> Prefs.update { it.copy(threaded = v) } })
    }
    SwitchLine(tr("Split the inbox into People, Newsletters and Notifications"), s.splitInbox) { v -> Prefs.update { it.copy(splitInbox = v) } }
    HorizontalDivider(color = LocalTokens.current.border.copy(alpha = LocalTokens.current.border.alpha * 0.7f), modifier = Modifier.padding(top = 0.6.rem))
    val names = mapOf("archive" to "Archive", "delete" to "Delete", "read" to "Mark read or unread", "flag" to "Flag or unflag",
        "snooze" to "Snooze", "later" to "Reply later", "none" to "Nothing")
    val options = SWIPE_ACTIONS.map { it to tr(names[it] ?: it) }
    SettingRow(tr("Swipe left")) { Select(options, s.swipeLeft, { v -> Prefs.update { it.copy(swipeLeft = v) } }, Modifier.widthIn(max = 18.rem)) }
    SettingRow(tr("Swipe right"), divider = false) { Select(options, s.swipeRight, { v -> Prefs.update { it.copy(swipeRight = v) } }, Modifier.widthIn(max = 18.rem)) }
}

@Composable
private fun Writing() {
    val s by Prefs.value.collectAsState()
    SettingRow(tr("Undo send"), divider = false) {
        Segmented(listOf(0 to tr("Off"), 5 to tr("5 seconds"), 10 to tr("10 seconds"), 20 to tr("20 seconds"), 30 to tr("30 seconds")), s.undoSendSecs, { v ->
            Prefs.update { it.copy(undoSendSecs = v) }
        })
    }
}

/** Settings' `.account-card`s: colour edge, avatar, name, server; Remove asks first. */
@Composable
private fun Accounts(onAddAccount: () -> Unit) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf<String?>(null) }
    Spacer(Modifier.height(0.6.rem))
    accounts.filter { it.sharedFrom == null }.forEach { a ->
        val acc = a.color.takeIf { it.startsWith("#") }?.let { hex(it) } ?: tk.accent
        val shape = RoundedCornerShape(tk.radius)
        Row(
            Modifier.fillMaxWidth().padding(bottom = 0.8.rem).clip(shape).background(tk.surface2).border(1.dp, tk.border, shape)
                .height(IntrinsicSize.Min),
        ) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(acc))
            Column(Modifier.weight(1f).padding(1.rem), verticalArrangement = Arrangement.spacedBy(0.7.rem)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.9.rem)) {
                    Avatar(a.displayName.ifBlank { null }, a.username, 36)
                    Column(Modifier.weight(1f)) {
                        Text(a.displayName.ifBlank { a.username }, color = tk.fg, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(a.server, color = tk.muted, fontSize = 0.85.remSp, maxLines = 1)
                    }
                }
                if (removing == a.key) {
                    Text(tr("Tern forgets the account and its saved mail on this phone. Nothing is deleted on the server."), color = tk.fg, fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                        Btn(tr("Remove"), { scope.launch { app.accounts.removeAccount(a.key) }; removing = null }, kind = Kind.DANGER, small = true)
                        Btn(tr("Cancel"), { removing = null }, kind = Kind.SECONDARY, small = true)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                        Btn(tr("Remove"), { removing = a.key }, kind = Kind.SECONDARY, small = true)
                    }
                }
            }
        }
    }
    Btn(tr("Add account"), onAddAccount, kind = Kind.SECONDARY, icon = "plus")
}

@Composable
private fun About() {
    val tk = LocalTokens.current
    Label(tr("Tern Beta"))
    Text(tr("Version {v}", "v" to BuildConfig.VERSION_NAME), color = tk.fg, fontWeight = FontWeight(550))
    Spacer(Modifier.height(0.4.rem))
    Hint(tr("The native Android version of Tern, a mail client for Stalwart."))
}

@Composable
private fun LockPage() {
    val s by Prefs.value.collectAsState()
    val activity = LocalContext.current as? androidx.fragment.app.FragmentActivity
    var error by remember { mutableStateOf<String?>(null) }
    SwitchLine(tr("Lock Tern"), s.appLock, hint = tr("Unlock with your fingerprint, face or the phone's screen lock. Screenshots are blocked while it's on.")) { v ->
        if (!v) { Prefs.update { it.copy(appLock = false) }; return@SwitchLine }
        val a = activity ?: return@SwitchLine
        if (!AppLock.available(a)) { error = tr("Set a screen lock on this phone first."); return@SwitchLine }
        // Asks once, so it's known to work before it's on.
        AppLock.unlock(a) { ok -> if (ok) Prefs.update { it.copy(appLock = true) } }
    }
    ErrorLine(error)
    if (s.appLock) {
        SettingRow(tr("Lock after"), divider = false) {
            Segmented(listOf(0 to tr("Immediately"), 60 to tr("1 minute"), 300 to tr("5 minutes")), s.lockAfter, { v -> Prefs.update { it.copy(lockAfter = v) } })
        }
    }
}
