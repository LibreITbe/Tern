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
import kotlinx.coroutines.launch

internal fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(I18n.locale, bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(I18n.locale, bytes / 1e6)
    bytes >= 1_000 -> "%.0f KB".format(I18n.locale, bytes / 1e3)
    else -> "$bytes B"
}

private data class AttachRow(val account: String, val item: AttachmentItem)

/** Attachments pages per account, kept while Tern runs (the server is asked again on open). */
private object AttachCache {
    val rows = mutableStateListOf<AttachRow>()
    val position = HashMap<String, Int>()
    val complete = HashSet<String>()
}

private val KINDS = listOf(null to "All", AttachmentKind.IMAGE to "Images", AttachmentKind.PDF to "PDFs", AttachmentKind.DOCUMENT to "Documents",
    AttachmentKind.SPREADSHEET to "Spreadsheets", AttachmentKind.ARCHIVE to "Archives", AttachmentKind.OTHER to "Other")

/** Mail › Attachments: every attachment, newest first (asked from the server, 100 per page). */
@Composable
fun AttachmentsScreen(nav: Nav) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf<AttachmentKind?>(null) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var offline by remember { mutableStateOf(false) }
    var owned by remember { mutableStateOf(emptyList<String>()) }

    suspend fun more(reset: Boolean) {
        busy = true
        val app = TernApp.instance
        var failed = false
        owned = Db.ownAccounts()
        for (a in owned) {
            if (reset) { AttachCache.position[a] = 0; AttachCache.complete.remove(a) }
            if (a in AttachCache.complete) continue
            val roles = Db.roles()[a].orEmpty()
            val pos = AttachCache.position[a] ?: 0
            val page = runCatching {
                app.accounts.withEngine(a) { it.client.attachmentPage(listOfNotNull(roles["trash"], roles["junk"]), pos, 100) }
            }.getOrNull()
            if (page == null) { failed = true; continue }
            if (reset) AttachCache.rows.removeAll { it.account == a }
            val known = AttachCache.rows.map { it.account + it.item.emailId + it.item.partId }.toSet()
            AttachCache.rows += page.items.map { AttachRow(a, it) }.filter { it.account + it.item.emailId + it.item.partId !in known }
            AttachCache.position[a] = pos + page.emails.size
            if (page.emails.size < 100) AttachCache.complete += a
        }
        offline = failed
        busy = false
    }
    LaunchedEffect(Unit) { more(true) }

    val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val shown = AttachCache.rows.sortedByDescending { it.item.receivedAt }.filter { r ->
        (kind == null || r.item.kind == kind) && words.all { w ->
            (r.item.name ?: "").lowercase().contains(w) || r.item.subject.lowercase().contains(w) ||
                (r.item.from?.email ?: "").lowercase().contains(w) || (r.item.from?.name ?: "").lowercase().contains(w)
        }
    }

    ViewScaffold(tr("Attachments"), nav) {
        item {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 8.dp), singleLine = true,
                placeholder = { Text(tr("Search files, senders, subjects")) }, leadingIcon = { TernIcon("search", null, size = 18.dp) },
                shape = RoundedCornerShape(tk.radius),
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 4.dp)) {
                for ((k, label) in KINDS) Chip(tr(label), kind == k) { kind = k }
            }
            if (offline) Muted(tr("Offline: showing saved attachments."), Modifier.padding(4.dp))
        }
        if (shown.isEmpty()) {
            item { if (busy) Loading(tr("Looking for attachments…")) else Calm("paperclip", if (AttachCache.rows.isEmpty()) tr("No attachments yet.") else tr("No attachments match.")) }
            return@ViewScaffold
        }
        item {
            Pane {
                for (r in shown) Row(
                    Modifier.fillMaxWidth().clickable { nav.openMail(r.account, r.item.emailId, r.item.threadId) }.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val ext = r.item.name?.substringAfterLast('.', "")?.take(4)?.uppercase().orEmpty().ifEmpty { r.item.kind.key.take(3).uppercase() }
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(tk.accentSoft), contentAlignment = Alignment.Center) {
                        Text(ext, color = tk.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.item.name ?: tr("attachment"), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Muted((r.item.from?.display ?: tr("Unknown sender")) + " · " + shortDate(r.item.receivedAt) + " · " + sizeText(r.item.size), maxLines = 1)
                        Muted(r.item.subject.ifBlank { tr("(no subject)") }, maxLines = 1)
                    }
                }
            }
        }
        if (AttachCache.rows.isNotEmpty() && owned.any { it !in AttachCache.complete }) item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (busy) Loading() else Ghost(tr("Look again"), "refresh") { scope.launch { more(false) } }
            }
        }
    }
}


private data class Sender(val account: String, val inbox: String, val stat: SenderStat)
private data class Big(val account: String, val email: BigEmail, val inTrash: Boolean)

