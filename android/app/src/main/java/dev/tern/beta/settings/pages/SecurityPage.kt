package dev.tern.beta.settings.pages

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.sync.Accounts
import dev.tern.beta.sync.AuthMethod
import dev.tern.beta.ui.*
import dev.tern.core.jmap.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Settings › Sign-in and security (port of AccountSecurity.svelte + AppPasswords.svelte):
 * change the password, see two-step verification (switched on/off on the server's own
 * page), sign out browser sign-ins, delete passkeys, and app passwords (the secret is
 * shown once, never stored). Stalwart only (`urn:stalwart:jmap`); online only.
 */

private class SecurityData(val overview: SecurityOverview?, val passwords: List<AppPassword>?, val stalwart: Boolean)

@Composable
fun SecurityPage(nav: Nav) {
    val accounts = ownAccounts()
    var key by rememberAccount(accounts)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var data by remember { mutableStateOf<SecurityData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(key, reload) {
        val k = key ?: return@LaunchedEffect
        error = null
        try {
            data = online(k) { e ->
                val stalwart = (e.client.session ?: e.client.connect()).has(Cap.STALWART)
                if (!stalwart) SecurityData(null, null, false)
                else SecurityData(runCatching { e.client.securityOverview() }.getOrNull(), runCatching { e.client.appPasswords() }.getOrNull(), true)
            }
        } catch (e: Exception) {
            data = null
            error = errorText(e)
        }
    }

    val row = accounts.firstOrNull { it.key == key }
    val method = row?.let { runCatching { TernJson.decodeFromString<AuthMethod>(it.auth) }.getOrNull() }
    val ownClientId = (method as? AuthMethod.OAuth)?.clientId

    fun act(op: suspend (JmapClient) -> Unit) {
        val k = key ?: return
        confirm = null; error = null
        scope.launch {
            try { online(k) { op(it.client) }; reload++ } catch (e: Exception) { error = errorText(e) }
        }
    }

    PageColumn {
        AccountPicker(accounts, key) { key = it; data = null }
        notice?.let { OkLine(it) }
        ErrorLine(error)
        val d = data
        if (d == null) {
            if (error == null) Hint(tr("Loading…")) else Btn(tr("Try again"), { reload++ }, kind = Kind.SECONDARY)
            return@PageColumn
        }
        if (!d.stalwart) {
            Hint(tr("This mail server doesn't offer these settings."))
            return@PageColumn
        }

        Label(tr("Password"))
        PasswordChange(key!!, method) { notice = it }

        val o = d.overview
        if (o != null) {
            Label(tr("Two-step verification"))
            when (o.twoFactor) {
                true -> Hint(tr("On: signing in asks for a code from your authenticator app."))
                false -> Hint(tr("Off. Turn it on to ask for a code from your phone when signing in."))
                null -> {}
            }
            if (method == AuthMethod.Basic && o.twoFactor != true) {
                Hint(tr("Tern signs in to this account with a password: after turning it on, sign in again with “Browser” or use an app password."))
            }
            Btn(tr("Manage on your server"), {
                val url = (row?.server ?: return@Btn).trimEnd('/').let { s -> Uri.parse(s).let { "${it.scheme}://${it.authority}/account" } }
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }, kind = Kind.SECONDARY, small = true, icon = "shieldCheck")

            Label(tr("Apps signed in through the browser"))
            if (o.grants.isEmpty()) Hint(tr("None."))
            o.grants.forEach { g ->
                val name = if (g.clientKind == "firstParty") tr("Your server's web interface") else g.clientName.ifBlank { tr("(unnamed app)") }
                val bits = buildList {
                    add(tr("Signed in {date}", "date" to fmtDate(g.createdAt)))
                    g.lastUsedAt?.let { add(tr("last used {date}", "date" to fmtDate(it))) }
                    g.remoteIp?.let { add(it) }
                    if (g.clientKind == "dynamic" || g.clientKind == "metadataDocument") add(tr("not verified by your administrator"))
                }
                ItemRow(
                    title = name + if (ownClientId != null && g.clientId == ownClientId) " · " + tr("Tern") else "",
                    sub = bits.joinToString(" · "),
                ) {
                    if (confirm == ("grant" to g.id)) {
                        Btn(tr("Sign out"), { act { it.revokeGrant(g.id) } }, kind = Kind.DANGER, small = true)
                        Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                    } else {
                        Btn(tr("Sign out…"), { confirm = "grant" to g.id }, kind = Kind.SECONDARY, small = true)
                    }
                }
            }
            if (ownClientId != null && o.grants.isNotEmpty()) {
                Hint(tr("Signing out the one marked Tern signs out every Tern that shares it; you'll be asked to sign in again."))
            }

            Label(tr("Passkeys"))
            if (o.passkeys.isEmpty()) Hint(tr("None. Passkeys are added on your server's account page."))
            o.passkeys.forEach { p ->
                ItemRow(p.description.ifBlank { tr("(unnamed passkey)") }, tr("Made {date}", "date" to fmtDate(p.createdAt))) {
                    if (confirm == ("passkey" to p.id)) {
                        Btn(tr("Delete"), { act { it.deletePasskey(p.id) } }, kind = Kind.DANGER, small = true)
                        Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                    } else {
                        IconBtn("trash", tr("Delete {name}", "name" to p.description), { confirm = "passkey" to p.id })
                    }
                }
            }
        }

        d.passwords?.let { list -> AppPasswords(key!!, list, confirm, { confirm = it }) { reload++ } }
    }
}

@Composable
private fun ItemRow(title: String, sub: String, actions: @Composable RowScope.() -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold, color = tk.fg)
        if (sub.isNotBlank()) Text(sub, color = tk.muted, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

@Composable
private fun PasswordChange(key: String, method: AuthMethod?, onNotice: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var changing by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    if (!changing) {
        Btn(tr("Change password…"), { changing = true }, kind = Kind.SECONDARY, small = true)
        return
    }
    val mismatch = repeat.isNotEmpty() && next != repeat
    Field(current, { current = it }, label = tr("Current password"), password = true)
    Spacer(Modifier.height(8.dp))
    Field(next, { next = it }, label = tr("New password"), password = true)
    Text(tr("At least 8 characters."), color = LocalTokens.current.muted, style = MaterialTheme.typography.bodySmall)
    Spacer(Modifier.height(8.dp))
    Field(repeat, { repeat = it }, label = tr("New password again"), password = true)
    if (mismatch) ErrorLine(tr("The two new passwords differ."))
    ErrorLine(error)
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn(if (busy) tr("Changing…") else tr("Change password"), {
            busy = true; error = null
            val cur = current
            val new = next
            scope.launch {
                try {
                    online(key) { it.client.changePassword(cur.toCharArray(), new.toCharArray()) }
                    // Keep signing in only when the stored secret was exactly the old password.
                    val app = TernApp.instance
                    val name = Accounts.secretName(key)
                    val reconnected = method == AuthMethod.Basic && withContext(Dispatchers.IO) { app.accounts.secrets.get(name) } == cur
                    if (reconnected) {
                        withContext(Dispatchers.IO) { app.accounts.secrets.put(name, new) }
                        app.db.accounts().get(key)?.let { row ->
                            val shared = app.db.accounts().list().filter { it.sharedFrom == key }
                            app.accounts.stop(key); app.accounts.start(row)
                            shared.forEach { s -> app.accounts.stop(s.key); app.accounts.start(s) }
                        }
                    }
                    onNotice(if (reconnected) tr("Password changed. Tern signs in with the new one from now on.") else tr("Password changed. Other apps that use it need the new one."))
                    changing = false; current = ""; next = ""; repeat = ""
                } catch (e: Exception) {
                    error = errorText(e)
                } finally {
                    busy = false
                }
            }
        }, enabled = !busy && !mismatch && next.length >= 8 && current.isNotEmpty() && next == repeat)
        Btn(tr("Cancel"), { changing = false; current = ""; next = ""; repeat = "" }, kind = Kind.SECONDARY)
    }
}

@Composable
private fun AppPasswords(
    key: String,
    list: List<AppPassword>,
    confirm: Pair<String, String>?,
    setConfirm: (Pair<String, String>?) -> Unit,
    reload: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tk = LocalTokens.current
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // The new secret: shown once, kept only while this page is open.
    var fresh by remember(key) { mutableStateOf<Pair<String, String>?>(null) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(2000); copied = false } }

    Label(tr("App passwords"))
    Hint(tr("For your phone or other mail apps. With two-factor sign-in they can't use your normal password."))
    fresh?.let { (label, secret) ->
        Column(
            Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(10.dp)).background(tk.accentSoft)
                .border(1.dp, tk.accent.copy(alpha = 0.4f), RoundedCornerShape(10.dp)).padding(12.dp),
        ) {
            Text(tr("App password for “{name}”", "name" to label), fontWeight = FontWeight.SemiBold, color = tk.fg)
            SelectionContainer { Text(secret, fontFamily = FontFamily.Monospace, fontSize = 16.sp, color = tk.fg, modifier = Modifier.padding(vertical = 8.dp)) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn(if (copied) tr("Copied") else tr("Copy"), { copyText(context, secret, sensitive = true); copied = true }, kind = Kind.SECONDARY, small = true, icon = "copy")
                IconBtn("close", tr("Close"), { fresh = null })
            }
            Text(tr("Shown only now: copy it into the other app."), color = tk.muted, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (list.isEmpty()) Empty(tr("No app passwords yet."))
    list.forEach { p ->
        ItemRow(p.description.ifBlank { tr("(no name)") }, tr("Made {date}", "date" to fmtDate(p.createdAt))) {
            if (confirm == ("app" to p.id)) {
                Btn(tr("Delete"), {
                    setConfirm(null); error = null
                    scope.launch {
                        try { online(key) { it.client.deleteAppPassword(p.id) }; reload() } catch (e: Exception) { error = errorText(e) }
                    }
                }, kind = Kind.DANGER, small = true)
                Btn(tr("Cancel"), { setConfirm(null) }, kind = Kind.SECONDARY, small = true)
            } else {
                IconBtn("trash", tr("Delete {name}", "name" to p.description), { setConfirm("app" to p.id) })
            }
        }
    }
    Text(tr("New app password"), color = tk.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Field(name, { name = it }, Modifier.weight(1f), placeholder = tr("e.g. Phone"))
        Btn(tr("Create"), {
            val n = name.trim()
            busy = true; error = null
            scope.launch {
                try {
                    val made = online(key) { it.client.createAppPassword(n) }
                    fresh = n to String(made.secret)
                    made.secret.fill(' ')
                    name = ""
                    reload()
                } catch (e: Exception) { error = errorText(e) } finally { busy = false }
            }
        }, enabled = !busy && name.isNotBlank(), icon = "plus")
    }
    ErrorLine(error)
}
