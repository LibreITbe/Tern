package dev.tern.beta.compose

import android.annotation.SuppressLint
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.tern.beta.ui.*
import dev.tern.core.jmap.TernJson
import dev.tern.core.misc.DraftAttachment
import dev.tern.core.misc.isValidEmail
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail
import dev.tern.core.model.Identity
import dev.tern.core.render.cleanHtml
import dev.tern.beta.crypto.withCrypto
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.resume

/** What the composer reports back (for the Undo toast). */
object ComposeEvents {
    val lastSent = mutableStateOf<SentMessage?>(null)
}

private const val EDITOR_CSP = "default-src 'none'; img-src data:; style-src 'unsafe-inline'"

/** The editor document: our own page, its content sanitized (`cleanHtml`) before it goes in. */
private fun editorPage(html: String, dark: Boolean): String = """<!DOCTYPE html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="$EDITOR_CSP"><meta name="viewport" content="width=device-width, initial-scale=1">
<style>html,body{margin:0;min-height:100%}body{padding:12px 16px 80px;font:16px/1.5 sans-serif;outline:none;overflow-wrap:anywhere;
${if (dark) "background:#14171f;color:#e7e9ee" else "background:#fff;color:#111827"}}
img{max-width:100%;height:auto}blockquote{margin:0 0 0 .4em;padding-left:.8em;border-left:3px solid #c7cbd4;color:${if (dark) "#a3a9b6" else "#525a67"}}
.tern-signature{color:${if (dark) "#a3a9b6" else "#525a67"}}a{color:#4f46e5}</style></head>
<body contenteditable="true" spellcheck="true">$html</body></html>"""

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ComposeScreen(account: String?, replyTo: FullEmail?, mode: String?, draftId: String? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val tk = LocalTokens.current
    var editing by remember { mutableStateOf<Editing?>(null) }
    var identities by remember { mutableStateOf<List<Pair<String, Identity>>>(emptyList()) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showCc by remember { mutableStateOf(false) }
    var attachments by remember { mutableStateOf<List<DraftAttachment>>(emptyList()) }

    LaunchedEffect(Unit) {
        identities = Drafts.allIdentities()
        val e = draftId?.let { Drafts.load(it) } ?: Drafts.create(account, replyTo, mode)
        editing = e
        attachments = e.draft.attachments
        showCc = e.draft.cc.isNotEmpty() || e.draft.bcc.isNotEmpty()
    }

    /** The editor's HTML, cleaned. */
    suspend fun body(): String? {
        val w = web ?: return null
        val raw = suspendCancellableCoroutine<String?> { c -> w.evaluateJavascript("document.body.innerHTML") { c.resume(it) } }
        val html = runCatching { (TernJson.parseToJsonElement(raw ?: "\"\"") as JsonPrimitive).content }.getOrNull() ?: return null
        return html
    }

    suspend fun persist(): Editing? {
        val e = editing ?: return null
        val html = body() ?: e.draft.html
        val next = e.copy(draft = e.draft.copy(html = html, attachments = attachments))
        editing = next
        Drafts.save(next)
        return next
    }

    // Autosave every few seconds.
    LaunchedEffect(editing?.draft?.id) {
        while (true) { delay(4000); persist() }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        val e = editing ?: return@rememberLauncherForActivityResult
        scope.launch {
            for (u in uris) {
                val (name, size) = ctx.contentResolver.query(u, null, null, null, null)?.use { c ->
                    c.moveToFirst()
                    c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) to c.getLong(c.getColumnIndexOrThrow(OpenableColumns.SIZE))
                } ?: ("attachment" to 0L)
                if (size > 50_000_000) { error = tr("{name} is too large to attach.", "name" to name); continue }
                val bytes = ctx.contentResolver.openInputStream(u)?.use { it.readBytes() } ?: continue
                val type = ctx.contentResolver.getType(u) ?: "application/octet-stream"
                attachments = attachments + Drafts.addAttachment(e.draft.id, name, type, bytes)
            }
            persist()
        }
    }

    fun close() {
        scope.launch {
            val e = persist()
            onClose()
            // The draft goes to the server's Drafts folder with the next sync.
            e?.let { dev.tern.beta.TernApp.instance.accounts.wake(it.account) }
        }
    }
    androidx.activity.compose.BackHandler { close() }

    var later by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf<dev.tern.beta.crypto.CryptoLocked?>(null) }
    var pendingAt by remember { mutableStateOf<Long?>(null) }

    fun send(at: Long? = null) {
        val e = editing ?: return
        val all = e.draft.to + e.draft.cc + e.draft.bcc
        if (all.isEmpty()) { error = tr("Add at least one recipient."); return }
        all.firstOrNull { !isValidEmail(it.email) }?.let { error = tr("This address doesn't look right: {address}", "address" to it.email); return }
        busy = true; error = null
        scope.launch {
            try {
                val saved = persist() ?: return@launch
                val hold = dev.tern.beta.settings.Prefs.current.undoSendSecs.toLong()
                val d = saved.draft
                val sent = if (d.pgpSign || d.pgpEncrypt) {
                    val from = identities.firstOrNull { it.second.id == d.identityId }?.second?.email ?: ""
                    dev.tern.beta.crypto.cryptoBlocker(saved.account, from, (d.to + d.cc + d.bcc).map { it.email }, d.withCryptoChoice())?.let { error = it; return@launch }
                    try {
                        dev.tern.beta.crypto.CryptoSend.sendEncrypted(saved, null, hold, at)
                    } catch (l: dev.tern.beta.crypto.CryptoLocked) {
                        locked = l; pendingAt = at; return@launch
                    }
                } else Drafts.send(saved, holdSeconds = hold, at = at)
                if (at == null) ComposeEvents.lastSent.value = sent
                onClose()
            } catch (ex: Exception) {
                error = ex.message ?: ex.javaClass.simpleName
            } finally { busy = false }
        }
    }

    locked?.let { l ->
        dev.tern.beta.crypto.PassphraseDialog(l.account, l.fingerprint, l.userId) { ok -> locked = null; if (ok) send(pendingAt) }
    }
    if (later) WhenDialog(tr("Send later"), onPick = { t -> later = false; send(t) }, onDismiss = { later = false })

    dev.tern.beta.ui.Canvas(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = {},
                    navigationIcon = { IconButton(::close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) } },
                    actions = {
                        IconButton({ pick.launch(arrayOf("*/*")) }) { TernIcon("paperclip", tr("Attach")) }
                        IconButton({ later = true }) { TernIcon("clock", tr("Send later")) }
                        IconButton({ val e = editing; if (e != null) scope.launch { Drafts.discard(e); onClose() } }) { TernIcon("trash", tr("Discard")) }
                        Box(
                            Modifier.padding(end = 12.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(tk.radius))
                                .background(primaryBrush()).clickable(enabled = !busy) { send() }.padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.AutoMirrored.Filled.Send, null, tint = Color.White, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (busy) tr("Sending…") else tr("Send"), color = Color.White)
                            }
                        }
                    },
                )
            },
        ) { pad ->
            val e = editing
            if (e == null) { Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Scaffold }
            Column(Modifier.padding(pad).fillMaxSize().background(tk.paneBg).imePadding()) {
                error?.let { Text(translateMessage(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) }
                // From
                val mine = identities.filter { it.first == e.account }.map { it.second }
                if (mine.size > 1) {
                    var open by remember { mutableStateOf(false) }
                    val cur = mine.firstOrNull { it.id == e.draft.identityId } ?: mine.first()
                    FieldRow(tr("From")) {
                        Box {
                            Text(if (cur.name.isBlank()) cur.email else "${cur.name} <${cur.email}>", Modifier.clickable { open = true }.padding(vertical = 10.dp))
                            DropdownMenu(open, { open = false }) {
                                mine.forEach { i ->
                                    DropdownMenuItem(text = { Text(if (i.name.isBlank()) i.email else "${i.name} <${i.email}>") }, onClick = {
                                        open = false
                                        editing = e.copy(draft = e.draft.copy(identityId = i.id))
                                        // Swap the signature in the editor.
                                        val sig = Drafts.signatureHtml(i)
                                        web?.evaluateJavascript(
                                            "(function(){var s=document.querySelector('.tern-signature');var d=document.createElement('div');d.innerHTML=${JsonPrimitive(sig)};var n=d.firstElementChild;if(s){if(n)s.replaceWith(n);else s.remove();}})()", null,
                                        )
                                    })
                                }
                            }
                        }
                    }
                }
                RecipientField(tr("To"), e.draft.to, trailing = {
                    if (!showCc) TextButton({ showCc = true }) { Text(tr("Cc/Bcc")) }
                }) { editing = e.copy(draft = e.draft.copy(to = it)) }
                if (showCc) {
                    RecipientField(tr("Cc"), e.draft.cc) { editing = e.copy(draft = e.draft.copy(cc = it)) }
                    RecipientField(tr("Bcc"), e.draft.bcc) { editing = e.copy(draft = e.draft.copy(bcc = it)) }
                }
                FieldRow(tr("Subject")) {
                    BasicTextField(
                        e.draft.subject, { editing = e.copy(draft = e.draft.copy(subject = it)) },
                        textStyle = TextStyle(color = tk.fg, fontSize = MaterialTheme.typography.bodyLarge.fontSize),
                        cursorBrush = SolidColor(tk.accent), singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    )
                }
                if (attachments.isNotEmpty()) {
                    FlowRow(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        attachments.forEach { a ->
                            InputChip(
                                selected = false, onClick = {},
                                label = { Text("${a.name} · ${humanSize(a.size)}", maxLines = 1) },
                                trailingIcon = {
                                    Icon(Icons.Default.Close, tr("Remove"), Modifier.size(16.dp).clickable {
                                        attachments = attachments - a
                                        scope.launch { Drafts.removeAttachment(a.id); persist() }
                                    })
                                },
                            )
                        }
                    }
                }
                // OpenPGP / S/MIME: sign and encrypt (shown when the sender has a key or certificate).
                val fromEmail = identities.firstOrNull { it.second.id == e.draft.identityId }?.second?.email ?: identities.firstOrNull { it.first == e.account }?.second?.email ?: ""
                dev.tern.beta.crypto.CryptoToggles(
                    e.account, fromEmail, (e.draft.to + e.draft.cc + e.draft.bcc).map { it.email }, e.draft.withCryptoChoice(),
                    { c -> editing = e.copy(draft = e.draft.withCrypto(c)) }, fresh = replyTo == null && draftId == null,
                )
                HorizontalDivider(color = tk.border)
                FormatBar { cmd -> web?.evaluateJavascript(cmd, null) }
                val dark = tk.dark
                val initial = remember(e.draft.id) { cleanHtml(e.draft.html, emptyList()) }
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { c ->
                        WebView(c).apply {
                            settings.javaScriptEnabled = true // only for evaluateJavascript formatting; the page has no scripts (CSP)
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.blockNetworkLoads = true
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
                            }
                            loadDataWithBaseURL(null, editorPage(initial, dark), "text/html", "utf-8", null)
                            web = this
                        }
                    },
                )
            }
        }
    }
}

