package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.beta.files.Files
import dev.tern.beta.settings.StorageUse
import dev.tern.beta.files.fileSize
import dev.tern.beta.store.AccountRow
import dev.tern.beta.store.SettingRow
import dev.tern.beta.sync.AccountStatus
import dev.tern.beta.sync.ConnState
import dev.tern.core.filters.Vacation
import dev.tern.core.jmap.Cap
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.loadFilters
import dev.tern.core.misc.Draft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneOffset

// --- Small pieces of the mail screen (MailView.svelte, Sidebar.svelte, InboxZero.svelte) ---

/** The account's capabilities (from its stored session). */
fun AccountRow.hasCap(cap: String): Boolean =
    runCatching { TernJson.decodeFromString<List<String>>(capabilities) }.getOrDefault(emptyList()).contains(cap)

/** "1.2 GB of 5 GB" (format.ts `usage`). */
fun usageText(used: Long, limit: Long?): String =
    if (limit != null && limit > 0) tr("{used} of {limit}", "used" to fileSize(used), "limit" to fileSize(limit)) else fileSize(used)

/**
 * The offline line above the list (MailView `offlineAccounts`): accounts offline (not those
 * that need a new sign-in), reconnecting by themselves, and the queued changes.
 */
@Composable
fun OfflineBanner(accounts: List<AccountRow>, status: Map<String, AccountStatus>) {
    val tk = LocalTokens.current
    val pending by TernApp.instance.db.mail().opCount().collectAsState(0)
    val offline = accounts.filter { status[it.key]?.state == ConnState.OFFLINE }
    if (offline.isEmpty()) return
    val text = buildString {
        append(
            if (accounts.size > 1 && offline.size < accounts.size)
                tr("{accounts}: offline, showing saved mail.", "accounts" to offline.joinToString(", ") { accountName(it) })
            else tr("Offline: showing saved mail."),
        )
        append(' ').append(tr("Reconnecting automatically…"))
        if (pending > 0) append(' ').append(tn("{n} change waiting to sync.", "{n} changes waiting to sync.", pending))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 0.75.rem, vertical = 0.3.rem), horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
        TernIcon("offline", null, size = 14.dp, tint = tk.muted, modifier = Modifier.padding(top = 2.dp))
        Text(text, color = tk.muted, fontSize = 0.88.remSp)
    }
}

/** accounts.svelte.ts `accountLabel`: the display name when it differs from the login. */
fun accountName(a: AccountRow): String = a.displayName.takeIf { it.isNotBlank() && it != a.username } ?: a.username

private class Scene(val sky: List<Pair<Float, Long>>, val sun: Long, val tilt: Float, val line: String)

private val SCENES = listOf(
    Scene(listOf(0f to 0xFFFFD6A5, 0.45f to 0xFFFDB4A6, 1f to 0xFFC7B8EA), 0xFFFFF3C4, -12f, "All done. Enjoy the morning light."),
    Scene(listOf(0f to 0xFF8EC5FC, 0.6f to 0xFFC3E2FF, 1f to 0xFFE0F2FF), 0xFFFFFFFF, 8f, "Inbox zero. Clear skies ahead."),
    Scene(listOf(0f to 0xFFFBC2EB, 1f to 0xFFA6C1EE), 0xFFFFF0F6, -4f, "Nothing waiting. Time for something else."),
    Scene(listOf(0f to 0xFF0F2027, 0.55f to 0xFF203A43, 1f to 0xFF2C5364), 0xFFE8F1FF, 14f, "All quiet tonight."),
    Scene(listOf(0f to 0xFFA1C4FD, 0.55f to 0xFFC2E9FB, 1f to 0xFF7FC8C2), 0xFFFFFFFF, -16f, "Inbox zero. The tide is out."),
    Scene(listOf(0f to 0xFFF6D365, 1f to 0xFFFDA085), 0xFFFFFBE6, 4f, "Everything's answered. Well flown."),
    Scene(listOf(0f to 0xFF667EEA, 0.55f to 0xFF9F7AEA, 1f to 0xFFF6AD55), 0xFFFFF7E0, -8f, "Done for now. See you at the next wave."),
)

