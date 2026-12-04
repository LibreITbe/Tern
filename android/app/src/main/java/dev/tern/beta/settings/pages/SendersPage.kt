package dev.tern.beta.settings.pages

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.store.IdentityRow
import dev.tern.beta.ui.*
import dev.tern.core.filters.parseAddressList
import dev.tern.core.jmap.*
import dev.tern.core.model.Address
import dev.tern.core.model.Identity
import dev.tern.core.render.htmlToText
import dev.tern.core.render.cleanHtml
import dev.tern.core.render.sanitizeSignature
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Settings › Sender addresses (port of IdentitySettings.svelte + the signature part of
 * Settings › Writing): the identities of each own account (name, address, reply-to,
 * automatic BCC) and their signatures, all kept on the server (Identity/set), so
 * webmail and other devices use them too. Online only.
 */

/** Stalwart refuses `htmlSignature` / `textSignature` of 2048 bytes or more. */
private const val SIGNATURE_MAX_BYTES = 2047

/** Largest signature file "Import HTML file…" reads (Settings.svelte `SIGNATURE_FILE_MAX`). */
private const val SIGNATURE_FILE_MAX = 64 * 1024

private fun show(list: List<Address>) = list.joinToString(", ") { if (!it.name.isNullOrBlank()) "${it.name} <${it.email}>" else it.email }

private class Editing(val account: String, val id: String?, name: String, email: String, replyTo: String, bcc: String) {
    var name by mutableStateOf(name)
    var email by mutableStateOf(email)
    var replyTo by mutableStateOf(replyTo)
    var bcc by mutableStateOf(bcc)
}

/** Fresh identities from the server, written to the cache. */
private suspend fun refreshIdentities(key: String): List<Identity> = online(key) { e ->
    val list = e.client.identities()
    val mail = TernApp.instance.db.mail()
    val dirty = mail.identities(key).filter { it.dirty }.associateBy { it.id }
    mail.putIdentities(list.map { i -> dirty[i.id] ?: IdentityRow(key, i.id, TernJson.encodeToString(Identity.serializer(), i)) })
    mail.pruneIdentities(key, list.map { it.id }.ifEmpty { listOf("") })
    list
}

private suspend fun cachedIdentities(key: String): List<Identity> =
    TernApp.instance.db.mail().identities(key).mapNotNull { runCatching { TernJson.decodeFromString(Identity.serializer(), it.data) }.getOrNull() }

@Composable
fun SendersPage(nav: Nav) {
    val accounts = ownAccounts()
    val scope = rememberCoroutineScope()
    val lists = remember { mutableStateMapOf<String, List<Identity>>() }
    var editing by remember { mutableStateOf<Editing?>(null) }
    var confirming by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(accounts.map { it.key }) {
        for (a in accounts) {
            lists[a.key] = cachedIdentities(a.key)
            launch { runCatching { lists[a.key] = refreshIdentities(a.key) } }
        }
    }

    fun addressesOf(account: String) = lists[account].orEmpty().map { it.email.lowercase() }.distinct()

    PageColumn {
        Hint(tr("The names and addresses you send from, kept on your mail server (webmail uses them too). Your server decides which addresses are yours: your own and your aliases."))
        for (a in accounts) {
            val list = lists[a.key].orEmpty()
            if (accounts.size > 1) Label(accountLabel(a))
            for (i in list) {
                val ed = editing
                if (ed != null && ed.id == i.id && ed.account == a.key) {
                    IdentityForm(ed, addressesOf(a.key), busy, error, onSave = {
                        val replyTo = parseAddressList(ed.replyTo)
                        val bcc = parseAddressList(ed.bcc)
                        if (replyTo == null || bcc == null) { error = tr("Not a valid email address."); return@IdentityForm }
                        busy = true; error = null
                        scope.launch {
                            try {
                                online(a.key) { it.client.saveIdentity(IdentityEdit(ed.id, ed.name, ed.email, replyTo, bcc)) }
                                lists[a.key] = refreshIdentities(a.key)
                                TernApp.instance.accounts.wake(a.key)
                                editing = null
                            } catch (e: Exception) { error = errorText(e) } finally { busy = false }
                        }
                    }, onCancel = { editing = null; error = null })
                    continue
                }
                IdentityLine(i, confirming == i.id, busy, canEdit = editing == null, canDelete = i.mayDelete && list.size > 1,
                    onEdit = { error = null; editing = Editing(a.key, i.id, i.name, i.email, show(i.replyTo), show(i.bcc)) },
                    onDelete = { confirming = i.id },
                    onConfirm = {
                        busy = true; error = null
                        scope.launch {
                            try {
                                online(a.key) { it.client.deleteIdentity(i.id) }
                                lists[a.key] = refreshIdentities(a.key)
                                TernApp.instance.accounts.wake(a.key)
                                confirming = null
                            } catch (e: Exception) { error = errorText(e) } finally { busy = false }
                        }
                    },
                    onCancel = { confirming = null })
            }
            val ed = editing
            if (ed != null && ed.id == null && ed.account == a.key) {
                IdentityForm(ed, addressesOf(a.key), busy, error, onSave = {
                    val replyTo = parseAddressList(ed.replyTo)
                    val bcc = parseAddressList(ed.bcc)
                    if (replyTo == null || bcc == null) { error = tr("Not a valid email address."); return@IdentityForm }
                    busy = true; error = null
                    scope.launch {
                        try {
                            online(a.key) { it.client.saveIdentity(IdentityEdit(null, ed.name, ed.email, replyTo, bcc)) }
                            lists[a.key] = refreshIdentities(a.key)
                            TernApp.instance.accounts.wake(a.key)
                            editing = null
                        } catch (e: Exception) { error = errorText(e) } finally { busy = false }
                    }
                }, onCancel = { editing = null; error = null })
            } else {
                Btn(tr("Add a sender"), { error = null; editing = Editing(a.key, null, "", addressesOf(a.key).firstOrNull() ?: "", "", "") },
                    kind = Kind.SECONDARY, small = true, icon = "plus", enabled = editing == null, modifier = Modifier.padding(top = 6.dp))
            }
        }
        if (editing == null) ErrorLine(error)

        SignatureEditor(accounts.map { it.key to accountLabel(it) }, lists) { key, list -> lists[key] = list }
    }
}