fun humanSize(n: Long): String = when {
    n >= 1_000_000 -> String.format(I18n.locale, "%.1f MB", n / 1_000_000.0)
    n >= 1_000 -> "${n / 1000} KB"
    else -> "$n B"
}

@Composable
private fun FieldRow(label: String, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = LocalTokens.current.muted, modifier = Modifier.width(64.dp))
        content()
    }
    HorizontalDivider(color = LocalTokens.current.border)
}

@Composable
private fun FormatBar(run: (String) -> Unit) {
    fun exec(cmd: String, arg: String? = null) = run("document.execCommand('$cmd', false, ${if (arg == null) "null" else JsonPrimitive(arg)})")
    var linking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        IconButton({ exec("bold") }) { Icon(Icons.Default.FormatBold, tr("Bold")) }
        IconButton({ exec("italic") }) { Icon(Icons.Default.FormatItalic, tr("Italic")) }
        IconButton({ exec("underline") }) { Icon(Icons.Default.FormatUnderlined, tr("Underline")) }
        IconButton({ exec("insertUnorderedList") }) { Icon(Icons.Default.FormatListBulleted, tr("Bulleted list")) }
        IconButton({ exec("insertOrderedList") }) { Icon(Icons.Default.FormatListNumbered, tr("Numbered list")) }
        IconButton({ exec("formatBlock", "blockquote") }) { Icon(Icons.Default.FormatQuote, tr("Quote")) }
        IconButton({ linking = true }) { Icon(Icons.Default.Link, tr("Link")) }
        IconButton({ exec("removeFormat") }) { Icon(Icons.Default.FormatClear, tr("Clear formatting")) }
    }
    if (linking) {
        var url by remember { mutableStateOf("https://") }
        AlertDialog(
            onDismissRequest = { linking = false },
            title = { Text(tr("Link")) },
            text = { OutlinedTextField(url, { url = it.trim() }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)) },
            confirmButton = {
                TextButton({
                    linking = false
                    if (Regex("^(https?://|mailto:)\\S+$").matches(url)) exec("createLink", url)
                }) { Text(tr("Add")) }
            },
            dismissButton = { TextButton({ linking = false }) { Text(tr("Cancel")) } },
        )
    }
}

