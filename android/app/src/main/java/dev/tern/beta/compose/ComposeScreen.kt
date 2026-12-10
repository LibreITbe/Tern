package dev.tern.beta.compose

import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import android.annotation.SuppressLint
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.viewinterop.AndroidView
import dev.tern.beta.calendar.newMeetingUrl
import dev.tern.beta.crypto.withCrypto
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.jmap.TernJson
import dev.tern.core.misc.AddressError
import dev.tern.core.misc.Draft
import dev.tern.core.misc.DraftAttachment
import dev.tern.core.misc.parseAddresses
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail
import dev.tern.core.model.Identity
import dev.tern.core.render.cleanHtml
import dev.tern.core.render.remoteImageUrls
import dev.tern.core.render.toChunk
import dev.tern.core.mail.SendWarning
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume

/** What the composer reports back (for the Undo toast). */
object ComposeEvents {
    val lastSent = mutableStateOf<SentMessage?>(null)
}

private const val EDITOR_CSP = "default-src 'none'; img-src data:; style-src 'unsafe-inline'"

/**
 * The editor document (RichEditor.svelte's `.editor`): our own page, its content sanitized
 * (`cleanHtml`) before it goes in. White paper, or the theme's surface with "dark messages".
 */
internal fun editorPage(html: String, dark: Boolean, surface: String, fg: String, muted: String, spell: Boolean): String = """<!DOCTYPE html><html class="tern-fold"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="$EDITOR_CSP"><meta name="viewport" content="width=device-width, initial-scale=1">
<style>html,body{margin:0;min-height:100%}body{padding:15.4px 17.5px 80px;font:14px/1.5 system-ui,Roboto,sans-serif;outline:none;overflow-wrap:anywhere;
${if (dark) "color-scheme:dark;background:$surface;color:$fg" else "background:#fff;color:#1b1f23"}}
img{max-width:100%;height:auto}table{border-collapse:collapse}
blockquote{margin:7px 0 7px 2.8px;padding-left:11.2px;border-left:3px solid ${if (dark) "#3a404c" else "#c8d1dc"};color:${if (dark) "#b4bac5" else "#444"}}
.tern-signature{color:${if (dark) muted else "#555"}}
html.tern-fold body>blockquote[data-tern-quote]{border-left:0;padding:0;margin:4px 0 0;cursor:pointer}
html.tern-fold body>blockquote[data-tern-quote]>*{display:none}
html.tern-fold body>blockquote[data-tern-quote]::before{content:${cssString(tr("··· Show the quoted message"))};display:inline-block;padding:5px 12px;border-radius:999px;font-size:13px;
${if (dark) "background:#262b36;color:#b4bac5" else "background:#eef1f5;color:#4b5563"}}${if (dark) "a{color:#a5b4fc}" else ""}</style></head>
<body contenteditable="true" spellcheck="$spell">$html</body></html>"""

/**
 * Run in the editor page (evaluateJavascript; the page itself allows no scripts): remembers
 * the caret for inserting from the toolbar (`__ternInsert`), and expands `;name` + space or
 * Enter into the template whose shortcut that is (`__MAP__`: shortcut → sanitized HTML).
 * Soft keyboards don't always let `beforeinput` be cancelled, so a typed space is also
 * caught afterwards in `input`.
 */
private const val EDITOR_SCRIPT = """(function(){
window.__ternSc=__MAP__;
if(window.__ternOn)return;window.__ternOn=true;
document.addEventListener('click',function(e){var h=document.documentElement;if(!h.classList.contains('tern-fold'))return;var b=e.target&&e.target.closest?e.target.closest('body>blockquote[data-tern-quote]'):null;if(b){h.classList.remove('tern-fold');e.preventDefault();}},true);
document.addEventListener('selectionchange',function(){var s=getSelection();if(s.rangeCount&&document.body.contains(s.anchorNode))window.__ternRange=s.getRangeAt(0).cloneRange();});
window.__ternInsert=function(h){document.body.focus();var s=getSelection();if(window.__ternRange&&document.body.contains(window.__ternRange.startContainer)){s.removeAllRanges();s.addRange(window.__ternRange);}document.execCommand('insertHTML',false,h);};
function expand(space){var s=getSelection();if(!s||!s.isCollapsed||!s.rangeCount)return false;var n=s.anchorNode;if(!n||n.nodeType!==3||!document.body.contains(n))return false;
var before=(n.textContent||'').slice(0,s.anchorOffset);var m=before.match(space?/(?:^|\s);([\p{L}\p{N}][\p{L}\p{N}_-]*)[ \u00a0]$/u:/(?:^|\s);([\p{L}\p{N}][\p{L}\p{N}_-]*)$/u);if(!m)return false;
var h=window.__ternSc[m[1].toLowerCase()];if(!h)return false;var r=document.createRange();r.setStart(n,s.anchorOffset-m[1].length-1-(space?1:0));r.setEnd(n,s.anchorOffset);r.deleteContents();s.removeAllRanges();s.addRange(r);document.execCommand('insertHTML',false,h);return true;}
document.body.addEventListener('beforeinput',function(e){var t=e.inputType;var trig=(t==='insertText'&&(e.data===' '||e.data==='\u00a0'))||t==='insertParagraph'||t==='insertLineBreak';if(!trig||!e.cancelable)return;if(expand(false))e.preventDefault();});
document.body.addEventListener('input',function(e){if(e.inputType==='insertText'&&e.data&&/[ \u00a0]$/.test(e.data))expand(true);});
})()"""

/**
 * Marks the quoted message (the last top-level blockquote right after a line ending in ":",
 * the attribution) so `html.tern-fold` shows it as one "Show the quoted message" pill.
 * The cleaner drops the attribute when the draft is saved or sent.
 */
private const val MARK_QUOTE = """(function(){var q=null;for(var c=document.body.firstElementChild;c;c=c.nextElementSibling){if(c.tagName==='BLOCKQUOTE'){var p=c.previousElementSibling;if(p&&/:\s*$/.test(p.textContent||''))q=c;}}
if(q)q.setAttribute('data-tern-quote','');})()"""

/** Puts the caret on the empty line under the quote (replies written below the quote). */
private const val CARET_BELOW_QUOTE = """(function(){var q=null;for(var c=document.body.firstElementChild;c;c=c.nextElementSibling){if(c.tagName==='BLOCKQUOTE'){q=c;break;}}
if(!q||!q.nextElementSibling)return;var p=q.nextElementSibling;document.body.focus();var r=document.createRange();r.setStart(p,0);r.collapse(true);var s=getSelection();s.removeAllRanges();s.addRange(r);p.scrollIntoView({block:'center'});})()"""

/** A CSS string literal (for `content:`). */
private fun cssString(t: String) = "\"" + t.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\3c ") + "\""

