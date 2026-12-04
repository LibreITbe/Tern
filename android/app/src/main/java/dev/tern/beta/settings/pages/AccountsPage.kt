package dev.tern.beta.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.beta.settings.StorageUse
import dev.tern.beta.files.fileSize
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.AccountRow
import dev.tern.beta.sync.AuthMethod
import dev.tern.beta.sync.ConnState
import dev.tern.beta.ui.*
import dev.tern.core.jmap.Cap
import dev.tern.core.jmap.TernJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings.svelte ACCOUNT_COLORS. */
private val ACCOUNT_COLORS = listOf("#4f46e5", "#0d9488", "#e11d48", "#d97706", "#2563eb", "#16a34a", "#9333ea", "#64748b")

private fun AccountRow.has(cap: String) = runCatching { TernJson.decodeFromString<List<String>>(capabilities) }.getOrDefault(emptyList()).contains(cap)

/**
 * Settings › Accounts (Settings.svelte's last tab): settings on all devices, then a card per
 * account (status, storage, order, colour, sign in again, clear saved mail, remove, recover
 * deleted items).
 */
@Composable
fun AccountsPage(onAddAccount: () -> Unit) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val s by Prefs.value.collectAsState()
    val all by app.db.accounts().all().collectAsState(emptyList())
    val statuses by app.accounts.status.collectAsState()
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var signingIn by remember { mutableStateOf<AccountRow?>(null) }
    var recovering by remember { mutableStateOf<String?>(null) }
    val several = all.size > 1

    // Settings on all devices.
    val candidates = all.filter { it.sharedFrom == null && it.has(Cap.FILENODE) }
    if (candidates.isNotEmpty()) {
        val holder = candidates.firstOrNull { it.key == s.syncAccount } ?: candidates.first()
        SettingRow(tr("Settings on all devices"), divider = false) {
            CheckLine(tr("Use the same settings on every device where you use Tern"), s.syncSettings) { v -> Prefs.update { it.copy(syncSettings = v) }; scope.launch { runCatching { dev.tern.beta.settings.SettingsSync.check() } } }
        }
        if (s.syncSettings && candidates.size > 1) {
            SettingRow(tr("Kept in"), divider = false) {
                Select(candidates.map { it.key to accountLabel(it) }, holder.key, { v -> Prefs.update { it.copy(syncAccount = v) }; scope.launch { runCatching { dev.tern.beta.settings.SettingsSync.check() } } }, Modifier.widthIn(max = 20.rem))
            }
        }
        Hint(tr("Look, theme, reading and writing preferences are kept in a small file in the Files of {account} (folder .tern). Other apps that show your files can see that folder; Tern hides it. Things about this computer (sidebar width, background picture, closing to the tray) stay here.",
            "account" to accountLabel(holder)))
    }

    Spacer(Modifier.height(0.6.rem))
    all.forEachIndexed { i, a ->
        val acc = a.color.takeIf { it.startsWith("#") }?.let { hex(it) } ?: tk.accent
        val shape = RoundedCornerShape(tk.radius)
        val st = statuses[a.key]
        Row(Modifier.fillMaxWidth().padding(bottom = 0.8.rem).clip(shape).background(tk.surface2).border(1.dp, tk.border, shape).height(IntrinsicSize.Min)) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(acc))
            Column(Modifier.weight(1f).padding(1.rem), verticalArrangement = Arrangement.spacedBy(0.7.rem)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.9.rem)) {
                    Avatar(a.displayName.ifBlank { null }, if (a.sharedFrom != null) a.displayName else a.username, 44)
                    Column(Modifier.weight(1f)) {
                        Text(accountLabel(a), color = tk.fg, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(subtitle(a, all), color = tk.muted, fontSize = 0.85.remSp)
                        StorageLine(a)
                    }
                    StatusPill(st?.state)
                    if (several) {
                        Column {
                            IconBtn("chevron", tr("Move up"), { scope.launch { move(all, a.key, -1) } }, enabled = i > 0, size = 13, rotate = 180f)
                            IconBtn("chevron", tr("Move down"), { scope.launch { move(all, a.key, 1) } }, enabled = i < all.size - 1, size = 13)
                        }
                    }
                }
                if (several) ColourSwatches(a) { c -> scope.launch { app.db.accounts().get(a.key)?.let { app.db.accounts().upsert(it.copy(color = c)) } } }
                val c = confirm
                when {
                    c?.first == a.key && c.second == "reset" -> {
                        Text(tr("Download all mail of this account again?"), color = tk.fg, fontWeight = FontWeight.Medium)
                        Text(tr("Keeps drafts and changes waiting to sync"), color = tk.muted, fontSize = 0.85.remSp)
                        Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                            Btn(tr("Clear and sync again"), { scope.launch { resetCache(a); confirm = null; notice = a.key } }, kind = Kind.DANGER, small = true)
                            Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                        }
                    }
                    c?.first == a.key && c.second == "remove" -> {
                        Text(tr("Remove {account} and its saved mail from this device?", "account" to accountLabel(a)), color = tk.fg, fontWeight = FontWeight.Medium)
                        Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                            Btn(tr("Remove"), { scope.launch { app.accounts.removeAccount(a.key) }; confirm = null }, kind = Kind.DANGER, small = true)
                            Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                        }
                    }
                    else -> FlowButtons {
                        if (st?.state == ConnState.AUTH_FAILED && a.sharedFrom == null) Btn(tr("Sign in again"), { signingIn = a }, small = true)
                        Btn(tr("Clear saved mail…"), { confirm = a.key to "reset"; notice = null }, kind = Kind.SECONDARY, small = true)
                        if (a.sharedFrom == null) {
                            Btn(if (several) tr("Remove") else tr("Sign out"), { confirm = a.key to "remove" }, kind = Kind.SECONDARY, icon = "logout", small = true)
                        }
                    }
                }
                if (a.sharedFrom == null && a.has(Cap.STALWART)) {
                    Btn(tr("Recover deleted items"), { recovering = a.key }, kind = Kind.GHOST, icon = "undo", small = true)
                }
            }
        }
    }
    notice?.let { k -> all.firstOrNull { it.key == k }?.let { OkLine(tr("{account}: saved mail cleared, syncing again…", "account" to accountLabel(it))) } }
    Btn(tr("Add account"), onAddAccount, kind = Kind.SECONDARY, icon = "plus")
    Hint(tr("Each account keeps its own saved mail. Removing one deletes only its saved mail and sign-in from this device; the mail stays on the server."),
        Modifier.padding(top = 0.6.rem))

    signingIn?.let { a ->
        Dialog({ signingIn = null }, DialogProperties(usePlatformDefaultWidth = false)) {
            Canvas(Modifier.fillMaxSize()) { LoginScreen(onDone = { signingIn = null }, onCancel = { signingIn = null }, prefill = a.username) }
        }
    }
    recovering?.let { k -> RecoverDialog(k) { recovering = null } }
}