/** An empty Inbox (InboxZero.svelte): a tern in a quiet sky, a different scene each day. Static. */
@Composable
fun InboxZero() {
    val tk = LocalTokens.current
    val day = (System.currentTimeMillis() / 86_400_000L).toInt()
    val i = day % SCENES.size
    val scene = SCENES[i]
    val night = i == 3
    Column(Modifier.fillMaxWidth().padding(horizontal = 1.rem, vertical = 2.5.rem), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(0.9.rem)) {
        val shape = RoundedCornerShape(1.4.rem)
        BoxWithConstraints(
            Modifier.fillMaxWidth(0.8f).widthIn(max = 16.rem).aspectRatio(4f / 3f).shadow(8.dp, shape).clip(shape)
                .background(Brush.verticalGradient(*scene.sky.map { (at, c) -> at to Color(c) }.toTypedArray())),
        ) {
            val w = maxWidth
            val h = maxHeight
            // Sun: top 16 %, right 18 %, 18 % wide, with a soft white glow.
            Box(Modifier.offset(x = w * 0.64f - w * 0.06f, y = h * 0.16f - w * 0.06f).size(w * 0.30f).clip(CircleShape)
                .background(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.45f), Color.Transparent))))
            Box(Modifier.offset(x = w * 0.64f, y = h * 0.16f).size(w * 0.18f).clip(CircleShape).background(Color(scene.sun).copy(alpha = 0.9f)))
            if (night) for ((x, y) in listOf(18 to 22, 70 to 16, 82 to 40, 30 to 52, 55 to 30, 12 to 70)) {
                Box(Modifier.offset(x = w * (x / 100f), y = h * (y / 100f)).size(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.8f)))
            }
            // The wave: an ellipse rising from below.
            Box(Modifier.offset(x = -w * 0.1f, y = h * 0.78f).requiredWidth(w * 1.2f).height(h * 0.6f).clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = 0.28f)))
            Box(Modifier.align(Alignment.Center).offset(y = -h * 0.04f).rotate(scene.tilt)) {
                TernMark(64.dp, color = Color.White)
            }
        }
        Text(tr(scene.line), color = tk.muted, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 20.rem))
    }
}

/** An empty folder (MessageList `.empty`): an inbox icon and "Nothing here". */
@Composable
fun NothingHere(text: String = tr("Nothing here")) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 3.rem), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(0.6.rem)) {
        TernIcon("inbox", null, size = 40.dp, tint = tk.faint)
        Text(text, color = tk.muted)
    }
}

// --- Drawer state that lives outside one composition ---

/** Pinned view tiles, per device (the desktop's localStorage `tern.pinnedViews`). */
object PinnedViews {
    private const val KEY = "pinned_views"
    val DEFAULT = listOf("inboxes", "unread", "flagged", "replyLater", "orders")
    private val _value = MutableStateFlow(DEFAULT)
    val value: StateFlow<List<String>> = _value
    @Volatile private var loaded = false

    suspend fun load() {
        if (loaded) return
        loaded = true
        TernApp.instance.db.settings().get(KEY)?.let { raw ->
            runCatching { TernJson.decodeFromString<List<String>>(raw) }.getOrNull()?.let { _value.value = it }
        }
    }

    fun toggle(id: String) {
        val now = _value.value.let { if (id in it) it - id else it + id }
        _value.value = now
        TernApp.instance.scope.launch { TernApp.instance.db.settings().put(SettingRow(KEY, TernJson.encodeToString(now))) }
    }
}

/**
 * "Out-of-office reply is on" per account (accounts.svelte.ts `refreshAway`): asked once an
 * own account is online (at most every 10 minutes); failures leave it unknown.
 */
