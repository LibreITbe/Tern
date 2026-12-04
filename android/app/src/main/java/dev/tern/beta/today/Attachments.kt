package dev.tern.beta.today

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.sync.EmailOp
import dev.tern.beta.sync.Target
import dev.tern.beta.ui.*
import dev.tern.core.jmap.AttachmentItem
import dev.tern.core.jmap.AttachmentKind
import dev.tern.core.jmap.BigEmail
import dev.tern.core.jmap.SenderStat
import dev.tern.core.jmap.attachmentPage
import dev.tern.core.jmap.emailsFrom
import dev.tern.core.jmap.inboxSenders
import dev.tern.core.jmap.largestEmails
import dev.tern.core.jmap.emailsFull
import dev.tern.core.jmap.supportsFiles
import dev.tern.core.jmap.JmapException
import dev.tern.core.mail.unsubscribeInfo
import dev.tern.core.mail.unsubscribeMethod
import dev.tern.core.model.Attachment
import dev.tern.beta.store.AccountRow
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(I18n.locale, bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(I18n.locale, bytes / 1e6)
    bytes >= 1_000 -> "%.0f KB".format(I18n.locale, bytes / 1e3)
    else -> "$bytes B"
}

private data class AttachRow(override val account: String, val item: AttachmentItem) : AttachViewItem {
    val key get() = "$account/${item.emailId}/${item.partId}"
    override val attachment get() = Attachment(item.blobId, item.name, item.mediaType, item.size)
}

/** Attachments pages per account, kept while Tern runs (the server is asked again on open). */
private object AttachCache {
    val rows = mutableStateListOf<AttachRow>()
    val position = HashMap<String, Int>()
    val complete = HashSet<String>()
    /** Thumbnails by row key (null = none possible). */
    val thumbs = mutableStateMapOf<String, ImageBitmap?>()
}

private val KINDS = listOf(null to "All", AttachmentKind.IMAGE to "Images", AttachmentKind.PDF to "PDFs", AttachmentKind.DOCUMENT to "Documents",
    AttachmentKind.SPREADSHEET to "Spreadsheets", AttachmentKind.ARCHIVE to "Archives", AttachmentKind.OTHER to "Other")

/** Thumbnails only for images up to this size (like the desktop). */
private const val MAX_THUMB = 512L * 1024

private val PICTURE = Regex("^image/(png|jpe?g|gif|webp|bmp)$", RegexOption.IGNORE_CASE)
private fun AttachRow.isPicture() = item.kind == AttachmentKind.IMAGE && PICTURE.matches(item.mediaType)
private fun AttachRow.isPdf() = item.kind == AttachmentKind.PDF || item.mediaType.equals("application/pdf", true)

/** "PDF", "DOCX", … (the card's label when there is no thumbnail). */
private fun AttachRow.label(): String {
    val name = item.name ?: ""
    val ext = if ('.' in name) name.substringAfterLast('.').uppercase() else ""
    return if (ext.isNotEmpty() && ext.length <= 5) ext else item.mediaType.substringAfterLast('/').uppercase().take(5)
}