@Composable
private fun IdentityLine(
    i: Identity,
    confirming: Boolean,
    busy: Boolean,
    canEdit: Boolean,
    canDelete: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val tk = LocalTokens.current
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (i.name.isNotBlank() && i.name != i.email) i.name else tr("(no name)"), fontWeight = FontWeight.SemiBold, color = tk.fg)
            Text(i.email, color = tk.muted, style = MaterialTheme.typography.bodySmall)
            if (i.replyTo.isNotEmpty()) Text(tr("Replies to {addresses}", "addresses" to show(i.replyTo)), color = tk.muted, style = MaterialTheme.typography.bodySmall)
            if (i.bcc.isNotEmpty()) Text(tr("Always BCC {addresses}", "addresses" to show(i.bcc)), color = tk.muted, style = MaterialTheme.typography.bodySmall)
        }
        if (confirming) {
            Btn(tr("Delete"), onConfirm, kind = Kind.DANGER, small = true, enabled = !busy)
            Spacer(Modifier.width(6.dp))
            Btn(tr("Cancel"), onCancel, kind = Kind.SECONDARY, small = true)
        } else {
            Btn(tr("Edit"), onEdit, kind = Kind.GHOST, small = true, enabled = canEdit)
            if (canDelete) IconBtn("trash", tr("Delete"), onDelete, enabled = canEdit)
        }
    }
}

@Composable
private fun IdentityForm(ed: Editing, own: List<String>, busy: Boolean, error: String?, onSave: () -> Unit, onCancel: () -> Unit) {
    Card {
        Field(ed.name, { ed.name = it }, label = tr("Name"), placeholder = tr("Your name"))
        Spacer(Modifier.height(8.dp))
        if (ed.id == null && own.size > 1) {
            Text(tr("Address"), color = LocalTokens.current.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 4.dp))
            Select(own.map { it to it } + listOfNotNull((ed.email to ed.email).takeIf { ed.email.isNotBlank() && ed.email.lowercase() !in own }),
                ed.email, { ed.email = it }, Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
        }
        Field(ed.email, { ed.email = it }, label = if (ed.id == null && own.size > 1) null else tr("Address"), enabled = ed.id == null, keyboard = KeyboardType.Email)
        Spacer(Modifier.height(8.dp))
        Field(ed.replyTo, { ed.replyTo = it }, label = tr("Reply-To"), placeholder = tr("Optional: where replies should go"), keyboard = KeyboardType.Email)
        Spacer(Modifier.height(8.dp))
        Field(ed.bcc, { ed.bcc = it }, label = tr("Always BCC"), placeholder = tr("Optional: e.g. an archive address"), keyboard = KeyboardType.Email)
        ErrorLine(error)
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (busy) tr("Saving…") else tr("Save"), onSave, enabled = !busy && ed.email.contains('@'))
            Btn(tr("Cancel"), onCancel, kind = Kind.SECONDARY)
        }
    }
}

// --- signatures --------------------------------------------------------------------------