@Composable
private fun FlowButtons(content: @Composable () -> Unit) {
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(0.6.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) { content() }
}

private fun subtitle(a: AccountRow, all: List<AccountRow>): String {
    if (a.sharedFrom != null) {
        val parent = all.firstOrNull { it.key == a.sharedFrom }
        return tr("Shared with you · seen through {account}", "account" to (parent?.let { accountLabel(it) } ?: ""))
    }
    val host = runCatching { java.net.URI(a.server).host }.getOrNull() ?: a.server
    val how = when (val m = runCatching { TernJson.decodeFromString<AuthMethod>(a.auth) }.getOrNull()) {
        is AuthMethod.OAuth -> tr("browser sign-in ({host})", "host" to (runCatching { java.net.URI(m.issuer).host }.getOrNull() ?: m.issuer))
        else -> tr("password in your system keyring")
    }
    return (if (a.username != accountLabel(a)) "${a.username} · " else "") + "$host · $how"
}

/**
 * "Storage: 1.2 GB of 5 GB (24%)" when the server sets a limit, else Tern's estimate
 * "Storage: 1.2 GB used (mail and files; no limit set)" (Settings.svelte).
 */
@Composable
private fun StorageLine(a: AccountRow) {
    var storage by remember(a.key) { mutableStateOf<StorageUse.Usage?>(null) }
    LaunchedEffect(a.key) {
        storage = StorageUse.cached(a.key)
        storage = runCatching { StorageUse.of(a.key) }.getOrNull() ?: storage
    }
    val q = storage ?: return
    val limit = q.limit
    Text(
        if (limit != null && limit > 0) {
            val pct = Math.round(q.used * 100.0 / limit)
            tr("Storage: {usage} ({percent}%)", "usage" to tr("{used} of {limit}", "used" to fileSize(q.used), "limit" to fileSize(limit)), "percent" to pct)
        } else tr("Storage: {size} used (mail and files; no limit set)", "size" to fileSize(q.used)),
        color = LocalTokens.current.muted, fontSize = 0.85.remSp,
    )
}