internal fun css(c: Color): String = String.format("#%06x", 0xFFFFFF and android.graphics.Color.argb(255, (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt()))

/** `format.ts addressList`. Names with a comma or semicolon are quoted so they parse back. */
private fun addressText(list: List<Address>): String = list.joinToString(", ") { a ->
    val n = a.name?.takeIf { it.isNotBlank() && it != a.email }
    when {
        n == null -> a.email
        n.contains(',') || n.contains(';') -> "\"$n\" <${a.email}>"
        else -> "$n <${a.email}>"
    }
}

/** The address around [caret]: start, end (separators excluded) and its trimmed text. */
private fun addressToken(text: String, caret: Int): Triple<Int, Int, String> {
    val c = caret.coerceIn(0, text.length)
    val start = maxOf(if (c > 0) text.lastIndexOf(',', c - 1) else -1, if (c > 0) text.lastIndexOf(';', c - 1) else -1) + 1
    val end = listOf(text.indexOf(',', c), text.indexOf(';', c)).filter { it >= 0 }.minOrNull() ?: text.length
    return Triple(start, end, text.substring(start, end).trim())
}

/** While typing: every part that is already an address (drafts keep what's valid). */
private fun lenient(text: String): List<Address> =
    parseAddresses(text).getOrElse { text.split(',', ';').mapNotNull { parseAddresses(it).getOrNull()?.firstOrNull() } }

private fun esc(s: String) = org.jsoup.nodes.Entities.escape(s)

/** Raster images only (magic bytes), like the desktop's inline image check. */
private fun rasterType(b: ByteArray): String? = when {
    b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() -> "image/png"
    b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
    b.size > 6 && String(b, 0, 4, Charsets.ISO_8859_1) == "GIF8" -> "image/gif"
    b.size > 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
    else -> null
}

/**
 * The composer, laid out like the Tauri app's phone composer (Composer.svelte with
 * RichEditor `compact`): header with the title and close, a send bar (Send + Send later,
 * attach, read receipt, Sign/Encrypt, Remind me, video call, discard), the From / To /
 * Subject rows, the formatting bar and the body.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ComposeScreen(account: String?, replyTo: FullEmail?, mode: String?, draftId: String? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val tk = LocalTokens.current
    var editing by remember { mutableStateOf<Editing?>(null) }
    var identities by remember { mutableStateOf<List<Pair<String, Identity>>>(emptyList()) }
    var web by remember { mutableStateOf<WebView?>(null) }
    // The caret is in the body (the WebView has focus): with the keyboard up the screen "writes".
    var editorFocused by remember { mutableStateOf(false) }
    var peek by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showCc by remember { mutableStateOf(false) }
    var attachments by remember { mutableStateOf<List<DraftAttachment>>(emptyList()) }
    var toText by remember { mutableStateOf(TextFieldValue("")) }
    var ccText by remember { mutableStateOf(TextFieldValue("")) }
    var bccText by remember { mutableStateOf(TextFieldValue("")) }
    /** idle | saving | saved | error (Composer.svelte `statusText`). */
    var status by remember { mutableStateOf("idle") }
    /** The draft as last stored, to save only real changes. */
    var stored by remember { mutableStateOf<Draft?>(null) }
    var touched by remember { mutableStateOf(false) }
    var askClose by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    /** Templates of the draft's account (menu and `;name` shortcuts). */
    var templates by remember { mutableStateOf<List<dev.tern.core.jmap.Template>>(emptyList()) }
    /** Reply coach: what the original asked, ticks by hand, and the reply as last read. */
    var asks by remember { mutableStateOf<List<dev.tern.core.text.Ask>>(emptyList()) }
    var ticked by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var reply by remember { mutableStateOf(dev.tern.core.mail.readReply("")) }
    /** Send checks that asked "send anyway?": the warnings, the send-later time, archive. */
    var warnings by remember { mutableStateOf<Triple<List<dev.tern.core.mail.SendWarning>, Long?, Boolean>?>(null) }
    var proposing by remember { mutableStateOf(false) }
    var pickingFiles by remember { mutableStateOf(false) }
    var hasCalendar by remember { mutableStateOf(false) }
    var hasFiles by remember { mutableStateOf(false) }
    /** "Send and archive": the folder the replied conversation leaves. */
    var archiveFolder by remember { mutableStateOf<String?>(null) }
    var accountNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val freshReply = replyTo != null && mode != "forward" && draftId == null
    val nav = LocalNav.current
    val statuses by dev.tern.beta.TernApp.instance.accounts.status.collectAsState()
    /** The draft's account is connected (Composer.svelte `online`). */
    val online = editing?.account?.let { statuses[it]?.state == dev.tern.beta.sync.ConnState.ONLINE } ?: true
    /** Bumped on every edit: saves 1.2 s after the last one (Composer.svelte `changed`). */
    var editTick by remember { mutableStateOf(0) }
    fun edited() { status = "dirty"; editTick++ }
    /** Identifies our own editor script to the paste bridge (never in the page itself). */
    val bridgeToken = remember { java.util.UUID.randomUUID().toString() }

    LaunchedEffect(Unit) {
        identities = Drafts.allIdentities()
        var e = draftId?.let { Drafts.load(it) } ?: Drafts.create(account, replyTo, mode)
        // A reply worded in the reader (smart reply draft) goes above the quote.
        if (draftId == null && mode == "reply") dev.tern.beta.ui.ReplyIntro.take(replyTo?.id)?.let { intro ->
            e = e.copy(draft = e.draft.copy(html = intro + e.draft.html.removePrefix("<p><br></p>")))
        }
        editing = e
        stored = e.draft
        attachments = e.draft.attachments
        toText = TextFieldValue(addressText(e.draft.to))
        ccText = TextFieldValue(addressText(e.draft.cc))
        bccText = TextFieldValue(addressText(e.draft.bcc))
        showCc = !e.draft.merge && (e.draft.cc.isNotEmpty() || e.draft.bcc.isNotEmpty())
        accountNames = dev.tern.beta.TernApp.instance.db.accounts().list().associate { it.key to it.displayName.ifBlank { it.username } }
        hasCalendar = ComposeExtras.hasCalendar()
        hasFiles = ComposeExtras.hasFiles()
        if (replyTo != null && mode != "forward") archiveFolder = ComposeExtras.archiveFolder(account, replyTo)
        // Only fresh replies have the original at hand (a reopened draft has no context).
        if (freshReply && replyTo != null) {
            asks = runCatching {
                val original = dev.tern.beta.crypto.CryptoMemory.decrypted(e.account, replyTo.id) ?: replyTo
                val quoted = dev.tern.core.render.quoteBody(original.body.map { it.toChunk() })
                if (quoted.length > 512 * 1024) emptyList() else dev.tern.core.text.asksToAnswer(replyTo.subject, dev.tern.core.render.htmlToText(quoted), 8)
            }.getOrDefault(emptyList())
        }
    }
    // Templates: the cached list at once, then fresh from the server (only the first listing waits).
    LaunchedEffect(editing?.account) {
        val acc = editing?.account ?: return@LaunchedEffect
        templates = Templates.cached(acc) ?: emptyList()
        Templates.refresh(acc)?.let { templates = it }
    }
    // Reply coach: read the reply now and then (the editor has no change events).
    LaunchedEffect(asks.isNotEmpty()) {
        if (asks.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(1200)
            val w = web ?: continue
            val raw = suspendCancellableCoroutine<String?> { c -> w.evaluateJavascript("document.body.innerHTML") { c.resume(it) } }
            val html = runCatching { (TernJson.parseToJsonElement(raw ?: "\"\"") as JsonPrimitive).content }.getOrNull() ?: continue
            if (html != reply.html) reply = dev.tern.core.mail.readReply(html)
        }
    }
    fun askDone(a: dev.tern.core.text.Ask) = ticked[a.text] ?: dev.tern.core.mail.covered(a, reply, asks.size == 1)

    /** Web images of every own signature: the only remote images a draft may keep (sent as links). */
    fun ownImages(): Set<String> = identities.flatMap { remoteImageUrls(Drafts.signatureHtml(it.second)) }.toSet()

    /** The editor's HTML, own signature images back as links (never the shown copies). */
    suspend fun body(): String? {
        val w = web ?: return null
        return readRestored(w, ownImages())
    }

    /** Shows fetched copies of own signature images (the editor loads nothing from the web). */
    fun inlineSignatureImages() {
        val w = web ?: return
        val own = ownImages()
        if (own.isNotEmpty()) scope.launch { SignatureImages.inlineIn(w, own) }
    }

    fun same(a: Draft?, b: Draft?) = a != null && b != null && a.copy(updatedAt = 0, serverEmailId = null) == b.copy(updatedAt = 0, serverEmailId = null)

    /** Stores the draft when something changed (or always with [force]). */
    suspend fun persist(force: Boolean = false): Editing? {
        val e = editing ?: return null
        val html = body() ?: e.draft.html
        val next = e.copy(draft = e.draft.copy(html = html, attachments = attachments,
            to = lenient(toText.text), cc = lenient(ccText.text), bcc = lenient(bccText.text)))
        editing = next
        val changed = !same(next.draft, stored)
        // Edited, but back to what's stored: nothing to save.
        if (!changed && status == "dirty") status = "saved"
        if (changed || force) {
            if (changed) { touched = true; status = "saving" }
            try {
                Drafts.save(next)
                stored = next.draft
                if (changed) status = "saved"
            } catch (ex: Exception) {
                status = "error"; throw ex
            }
        }
        return next
    }

    // Autosave every few seconds (only what changed).
    LaunchedEffect(editing?.draft?.id) {
        while (true) { delay(4000); runCatching { persist() } }
    }
    LaunchedEffect(editTick) {
        if (editTick == 0) return@LaunchedEffect
        delay(1200)
        runCatching { persist() }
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
    // Inline image: raster only, ≤ 5 MB, inserted as a `data:` URL (turned into a cid part on save/send).
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u: Uri? ->
        if (u == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = runCatching { ctx.contentResolver.openInputStream(u)?.use { it.readBytes() } }.getOrNull() ?: return@launch
            val type = rasterType(bytes)
            if (type == null) return@launch
            if (bytes.size > 5_000_000) {
                val name = ctx.contentResolver.query(u, null, null, null, null)?.use { c -> c.moveToFirst(); c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) } ?: "image"
                error = tr("{name} is too large to attach.", "name" to name); return@launch
            }
            val url = "data:$type;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            web?.evaluateJavascript("document.body.focus();document.execCommand('insertImage', false, ${JsonPrimitive(url)})", null)
        }
    }

    fun closeSaved() {
        scope.launch {
            val e = runCatching { persist(force = true) }.getOrNull()
            onClose()
            // The draft goes to the server's Drafts folder with the next sync.
            e?.let { dev.tern.beta.TernApp.instance.accounts.wake(it.account) }
        }
    }

    fun discard() {
        val e = editing ?: return
        scope.launch { Drafts.discard(e); onClose() }
    }

    /** Close, or first ask (phone): a second back keeps the draft. A new message nobody touched is dropped. */
    fun requestClose() {
        if (askClose) { askClose = false; closeSaved(); return }
        scope.launch {
            val e = runCatching { persist() }.getOrNull()
            // Nothing written (also when it came from a mail link or the widget's pencil): just close.
            if (e != null && (Drafts.isBlank(e.draft) || !touched && draftId == null)) { Drafts.discard(e); onClose() } else askClose = true
        }
    }
    androidx.activity.compose.BackHandler { requestClose() }

    var later by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf<dev.tern.beta.crypto.CryptoLocked?>(null) }
    var pendingAt by remember { mutableStateOf<Long?>(null) }
    var pendingArchive by remember { mutableStateOf(false) }

    /** The send checks (Composer.svelte `send`): only help, never a reason not to send. */
    suspend fun checks(d: Draft): List<SendWarning> {
        val everyone = d.to + d.cc + d.bcc
        val list = dev.tern.core.mail.checkBeforeSend(d.html, d.subject, d.attachments.size, everyone).toMutableList()
        val open = asks.filter { !askDone(it) }
        if (open.isNotEmpty()) list += SendWarning.Asks(open.map { it.text })
        runCatching { ComposeExtras.typos(everyone.map { it.email }) }.getOrNull()?.forEach { (a, fix) -> list += SendWarning.Typo(a, fix) }
        val visible = d.to.size + d.cc.size
        if (mode == "replyAll" && !d.merge && visible >= dev.tern.core.mail.BIG_REPLY_ALL) list += SendWarning.Big(visible)
        if (replyTo != null) {
            val out = dev.tern.core.mail.outsiders(everyone, replyTo.from + replyTo.to + replyTo.cc, identities.map { it.second.email })
            if (out.isNotEmpty()) list += SendWarning.External(out)
        }
        return list
    }

    fun send(at: Long? = null, checked: Boolean = false, archive: Boolean = false) {
        val e = editing ?: return
        warnings = null
        val fields = listOf(toText.text, ccText.text, bccText.text).map { parseAddresses(it) }
        fields.firstOrNull { it.isFailure }?.let { r ->
            val bad = (r.exceptionOrNull() as? AddressError)?.input ?: ""
            error = tr("This address doesn't look right: {address}", "address" to bad); return
        }
        val (to, cc, bcc) = fields.map { it.getOrThrow() }
        if ((to + cc + bcc).isEmpty()) { error = tr("Add at least one recipient."); return }
        editing = e.copy(draft = e.draft.copy(to = to, cc = cc, bcc = bcc))
        busy = true; error = null
        scope.launch {
            try {
                val saved = persist(force = true) ?: return@launch
                val d = saved.draft
                if (!checked) {
                    val list = checks(d)
                    if (list.isNotEmpty()) { warnings = Triple(list, at, archive); return@launch }
                }
                if (d.merge) {
                    val m = MailMerge.send(saved)
                    if (m.stopped != null) {
                        // Some went out; the draft keeps the people not reached yet.
                        error = tr("Sent to {sent} of {total}; {reason}", "sent" to m.sent, "total" to m.total, "reason" to translateMessage(m.stopped))
                        Drafts.load(d.id)?.let { k -> editing = k; stored = k.draft; toText = TextFieldValue(addressText(k.draft.to)) }
                        return@launch
                    }
                    val msg = m.message
                    if (msg != null) ComposeEvents.lastSent.value = msg
                    else nav?.toast(tn("Sent to {n} person.", "Sent to {n} people.", m.sent))
                    dev.tern.beta.ui.TernFlight.go()
                    onClose()
                    return@launch
                }
                val hold = Prefs.current.undoSendSecs.toLong()
                var sent = if (d.pgpSign || d.pgpEncrypt) {
                    val from = identities.firstOrNull { it.second.id == d.identityId }?.second?.email ?: ""
                    dev.tern.beta.crypto.cryptoBlocker(saved.account, from, (d.to + d.cc + d.bcc).map { it.email }, d.withCryptoChoice())?.let { error = it; return@launch }
                    try {
                        dev.tern.beta.crypto.CryptoSend.sendEncrypted(saved, null, hold, at)
                    } catch (l: dev.tern.beta.crypto.CryptoLocked) {
                        locked = l; pendingAt = at; pendingArchive = archive; return@launch
                    }
                } else Drafts.send(saved, holdSeconds = hold, at = at)
                // Send and archive: undoing the send also undoes the archive.
                val folder = archiveFolder
                if (archive && folder != null && account != null && replyTo != null) {
                    runCatching { ComposeExtras.archive(account, replyTo, folder) }.getOrNull()?.let { sent = sent.copy(archived = it) }
                }
                // The toast counts down the undo time, or names the scheduled time.
                ComposeEvents.lastSent.value = sent.copy(sendAt = at ?: hold.takeIf { it > 0 }?.let { System.currentTimeMillis() / 1000 + it })
                dev.tern.beta.ui.TernFlight.go()
                onClose()
            } catch (ex: Exception) {
                error = ex.message ?: ex.javaClass.simpleName
            } finally { busy = false }
        }
    }

    locked?.let { l ->
        dev.tern.beta.crypto.PassphraseDialog(l.account, l.fingerprint, l.userId) { ok -> locked = null; if (ok) send(pendingAt, checked = true, archive = pendingArchive) }
    }
    /** "Their morning" for the first recipient, when they live in another time zone. */
    var morning by remember { mutableStateOf<Triple<String, Long, String>?>(null) }
    LaunchedEffect(later) {
        morning = null
        if (!later) return@LaunchedEffect
        val acc = editing?.account ?: return@LaunchedEffect
        val first = lenient(toText.text).firstOrNull()?.email ?: return@LaunchedEffect
        val (at, offset) = ComposeExtras.theirMorningFor(acc, first) ?: return@LaunchedEffect
        // Only worth offering when their clock differs from ours.
        val mine = ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds / 60
        if (offset == mine) return@LaunchedEffect
        val abs = kotlin.math.abs(offset)
        val utc = "UTC${if (offset < 0) "−" else "+"}${abs / 60}${if (abs % 60 != 0) ":" + (abs % 60).toString().padStart(2, '0') else ""}"
        morning = Triple(tr("Their morning"), at, tr("09:00 for {who} ({zone})", "who" to first, "zone" to utc))
    }
    if (later) WhenDialog(tr("Send later"), onPick = { t -> later = false; send(t) }, onDismiss = { later = false }, extra = morning, pickLabel = tr("Schedule"))

    fun js(cmd: String) = web?.evaluateJavascript(cmd, null)
    // Dictation: Android's own speech input (whatever the phone uses; nothing of Tern's own
    // leaves the device). The words go in at the caret, like typed text.
    val dictate = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val words = r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        if (r.resultCode == android.app.Activity.RESULT_OK && !words.isNullOrEmpty()) {
            js("window.__ternText&&window.__ternText(${JsonPrimitive("$words ")})")
            edited()
        }
    }
    fun startDictation() {
        val i = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, dev.tern.beta.ui.I18n.locale.toLanguageTag())
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, tr("Speak your message"))
        try { dictate.launch(i) } catch (_: android.content.ActivityNotFoundException) { error = tr("This phone has no speech input.") }
    }

    /** Puts [i]'s signature in place of the current one (or at the end when there is none). */
    fun swapSignature(i: Identity) {
        val sig = Drafts.signatureHtml(i)
        js("(function(){var s=document.querySelector('.tern-signature');var d=document.createElement('div');d.innerHTML=${JsonPrimitive(sig)};var n=d.firstElementChild;if(s){if(n)s.replaceWith(n);else s.remove();}else if(n){document.body.appendChild(n);}})()")
        inlineSignatureImages()
    }
    // A signature changed elsewhere (another app, Settings): refresh the senders and, when
    // this sender's signature is different now, swap it in (Composer.svelte `unlistenIdentities`).
    LaunchedEffect(Unit) {
        dev.tern.beta.TernApp.instance.accounts.events.collect { ev ->
            if (ev !is dev.tern.beta.sync.AppEvent.Synced || !ev.report.identities) return@collect
            val fresh = runCatching { Drafts.identities(ev.account) }.getOrNull() ?: return@collect
            val cur = editing ?: return@collect
            val before = identities.firstOrNull { it.first == ev.account && it.second.id == cur.draft.identityId }?.second
            // Own accounts only (shared ones have no identities), in the same order.
            val accs = identities.map { it.first }.distinct()
            if (ev.account !in accs) return@collect
            identities = accs.flatMap { a -> if (a == ev.account) fresh.map { a to it } else identities.filter { it.first == a } }
            val after = fresh.firstOrNull { it.id == cur.draft.identityId }
            if (ev.account == cur.account && after != null && before != null && Drafts.signatureHtml(after) != Drafts.signatureHtml(before)) swapSignature(after)
        }
    }
    /** Insert HTML at the caret the editor last had (the toolbar takes the focus away). */
    fun insertHtml(html: String) = js("(window.__ternInsert||function(h){document.body.focus();document.execCommand('insertHTML',false,h)})(${JsonPrimitive(cleanHtml(html, emptyList()))})")
    /** Text shortcuts: `;name` + space / Enter becomes that template (RichEditor `shortcuts`). */
    fun installEditorScripts() {
        val map = kotlinx.serialization.json.JsonObject(templates.associate { dev.tern.core.mail.shortcutName(it.name) to JsonPrimitive(cleanHtml(it.html, emptyList())) })
        js(EDITOR_SCRIPT.replace("__MAP__", map.toString()))
        js(PASTE_SCRIPT.replace("__TOKEN__", bridgeToken).replace("__MAX__", EditorBridge.MAX_FILE_BYTES.toString()))
    }
    // Pastes and drops (RichEditor.svelte `insertTransfer`): HTML is cleaned here
    // (`sanitizePaste`: structure only, no styles), images go in inline, other files are attached.
    val bridge = remember { EditorBridge(bridgeToken) }
    bridge.onInput = { edited() }
    bridge.onPaste = { html, text ->
        val clean = if (html.isBlank()) "" else runCatching { dev.tern.core.render.sanitizePaste(html) }.getOrDefault("")
        when {
            clean.isNotBlank() -> js("window.__ternPut&&window.__ternPut(${JsonPrimitive(clean)})")
            text.isNotEmpty() -> js("window.__ternText&&window.__ternText(${JsonPrimitive(text)})")
        }
    }
    bridge.onFile = { name, type, data ->
        val label = name.ifBlank { "attachment" }
        val e0 = editing
        if (data.isEmpty()) error = tr("{name} is too large to attach.", "name" to label)
        else if (e0 != null) scope.launch {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()
            } ?: return@launch
            val raster = if (type.startsWith("image/") || type.isEmpty()) rasterType(bytes) else null
            if (raster != null && bytes.size <= 5_000_000) {
                // Raster images go into the text as `data:` (cid parts on save/send).
                val url = "data:$raster;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                js("window.__ternPut&&window.__ternPut(${JsonPrimitive("<img src=\"$url\">")})")
            } else {
                attachments = attachments + Drafts.addAttachment(e0.draft.id, label, type.ifBlank { "application/octet-stream" }, bytes)
                runCatching { persist() }
            }
        }
    }
    LaunchedEffect(templates, web) { installEditorScripts() }

    Canvas(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding().background(tk.surface).navigationBarsPadding().imePadding()) {
            val e = editing
            if (e == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }

            // Writing mode: keyboard up and the caret in the body. The title row goes, From / To /
            // Subject fold into one line and the reply coach into its next open ask, so the text
            // keeps most of what the keyboard leaves. Tapping the line brings the fields back.
            val imeUp = WindowInsets.isImeVisible
            LaunchedEffect(imeUp, editorFocused) { if (!imeUp || !editorFocused) peek = false }
            val writing = imeUp && editorFocused && !peek

            if (askClose) CloseAsk(onKeep = { askClose = false; closeSaved() }, onDiscard = { askClose = false; discard() }, onContinue = { askClose = false })

            // Header: title, save status, close.
            if (!writing) Row(Modifier.fillMaxWidth().padding(start = 1.25.rem, end = 0.8.rem, top = 0.7.rem, bottom = 0.4.rem),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.75.rem)) {
                Text(
                    when { mode == "forward" -> tr("Forward"); mode != null -> tr("Reply"); else -> tr("New message") },
                    fontSize = 1.05.remSp, fontWeight = FontWeight.Bold, color = tk.fg, modifier = Modifier.weight(1f),
                )
                val st = when (status) {
                    "dirty" -> tr("Editing…")
                    "saving" -> tr("Saving…")
                    "saved" -> if (online) tr("Saved") else tr("Saved on this device (you're offline)")
                    "error" -> tr("Not saved")
                    else -> ""
                }
                if (st.isNotEmpty()) Text(st, color = tk.muted, fontSize = 0.85.remSp)
                Ghost(::requestClose) { TernIcon("close", tr("Close"), size = 18.dp) }
            }

            // Send bar: Send, Attach and "More" (everything else, in a sheet), so nothing hides off
            // the side. While writing the title row is gone, so its close button sits at the end.
            val toCount = toText.text.count { it == '@' }
            Row(
                Modifier.fillMaxWidth().padding(start = 1.25.rem, end = 0.8.rem, top = if (writing) 0.6.rem else 0.3.rem, bottom = 0.6.rem),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
            ) {
                SendGroup(busy, online, onSend = { send() }, onLater = { later = true },
                    onArchive = if (archiveFolder != null && !e.draft.merge) ({ send(archive = true) }) else null)
                Ghost({ pick.launch(arrayOf("*/*")) }, enabled = !busy) { TernIcon("paperclip", tr("Attach files"), size = 18.dp) }
                // A dot when something in the sheet is switched on (receipt, reminder, separate copies).
                val set = e.draft.requestReceipt || e.draft.followUpAt != null || e.draft.merge
                Box {
                    Ghost({ moreOpen = true }, enabled = !busy) { TernIcon("more", tr("More"), size = 18.dp) }
                    if (set) Box(Modifier.align(Alignment.TopEnd).padding(top = 5.dp, end = 5.dp).size(7.dp).clip(CircleShape).background(tk.accent))
                    DropdownMenu(moreOpen, { moreOpen = false; confirmDiscard = false }, containerColor = tk.surface) {
                Column(Modifier.widthIn(min = 230.dp).padding(horizontal = 0.6.rem, vertical = 0.3.rem), verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                    // Mail merge: offered with two or more people in To.
                    if (toCount >= 2 || e.draft.merge) {
                        SmallCheck(tr("Send individually"), e.draft.merge, enabled = !busy) { on ->
                            var d = e.draft.copy(merge = on)
                            if (on) {
                                ccText = TextFieldValue(""); bccText = TextFieldValue(""); showCc = false
                                d = d.copy(pgpSign = false, pgpEncrypt = false)
                            }
                            editing = e.copy(draft = d); edited()
                        }
                    }
                    SmallCheck(tr("Read receipt"), e.draft.requestReceipt) { v -> editing = e.copy(draft = e.draft.copy(requestReceipt = v)); edited() }
                    RemindButton(e.draft.followUpAt, enabled = !busy) { at -> editing = e.copy(draft = e.draft.copy(followUpAt = at)); edited() }
                    TemplatesButton(
                        e.account, templates, e.draft.subject, enabled = !busy, online = online, getHtml = { body() },
                        onInsert = { moreOpen = false; insertHtml(it) }, onChanged = { templates = it }, onError = { error = it },
                    )
                    if (hasCalendar) Ghost({ moreOpen = false; proposing = true }, enabled = !busy) {
                        TernIcon("calendar", null, size = 17.dp); Text(tr("Propose times"), fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                    if (hasFiles) Ghost({ moreOpen = false; pickingFiles = true }, enabled = !busy) {
                        TernIcon("cloud", null, size = 17.dp); Text(tr("Attach from Files"), fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                    Ghost({
                        moreOpen = false
                        val url = newMeetingUrl(Prefs.current.videoServer)
                        val parts = tr("Join the video call: {url}", "url" to "\u0000").split("\u0000")
                        insertHtml("<p>${esc(parts[0])}<a href=\"${esc(url)}\">${esc(url)}</a>${esc(parts.getOrElse(1) { "" })}</p>")
                    }, enabled = !busy) { TernIcon("video", null, size = 17.dp); Text(tr("Insert a video call link"), fontWeight = FontWeight.Medium, maxLines = 1) }
                    HorizontalDivider(color = tk.border, modifier = Modifier.padding(vertical = 0.3.rem))
                    if (confirmDiscard) Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        CssButton(tr("Discard draft?"), { confirmDiscard = false; moreOpen = false; discard() }, kind = "danger")
                        CssButton(tr("Keep"), { confirmDiscard = false }, kind = "secondary")
                    } else Ghost({ confirmDiscard = true }) {
                        TernIcon("trash", null, size = 17.dp, tint = tk.danger); Text(tr("Discard draft"), color = tk.danger, fontWeight = FontWeight.Medium)
                    }
                }
                    }
                }
                Spacer(Modifier.weight(1f))
                if (writing) Ghost(::requestClose) { TernIcon("close", tr("Close"), size = 18.dp) }
            }
            // OpenPGP / S/MIME: Sign and Encrypt (only when the sender has a key or certificate).
            val fromEmail = identities.firstOrNull { it.second.id == e.draft.identityId }?.second?.email ?: identities.firstOrNull { it.first == e.account }?.second?.email ?: ""
            Box(Modifier.padding(horizontal = 1.25.rem)) {
                dev.tern.beta.crypto.CryptoToggles(
                    e.account, fromEmail, (lenient(toText.text) + lenient(ccText.text) + lenient(bccText.text)).map { it.email }, e.draft.withCryptoChoice(),
                    { c -> editing = e.copy(draft = e.draft.withCrypto(c)) }, fresh = replyTo == null && draftId == null,
                )
            }
            // A colleague already replying to this conversation (team inbox).
            if (replyTo != null) CollisionBanner(e.account, replyTo.threadId)
            error?.let { Text(translateMessage(it), color = tk.danger, fontSize = 0.88.remSp, modifier = Modifier.padding(start = 1.25.rem, end = 1.25.rem, bottom = 0.4.rem)) }
            warnings?.let { (list, at, archive) ->
                fun settle(w: SendWarning) { val left = list - w; warnings = if (left.isEmpty()) null else Triple(left, at, archive) }
                SendWarnings(
                    list, senderName = replyTo?.from?.firstOrNull()?.let { it.name?.ifBlank { null } ?: it.email },
                    onFix = { w ->
                        // Replace the mistyped address in whichever field has it.
                        val re = Regex(Regex.escape(w.address), RegexOption.IGNORE_CASE)
                        fun swap(v: TextFieldValue) = TextFieldValue(re.replace(v.text, w.fix))
                        toText = swap(toText); ccText = swap(ccText); bccText = swap(bccText)
                        settle(w)
                    },
                    onOnlySender = { w ->
                        replyTo?.from?.takeIf { it.isNotEmpty() }?.let { toText = TextFieldValue(addressText(it)); ccText = TextFieldValue("") }
                        settle(w)
                    },
                    onBack = { warnings = null },
                    onSendAnyway = { send(at, checked = true, archive = archive) },
                )
            }

            // From / To (Cc / Bcc) / Subject.
            if (writing) {
                val names = lenient(toText.text).map { it.name?.ifBlank { null } ?: it.email }
                val more = lenient(ccText.text).size + lenient(bccText.text).size
                Row(
                    Modifier.fillMaxWidth().clickable { peek = true }.padding(start = 1.25.rem, end = 1.25.rem, top = 0.1.rem, bottom = 0.55.rem),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.45.rem),
                ) {
                    Text(tr("To"), color = tk.muted, fontSize = 0.88.remSp)
                    Text(names.joinToString(", "), color = tk.fg, fontSize = 0.88.remSp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 170.dp))
                    if (more > 0) Text("+$more", color = tk.accent, fontSize = 0.82.remSp, fontWeight = FontWeight.SemiBold)
                    if (e.draft.subject.isNotBlank()) Text("· " + e.draft.subject, color = tk.muted, fontSize = 0.88.remSp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    else Spacer(Modifier.weight(1f))
                    TernIcon("chevron", tr("Subject"), size = 12.dp, tint = tk.muted)
                }
            } else Column(Modifier.fillMaxWidth().padding(start = 1.25.rem, end = 1.25.rem, bottom = 0.3.rem)) {
                // Every own account's addresses; choosing another account's moves the draft there.
                val mine = identities.filter { it.first == e.account }.map { it.second }
                if (identities.isNotEmpty()) {
                    var open by remember { mutableStateOf(false) }
                    val cur = mine.firstOrNull { it.id == e.draft.identityId } ?: mine.firstOrNull()
                    val several = identities.map { it.first }.distinct().size > 1
                    FieldRow(tr("From")) {
                        Box(Modifier.weight(1f)) {
                            Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { open = true }.padding(vertical = 0.55.rem, horizontal = 0.2.rem),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(cur?.let { identityLabel(it) } ?: "", color = tk.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                TernIcon("chevron", null, size = 12.dp, tint = hex("#9ca3af"))
                                Spacer(Modifier.width(0.4.rem))
                            }
                            DropdownMenu(open, { open = false }) {
                                identities.groupBy { it.first }.forEach { (acc, list) ->
                                    if (several) Text(accountNames[acc] ?: acc, color = tk.faint, fontSize = 0.8.remSp, fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 0.9.rem, vertical = 0.3.rem))
                                    list.forEach { (_, i) ->
                                        DropdownMenuItem(text = { Text(identityLabel(i)) }, onClick = {
                                            open = false
                                            if (acc == e.account) {
                                                editing = e.copy(draft = e.draft.copy(identityId = i.id))
                                                swapSignature(i); edited()
                                            } else scope.launch {
                                                try {
                                                    val now = persist(force = true) ?: return@launch
                                                    val moved = Drafts.moveDraft(now, acc)
                                                    val next = moved.copy(draft = moved.draft.copy(identityId = i.id))
                                                    Drafts.save(next)
                                                    editing = next; stored = next.draft; attachments = next.draft.attachments
                                                    swapSignature(i)
                                                } catch (ex: Exception) { error = ex.message ?: ex.javaClass.simpleName }
                                            }
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
                // A new message (nobody in To yet) starts in To, with the keyboard up (the Tauri phone app's).
                val toFocus = remember { androidx.compose.ui.focus.FocusRequester() }
                LaunchedEffect(e.draft.id) {
                    if (replyTo == null && draftId == null && e.draft.to.isEmpty()) { delay(150); runCatching { toFocus.requestFocus() } }
                }
                RecipientRow(tr("To"), toText, { if (it.text != toText.text) edited(); toText = it }, focus = toFocus, trailing = {
                    if (!showCc && !e.draft.merge) Box(Modifier.clip(RoundedCornerShape(tk.radius * 0.55f)).clickable { showCc = true }.padding(horizontal = 0.5.rem, vertical = 0.2.rem)) {
                        Text("Cc / Bcc", color = tk.muted, fontWeight = FontWeight.Medium, fontSize = 0.85.remSp)
                    }
                })
                if (e.draft.merge) MergeBar(toText.text.count { it == '@' }) { f -> insertHtml(esc(f)) }
                if (showCc && !e.draft.merge) {
                    RecipientRow(tr("Cc"), ccText, { if (it.text != ccText.text) edited(); ccText = it })
                    RecipientRow(tr("Bcc"), bccText, { if (it.text != bccText.text) edited(); bccText = it })
                }
                FieldRow(tr("Subject"), last = true) {
                    BasicTextField(
                        e.draft.subject, { editing = e.copy(draft = e.draft.copy(subject = it)); edited() },
                        textStyle = TextStyle(color = tk.fg, fontSize = 1.remSp),
                        cursorBrush = SolidColor(tk.accent), singleLine = true,
                        modifier = Modifier.weight(1f).padding(vertical = 0.55.rem, horizontal = 0.2.rem),
                    )
                }
            }
            HorizontalDivider(color = tk.border)
            // Recipients in a space: what's open with them.
            // Not in mail merge (everyone gets their own copy).
            if (!e.draft.merge && !writing) SpaceHint(toText.text + " " + ccText.text, onOpen = nav?.let { n ->
                { id: String ->
                    // The draft is kept (saved first), then the space opens.
                    scope.launch {
                        runCatching { persist(force = true) }
                        editing?.let { dev.tern.beta.TernApp.instance.accounts.wake(it.account) }
                        dev.tern.beta.ui.SpaceOpen.open(n, id)
                    }
                }
            })

            if (attachments.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 1.25.rem, vertical = 0.6.rem),
                    horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                    attachments.forEach { a ->
                        Row(
                            Modifier.clip(CircleShape).border(1.dp, tk.border, CircleShape).background(tk.surface2)
                                .padding(start = 0.6.rem, end = 0.3.rem, top = 0.25.rem, bottom = 0.25.rem),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.35.rem),
                        ) {
                            TernIcon("paperclip", null, size = 14.dp, tint = tk.fg)
                            Text(a.name, color = tk.fg, fontSize = 0.9.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
                            Text(humanSize(a.size), color = tk.muted, fontSize = (0.9 * 0.85).remSp)
                            Box(Modifier.clip(RoundedCornerShape(tk.radius * 0.55f)).clickable {
                                attachments = attachments - a
                                scope.launch { Drafts.removeAttachment(a.id); persist() }
                            }.padding(0.15.rem)) { TernIcon("close", tr("Remove {name}", "name" to a.name), size = 13.dp, tint = tk.muted) }
                        }
                    }
                }
                HorizontalDivider(color = tk.border)
            }

            if (asks.isNotEmpty()) {
                val who = replyTo?.from?.firstOrNull()?.let { it.name?.ifBlank { null } ?: it.email } ?: tr("They")
                ReplyCoachPanel(asks, ::askDone, who, compact = writing,
                    onToggle = { a -> ticked = ticked + (a.text to !askDone(a)) },
                    onAnswerHere = { a -> insertHtml("<blockquote><p>${esc(a.text)}</p></blockquote><p><br></p>") })
            }

            if (proposing) ProposeTimesDialog(onInsert = { insertHtml(it) }, onClose = { proposing = false })
            if (pickingFiles) FilesPickerDialog(e.account, onPick = { filesAccount, nodes ->
                pickingFiles = false
                scope.launch {
                    try {
                        attachments = attachments + ComposeExtras.attachFromFiles(e.account, e.draft.id, filesAccount, nodes)
                        persist()
                    } catch (ex: Exception) { error = ex.message ?: ex.javaClass.simpleName }
                }
            }, onCancel = { pickingFiles = false })


            val dark = tk.dark && Prefs.current.darkMessages
            // Own signatures' web images stay (sent as links, like the desktop); identities are loaded
            // before the draft, so they're here when the editor opens.
            val initial = remember(e.draft.id) { cleanHtml(e.draft.html, ownImages()) }
            val page = remember(e.draft.id) { editorPage(initial, dark, css(tk.surface), css(tk.fg), css(tk.muted), Prefs.current.spellCheck) }
            AndroidView(
                // Its own clipped layer: without it, resizing the WebView (the Sign / Encrypt row
                // appearing above it) blanked the whole window for a frame, canvas included.
                modifier = Modifier.fillMaxWidth().weight(1f).graphicsLayer { clip = true },
                factory = { c ->
                    WebView(c).apply {
                        settings.javaScriptEnabled = true // only for evaluateJavascript formatting; the page has no scripts (CSP)
                        // Pastes come to Kotlin to be cleaned (see EditorBridge); added before the page loads.
                        addJavascriptInterface(bridge, EditorBridge.NAME)
                        setOnFocusChangeListener { _, has -> editorFocused = has }
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.blockNetworkLoads = true
                        setBackgroundColor(if (dark) android.graphics.Color.TRANSPARENT else android.graphics.Color.WHITE)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
                            override fun onPageFinished(view: WebView, url: String?) {
                                installEditorScripts()
                                js(MARK_QUOTE)
                                inlineSignatureImages()
                                val p = Prefs.current
                                if (freshReply && p.includeQuote && p.replyPosition == dev.tern.core.settings.ReplyPosition.BELOW) js(CARET_BELOW_QUOTE)
                                // The editor re-serialises the HTML: take its form as the stored one,
                                // so an untouched draft doesn't count as changed.
                                scope.launch {
                                    val b = body() ?: return@launch
                                    val cur = editing ?: return@launch
                                    if (same(cur.draft, stored)) { editing = cur.copy(draft = cur.draft.copy(html = b)); stored = editing?.draft }
                                }
                            }
                        }
                        loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
                        web = this
                    }
                },
            )
            // Formatting sits under the text: with the keyboard up it rides right on top of it.
            FormatBar(::js, onImage = { pickImage.launch("image/*") }, onAttach = null, onError = { error = it },
                onDictate = ::startDictation, bottom = true)
        }
    }
}

private fun identityLabel(i: Identity) = if (i.name.isNotBlank() && i.name != i.email) "${i.name} <${i.email}>" else i.email

fun humanSize(n: Long): String = when {
    n >= 1_000_000 -> String.format(I18n.locale, "%.1f MB", n / 1_000_000.0)
    n >= 1_000 -> "${n / 1000} KB"
    else -> "$n B"
}

/** `button.ghost` (app.css): transparent, muted, padding 0.4rem 0.55rem. */
@Composable
private fun Ghost(onClick: () -> Unit, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.alpha(if (enabled) 1f else 0.55f).clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 0.55.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
    ) { CompositionLocalProvider(LocalContentColor provides tk.muted) { content() } }
}

/** app.css buttons: primary (gradient), secondary, danger, ghost; [small] = `button.small`. */
@Composable
private fun CssButton(label: String, onClick: () -> Unit, kind: String = "primary", small: Boolean = false) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    val m = when (kind) {
        "secondary" -> Modifier.background(tk.surface, shape).border(1.dp, tk.border, shape)
        "danger" -> Modifier.background(tk.danger, shape)
        "ghost" -> Modifier
        else -> Modifier.background(primaryBrush(), shape)
    }
    val fg = when (kind) { "secondary" -> tk.fg; "ghost" -> tk.muted; else -> Color.White }
    Box(
        Modifier.clip(shape).then(m).clickable(onClick = onClick)
            .padding(horizontal = if (small) 0.6.rem else 1.rem, vertical = if (small) 0.25.rem else 0.5.rem),
    ) {
        Text(label, color = fg, fontWeight = if (kind == "secondary" || kind == "ghost") FontWeight.Medium else FontWeight.SemiBold,
            fontSize = if (small) 0.85.remSp else 1.remSp, maxLines = 1)
    }
}

/** Send with its "Send later" half (`.send-group`). */
@Composable
private fun SendGroup(busy: Boolean, online: Boolean, onSend: () -> Unit, onLater: () -> Unit, onArchive: (() -> Unit)? = null) {
    val tk = LocalTokens.current
    val r = tk.radius * 0.55f
    Row(Modifier.alpha(if (busy) 0.55f else 1f).clip(RoundedCornerShape(r)).background(primaryBrush()).height(IntrinsicSize.Min)) {
        Row(
            Modifier.onGloballyPositioned { dev.tern.beta.ui.TernFlight.origin = it.boundsInWindow().center }
                .clickable(enabled = !busy, onClick = onSend).padding(horizontal = 1.rem, vertical = 0.5.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
        ) {
            TernIcon("sent", null, size = 16.dp, tint = Color.White)
            Text(if (busy) tr("Sending…") else tr("Send"), color = Color.White, fontWeight = FontWeight.SemiBold)
        }
        if (onArchive != null) {
            // Send and archive (replies): the conversation leaves the folder once sent.
            Box(Modifier.fillMaxHeight().width(1.dp).background(Color.White.copy(alpha = 0.25f)))
            Box(Modifier.fillMaxHeight().clickable(enabled = !busy, onClick = onArchive).padding(horizontal = 0.55.rem), contentAlignment = Alignment.Center) {
                TernIcon("archive", tr("Send and archive"), size = 16.dp, tint = Color.White)
            }
        }
        Box(Modifier.fillMaxHeight().width(1.dp).background(Color.White.copy(alpha = 0.25f)))
        // Holding a message for later needs the server: offline only Send (it waits in the draft).
        Box(Modifier.fillMaxHeight().alpha(if (online || busy) 1f else 0.55f).clickable(enabled = !busy && online, onClick = onLater).padding(horizontal = 0.55.rem),
            contentAlignment = Alignment.Center) {
            TernIcon("clock", if (online) tr("Send later") else tr("Send later needs a connection"), size = 16.dp, tint = Color.White)
        }
    }
}

/** A label with a small checkbox (`.receipt`: 0.88em, muted). */
@Composable
private fun SmallCheck(label: String, value: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val tk = LocalTokens.current
    Row(Modifier.alpha(if (enabled) 1f else 0.55f).clickable(enabled = enabled) { onChange(!value) }.padding(vertical = 0.3.rem), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.35.rem)) {
        Box(
            Modifier.size(16.dp).clip(RoundedCornerShape(4.dp))
                .then(if (value) Modifier.background(tk.accent) else Modifier.background(tk.surface).border(1.dp, tk.muted.copy(alpha = 0.6f), RoundedCornerShape(4.dp))),
            contentAlignment = Alignment.Center,
        ) { if (value) TernIcon("check", null, size = 12.dp, tint = Color.White) }
        Text(label, color = tk.muted, fontSize = 0.88.remSp, maxLines = 1)
    }
}

/** FollowUpButton.svelte: "Remind me" with its menu; accent when set. */
@Composable
private fun RemindButton(value: Long?, enabled: Boolean, onChange: (Long?) -> Unit) {
    val tk = LocalTokens.current
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    fun inDays(n: Int) = System.currentTimeMillis() / 1000 + n * 86_400L
    Box {
        Ghost({ menu = true }, enabled = enabled) {
            val c = if (value != null) tk.accent else tk.muted
            TernIcon("bell", null, size = 16.dp, tint = c)
            val label = value?.let {
                tr("Remind {date}", "date" to Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEE d MMM HH:mm", I18n.locale)))
            } ?: tr("Remind me")
            Text(label, color = c, fontWeight = FontWeight.Medium, maxLines = 1)
        }
        DropdownMenu(menu, { menu = false }) {
            if (value != null) DropdownMenuItem(text = { Text(tr("No reminder")) }, leadingIcon = { TernIcon("close", null) }, onClick = { menu = false; onChange(null) })
            DropdownMenuItem(text = { Text(tr("If no reply in 1 day")) }, onClick = { menu = false; onChange(inDays(1)) })
            DropdownMenuItem(text = { Text(tr("If no reply in 3 days")) }, onClick = { menu = false; onChange(inDays(3)) })
            DropdownMenuItem(text = { Text(tr("If no reply in a week")) }, onClick = { menu = false; onChange(inDays(7)) })
            DropdownMenuItem(text = { Text(tr("Pick a date…")) }, leadingIcon = { TernIcon("calendar", null) }, onClick = { menu = false; picking = true })
        }
    }
    if (picking) WhenDialog(tr("Remind me if nobody replies"), onPick = { t -> picking = false; onChange(t) }, onDismiss = { picking = false }, pickLabel = tr("Set reminder"))
}

/** Composer.svelte `.close-ask` (phone): keep, discard or continue. */
@Composable
private fun CloseAsk(onKeep: () -> Unit, onDiscard: () -> Unit, onContinue: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Column(
        Modifier.fillMaxWidth().padding(start = 0.9.rem, end = 0.9.rem, top = 0.6.rem).clip(shape).border(1.dp, tk.border, shape)
            .background(tk.surface2).padding(horizontal = 0.9.rem, vertical = 0.8.rem),
        verticalArrangement = Arrangement.spacedBy(0.6.rem),
    ) {
        Text(tr("Keep this message as a draft?"), color = tk.fg, fontWeight = FontWeight.SemiBold)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
            CssButton(tr("Keep draft"), onKeep)
            CssButton(tr("Discard"), onDiscard, kind = "danger")
            CssButton(tr("Continue writing"), onContinue, kind = "secondary")
        }
    }
}

/** A labelled row of `.fields` (label 5.5rem, muted 0.9em; hairline, accent while focused). */
@Composable
private fun FieldRow(label: String, last: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val tk = LocalTokens.current
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.onFocusChanged { focused = it.hasFocus }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            Text(label, color = tk.muted, fontSize = 0.9.remSp, modifier = Modifier.width(5.5.rem))
            content()
        }
        if (!last || focused) HorizontalDivider(color = if (focused) tk.accent else tk.border)
    }
}