object AwayState {
    private val _value = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val value: StateFlow<Map<String, Boolean>> = _value
    private val asked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Is this out-of-office reply sending today (dates are UTC days)? */
    fun isAway(v: Vacation): Boolean {
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        return v.enabled && (v.fromDate == null || v.fromDate!! <= today) && (v.toDate == null || v.toDate!! >= today)
    }

    suspend fun refresh(account: AccountRow) {
        if (account.sharedFrom != null) return
        val now = System.currentTimeMillis()
        if (now - (asked[account.key] ?: 0L) < 10 * 60_000) return
        asked[account.key] = now
        val c = TernApp.instance.accounts.engine(account.key)?.client ?: return
        runCatching { c.loadFilters() }.onSuccess { st ->
            _value.value = _value.value + (account.key to isAway(st.filters.vacation))
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }
}

/** Storage per account, refreshed from [Files.storage] (at most every 5 minutes there). */
object StorageState {
    private val _value = MutableStateFlow<Map<String, StorageUse.Usage>>(emptyMap())
    val value: StateFlow<Map<String, StorageUse.Usage>> = _value

    /** The server's limit when set, else Tern's estimate (mail + files), like the desktop. */
    suspend fun refresh(account: String) {
        val s = runCatching { StorageUse.of(account) }.getOrNull() ?: return
        _value.value = _value.value + (account to s)
    }
}

/** Keeps [AwayState] and [StorageState] current for online own accounts. */
@Composable
fun RefreshAccountInfo(accounts: List<AccountRow>, status: Map<String, AccountStatus>) {
    val online = accounts.filter { it.sharedFrom == null && status[it.key]?.state == ConnState.ONLINE }.map { it.key }
    LaunchedEffect(online) {
        for (key in online) {
            val a = accounts.firstOrNull { it.key == key } ?: continue
            launch { AwayState.refresh(a) }
            launch { StorageState.refresh(key) }
        }
    }
}

/**
 * A storage bar under an account (Sidebar `.quota`): tap = Clean up. Without a limit only
 * "1.2 MB used" (mail and files added up), as on the desktop.
 */
@Composable
fun StorageBar(s: StorageUse.Usage, onClick: () -> Unit) {
    val tk = LocalTokens.current
    if (s.limit == null || s.limit <= 0) {
        Text(tr("{usage} used", "usage" to fileSize(s.used)), color = tk.muted, fontSize = 0.72.remSp,
            modifier = Modifier.padding(horizontal = 1.1.rem, vertical = 0.35.rem))
        return
    }
    val share = (s.used.toFloat() / s.limit).coerceIn(0f, 1f)
    Column(
        Modifier.padding(horizontal = 1.1.rem, vertical = 0.15.rem).fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable(onClick = onClick)
            .padding(vertical = 0.2.rem),
        verticalArrangement = Arrangement.spacedBy(0.2.rem),
    ) {
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)).background(tk.fg.copy(alpha = 0.1f))) {
            Box(Modifier.fillMaxWidth(maxOf(share, 0.015f)).fillMaxHeight().clip(RoundedCornerShape(50))
                .background(if (share > 0.9f) tk.danger else tk.accent))
        }
        Text(usageText(s.used, s.limit), color = tk.muted, fontSize = 0.72.remSp)
    }
}

/** "Out-of-office reply is on" (Sidebar `.away`): opens Settings › Out of office. */
@Composable
fun AwayLine(onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(horizontal = 0.9.rem, vertical = 0.15.rem).fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick)
            .padding(horizontal = 0.3.rem, vertical = 0.25.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.45.rem),
    ) {
        Box(Modifier.size(0.5.rem).clip(CircleShape).background(Color(0xFFF59E0B)))
        Text(tr("Out-of-office reply is on"), color = tk.muted, fontSize = 0.82.remSp)
    }
}