@Composable
private fun SignatureEditor(
    accounts: List<Pair<String, String>>,
    lists: Map<String, List<Identity>>,
    onSaved: (String, List<Identity>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val all = accounts.flatMap { (k, label) -> lists[k].orEmpty().map { Triple(k, label, it) } }
    var chosen by remember { mutableStateOf<String?>(null) }
    val current = all.firstOrNull { "${it.first}|${it.third.id}" == chosen } ?: all.firstOrNull()
    var html by remember { mutableStateOf("") }
    /** What the editor was (re)loaded with, and a counter that reloads it (other sender, import). */
    var loadedHtml by remember { mutableStateOf("") }
    var version by remember { mutableStateOf(0) }
    val handle = remember { dev.tern.beta.compose.RichEditorHandle() }
    var dirty by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf("clean") }
    var error by remember { mutableStateOf<String?>(null) }
    val currentKey = current?.let { "${it.first}|${it.third.id}" }
    LaunchedEffect(currentKey) {
        val i = current?.third ?: return@LaunchedEffect
        html = i.htmlSignature.ifBlank {
            i.textSignature.lines().joinToString("<br>") { it.replace("&", "&amp;").replace("<", "&lt;") }
        }
        loadedHtml = html; version++
        dirty = false; state = "clean"; error = null
    }
    val context = LocalContext.current
    // Import: the file replaces the editor's content, sanitized like the desktop's `clean_html`
    // for the signature editor (any https image kept); saved as usual.
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        error = null
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) { readSignatureFile(context, uri) }
                if (text == null) { error = tr("That file is too large for a signature (at most 64 KB)."); return@launch }
                html = withContext(Dispatchers.Default) { cleanHtml(text, emptyList(), signature = true) }
                loadedHtml = html; version++
                dirty = true; state = "dirty"
            } catch (e: Exception) { error = errorText(e) }
        }
    }

    Label(tr("Signature"))
    if (current == null) {
        Empty(tr("Sending addresses load once you're connected."))
        return
    }
    Hint(tr("Saved on your mail server, so webmail and your other devices use it too."))
    if (all.size > 1) {
        Select(all.map { (k, label, i) ->
            "$k|${i.id}" to (if (i.name.isNotBlank()) "${i.name} <${i.email}>" else i.email) + if (accounts.size > 1) " ($label)" else ""
        }, currentKey, { chosen = it }, Modifier.fillMaxWidth().padding(bottom = 8.dp), description = tr("Signature for"))
    }
    // A rich editor like the composer's (RichEditor.svelte): web images (a logo) show as copies
    // fetched by Tern, and go back to links when read.
    if (version > 0) key(version) {
        val v = version
        val tk = LocalTokens.current
        dev.tern.beta.compose.SignatureRichEditor(
            loadedHtml, handle,
            onChange = { h, user -> if (v == version) { html = h; if (user) { dirty = true; if (state != "saving") state = "dirty" } } },
            onError = { error = it },
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f)).border(1.dp, tk.border, RoundedCornerShape(tk.radius * 0.55f)),
        )
    }
    val clean = remember(html) { sanitizeSignature(html) }
    val bytes = clean.toByteArray(Charsets.UTF_8).size
    if (bytes > SIGNATURE_MAX_BYTES) {
        ErrorLine(tr("This signature is {size} including formatting; the mail server accepts at most 2 KB. Shorten it or remove images before saving.",
            "size" to "${(bytes + 1023) / 1024} KB"))
    }
    ErrorLine(error)
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Btn(if (state == "saving") tr("Saving…") else tr("Save signature"), {
            val (key, _, i) = current
            state = "saving"; error = null
            scope.launch {
                try {
                    // The editor's latest content (typing is reported with a delay).
                    handle.html()?.let { html = it }
                    val clean = sanitizeSignature(html)
                    val text = htmlToText(clean)
                    if (clean.toByteArray(Charsets.UTF_8).size > SIGNATURE_MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > SIGNATURE_MAX_BYTES) {
                        state = "dirty"; return@launch
                    }
                    online(key) { e ->
                        val r = e.client.call(
                            "Identity/set",
                            jsonOf("accountId" to (e.client.session ?: e.client.connect()).mailAccountId,
                                "update" to mapOf(i.id to mapOf("htmlSignature" to clean, "textSignature" to text))),
                            listOf(Cap.MAIL, Cap.SUBMISSION),
                        )
                        r.o("notUpdated")?.o(i.id)?.let { err ->
                            throw JmapException.Rejected(err.s("type") ?: "refused", err.s("description"))
                        }
                    }
                    onSaved(key, refreshIdentities(key))
                    html = clean
                    dirty = false
                    state = "saved"
                } catch (e: Exception) {
                    error = errorText(e); state = "dirty"
                }
            }
        }, enabled = dirty && state != "saving" && bytes <= SIGNATURE_MAX_BYTES)
        Btn(tr("Import HTML file…"), {
            importer.launch(arrayOf("text/html", "application/xhtml+xml", "text/*", "*/*"))
        }, kind = Kind.GHOST, enabled = state != "saving")
        if (state == "saved") OkLine(tr("Saved."))
    }
    Hint(tr("Importing replaces the signature above; check it before saving. Images from the web are sent as links (recipients' mail apps may ask before showing them); embedded images don't fit, since the server keeps signatures under 2 KB."))
}

/** At most 64 KB from a picked file (like Settings.svelte's `SIGNATURE_FILE_MAX`); null when larger. */
private fun readSignatureFile(context: Context, uri: Uri): String? = context.contentResolver.openInputStream(uri)?.use { input ->
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > SIGNATURE_FILE_MAX) return null
    }
    out.toString(Charsets.UTF_8.name())
}