/** RecipientInput.svelte: a plain "Name <a@b>, c@d" field that suggests the address being typed. */
@Composable
private fun RecipientRow(label: String, value: TextFieldValue, onChange: (TextFieldValue) -> Unit, trailing: @Composable () -> Unit = {}, focus: androidx.compose.ui.focus.FocusRequester? = null) {
    val tk = LocalTokens.current
    var suggestions by remember { mutableStateOf<List<Suggestion>>(emptyList()) }
    var focused by remember { mutableStateOf(false) }
    // The address being typed: between the separators around the caret (RecipientInput `currentToken`).
    val token = remember(value.text, value.selection) { addressToken(value.text, value.selection.start) }
    val term = token.third
    LaunchedEffect(term, focused) {
        delay(120)
        val others = value.text.removeRange(token.first, token.second)
        val have = lenient(others).map { it.email.lowercase() }.toSet()
        // Already a full "Name <address>": nothing to suggest.
        suggestions = if (!focused || term.isEmpty() || term.contains('<') || dev.tern.core.misc.isValidEmail(term)) emptyList()
        else Drafts.suggestions(term).filter { it.members != null || it.address.email.lowercase() !in have }
    }
    fun accept(s: Suggestion) {
        // Only the address at the caret is replaced; what follows it stays.
        val (start, end) = token
        val before = value.text.substring(0, start)
        val after = value.text.substring(end).replace(Regex("^\\s*[,;]?\\s*"), "")
        val lead = if (before.isNotBlank()) " " else ""
        // A group expands into its members (no server-side lists), minus who's already there.
        val present = value.text.lowercase()
        val add = s.members?.filter { !present.contains(it.email.lowercase()) }?.distinctBy { it.email.lowercase() } ?: listOf(s.address)
        val text = addressText(add)
        val inserted = if (text.isNotEmpty()) "$lead$text, " else lead
        val t = before + inserted + after
        onChange(TextFieldValue(t, TextRange((before + inserted).length)))
        suggestions = emptyList()
    }
    Column {
        FieldRow(label) {
            BasicTextField(
                value, onChange,
                textStyle = TextStyle(color = tk.fg, fontSize = 1.remSp),
                cursorBrush = SolidColor(tk.accent), singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onNext = { suggestions.firstOrNull()?.let { accept(it) } ?: run { onChange(value) } }),
                modifier = Modifier.weight(1f).padding(vertical = 0.55.rem, horizontal = 0.2.rem)
                    .let { m -> focus?.let { m.focusRequester(it) } ?: m }.onFocusChanged { focused = it.isFocused },
            )
            trailing()
        }
        if (suggestions.isNotEmpty()) {
            val shape = RoundedCornerShape(tk.radius)
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(shape).border(1.dp, tk.border, shape).background(tk.surface).padding(0.3.rem)) {
                suggestions.take(6).forEach { sg ->
                    val s = sg.address
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f)).clickable { accept(sg) }.padding(horizontal = 0.5.rem, vertical = 0.4.rem),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem),
                    ) {
                        if (sg.members != null) {
                            Box(Modifier.size(26.dp).clip(CircleShape).background(tk.accentSoft), contentAlignment = Alignment.Center) {
                                TernIcon("contacts", null, size = 15.dp, tint = tk.accent)
                            }
                        } else Avatar(s.name, s.email, 26)
                        Column(Modifier.weight(1f)) {
                            s.name?.takeIf { it.isNotBlank() }?.let { Text(it, color = tk.fg, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            val sub = sg.members?.let { m -> tn("{n} member", "{n} members", m.size) } ?: s.email
                            Text(sub, color = tk.muted, fontSize = 0.88.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val tag = if (sg.members != null) tr("group") else if (sg.contact) tr("contact") else null
                        tag?.let { Text(it, color = tk.faint, fontSize = 0.72.remSp) }
                    }
                }
            }
        }
    }
}