/** Local drafts that haven't reached the server yet (Sidebar `.local-drafts`). */
@Composable
fun UnsyncedDrafts(accounts: List<AccountRow>, onOpen: (account: String, draftId: String) -> Unit) {
    val tk = LocalTokens.current
    val drafts by TernApp.instance.db.drafts().all().collectAsState(emptyList())
    val unsynced = drafts.filter { d -> d.serverEmailId == null &&
        runCatching { !dev.tern.beta.compose.Drafts.isBlank(TernJson.decodeFromString<Draft>(d.data)) }.getOrDefault(true) }
    if (unsynced.isEmpty()) return
    val several = accounts.size > 1
    HorizontalDivider(color = tk.border)
    Column(Modifier.fillMaxWidth().padding(horizontal = 0.6.rem, vertical = 0.4.rem)) {
        Text(tr("Not yet synced").uppercase(), fontSize = 0.72.remSp, fontWeight = FontWeight.Bold, color = tk.muted,
            modifier = Modifier.padding(horizontal = 0.5.rem, vertical = 0.2.rem))
        for (d in unsynced.take(10)) {
            val subject = runCatching { TernJson.decodeFromString<Draft>(d.data).subject }.getOrDefault("")
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { onOpen(d.account, d.id) }.padding(horizontal = 0.7.rem, vertical = 0.35.rem),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem),
            ) {
                TernIcon("drafts", null, size = 15.dp, tint = tk.muted)
                Text(subject.ifBlank { tr("(no subject)") }, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 0.92.remSp)
                if (several) accounts.firstOrNull { it.key == d.account }?.let {
                    Box(Modifier.size(0.5.rem).clip(CircleShape).background(parseColor(it.color)))
                }
            }
        }
    }
}

/**
 * The account menu (Sidebar `.account-menu`), as a bottom-anchored panel: one card per
 * account (status dot, login / "Shared with you", storage or "Sign in again"), then Add
 * account and Settings.
 */
@Composable
fun AccountMenu(
    accounts: List<AccountRow>,
    status: Map<String, AccountStatus>,
    storage: Map<String, StorageUse.Usage>,
    onAccount: (AccountRow) -> Unit,
    onSignInAgain: (AccountRow) -> Unit,
    onAddAccount: () -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tk = LocalTokens.current
    androidx.compose.material3.DropdownMenu(true, onDismiss, containerColor = tk.surface, modifier = Modifier.widthIn(min = 16.rem, max = 19.rem)) {
        Text(tr("Accounts"), color = tk.muted, fontSize = 0.78.remSp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 1.rem, vertical = 0.3.rem))
        for (a in accounts) {
            val st = status[a.key]?.state
            val failed = st == ConnState.AUTH_FAILED
            val q = storage[a.key]
            Row(
                Modifier.fillMaxWidth().clickable { onDismiss(); if (failed) onSignInAgain(a) else onAccount(a) }
                    .padding(horizontal = 1.rem, vertical = 0.5.rem),
                horizontalArrangement = Arrangement.spacedBy(0.7.rem),
            ) {
                Box(Modifier.padding(top = 3.dp).size(1.2.rem)) {
                    AccountIcon(a, 1.2.rem) { Box(Modifier.fillMaxSize().clip(CircleShape).background(parseColor(a.color))) }
                    val dot = when (st) {
                        ConnState.ONLINE -> Color(0xFF16A34A)
                        ConnState.OFFLINE -> tk.faint
                        ConnState.AUTH_FAILED -> tk.danger
                        else -> Color(0xFFF59E0B)
                    }
                    Box(Modifier.align(Alignment.BottomEnd).offset(3.dp, 3.dp).size(0.6.rem).clip(CircleShape).background(tk.surface).padding(1.5.dp).clip(CircleShape).background(dot))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(accountName(a), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    when {
                        a.sharedFrom != null -> Text(tr("Shared with you"), color = tk.muted, fontSize = 0.82.remSp)
                        accountName(a) != a.username -> Text(a.username, color = tk.muted, fontSize = 0.82.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (failed) Text(tr("Sign in again"), color = tk.danger, fontSize = 0.82.remSp, fontWeight = FontWeight.SemiBold)
                    else if (q != null && (q.limit == null || q.limit <= 0)) {
                        Text(tr("{usage} used", "usage" to fileSize(q.used)), color = tk.muted, fontSize = 0.78.remSp)
                    } else if (q != null) {
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)).background(tk.fg.copy(alpha = 0.1f))) {
                            Box(Modifier.fillMaxWidth((q.used.toFloat() / q.limit!!).coerceIn(0.015f, 1f)).fillMaxHeight().clip(RoundedCornerShape(50)).background(tk.accent))
                        }
                        Text(usageText(q.used, q.limit), color = tk.muted, fontSize = 0.78.remSp)
                    }
                }
            }
        }
        HorizontalDivider(color = tk.border)
        androidx.compose.material3.DropdownMenuItem(
            text = { Text(tr("Add account")) }, leadingIcon = { TernIcon("userPlus", null, size = 16.dp, tint = tk.muted) },
            onClick = { onDismiss(); onAddAccount() },
        )
        androidx.compose.material3.DropdownMenuItem(
            text = { Text(tr("Settings")) }, leadingIcon = { TernIcon("settings", null, size = 16.dp, tint = tk.muted) },
            onClick = { onDismiss(); onSettings() },
        )
    }
}