/** Mail › Attachments: every attachment, newest first (asked from the server, 100 per page). */
@Composable
fun AttachmentsScreen(nav: Nav) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val app = TernApp.instance
    var kind by remember { mutableStateOf<AttachmentKind?>(null) }
    var query by remember { mutableStateOf("") }
    var account by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var offline by remember { mutableStateOf(false) }
    var owned by remember { mutableStateOf(emptyList<AccountRow>()) }
    var filesFor by remember { mutableStateOf(emptySet<String>()) }
    var viewing by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf<AttachRow?>(null) }
    var toFiles by remember { mutableStateOf<AttachRow?>(null) }
    var viewingPdf by remember { mutableStateOf<AttachRow?>(null) }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val r = saving
        saving = null
        if (uri != null && r != null) app.scope.launch {
            runCatching { Attachments.saveTo(ctx, r.account, r.attachment, uri) }
                .onSuccess { nav.toast(tr("Saved to {path}", "path" to (r.item.name ?: tr("attachment")))) }
                .onFailure { nav.toast(translateMessage(it.message ?: "error")) }
        }
    }

    suspend fun more(reset: Boolean) {
        busy = true
        var failed = false
        owned = app.db.accounts().list().filter { it.sharedFrom == null }
        filesFor = owned.filter { app.accounts.engine(it.key)?.client?.supportsFiles() == true }.map { it.key }.toSet()
        for (a in owned.map { it.key }) {
            if (reset) { AttachCache.position[a] = 0; AttachCache.complete.remove(a) }
            if (a in AttachCache.complete) continue
            val roles = Db.roles()[a].orEmpty()
            val pos = AttachCache.position[a] ?: 0
            val page = runCatching {
                app.accounts.withEngine(a) { it.client.attachmentPage(listOfNotNull(roles["trash"], roles["junk"]), pos, 100) }
            }.getOrNull()
            if (page == null) { failed = true; continue }
            if (reset) AttachCache.rows.removeAll { it.account == a }
            val known = AttachCache.rows.map { it.key }.toSet()
            AttachCache.rows += page.items.map { AttachRow(a, it) }.filter { it.key !in known }
            AttachCache.position[a] = pos + page.emails.size
            if (page.emails.size < 100) AttachCache.complete += a
        }
        offline = failed
        busy = false
    }
    LaunchedEffect(Unit) { more(true) }

    val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    // Text read from inside attachments matches too (`account|blobId`).
    var inside by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(query) { inside = dev.tern.beta.sync.AttachIndex.blobsMatching(query) }
    val shown = AttachCache.rows.sortedByDescending { it.item.receivedAt }.filter { r ->
        (account == null || r.account == account) && (kind == null || r.item.kind == kind) && ("${r.account}|${r.item.blobId}" in inside || words.all { w ->
            (r.item.name ?: "").lowercase().contains(w) || r.item.subject.lowercase().contains(w) ||
                (r.item.from?.email ?: "").lowercase().contains(w) || (r.item.from?.name ?: "").lowercase().contains(w)
        })
    }
    val pictures = shown.filter { it.isPicture() }

    fun view(r: AttachRow) {
        if (r.isPicture()) { viewing = pictures.indexOf(r); return }
        if (r.isPdf() && r.item.size <= Attachments.MAX_PDF) { viewingPdf = r; return }
        scope.launch {
            runCatching { Attachments.openWith(ctx, r.account, r.attachment) }
                .onSuccess { if (!it) nav.toast(tr("No app on this phone opens this kind of file. Save it instead.")) }
                .onFailure { nav.toast(translateMessage(it.message ?: "error")) }
        }
    }
    fun save(r: AttachRow) { saving = r; saver.launch(Attachments.safeName(r.item.name)) }

    viewing?.let { start ->
        PictureViewer(pictures, start, onSave = { save(it as AttachRow) }, onClose = { viewing = null })
    }
    viewingPdf?.let { r -> PdfViewer(r.account, r.attachment) { viewingPdf = null } }
    toFiles?.let { r -> SaveToFilesDialog(r.account, r.attachment) { m -> toFiles = null; if (m != null) nav.toast(m) } }

    val cols = (LocalConfiguration.current.screenWidthDp / 130).coerceIn(2, 6)
    ViewScaffold(tr("Attachments"), nav) {
        item {
            Field(
                query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 8.dp), singleLine = true,
                placeholder = { Text(tr("Search files, senders, subjects")) }, leadingIcon = { TernIcon("search", null, size = 16.dp, tint = LocalTokens.current.faint) },
            )
            if (owned.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 2.dp)) {
                Chip(tr("All accounts"), account == null) { account = null }
                for (a in owned) Chip(a.displayName.ifBlank { a.username }, account == a.key) { account = a.key }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 4.dp)) {
                for ((k, label) in KINDS) Chip(tr(label), kind == k) { kind = k }
            }
            if (offline) Muted(tr("Offline: showing saved attachments."), Modifier.padding(4.dp))
        }
        if (shown.isEmpty()) {
            item {
                if (busy) Loading(tr("Looking for attachments…"))
                else Calm("paperclip", if (query.isNotBlank() || kind != null || account != null) tr("No attachments match.") else tr("No attachments yet."))
            }
            return@ViewScaffold
        }
        for (chunk in shown.chunked(cols)) item(key = chunk.first().key) {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (r in chunk) AttachCard(
                    r, Modifier.weight(1f), files = r.account in filesFor,
                    onView = { view(r) }, onSave = { save(r) }, onFiles = { toFiles = r },
                    onConversation = { nav.openMail(r.account, r.item.emailId, r.item.threadId) },
                )
                repeat(cols - chunk.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (AttachCache.rows.isNotEmpty() && owned.any { it.key !in AttachCache.complete }) item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (busy) Loading() else Ghost(tr("Look again"), "refresh") { scope.launch { more(false) } }
            }
        }
    }
}