/** Recipients as chips plus a field with suggestions (people written to, contacts). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecipientField(label: String, value: List<Address>, trailing: @Composable () -> Unit = {}, onChange: (List<Address>) -> Unit) {
    val tk = LocalTokens.current
    var text by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf<List<Address>>(emptyList()) }
    LaunchedEffect(text) {
        delay(120)
        suggestions = if (text.isBlank()) emptyList() else Drafts.suggest(text).filter { s -> value.none { it.email.equals(s.email, true) } }
    }
    fun commit() {
        val parts = text.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        val added = parts.filter { isValidEmail(it) }.map { Address(null, it) }
        if (added.isNotEmpty()) { onChange(value + added); text = parts.filterNot { isValidEmail(it) }.joinToString(" ") }
    }
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = tk.muted, modifier = Modifier.width(64.dp))
            FlowRow(Modifier.weight(1f).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.Center) {
                value.forEach { a ->
                    InputChip(selected = false, onClick = { onChange(value - a) }, label = { Text(a.name ?: a.email, maxLines = 1) },
                        trailingIcon = { Icon(Icons.Default.Close, tr("Remove"), Modifier.size(14.dp)) })
                }
                BasicTextField(
                    text, { v -> text = v; if (v.endsWith(",") || v.endsWith(";") || v.endsWith(" ")) commit() },
                    textStyle = TextStyle(color = tk.fg, fontSize = MaterialTheme.typography.bodyLarge.fontSize),
                    cursorBrush = SolidColor(tk.accent), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { commit() }),
                    modifier = Modifier.widthIn(min = 120.dp).padding(vertical = 10.dp)
                        .onFocusLost { commit() },
                )
            }
            trailing()
        }
        suggestions.take(5).forEach { s ->
            Row(Modifier.fillMaxWidth().clickable { onChange(value + s); text = "" }.padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(s.name, s.email, 28)
                Spacer(Modifier.width(10.dp))
                Column {
                    s.name?.let { Text(it) }
                    Text(s.email, color = tk.muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        HorizontalDivider(color = tk.border)
    }
}

private fun Modifier.onFocusLost(block: () -> Unit): Modifier =
    this.then(Modifier.onFocusChanged { if (!it.isFocused) block() })

private fun dev.tern.core.misc.Draft.withCryptoChoice() = dev.tern.beta.crypto.CryptoChoice(pgpSign, pgpEncrypt, smime)