/** Mail › Clean up: who fills the inbox, and the biggest messages. */
@Composable
fun CleanUpScreen(nav: Nav) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf("senders") }
    var senders by remember { mutableStateOf<List<Sender>?>(null) }
    var big by remember { mutableStateOf<List<Big>?>(null) }
    var partial by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf(emptySet<String>()) }
    val app = TernApp.instance

    suspend fun countSenders() {
        senders = null
        var failed = false
        val out = ArrayList<Sender>()
        for (a in Db.ownAccounts()) {
            val inbox = app.db.mail().mailboxByRole(a, "inbox")?.id ?: continue
            runCatching { app.accounts.withEngine(a) { it.client.inboxSenders(inbox, 3000) } }
                .onSuccess { l -> out += l.map { Sender(a, inbox, it) } }.onFailure { failed = true }
        }
        partial = failed
        senders = out.sortedByDescending { it.stat.count }.take(100)
    }
    suspend fun findBig() {
        big = null
        val out = ArrayList<Big>()
        for (a in Db.ownAccounts()) {
            val trash = app.db.mail().mailboxByRole(a, "trash")?.id
            runCatching { app.accounts.withEngine(a) { it.client.largestEmails(150) } }
                .onSuccess { l -> out += l.map { Big(a, it, trash != null && trash in it.mailboxIds) } }.onFailure { partial = true }
        }
        big = out.sortedByDescending { it.email.size }
    }
    LaunchedEffect(tab) { if (tab == "senders" && senders == null) countSenders() else if (tab == "size" && big == null) findBig() }

    suspend fun clear(s: Sender, role: String) {
        val ids = app.accounts.withEngine(s.account) { it.client.emailsFrom(s.stat.email, s.inbox, false) }
        val q = app.accounts.engine(s.account)?.queue ?: return
        for (chunk in ids.chunked(250)) q.enqueue(s.account, EmailOp.Move(chunk, s.inbox, Target(role = role)))
        app.accounts.wake(s.account)
        gone = gone + (s.account + s.stat.email)
        nav.toast(if (role == "archive") tn("{n} message archived.", "{n} messages archived.", ids.size) else tn("{n} message moved to Trash.", "{n} messages moved to Trash.", ids.size))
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
                    Muted(tr("Who sends the most mail to your inbox (the newest {n} messages).", "n" to 3000), Modifier.weight(1f).padding(4.dp))
                    Ghost(tr("Count again"), "refresh") { scope.launch { countSenders() } }
                }
            }
            if (list == null) { item { Loading(tr("Counting who sends the most mail to your inbox…")) }; return@ViewScaffold }
            if (list.isEmpty()) { item { Calm("inbox", tr("Your inbox is empty.")) }; return@ViewScaffold }
            item {
                Pane {
                    for (s in list.filter { it.account + it.stat.email !in gone }) Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(s.stat.name, s.stat.email, 32)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(s.stat.name ?: s.stat.email, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Muted(s.stat.email + " · " + tr("latest {date}", "date" to shortDate(s.stat.newestAt)), maxLines = 1)
                            }
                            Text(s.stat.count.toString(), fontWeight = FontWeight.Bold, color = tk.accent)
                        }
                        Row(Modifier.padding(start = 34.dp)) {
                            Ghost(tr("Archive all"), "archive") { scope.launch { runCatching { clear(s, "archive") }.onFailure { nav.toast(translateMessage(it.message ?: "")) } } }
                            Ghost(tr("Delete all"), "trash", color = tk.danger) { scope.launch { runCatching { clear(s, "trash") }.onFailure { nav.toast(translateMessage(it.message ?: "")) } } }
                        }
                    }
                }
            }
        } else {
            val list = big
            item { Muted(tr("What takes the most room on your server, biggest first.") + " " + tr("Messages moved to Trash still count until Trash is emptied."), Modifier.padding(4.dp)) }
            if (list == null) { item { Loading(tr("Looking for your biggest messages…")) }; return@ViewScaffold }
            if (list.isEmpty()) { item { Calm("archive", tr("No mail found.")) }; return@ViewScaffold }
            item {
                Pane {
                    for (b in list.filter { it.account + it.email.id !in gone }) Row(
                        Modifier.fillMaxWidth().clickable { nav.openMail(b.account, b.email.id, b.email.threadId) }.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(b.email.subject.ifBlank { tr("(no subject)") }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Muted((b.email.fromName ?: b.email.fromEmail) + " · " + shortDate(b.email.receivedAt), maxLines = 1)
                            b.email.attachments.firstOrNull()?.let { a -> Muted((a.name ?: tr("attachment")) + " · " + sizeText(a.size), maxLines = 1) }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(sizeText(b.email.size), fontWeight = FontWeight.Bold)
                            Ghost(if (b.inTrash) tr("Delete for good") else tr("Move to Trash"), color = tk.danger) {
                                scope.launch {
                                    val q = app.accounts.engine(b.account)?.queue ?: return@launch
                                    val op = if (b.inTrash) EmailOp.Destroy(listOf(b.email.id))
                                    else EmailOp.Move(listOf(b.email.id), b.email.mailboxIds.firstOrNull(), Target(role = "trash"))
                                    q.enqueue(b.account, op)
                                    app.accounts.wake(b.account)
                                    gone = gone + (b.account + b.email.id)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