/**
 * "Sign in again" for one account (MailView's login dialog with `prefill`): the login
 * screen with the address filled in, under "{account} needs you to sign in again.".
 */
@Composable
fun SignInAgainDialog(account: AccountRow, onClose: () -> Unit) {
    val tk = LocalTokens.current
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize()) {
            LoginScreen(onDone = onClose, onCancel = onClose, prefill = account.username)
            Text(
                tr("{account} needs you to sign in again.", "account" to accountName(account)),
                color = tk.fg, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 0.8.rem, start = 1.rem, end = 1.rem)
                    .clip(RoundedCornerShape(tk.radius)).background(tk.surface).padding(horizontal = 0.9.rem, vertical = 0.5.rem),
            )
        }
    }
}

/** Does this own account offer "Recover deleted items" (Stalwart management objects)? */
fun recoverable(a: AccountRow?): Boolean = a != null && a.sharedFrom == null && a.hasCap(Cap.STALWART)

/**
 * Offline, seen from anywhere: a small pill above the bottom bar on the screens without the
 * mail list's [OfflineBanner] ("Offline · 3 changes waiting"), and once the connection is back
 * with changes that waited, a short "Back online" note when they're sent.
 */
@Composable
fun OfflinePill(modifier: Modifier, show: Boolean, nav: Nav) {
    val tk = LocalTokens.current
    val app = TernApp.instance
    val status by app.accounts.status.collectAsState()
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val pending by app.db.mail().opCount().collectAsState(0)
    val own = accounts.filter { it.sharedFrom == null }
    val offline = own.isNotEmpty() && own.all { status[it.key]?.state == ConnState.OFFLINE }
    // Changes that waited while offline: say so when they've gone out.
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(offline, pending) {
        if (offline && pending > 0) waited = true
        if (!offline && waited && pending == 0) {
            waited = false
            nav.toast(tr("Back online. Your changes are sent."))
        }
    }
    androidx.compose.animation.AnimatedVisibility(show && offline, modifier,
        enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.slideInVertically { it / 2 },
        exit = androidx.compose.animation.fadeOut()) {
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(tk.surface).border(1.dp, tk.border, RoundedCornerShape(50))
                .padding(horizontal = 0.8.rem, vertical = 0.35.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
        ) {
            TernIcon("offline", null, size = 14.dp, tint = tk.muted)
            Text(
                if (pending > 0) tn("Offline · {n} change waiting", "Offline · {n} changes waiting", pending) else tr("Offline"),
                color = tk.fg, fontSize = 0.85.remSp, maxLines = 1,
            )
        }
    }
}