/** One attachment: thumbnail (images ≤ 512 KB) or its type, name, size · date, sender; "…" for the actions. */
@Composable
private fun AttachCard(r: AttachRow, modifier: Modifier, files: Boolean, onView: () -> Unit, onSave: () -> Unit, onFiles: () -> Unit, onConversation: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    val viewable = r.isPicture() || r.isPdf()
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(r.key) {
        if (r.item.kind != AttachmentKind.IMAGE || r.item.size > MAX_THUMB || r.key in AttachCache.thumbs) return@LaunchedEffect
        AttachCache.thumbs[r.key] = null
        val bytes = runCatching { TernApp.instance.accounts.engine(r.account)?.blob(r.item.blobId, Attachments.safeName(r.item.name), r.item.mediaType) }.getOrNull()
        if (bytes != null) AttachCache.thumbs[r.key] = withContext(Dispatchers.Default) { decodePicture(bytes, 320)?.asImageBitmap() }
    }
    val thumb = AttachCache.thumbs[r.key]
    Column(modifier.clip(shape).background(tk.surface.copy(alpha = tk.surface.alpha * 0.7f)).border(1.dp, tk.border, shape)
        .clickable { if (viewable) onView() else onConversation() }) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.3f).background(tk.surface2), contentAlignment = Alignment.Center) {
            if (thumb != null) Image(thumb, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TernIcon("file", null, size = 30.dp, tint = tk.muted)
                Text(r.label(), color = tk.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
            Box(Modifier.align(Alignment.TopEnd)) {
                Box(Modifier.padding(2.dp).size(32.dp).clip(RoundedCornerShape(50)).background(tk.surface.copy(alpha = 0.85f)).clickable { menu = true }, contentAlignment = Alignment.Center) {
                    TernIcon("more", tr("More"), size = 16.dp, tint = tk.fg)
                }
                DropdownMenu(menu, { menu = false }) {
                    if (viewable) DropdownMenuItem(text = { Text(tr("View attachment")) }, leadingIcon = { TernIcon("eye", null) }, onClick = { menu = false; onView() })
                    DropdownMenuItem(text = { Text(tr("Save…")) }, leadingIcon = { TernIcon("download", null) }, onClick = { menu = false; onSave() })
                    if (files) DropdownMenuItem(text = { Text(tr("Save to Files")) }, leadingIcon = { TernIcon("folder", null) }, onClick = { menu = false; onFiles() })
                    DropdownMenuItem(text = { Text(tr("Open conversation")) }, leadingIcon = { TernIcon("mail", null) }, onClick = { menu = false; onConversation() })
                }
            }
        }
        Column(Modifier.padding(horizontal = 0.5.rem, vertical = 0.4.rem)) {
            Text(r.item.name ?: tr("attachment"), fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Muted(sizeText(r.item.size) + " · " + shortDate(r.item.receivedAt), maxLines = 1)
            Muted(r.item.from?.display ?: tr("Unknown sender"), maxLines = 1)
        }
    }
}


private data class Sender(val account: String, val inbox: String, val stat: SenderStat) {
    val key get() = "$account|${stat.email}"
}
/** [from] = the folder it's shown in (not Trash when it's elsewhere too); [inTrash] = only in Trash. */
private data class Big(val account: String, val email: BigEmail, val inTrash: Boolean, val from: String?) {
    val key get() = account + "|" + email.id
}

/** Clean up's Unsubscribe: the sender's newest message's List-Unsubscribe (true = only a page opened). */
private suspend fun unsubscribeSender(ctx: android.content.Context, s: Sender): Boolean {
    val client = TernApp.instance.accounts.engine(s.account)?.client ?: throw JmapException.Network("the account isn't connected")
    val e = client.emailsFull(listOf(s.stat.newestId)).firstOrNull() ?: throw JmapException.Rejected("notFound", "the message is gone")
    val method = unsubscribeInfo(e.listHeaders)?.let(::unsubscribeMethod)
        ?: throw JmapException.Rejected("refused", "this message has no unsubscribe link")
    return Unsubscribing.run(ctx, s.account, e, method)
}

/** Mail › Clean up: who fills the inbox, and the biggest messages. */
@Composable
fun CleanUpScreen(nav: Nav) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf("senders") }
    var senders by remember { mutableStateOf<List<Sender>?>(null) }
    var big by remember { mutableStateOf<List<Big>?>(null) }
    var partial by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf(emptySet<String>()) }
    var several by remember { mutableStateOf(false) }
    /** Per sender: "archive" / "delete" / "unsubscribe" while it runs. */
    var busy by remember { mutableStateOf(emptyMap<String, String>()) }
    var confirming by remember { mutableStateOf<String?>(null) }
    var unsubscribed by remember { mutableStateOf(emptySet<String>()) }
    var rule by remember { mutableStateOf<Pair<Sender, String>?>(null) }
    /** Biggest messages: the ticked rows (BiggestMail.svelte `picked`). */
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var confirmingRemove by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val app = TernApp.instance

    suspend fun countSenders() {
        senders = null
        var failed = false
        val out = ArrayList<Sender>()
        val own = Db.ownAccounts()
        several = own.size > 1
        for (a in own) {
            val inbox = app.db.mail().mailboxByRole(a, "inbox")?.id ?: continue
            runCatching { app.accounts.withEngine(a) { it.client.inboxSenders(inbox, 3000) } }
                .onSuccess { l -> out += l.map { Sender(a, inbox, it) } }.onFailure { failed = true }
        }
        partial = failed
        senders = out.sortedByDescending { it.stat.count }.take(100)
    }
    suspend fun findBig() {
        big = null
        picked = emptySet()
        confirmingRemove = false
        val out = ArrayList<Big>()
        val own = Db.ownAccounts()
        several = own.size > 1
        for (a in own) {
            val trash = app.db.mail().mailboxByRole(a, "trash")?.id
            runCatching { app.accounts.withEngine(a) { it.client.largestEmails(150) } }
                .onSuccess { l ->
                    out += l.map { e ->
                        val from = e.mailboxIds.firstOrNull { it != trash } ?: e.mailboxIds.firstOrNull()
                        Big(a, e, trash != null && from == trash, from)
                    }
                }.onFailure { partial = true }
        }
        big = out.sortedByDescending { it.email.size }
    }
    LaunchedEffect(tab) { if (tab == "senders" && senders == null) countSenders() else if (tab == "size" && big == null) findBig() }

    fun clear(s: Sender, role: String) {
        busy = busy + (s.key to role)
        scope.launch {
            try {
                val ids = app.accounts.withEngine(s.account) { it.client.emailsFrom(s.stat.email, s.inbox, false) }
                val q = app.accounts.engine(s.account)?.queue ?: return@launch
                for (chunk in ids.chunked(250)) q.enqueue(s.account, EmailOp.Move(chunk, s.inbox, Target(role = role)))
                app.accounts.wake(s.account)
                gone = gone + s.key
                nav.toast(if (role == "archive") tn("{n} message archived.", "{n} messages archived.", ids.size) else tn("{n} message moved to Trash.", "{n} messages moved to Trash.", ids.size))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                nav.toast(translateMessage(e.message ?: "error"))
            } finally {
                busy = busy - s.key
            }
        }
    }
    fun leave(s: Sender) {
        confirming = null
        busy = busy + (s.key to "unsubscribe")
        app.scope.launch {
            runCatching { unsubscribeSender(ctx, s) }
                .onSuccess { page ->
                    unsubscribed = unsubscribed + s.key
                    nav.toast(if (page) tr("The unsubscribe page opened in your browser.") else tr("Unsubscribed."))
                }
                .onFailure { nav.toast(translateMessage(it.message ?: "error")) }
            busy = busy - s.key
        }
    }

    /** Biggest messages: the ticked ones to Trash (queued), or for good when they're already there. */
    fun removePicked() {
        confirmingRemove = false
        val chosen = big.orEmpty().filter { it.key in picked && it.key !in gone }
        if (chosen.isEmpty()) return
        removing = true
        scope.launch {
            try {
                for ((account, rows) in chosen.groupBy { it.account }) {
                    val q = app.accounts.engine(account)?.queue ?: throw JmapException.Network("the account isn't connected")
                    for (chunk in rows.filter { it.inTrash }.map { it.email.id }.chunked(250)) q.enqueue(account, EmailOp.Destroy(chunk))
                    for ((from, moved) in rows.filterNot { it.inTrash }.groupBy { it.from }) {
                        for (chunk in moved.map { it.email.id }.chunked(250)) q.enqueue(account, EmailOp.Move(chunk, from, Target(role = "trash")))
                    }
                    app.accounts.wake(account)
                    gone = gone + rows.map { it.key }
                }
                val n = chosen.size
                picked = emptySet()
                nav.toast(
                    if (chosen.all { it.inTrash }) tn("{n} message deleted for good.", "{n} messages deleted for good.", n)
                    else tn("{n} message moved to Trash. Empty Trash to free the space.", "{n} messages moved to Trash. Empty Trash to free the space.", n),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                nav.toast(translateMessage(e.message ?: "error"))
            } finally {
                removing = false
            }
        }
    }

    rule?.let { (s, kind) ->
        CompositionLocalProvider(LocalNav provides nav) {
            SenderRuleDialog(s.account, s.stat.email, kind, s.inbox, onClose = { rule = null })
        }
    }

    ViewScaffold(tr("Clean up"), nav) {
        item {
            Row(Modifier.padding(bottom = 6.dp)) {
                Chip(tr("Who sends the most"), tab == "senders") { tab = "senders" }
                Chip(tr("Biggest messages"), tab == "size") { tab = "size" }
            }
            if (partial) Muted(tr("Some accounts are offline and weren't counted."), Modifier.padding(4.dp))
        }
        if (tab == "senders") {
            val list = senders
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Muted(
                        if (list == null) tr("Counting who sends the most mail to your inbox…")
                        else tr("Who sends the most mail to your inbox (the newest {n} messages).", "n" to 3000),
                        Modifier.weight(1f).padding(4.dp),
                    )
                    IconAction("refresh", tr("Count again")) { scope.launch { countSenders() } }
                }
            }
            if (list == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
            if (list.isEmpty()) { item { Calm("inbox", tr("Your inbox is empty.")) }; return@ViewScaffold }
            item {
                Pane {
                    for (s in list.filter { it.key !in gone }) {
                        val b = busy[s.key]
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Avatar(s.stat.name, s.stat.email, 34)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(s.stat.name ?: s.stat.email, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (several) { AccountDot(s.account); Spacer(Modifier.width(4.dp)) }
                                        Muted((if (s.stat.name != null) s.stat.email + " · " else "") + tr("latest {date}", "date" to shortDate(s.stat.newestAt)), maxLines = 1)
                                    }
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(s.stat.count.toString(), fontWeight = FontWeight.Bold, color = tk.accent)
                                    if (s.stat.unread > 0) Text(tn("{n} unread", "{n} unread", s.stat.unread), color = tk.muted, fontSize = 11.sp)
                                }
                            }
                            if (confirming == s.key) {
                                Row(Modifier.padding(start = 44.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(tr("Unsubscribe?"), fontWeight = FontWeight.SemiBold)
                                    SmallButton(tr("Unsubscribe"), "danger") { leave(s) }
                                    SmallButton(tr("Cancel"), "secondary") { confirming = null }
                                }
                            } else FlowRow(Modifier.padding(start = 38.dp), verticalArrangement = Arrangement.Center) {
                                if (s.stat.list && s.key !in unsubscribed) {
                                    Ghost(if (b == "unsubscribe") tr("Unsubscribing…") else tr("Unsubscribe")) { if (b == null) confirming = s.key }
                                }
                                Ghost(if (b == "archive") tr("Archiving…") else tr("Archive all"), "archive") { if (b == null) clear(s, "archive") }
                                IconAction("trash", tr("Delete all"), tint = tk.danger) { if (b == null) clear(s, "trash") }
                                Box {
                                    var menu by remember { mutableStateOf(false) }
                                    IconAction("filter", tr("Make a rule")) { if (b == null) menu = true }
                                    DropdownMenu(menu, { menu = false }) {
                                        DropdownMenuItem(text = { Text(tr("Rule: always move to…")) }, leadingIcon = { TernIcon("move", null) }, onClick = { menu = false; rule = s to "move" })
                                        DropdownMenuItem(text = { Text(tr("Rule: always mark as read")) }, leadingIcon = { TernIcon("check", null) }, onClick = { menu = false; rule = s to "markRead" })
                                        DropdownMenuItem(text = { Text(tr("Rule: always delete"), color = tk.danger) }, leadingIcon = { TernIcon("trash", null, tint = tk.danger) }, onClick = { menu = false; rule = s to "delete" })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val list = big
            item { Muted(tr("What takes the most room on your server, biggest first.") + " " + tr("Messages moved to Trash still count until Trash is emptied."), Modifier.padding(4.dp)) }
            if (list == null) { item { Loading(tr("Looking for your biggest messages…")) }; return@ViewScaffold }
            if (list.isEmpty()) { item { Calm("archive", tr("No mail found.")) }; return@ViewScaffold }
            val rows = list.filter { it.key !in gone }
            val chosen = rows.filter { it.key in picked }
            val forever = chosen.count { it.inTrash }
            // The select bar (BiggestMail.svelte `.select-bar`).
            item {
                Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val all = rows.isNotEmpty() && chosen.size == rows.size
                        TickBox(all, tr("Select all")) { on -> picked = if (on) rows.map { it.key }.toSet() else emptySet(); confirmingRemove = false }
                        Text(tr("Select all"), Modifier.clickable { picked = if (all) emptySet() else rows.map { it.key }.toSet(); confirmingRemove = false })
                        Spacer(Modifier.weight(1f))
                        if (chosen.isNotEmpty() && !confirmingRemove) {
                            if (removing) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = tk.accent)
                            else SmallButton(if (forever > 0) tr("Delete") else tr("Move to Trash"), "danger", icon = "trash") {
                                if (forever > 0) confirmingRemove = true else removePicked()
                            }
                        }
                    }
                    if (chosen.isNotEmpty()) Text(
                        tn("{n} message selected · {size}", "{n} messages selected · {size}", chosen.size, "size" to sizeText(chosen.sumOf { it.email.size })),
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 6.dp, top = 2.dp),
                    )
                    if (confirmingRemove && chosen.isNotEmpty()) FlowRow(
                        Modifier.padding(start = 6.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(tn("Delete {n} message for good? This can't be undone.", "Delete {n} messages for good? This can't be undone.", forever), color = tk.muted,
                            modifier = Modifier.align(Alignment.CenterVertically))
                        SmallButton(tr("Delete for good"), "danger") { removePicked() }
                        SmallButton(tr("Cancel"), "secondary") { confirmingRemove = false }
                    }
                }
            }
            item {
                Pane {
                    for (b in rows) Row(
                        Modifier.fillMaxWidth().background(if (b.key in picked) tk.accentSoft.copy(alpha = 0.5f) else androidx.compose.ui.graphics.Color.Transparent)
                            .clickable { nav.openMail(b.account, b.email.id, b.email.threadId) }.padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TickBox(b.key in picked, tr("Select {subject}", "subject" to b.email.subject.ifBlank { tr("(no subject)") })) { on ->
                            picked = if (on) picked + b.key else picked - b.key
                            confirmingRemove = false
                        }
                        Spacer(Modifier.width(4.dp))
                        Column(Modifier.weight(1f)) {
                            Text(b.email.subject.ifBlank { tr("(no subject)") }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (several) { AccountDot(b.account); Spacer(Modifier.width(4.dp)) }
                                Muted((b.email.fromName ?: b.email.fromEmail) + " · " + shortDate(b.email.receivedAt) + if (b.inTrash) " · " + tr("Trash") else "", maxLines = 1)
                            }
                            b.email.attachments.firstOrNull()?.let { a -> Muted((a.name ?: tr("attachment")) + " · " + sizeText(a.size), maxLines = 1) }
                        }
                        Text(sizeText(b.email.size), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/** The account's colour as a small dot (CleanupView's `.dot` with several accounts). */
@Composable
private fun AccountDot(account: String) {
    var color by remember(account) { mutableStateOf<String?>(null) }
    LaunchedEffect(account) { color = TernApp.instance.db.accounts().get(account)?.color }
    Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(color?.let(::parseColor) ?: LocalTokens.current.accent))
}