/** RichEditor.svelte's toolbar in `compact` mode: B I U S A | •≡ 1≡ 🔗 🖼 Tx | attach. */
@Composable
internal fun FormatBar(run: (String) -> Unit, onImage: (() -> Unit)?, onAttach: (() -> Unit)?, onError: (String) -> Unit, onDictate: (() -> Unit)? = null, bottom: Boolean = false) {
    val tk = LocalTokens.current
    fun exec(cmd: String, arg: String? = null) = run("document.execCommand('$cmd', false, ${if (arg == null) "null" else JsonPrimitive(arg)})")
    var linkUrl by remember { mutableStateOf<String?>(null) }
    var colors by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    NudgeOnce(scroll, "compose.format")
    if (bottom) HorizontalDivider(color = tk.border)
    Row(
        Modifier.fillMaxWidth().hintScroll(scroll).padding(horizontal = 0.6.rem, vertical = 0.35.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.15.rem),
    ) {
        if (onDictate != null) {
            Tool(tr("Dictate"), onDictate) { c -> TernIcon("mic", null, size = 17.dp, tint = c) }
            Sep()
        }
        Tool(tr("Bold"), { exec("bold") }) { Text("B", fontWeight = FontWeight.Bold, color = it) }
        Tool(tr("Italic"), { exec("italic") }) { Text("I", fontStyle = FontStyle.Italic, fontWeight = FontWeight.Medium, color = it) }
        Tool(tr("Underline"), { exec("underline") }) { Text("U", textDecoration = TextDecoration.Underline, fontWeight = FontWeight.Medium, color = it) }
        Tool(tr("Strikethrough"), { exec("strikeThrough") }) { Text("S", textDecoration = TextDecoration.LineThrough, fontWeight = FontWeight.Medium, color = it) }
        Box {
            Tool(tr("Text color"), { colors = true }) { Text("A", fontWeight = FontWeight.SemiBold, color = it) }
            DropdownMenu(colors, { colors = false }) {
                Row(Modifier.padding(horizontal = 0.6.rem, vertical = 0.3.rem), horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                    listOf("#111827", "#6b7280", "#dc2626", "#d97706", "#16a34a", "#2563eb", "#7c3aed", "#db2777").forEach { c ->
                        Box(Modifier.size(26.dp).clip(CircleShape).background(hex(c)).border(1.dp, tk.border, CircleShape).clickable { colors = false; exec("foreColor", c) })
                    }
                }
            }
        }
        Sep()
        Tool(tr("Bulleted list"), { exec("insertUnorderedList") }) { Text("•≡", fontWeight = FontWeight.Medium, color = it) }
        Tool(tr("Numbered list"), { exec("insertOrderedList") }) { Text("1≡", fontWeight = FontWeight.Medium, color = it) }
        Tool(tr("Link"), { linkUrl = "https://" }) { Text("🔗") }
        if (onImage != null) Tool(tr("Insert image"), onImage) { Text("🖼") }
        Tool(tr("Clear formatting"), { exec("removeFormat") }) { Text("Tx", fontWeight = FontWeight.Medium, color = it) }
        if (onAttach != null) {
            Sep()
            Tool(tr("Attach files"), onAttach) { c -> TernIcon("paperclip", null, size = 16.dp, tint = c) }
        }
    }
    linkUrl?.let { url ->
        fun apply() {
            val u = url.trim()
            if (Regex("^(https?:|mailto:)", RegexOption.IGNORE_CASE).containsMatchIn(u)) exec("createLink", u)
            else if (u.isNotEmpty()) onError(tr("Links must start with https://, http:// or mailto:"))
            linkUrl = null
        }
        HorizontalDivider(color = tk.border)
        Row(Modifier.fillMaxWidth().background(tk.surface2).padding(horizontal = 0.8.rem, vertical = 0.45.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            val shape = RoundedCornerShape(tk.radius * 0.55f)
            BasicTextField(
                url, { linkUrl = it }, singleLine = true,
                textStyle = TextStyle(color = tk.fg, fontSize = 1.remSp), cursorBrush = SolidColor(tk.accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { apply() }),
                modifier = Modifier.weight(1f).clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(horizontal = 0.5.rem, vertical = 0.3.rem),
            )
            CssButton(tr("Add link"), { apply() }, kind = "secondary", small = true)
            CssButton(tr("Cancel"), { linkUrl = null }, kind = "ghost", small = true)
        }
    }
    if (!bottom) HorizontalDivider(color = tk.border)
}

@Composable
private fun Tool(desc: String, onClick: () -> Unit, content: @Composable (Color) -> Unit) {
    val tk = LocalTokens.current
    Box(
        Modifier.widthIn(min = 2.rem).clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(onClickLabel = desc, onClick = onClick)
            .padding(horizontal = 0.45.rem, vertical = 0.3.rem)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) { content(tk.muted) }
}

@Composable
private fun Sep() {
    Box(Modifier.padding(horizontal = 0.3.rem).width(1.dp).height(1.3.rem).background(LocalTokens.current.border))
}

private fun dev.tern.core.misc.Draft.withCryptoChoice() = dev.tern.beta.crypto.CryptoChoice(pgpSign, pgpEncrypt, smime)