@Composable
private fun StatusPill(state: ConnState?) {
    val tk = LocalTokens.current
    val (text, color) = when (state) {
        ConnState.AUTH_FAILED -> tr("Needs sign-in") to tk.danger
        ConnState.ONLINE -> tr("Connected") to tk.ok
        ConnState.OFFLINE -> tr("Offline") to tk.muted
        ConnState.CONNECTING, null -> tr("Connecting…") to tk.muted
    }
    Text(
        text, color = color, fontSize = 0.78.remSp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.12f)).padding(horizontal = 0.55.rem, vertical = 0.15.rem),
    )
}

@Composable
private fun ColourSwatches(a: AccountRow, onPick: (String) -> Unit) {
    val tk = LocalTokens.current
    val desc = tr("Colour of {account}", "account" to accountLabel(a))
    Row(Modifier.horizontalScroll(rememberScrollState()).semantics { contentDescription = desc }, horizontalArrangement = Arrangement.spacedBy(0.35.rem)) {
        ACCOUNT_COLORS.forEach { c ->
            val on = a.color.equals(c, true)
            Box(
                Modifier.size(1.5.rem + 6.dp).then(if (on) Modifier.border(2.dp, hex(c), CircleShape) else Modifier).padding(3.dp)
                    .clip(CircleShape).background(hex(c)).selectable(on, role = Role.RadioButton) { onPick(c) },
            )
        }
    }
}

private suspend fun move(all: List<AccountRow>, key: String, step: Int) {
    val keys = all.map { it.key }.toMutableList()
    val i = keys.indexOf(key)
    val j = i + step
    if (i < 0 || j < 0 || j >= keys.size) return
    keys[i] = keys[j].also { keys[j] = keys[i] }
    val db = TernApp.instance.db
    keys.forEachIndexed { pos, k -> db.accounts().get(k)?.let { if (it.position != pos) db.accounts().upsert(it.copy(position = pos)) } }
}

/** "Clear saved mail": the account's mail cache goes, drafts and queued changes stay; then a full sync. */
private suspend fun resetCache(a: AccountRow) {
    val app = TernApp.instance
    app.accounts.stop(a.key)
    withContext(Dispatchers.IO) {
        val w = app.db.openHelper.writableDatabase
        for (t in listOf("mailbox", "email", "email_mailbox", "thread", "body", "blob", "mailbox_page", "email_fts")) {
            w.execSQL("DELETE FROM $t WHERE account = ?", arrayOf(a.key))
        }
        w.execSQL("DELETE FROM sync_state WHERE account = ? AND type IN ('Mailbox', 'Email', 'Thread')", arrayOf(a.key))
    }
    app.db.accounts().get(a.key)?.let { app.accounts.start(it) }
}
