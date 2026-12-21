package dev.tern.beta.ui

import dev.tern.beta.ui.hintScroll
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.SettingRow
import dev.tern.core.model.Attachment
import dev.tern.core.model.FullEmail
import dev.tern.core.render.InlineImage
import dev.tern.core.render.referencedRemoteImages
import dev.tern.core.render.riskyAttachment
import dev.tern.core.render.toChunk
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The conversation reader, laid out like the desktop app's phone reader. */
@Composable
fun ReaderScreen(
    row: Row, mailbox: String?, onBack: () -> Unit, onReply: (FullEmail, String) -> Unit,
    bottomBar: @Composable () -> Unit = {},
    /** The conversation before (older = true) or after this one in the list it came from. */
    neighbour: (older: Boolean) -> Row? = { null },
    onSwipe: (Row) -> Unit = {},
    nav: Nav? = null,
    /** Opens the composer on a local draft (account, draft id): "Continue writing". */
    onOpenDraft: (String, String) -> Unit = { _, _ -> },
) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var emails by remember(row.key) { mutableStateOf<List<FullEmail>?>(null) }
    var error by remember(row.key) { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val boxes by app.db.mail().mailboxes(row.account).collectAsState(emptyList())
    val role = boxes.firstOrNull { it.id == mailbox }?.role
    // Shared folders: no Archive / Snooze, Delete is permanent (confirmed).
    val shared by produceState(false, row.account) { value = app.db.accounts().get(row.account)?.sharedFrom != null }
    // The conversation (Reader.svelte): drafts are left out outside Drafts ("Continue writing").
    val draftsBox = boxes.firstOrNull { it.role == "drafts" }?.id
    val inDrafts = role == "drafts"
    val shown = remember(emails, draftsBox, inDrafts) { emails?.filter { inDrafts || !it.isDraftIn(draftsBox) } }
    val unsent = remember(emails, draftsBox, inDrafts) { if (inDrafts) emptyList() else emails?.filter { it.isDraftIn(draftsBox) }.orEmpty() }
    /** Opened / folded by the user; otherwise the newest and unread messages are open. */
    val openState = remember(row.key) { mutableStateMapOf<String, Boolean>() }
    val openIds = shown.orEmpty().filter { e -> openState[e.id] ?: (e == shown?.firstOrNull() || !e.seen) }.map { it.id }.toSet()
    /** The message replies and the "…" menu act on (the last one opened). */
    var focusId by remember(row.key) { mutableStateOf<String?>(null) }
    val focused = shown?.firstOrNull { it.id == focusId } ?: shown?.firstOrNull()
    var person by remember { mutableStateOf<dev.tern.core.model.Address?>(null) }
    var source by remember { mutableStateOf<FullEmail?>(null) }
    var noteEditing by remember { mutableStateOf(false) }
    /** The thread map: inline card above the conversation, or the window-wide dialog ("Bigger"). */
    var mapOn by remember { mutableStateOf(false) }
    var mapBig by remember { mutableStateOf(false) }
    /** Labels of the conversation (chips under the subject), kept up to date by the label dialog. */
    var labels by remember(row.key) { mutableStateOf<Set<String>>(emptySet()) }
    /** Marked read here (on opening or with the toolbar button): the toolbar then offers "Mark unread". */
    var readHere by remember(row.key) { mutableStateOf(false) }
    var rule by remember { mutableStateOf<Pair<String, String>?>(null) }
    val own = rememberOwnAddresses()
    val scroll = rememberScrollState()
    val itemTops = remember(row.key) { HashMap<String, Int>() }
    fun jump(id: String) {
        openState[id] = true
        focusId = id
        itemTops[id]?.let { y -> scope.launch { scroll.animateScrollTo(y) } }
    }
    // Notes, spam reports: own accounts only (not shared folders).
    var ownAccount by remember(row.account) { mutableStateOf(false) }
    LaunchedEffect(row.account) { ownAccount = app.db.accounts().get(row.account)?.sharedFrom == null }
    val muted = emails?.any { it.has(dev.tern.core.mail.MUTED) } == true
    val replyLater = emails?.any { it.has(dev.tern.core.mail.REPLY_LATER) } == true
    var emlMessage by remember { mutableStateOf<String?>(null) }
    var emlFor by remember { mutableStateOf<FullEmail?>(null) }
    val saveEml = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("message/rfc822")) { uri ->
        val e = emlFor ?: return@rememberLauncherForActivityResult
        val blob = e.blobId ?: return@rememberLauncherForActivityResult
        if (uri != null) scope.launch {
            emlMessage = runCatching {
                Attachments.saveTo(ctx, row.account, Attachment(blob, emlName(e), "message/rfc822", e.size), uri); tr("Saved.")
            }.getOrElse { translateMessage(it.message ?: "error") }
        }
    }

    LaunchedEffect(row.key) {
        try {
            // Reading never waits for a running sync (the cache and the server can be read meanwhile).
            val engine = app.accounts.engine(row.account) ?: throw dev.tern.core.jmap.JmapException.Network("the account isn't connected")
            val list = engine.loadThread(row.summary.threadId)
            // "Separate messages": only the email that was opened (Reader shows one, actions carry emailIds).
            val one = if (!Prefs.current.threaded) list.filter { it.id == row.summary.id }.ifEmpty { list } else list
            emails = one.sortedByDescending { it.receivedAt }
            labels = conversationLabels(one) + shownLabels(row.summary.labels)
            // The conversations a swipe goes to are read ahead, so they open complete.
            for (older in listOf(true, false)) neighbour(older)?.let { n ->
                app.accounts.engine(n.account)?.let { e -> runCatching { e.loadThread(n.summary.threadId) } }
            }
            if (list.any { !it.seen }) {
                MailData.markReadOnOpen(row, mailbox)
                if (Prefs.current.markRead != dev.tern.core.settings.MarkRead.MANUALLY) readHere = true
            }
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        }
    }

    fun act(action: String, leave: Boolean = action in setOf("archive", "trash", "spam", "notspam", "destroy", "unread", "move")) {
        dev.tern.beta.TernApp.instance.scope.launch { MailData.act(row, action, mailbox) }
        if (leave) onBack()
    }
    val flagged = emails?.any { it.flagged } ?: row.summary.flagged
    val anyUnread = !readHere && (emails?.any { !it.seen } ?: !row.summary.seen)
    val inboxId = boxes.firstOrNull { it.role == "inbox" }?.id

    Canvas(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            // Toolbar: back, snooze, archive, delete, move | unread, flag, label, more.
            Row(Modifier.fillMaxWidth().background(tk.paneBg).padding(horizontal = 0.5.rem, vertical = 0.4.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.15.rem)) {
                ToolButton(onBack) { TernIcon("left", tr("Back")) }
                // Scheduled: moving or deleting wouldn't stop the send ("Cancel sending" does).
                val scheduled = role == "scheduled"
                if (!shared && !scheduled && !inDrafts) ToolButton({ dialog = "snooze" }) { TernIcon("snooze", tr("Snooze")) }
                if (role == "snoozed" && inboxId != null) ToolButton({
                    dev.tern.beta.TernApp.instance.scope.launch { MailData.act(row, "move", mailbox, target = inboxId) }
                    onBack()
                }) { TernIcon("inbox", tr("Back to Inbox")) }
                if (role != "archive" && !shared && !scheduled) ToolButton({ act("archive") }) { TernIcon("archive", tr("Archive")) }
                if (!scheduled) ToolButton({ if (role == "trash" || shared) dialog = "destroy" else act("trash") }) { TernIcon("trash", tr("Delete")) }
                if (!scheduled) ToolButton({ dialog = "move" }) { TernIcon("move", tr("Move")) }
                Box(Modifier.padding(horizontal = 0.3.rem).width(1.dp).height(1.4.rem).background(tk.border))
                if (anyUnread) ToolButton({ act("read", leave = false); readHere = true }) { TernIcon("check", tr("Mark read")) }
                else ToolButton({ readHere = false; act("unread") }) { TernIcon("mail", tr("Mark unread")) }
                ToolButton({ act(if (flagged) "unflag" else "flag", leave = false) }) {
                    TernIcon("star", tr("Flag"), filled = flagged, size = 18.dp, tint = if (flagged) Color(0xFFF59E0B) else tk.muted)
                }
                if (!inDrafts && !scheduled) ToolButton({ dialog = "label" }) { TernIcon("tag", tr("Labels")) }
                Spacer(Modifier.weight(1f))
                Box {
                    ToolButton({ menu = true }) { TernIcon("more", tr("More")) }
                    // Reader.svelte moreItems on the phone.
                    DropdownMenu(menu, { menu = false }) {
                        val plain = !inDrafts && role != "scheduled"
                        if (plain) {
                            if (replyLater) DropdownMenuItem(text = { Text(tr("Remove from Reply later")) }, leadingIcon = { TernIcon("clock", null) }, onClick = {
                                menu = false; dev.tern.beta.TernApp.instance.scope.launch { MailData.act(row, "unlabel", null, target = dev.tern.core.mail.REPLY_LATER) }
                            })
                            else DropdownMenuItem(text = { Text(tr("Reply later")) }, leadingIcon = { TernIcon("clock", null) }, onClick = { menu = false; act("later", leave = false) })
                        }
                        if (ownAccount && emails?.isNotEmpty() == true) DropdownMenuItem(text = { Text(tr("Note")) }, leadingIcon = { TernIcon("note", null) }, onClick = { menu = false; noteEditing = true })
                        if ((shown?.size ?: 0) >= 3) DropdownMenuItem(text = { Text(tr("Thread map")) }, leadingIcon = { TernIcon("branches", null) }, onClick = { menu = false; mapOn = !mapOn })
                        if (focused?.blobId != null) {
                            DropdownMenuItem(text = { Text(tr("Save as .eml…")) }, leadingIcon = { TernIcon("download", null) }, onClick = { menu = false; emlFor = focused; saveEml.launch(emlName(focused)) })
                            DropdownMenuItem(text = { Text(tr("Show original")) }, leadingIcon = { TernIcon("file", null) }, onClick = { menu = false; source = focused })
                        }
                        if (ownAccount && plain && role != "sent") {
                            if (role == "junk") DropdownMenuItem(text = { Text(tr("Not spam")) }, leadingIcon = { TernIcon("inbox", null) }, onClick = { menu = false; act("notspam") })
                            else DropdownMenuItem(text = { Text(tr("Report spam")) }, leadingIcon = { TernIcon("spam", null) }, onClick = { menu = false; act("spam") })
                        }
                        if (plain && role !in setOf("sent", "trash", "junk")) {
                            if (muted) DropdownMenuItem(text = { Text(tr("Unmute conversation")) }, leadingIcon = { TernIcon("bell", null) }, onClick = { menu = false; act("unmute", leave = false) })
                            else DropdownMenuItem(text = { Text(tr("Mute conversation")) }, leadingIcon = { TernIcon("bell", null) }, onClick = { menu = false; act("mute", leave = true) })
                        }
                        // Rules for the sender (Reader.svelte ruleItems).
                        val ruleSender = if (!shared && !inDrafts && role != "scheduled") focused?.from?.firstOrNull()?.email else null
                        if (ruleSender != null) {
                            DropdownMenuItem(text = { Text(tr("Rule: always move to…")) }, leadingIcon = { TernIcon("filter", null) }, onClick = { menu = false; rule = "move" to ruleSender })
                            DropdownMenuItem(text = { Text(tr("Rule: always mark as read")) }, leadingIcon = { TernIcon("filter", null) }, onClick = { menu = false; rule = "markRead" to ruleSender })
                            DropdownMenuItem(text = { Text(tr("Rule: always delete")) }, leadingIcon = { TernIcon("filter", null) }, onClick = { menu = false; rule = "delete" to ruleSender })
                        }
                    }
                }
            }
            HorizontalDivider(color = tk.border)
            // Swipes are followed by MainActivity.dispatchTouchEvent (the mail's WebView keeps
            // the touches from Compose) and drawn by SwipeStage: the message follows the finger.
            SwipeStage(Modifier.weight(1f).fillMaxWidth(), neighbour, onSwipe) { stage ->
            Box(stage.background(tk.paneBg)) {
                val list = shown
                when {
                    error != null -> Text(translateMessage(error!!), color = tk.danger, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    // The subject at once (from the list row), the conversation when it's loaded.
                    list == null -> Column(Modifier.fillMaxSize()) {
                        Text(row.summary.subject.ifBlank { tr("(no subject)") }, fontSize = 1.4.remSp, fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.2).sp, lineHeight = 1.75.remSp, modifier = Modifier.padding(start = 1.rem, end = 1.rem, top = 0.9.rem))
                        // Not cached yet: after a moment (cached mail opens before it shows), say it's coming.
                        val slow by produceState(false, row.key) { kotlinx.coroutines.delay(350); value = true }
                        androidx.compose.animation.AnimatedVisibility(slow, enter = androidx.compose.animation.fadeIn()) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 1.rem, vertical = 0.9.rem), verticalArrangement = Arrangement.spacedBy(0.6.rem)) {
                                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp)),
                                    color = tk.accent, trackColor = tk.border)
                                Text(tr("Loading the message…"), color = tk.muted, fontSize = 0.9.remSp)
                                row.summary.preview.takeIf { it.isNotBlank() }?.let {
                                    Text(it, color = tk.faint, fontSize = 0.95.remSp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    // A plain scrolling column: a WebView inside a lazy list made the list re-anchor
                    // while the body grew, painting the body over the whole reader for a moment.
                    else -> CompositionLocalProvider(LocalBodyScroll provides scroll) { Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                        Text(row.summary.subject.ifBlank { tr("(no subject)") }, fontSize = 1.4.remSp, fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.2).sp, lineHeight = 1.75.remSp, modifier = Modifier.padding(start = 1.rem, end = 1.rem, top = 0.9.rem))
                        val space = remember(list, Prefs.current.spaces) { spaceFor(list.flatMap { e -> (e.from + e.to).map { it.email } }) }
                        TeamSection(row, mailbox, list)
                        if (ownAccount) NoteBox(row.account, row.summary.threadId) { noteEditing = true }
                        if (muted) MutedLine { act("unmute", leave = false) }
                        // Smart reply draft for the message the reply bar answers.
                        focused?.let { t ->
                            SmartReplyLine(t, own) { html ->
                                ReplyIntro.pending = t.id to html
                                app.scope.launch { Team.startReply(row, mailbox, "reply") }
                                onReply(t, "reply")
                            }
                        }
                        val chips = shownLabels(labels)
                        if (space != null || chips.isNotEmpty()) FlowRow(
                            Modifier.padding(start = 1.rem, end = 1.rem, top = 0.45.rem),
                            horizontalArrangement = Arrangement.spacedBy(0.35.rem), verticalArrangement = Arrangement.spacedBy(0.3.rem),
                        ) {
                            if (space != null) SpaceReaderChip(space, nav?.let { n -> { SpaceOpen.open(n, space.id) } })
                            for (k in chips) LabelChip(k)
                        }
                        val thread = remember(list) { list.filterNot(::isTeamNote) }
                        val oldestFirst = remember(thread) { thread.asReversed().toList() }
                        if (thread.size >= 6) ThreadDigestCard(row.account, row.summary.subject, oldestFirst, own, ::jump)
                        if (mapOn && list.size >= 3) ThreadMapCard(list.asReversed(), own, openIds, onOpen = { id -> jump(id) }, onExpand = { mapBig = true }, onClose = { mapOn = false })
                        for (d in unsent) key("draft-" + d.id) {
                            DraftNote {
                                scope.launch {
                                    runCatching { dev.tern.beta.compose.Drafts.fromServer(row.account, d.id) }
                                        .onSuccess { ed -> onOpenDraft(ed.account, ed.draft.id) }
                                        .onFailure { nav?.toast(translateMessage(it.message ?: "error")) }
                                }
                            }
                        }
                        Spacer(Modifier.height(0.3.rem))
                        // Newest first; replies hook into a line down to the message they answer.
                        val layout = remember(thread) { conversationLayout(oldestFirst) }
                        for (e in thread) key(e.id) {
                            val isOpen = e.id in openIds
                            ThreadItem(layout, e.id, isOpen, Modifier.onGloballyPositioned { itemTops[e.id] = it.positionInParent().y.toInt() }) {
                                if (isOpen) Message(
                                    row.account, e, expandedAtStart = true,
                                    onCollapse = { openState[e.id] = false; if (focusId == e.id) focusId = null },
                                    onPerson = { person = it },
                                )
                                else CollapsedRow(e) { openState[e.id] = true; focusId = e.id }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    } }
                }
            }
            }
            // Reply bar: answers the message opened last (the newest until another is opened).
            val target = focused
            if (target != null) {
                HorizontalDivider(color = tk.border)
                if (target != shown?.firstOrNull()) Text(
                    tr("Replying to {name}", "name" to (target.from.firstOrNull()?.display ?: "")) + " · " + shortDate(target.receivedAt),
                    fontSize = 0.78.remSp, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().background(tk.paneBg).padding(start = 1.rem, end = 1.rem, top = 0.35.rem),
                )
                Row(Modifier.fillMaxWidth().background(tk.paneBg).padding(horizontal = 0.4.rem, vertical = 0.1.rem)) {
                    ReplyButton("reply", tr("Reply")) { app.scope.launch { Team.startReply(row, mailbox, "reply") }; onReply(target, "reply") }
                    ReplyButton("replyAll", tr("Reply all")) { app.scope.launch { Team.startReply(row, mailbox, "replyAll") }; onReply(target, "replyAll") }
                    ReplyButton("forward", tr("Forward")) { onReply(target, "forward") }
                }
            }
            emlMessage?.let { m ->
                LaunchedEffect(m) { kotlinx.coroutines.delay(4000); emlMessage = null }
                Text(m, fontSize = 0.8.remSp, color = tk.muted, modifier = Modifier.fillMaxWidth().background(tk.paneBg).padding(horizontal = 1.rem, vertical = 0.3.rem))
            }
            bottomBar()
        }
    }

    when (dialog) {
        "snooze" -> WhenDialog(tr("Snooze until"), onPick = { t ->
            dialog = null
            dev.tern.beta.TernApp.instance.scope.launch { MailData.snooze(row, mailbox, t) }
            onBack()
        }, onDismiss = { dialog = null })
        "move" -> FolderDialog(row.account, exclude = mailbox, onPick = { id ->
            dialog = null
            dev.tern.beta.TernApp.instance.scope.launch { MailData.act(row, "move", mailbox, target = id) }
            onBack()
        }, onDismiss = { dialog = null })
        "label" -> LabelDialog(row, initial = labels, onChange = { labels = it }, onDismiss = { dialog = null })
        "destroy" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Delete forever?")) },
            text = { Text(tr("This conversation is deleted for good. It can't be undone.")) },
            confirmButton = { TextButton({ dialog = null; act("destroy") }) { Text(tr("Delete forever"), color = tk.danger) } },
            dismissButton = { TextButton({ dialog = null }) { Text(tr("Cancel")) } },
        )
    }
    person?.let { p -> PersonCard(p, nav, onOpen = { r -> nav?.openMail(r.account, r.summary.id, r.summary.threadId) }, onDismiss = { person = null }) }
    source?.let { e -> SourceDialog(row.account, e, onDismiss = { source = null }) }
    SmartReplySheet()
    DisposableEffect(Unit) { onDispose { SmartReplySheetState.request = null } }
    if (mapBig) shown?.let { s ->
        ThreadMapDialog(s.asReversed(), own, openIds, onOpen = { id -> mapBig = false; jump(id) }, onDismiss = { mapBig = false })
    }
    rule?.let { (kind, sender) -> SenderRuleDialog(row.account, sender, kind, inboxId, onClose = { rule = null }) }
    if (noteEditing) {
        var initial by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) { initial = dev.tern.beta.today.Notes.get(row.account, row.summary.threadId)?.text ?: "" }
        initial?.let { text ->
            dev.tern.beta.today.NoteDialog(text, onDismiss = { noteEditing = false }) { value ->
                noteEditing = false
                val newestId = emails?.firstOrNull()?.id ?: row.summary.id
                scope.launch { dev.tern.beta.today.Notes.set(row.account, row.summary.threadId, value, row.summary.subject, newestId) }
            }
        }
    }
}

@Composable
private fun RowScope.ReplyButton(icon: String, label: String, onClick: () -> Unit) {
    Row(Modifier.weight(1f).clip(RoundedCornerShape(LocalTokens.current.radius / 2)).clickable(onClick = onClick).padding(horizontal = 0.2.rem, vertical = 0.6.rem),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        TernIcon(icon, null, size = 16.dp, tint = LocalTokens.current.fg)
        Spacer(Modifier.width(0.35.rem))
        Text(label, fontSize = 0.82.remSp, fontWeight = FontWeight.Medium, color = LocalTokens.current.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Move to a folder of the same account. */
@Composable
fun FolderDialog(account: String, exclude: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val boxes by TernApp.instance.db.mail().mailboxes(account).collectAsState(emptyList())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Move to")) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(folderTree(boxes).filter { it.first.id != exclude && it.first.role !in setOf("drafts", "scheduled") }) { (m, depth) ->
                    Row(Modifier.fillMaxWidth().clickable { onPick(m.id) }.padding(start = (depth * 18).dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        TernIcon(ICON_FOR_ROLE[m.role] ?: "folder", null, size = 20.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(folderName(m))
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
    )
}

/** Labels on the whole conversation (the desktop's LabelMenu). */
@Composable
fun LabelDialog(row: Row, initial: Set<String> = row.summary.labels.toSet(), onChange: (Set<String>) -> Unit = {}, onDismiss: () -> Unit) {
    val prefs by Prefs.value.collectAsState()
    var on by remember { mutableStateOf(initial.map { it.lowercase() }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Labels")) },
        text = {
            Column {
                prefs.labels.forEach { l ->
                    val k = l.keyword.lowercase()
                    Row(Modifier.fillMaxWidth().clickable {
                        val now = k !in on
                        on = if (now) on + k else on - k
                        onChange(on)
                        dev.tern.beta.TernApp.instance.scope.launch { MailData.act(row, if (now) "label" else "unlabel", null, target = l.keyword) }
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(k in on, null)
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).background(parseColor(l.color)))
                        Spacer(Modifier.width(10.dp))
                        Text(l.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Done")) } },
    )
}

@Composable
private fun Message(
    account: String, e: FullEmail, expandedAtStart: Boolean,
    /** The conversation folds the message into a collapsed row (else the header toggles in place). */
    onCollapse: (() -> Unit)? = null,
    /** The sender's picture or name was tapped (PersonCard). */
    onPerson: ((dev.tern.core.model.Address) -> Unit)? = null,
) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember(e.id) { mutableStateOf(expandedAtStart) }
    /** Shown in dark colours (dark theme + the preference); the sun/moon switch overrides it per message. */
    var darkBody by remember(e.id) { mutableStateOf(true) }
    val prefs by Prefs.value.collectAsState()
    // OpenPGP / S/MIME: the decrypted message (memory only) and its badge.
    val cryptoChanges by dev.tern.beta.crypto.CryptoMemory.changes.collectAsState()
    var opened by remember(e.id) { mutableStateOf<dev.tern.beta.crypto.Opened?>(null) }
    var reopen by remember(e.id) { mutableIntStateOf(0) }
    LaunchedEffect(e.id, cryptoChanges, reopen) {
        opened = if (dev.tern.beta.crypto.CryptoOpen.applies(e)) runCatching { dev.tern.beta.crypto.CryptoOpen.open(account, e) }.getOrNull() else null
    }
    val shown = opened?.email ?: e
    val who = e.from.firstOrNull()
    // Sender checks: Stalwart's verdict in the topmost Authentication-Results (only that one is trusted).
    val check = remember(e.id) { dev.tern.core.mail.senderCheck(e.authResults, who?.email) }
    val spam = remember(e.id) { dev.tern.core.mail.spamInfo(e.spamStatus, e.spamScore, e.spamResult) }
    var showCheck by remember(e.id) { mutableStateOf(false) }
    // The reader's notices (ReaderNotices.kt), worked out from the message as shown.
    val notices = rememberNotices(account, shown, check?.verdict == dev.tern.core.mail.SenderVerdict.FAILED, active = expanded)
    val body = if (expanded) rememberMailBody(account, shown, prefs.darkMessages && darkBody) else null
    // Reader.svelte `canDarken`: only messages without colours of their own are turned dark.
    val canDarken = tk.dark && prefs.darkMessages && body?.doc?.ownColors == false
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable { if (onCollapse != null) onCollapse() else expanded = !expanded }.padding(start = 1.1.rem, end = 1.1.rem, top = 1.rem, bottom = 0.8.rem), verticalAlignment = Alignment.Top) {
            val aboutSender = if (who != null && onPerson != null) Modifier.clickable { onPerson(who) } else Modifier
            Box(Modifier.clip(RoundedCornerShape(50)).then(aboutSender)) { Avatar(who?.name, who?.email ?: "", 40, brand = check?.brandDomain()) }
            Spacer(Modifier.width(0.75.rem))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(who?.display ?: tr("(no sender)"), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).then(aboutSender))
                    if (expanded && check != null) {
                        Spacer(Modifier.width(0.3.rem))
                        CheckBadge(check.verdict) { showCheck = !showCheck }
                    }
                    if (expanded && who != null) SenderActions(account, who, notices)
                }
                Text(
                    if (expanded) recipientsLine(e)
                    else e.preview.replace(Regex("\\s+"), " "),
                    fontSize = 0.85.remSp, lineHeight = 1.2.remSp, color = tk.muted, maxLines = if (expanded) 3 else 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(shortDate(e.sentAt ?: e.receivedAt), fontSize = 0.85.remSp, color = tk.muted)
            }
            if (expanded && canDarken) {
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(28.dp).clip(RoundedCornerShape(50)).clickable { darkBody = !darkBody }, contentAlignment = Alignment.Center) {
                    TernIcon(
                        if (darkBody) "sun" else "moon",
                        if (darkBody) tr("Show this message on a light background") else tr("Show this message in dark colours"),
                        size = 20.dp, tint = tk.muted,
                    )
                }
            }
        }
        if (expanded && body != null) {
            val links = (body.doc?.linkWarnings ?: 0) > 0
            // 1. Warnings: a forged-looking sender (with misleading links folded in), the crypto badge, the details.
            if (check?.verdict == dev.tern.core.mail.SenderVerdict.FAILED && !showCheck) ForgedBanner(check.fromDomain, links) { showCheck = true }
            else if (links) LinkWarningBanner()
            opened?.view?.let { v -> dev.tern.beta.crypto.CryptoBadge(account, v) { reopen++ } }
            if (showCheck && check != null) CheckDetails(check, spam)
            // 2. To decide, 3. about the content, 4. quiet lines.
            DecideNotices(account, shown, notices)
            RemoteImagesBanner(body)
            ContentNotices(shown, notices)
            QuietNotices(account, shown, notices) { TrackersLine(body) }
            TruncatedNotice(shown)
            MailBodyView(body)
            // A bounce's report parts are shown as its notice.
            AttachmentList(account, if (notices.bounce == null) shown else shown.copy(attachments = shown.attachments.filterNot { isReportPart(it.mimeType) }))
        }
        HorizontalDivider(color = tk.border)
    }
}

@Composable
private fun AttachmentList(account: String, e: FullEmail) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val shown = e.attachments.filter { it.cid == null || it.disposition == "attachment" }
    var saving by remember { mutableStateOf<Attachment?>(null) }
    // Programs, scripts and macro documents: saving them is confirmed first.
    var riskyAsk by remember { mutableStateOf<Attachment?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val a = saving ?: return@rememberLauncherForActivityResult
        if (uri != null) scope.launch {
            message = runCatching { Attachments.saveTo(ctx, account, a, uri); tr("Saved.") }.getOrElse { translateMessage(it.message ?: "error") }
        }
    }
    val filesHere = rememberFilesHere(account)
    var toFiles by remember { mutableStateOf<Attachment?>(null) }
    var viewingPdf by remember { mutableStateOf<Attachment?>(null) }
    if (shown.isEmpty()) return
    viewingPdf?.let { a -> PdfViewer(account, a) { viewingPdf = null } }
    ImageGallery(account, remember(shown) { galleryImages(shown) }) { a -> saving = a; save.launch(Attachments.safeName(a.name)) }
    toFiles?.let { a -> SaveToFilesDialog(account, a) { m -> toFiles = null; if (m != null) message = m } }
    Row(Modifier.fillMaxWidth().hintScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.forEach { a ->
            val risky = riskyAttachment(a.name, a.mimeType) != null
            Row(
                Modifier.clip(RoundedCornerShape(12.dp)).background(if (risky) tk.danger.copy(alpha = 0.12f) else tk.surface2)
                    .border(1.dp, if (risky) tk.danger else tk.border, RoundedCornerShape(12.dp))
                    .clickable {
                        scope.launch {
                            if (risky) { riskyAsk = a; return@launch }
                            message = tr("Opening {name}…", "name" to (a.name ?: tr("attachment")))
                            val ok = runCatching { Attachments.openWith(ctx, account, a) }.getOrElse { message = translateMessage(it.message ?: "error"); return@launch }
                            message = if (ok) null else tr("No app on this phone can open this file. Save it instead.")
                        }
                    }.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TernIcon(if (risky) "shieldAlert" else "paperclip", null, size = 18.dp, tint = if (risky) tk.danger else tk.muted)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.widthIn(max = 200.dp)) {
                    Text(a.name ?: tr("attachment"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(dev.tern.beta.compose.humanSize(a.size), fontSize = 12.sp, color = tk.muted)
                        if (risky) {
                            Spacer(Modifier.width(6.dp))
                            Text(tr("Can run programs"), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tk.danger, maxLines = 1,
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(tk.danger.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 1.dp))
                        }
                    }
                }
                if (!risky && Attachments.isPdf(a) && a.size <= Attachments.MAX_PDF)
                    IconButton({ viewingPdf = a }) { TernIcon("eye", tr("View in Tern"), size = 20.dp) }
                if (filesHere && !dev.tern.beta.crypto.CryptoOpen.isPseudo(a.blobId))
                    IconButton({ toFiles = a }) { TernIcon("cloud", tr("Save to Files"), size = 20.dp) }
                IconButton({ if (risky) riskyAsk = a else { saving = a; save.launch(Attachments.safeName(a.name)) } }) { TernIcon("download", tr("Save"), size = 20.dp) }
            }
        }
    }
    riskyAsk?.let { a -> RiskyBanner(a.name, onSave = { riskyAsk = null; saving = a; save.launch(Attachments.safeName(a.name)) }, onCancel = { riskyAsk = null }) }
    message?.let { Text(it, color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
}

/** A message body being rendered: the document and whether remote images are allowed. */
/**
 * Measured fit-to-width per message (and screen width), for this run: reopening a wide
 * message lays it out at the right size at once instead of measuring it again.
 */
object FitMemory {
    private val map = object : LinkedHashMap<String, Double>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Double>?) = size > 500
    }
    private fun key(id: String) = "$id@${BodyRender.screenWidthDp}"
    fun get(id: String): Double? = synchronized(map) { map[key(id)] }
    fun put(id: String, fit: Double) { synchronized(map) { map[key(id)] = fit } }
}

class BodyState(val account: String, val e: FullEmail) {
    var doc by mutableStateOf<RenderedBody?>(null)
    var allowed by mutableStateOf(false)
    /** The reader's pinch zoom on top of fit-to-width (1–3), kept while the message is open. */
    var zoom by mutableStateOf(1f)
    /**
     * Fit-to-width as measured: the guess from the HTML (`RenderedBody.fit`) misses mail without
     * fixed widths (wide tables in % or none, responsive mail that isn't, long unbreakable
     * lines), which then needed sideways scrolling and couldn't be pinched smaller. Once laid
     * out, a page wider than the view is zoomed out to fit (≥ 0.4) before it shows.
     */
    var fit by mutableStateOf(FitMemory.get(e.id))
    /** Measuring passes for this document (text rewraps at a new zoom: at most two). */
    var fitPasses = 0
}

/**
 * The body document at the measured fit (`html{zoom}`, replacing the guess [guess]) and the
 * reader's pinch [zoom] on top. Zoomed, the page keeps its layout width (the view's width [vw] in
 * CSS px at the fit) and only gets bigger, like a picture you can move around in: zooming the
 * body instead rewrapped the text into lines that were cut off at the edge.
 */
private fun zoomed(html: String, fit: Double?, guess: Double, zoom: Float, vw: Float): String {
    val styles = if (zoom != 1f) {
        val f = fit ?: if (guess < 1.0) guess else 1.0
        "html{zoom:${f * zoom}!important;width:${vw / f}px!important}"
    } else if (fit != null) "html{zoom:$fit!important}" else ""
    return if (styles.isEmpty()) html else html.replaceFirst("</head>", "<style>$styles</style></head>")
}

@Composable
fun rememberMailBody(account: String, e: FullEmail, darkBody: Boolean = true): BodyState {
    val tk = LocalTokens.current
    val dark = tk.dark && darkBody
    val sender = e.from.firstOrNull()?.email?.lowercase() ?: ""
    // Keyed on the content, not the id alone: a decrypted message has the same id as its
    // encrypted form (but other parts). Not on the whole email: marking it read (new keywords)
    // started the body over.
    val content = Triple(e.id, e.body, e.attachments)
    val state = remember(content) { BodyState(account, e) }
    LaunchedEffect(e.id) {
        state.allowed = RemoteAllow.allowed(account, sender, e.id)
    }
    val glass = Looks.style.value == Style.AURORA
    val allowed = state.allowed
    LaunchedEffect(content, dark, allowed, glass) {
        // Off the main thread: sanitizing a big newsletter takes a while, and the images are
        // fetched side by side (one after another, a message with many waited for each).
        state.doc = withContext(Dispatchers.Default) {
            val engine = TernApp.instance.accounts.engine(account)
            val images = coroutineScope {
                BodyRender.wantedImages(e).filter { it.second.size <= 5_000_000 }.map { (key, a) ->
                    async {
                        val bytes = if (dev.tern.beta.crypto.CryptoOpen.isPseudo(a.blobId)) dev.tern.beta.crypto.CryptoMemory.blob(account, a.blobId)?.second
                            else runCatching { engine?.blob(a.blobId, a.name ?: "image", a.mimeType) }.getOrNull()
                        bytes?.let { key to InlineImage(a.mimeType, it) }
                    }
                }.awaitAll().filterNotNull().toMap()
            }
            val remote = if (allowed) RemoteImages.fetch(referencedRemoteImages(e.body.map { it.toChunk() })) else emptyMap()
            BodyRender.render(e, images, remote, dark, glass)
        }
        // A new document (dark switch, images allowed) is measured again.
        state.fit = FitMemory.get(e.id)
        state.fitPasses = 0
    }
    return state
}

/** The body with its own notices (link warnings, remote images, trackers) above it. */
@Composable
fun MailBody(account: String, e: FullEmail, darkBody: Boolean = true) {
    val state = rememberMailBody(account, e, darkBody)
    if ((state.doc?.linkWarnings ?: 0) > 0) LinkWarningBanner()
    RemoteImagesBanner(state)
    TrackersLine(state)
    MailBodyView(state)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MailBodyView(state: BodyState) {
    // The WebView and its callbacks outlive a composition: they read the current state through
    // this (they kept the first one, so a fit measured for a newer body state was lost).
    val live = rememberUpdatedState(state)
    val context = LocalContext.current
    BodyRender.screenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val d = state.doc ?: return Box(Modifier.fillMaxWidth().height(80.dp))
    // Shown (faded in from Compose, not View visibility) once the page is laid out and painted:
    // a WebView still settling its height painted over the reader (the "flash" on opening).
    var ready by remember { mutableStateOf(false) }
    // Pinch zoom (ZoomWebView): the live stretch while the fingers move, around where they
    // started; on release the page is laid out at `state.zoom` and this goes back to 1 once
    // the new layout is there. `anchor`: what to keep under the fingers across that reload.
    var pinch by remember { mutableStateOf(1f) }
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val anchor = remember { arrayOfNulls<FloatArray>(1) }
    // While the zoomed page reloads: a picture of the stretched old one (bitmap + its top in view
    // pixels) in front of the hidden WebView. Chromium paints the new layout as soon as it has it,
    // and still stretched that showed the zoom twice (3× on 3×) until the new height settled.
    var cover by remember { mutableStateOf<ZoomCover?>(null) }
    // Where the body sits in the window and the part of it that shows (for the screen copy).
    val where = remember { arrayOf(androidx.compose.ui.geometry.Rect.Zero, androidx.compose.ui.geometry.Rect.Zero) }
    val window = remember(context) { generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<android.app.Activity>().firstOrNull()?.window }
    val scroll = LocalBodyScroll.current
    val scope = rememberCoroutineScope()
    // The stretched body stays inside its own area (it would cover the lines above it).
    Box(Modifier.fillMaxWidth().clipToBounds().onGloballyPositioned { c ->
        where[0] = androidx.compose.ui.geometry.Rect(c.positionInWindow(), c.size.toSize())
        where[1] = c.boundsInWindow()
    }) {
    AndroidView(
        modifier = Modifier.fillMaxWidth().graphicsLayer {
            alpha = if (ready && cover == null) 1f else 0f
            clip = true
            scaleX = pinch
            scaleY = pinch
            if (size.width > 0f && size.height > 0f)
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(origin.x / size.width, origin.y / size.height)
        },
        factory = { ctx ->
            ZoomWebView(ctx).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = false
                // Pinch zoom is Tern's own (see ZoomWebView); the built-in one fought the reader's scrolling.
                settings.setSupportZoom(false)
                settings.builtInZoomControls = false
                settings.displayZoomControls = false
                onPinch = { phase, s, x, y ->
                    when (phase) {
                        ZoomWebView.Phase.START -> { origin = androidx.compose.ui.geometry.Offset(x, y); pinch = 1f }
                        ZoomWebView.Phase.MOVE -> pinch = pinchStretch(s, live.value.zoom)
                        ZoomWebView.Phase.END -> {
                            val old = live.value.zoom
                            val new = (old * s).coerceIn(1f, 3f)
                            if (kotlin.math.abs(new - old) < 0.03f) pinch = 1f
                            else {
                                // The point under the fingers as a share of the page's width and height
                                // (the page partly rewraps at a new zoom, so it isn't a plain scale), and
                                // where it was in the view.
                                val wide = contentWidth().coerceAtLeast(1)
                                val high = height.coerceAtLeast(1)
                                val at = floatArrayOf((scrollX + x) / wide, x, y / high, y)
                                // Until the page is laid out again: stretched to what it becomes (a pinch
                                // past 1× or 3× springs back to the limit).
                                val relayout = {
                                    zoomedIn = new > 1f
                                    anchor[0] = at
                                    pinch = new / old
                                    live.value.zoom = new
                                }
                                // First a copy of the screen as it is (stretched), shown in front of the
                                // WebView while it reloads. WebView.draw into a bitmap came out blank on
                                // phones (fine on the emulator).
                                val shows = where[1]
                                val w = window
                                if (w == null || shows.width < 1f || shows.height < 1f) relayout()
                                else {
                                    val r = android.graphics.Rect(shows.left.toInt(), shows.top.toInt(), shows.right.toInt(), shows.bottom.toInt())
                                    val bmp = android.graphics.Bitmap.createBitmap(r.width(), r.height(), android.graphics.Bitmap.Config.ARGB_8888)
                                    val stretch = pinch
                                    val box = where[0]
                                    runCatching {
                                        android.view.PixelCopy.request(w, r, bmp, { result ->
                                            if (result == android.view.PixelCopy.SUCCESS)
                                                cover = ZoomCover(bmp, r.left - box.left, r.top - box.top, stretch)
                                            relayout()
                                        }, android.os.Handler(android.os.Looper.getMainLooper()))
                                    }.onFailure { relayout() }
                                }
                            }
                        }
                    }
                }
                onPanY = { dy -> scroll?.dispatchRawDelta(dy) ?: 0f }
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                // Taking focus made the reader scroll the body to the top ("bring into view"),
                // hiding the header for a moment when a message opened.
                isFocusable = false
                isFocusableInTouchMode = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        // A zoom reload: once the view has its new height, put the point that was
                        // under the fingers back there (sideways in the page, up/down by scrolling
                        // the reader) and drop the live stretch (the page is that size now).
                        val zoomAnchor = anchor[0]
                        anchor[0] = null
                        // Reveal once the view's height matches its content (its first frames,
                        // drawn before that, landed over the reader) and the page is painted.
                        val token = view.tag
                        var tries = 0
                        var last = -1 to -1
                        val zv = view as ZoomWebView
                        /** Wider than the view (and not pinched): zoom out to fit and lay it out again. */
                        fun refit(): Boolean {
                            val st = live.value
                            val wide = zv.contentWidth()
                            if (zoomAnchor != null || pinch != 1f || st.zoom != 1f || st.fitPasses >= 2 || view.width == 0 || wide <= view.width * 1.02) return false
                            val current = st.fit ?: st.doc?.fit ?: 1.0
                            val next = kotlin.math.max(0.4, kotlin.math.floor(current * view.width / wide * 1000) / 1000)
                            if (next >= current - 0.005) return false
                            st.fitPasses++
                            st.fit = next
                            FitMemory.put(st.e.id, next)
                            return true
                        }
                        // After it shows: the first measurements right after a load can still be the
                        // previous page's, so watch the width a little longer (refit hides and reloads).
                        fun watch(n: Int) {
                            if (view.tag !== token || n > 12) return
                            if (!refit()) view.postDelayed({ watch(n + 1) }, 150)
                        }
                        fun check() {
                            if (view.tag !== token) return
                            val content = (view.contentHeight * view.resources.displayMetrics.density).toInt()
                            val now = content to zv.contentWidth()
                            // Settled = the height matches the content and both held still since the last
                            // look. contentHeight is in whole CSS pixels: up to one CSS pixel (`density`
                            // view pixels) of rounding, else this never matched and waited for the timeout.
                            val slack = kotlin.math.ceil(view.resources.displayMetrics.density).toInt() + 1
                            val steady = now == last
                            last = now
                            // Clearly too wide: shrink at once (an unfitted wide page's height rarely
                            // matched its content, so this waited out the whole timeout first).
                            if (content > 0 && steady && refit()) return
                            if ((content > 0 && steady && kotlin.math.abs(view.height - content) <= slack) || tries++ > 20) {
                                // Still hidden: a page wider than the view is zoomed out to fit first.
                                if (refit()) return
                                if (zoomAnchor != null) {
                                    val (shareX, x, shareY, y) = zoomAnchor
                                    view.scrollTo(kotlin.math.max(0f, shareX * zv.contentWidth() - x).toInt(), 0)
                                    pinch = 1f
                                    scroll?.let { sc -> scope.launch { sc.scrollBy(shareY * view.height - y) } }
                                }
                                view.postOnAnimation { view.postOnAnimation { if (view.tag === token) { ready = true; cover = null; watch(0) } } }
                            } else view.postDelayed({ check() }, 30)
                        }
                        check()
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (url.scheme in setOf("http", "https", "mailto")) {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                        return true
                    }
                }
            }
        },
        update = { w ->
            // Only when the document changed (update runs on every recomposition).
            (w as ZoomWebView).zoomedIn = state.zoom > 1f
            val vw = if (w.width > 0) w.width / w.resources.displayMetrics.density else BodyRender.screenWidthDp.toFloat()
            val html = zoomed(d.html, state.fit, d.fit, state.zoom, vw)
            if (w.tag != html) {
                // A new zoom of the same document stays visible (as `cover`) while it reloads.
                if (anchor[0] == null) { ready = false; cover = null }
                w.tag = html
                w.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        },
    )
    cover?.let { c ->
        val image = remember(c) { c.picture.asImageBitmap() }
        // The copy is already stretched (by `c.stretch`); it only follows a spring back to the limit.
        Box(Modifier.matchParentSize().graphicsLayer {
            scaleX = pinch / c.stretch
            scaleY = pinch / c.stretch
            if (size.width > 0f && size.height > 0f)
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(origin.x / size.width, origin.y / size.height)
        }.drawBehind { drawImage(image, androidx.compose.ui.geometry.Offset(c.left, c.top)) })
    }
    }
}

/**
 * The live stretch for a pinch of [s] (since the fingers started) on a page at [zoom]: held to
 * the reader's 1–3× with a little give past the ends (it springs back on release).
 */
private fun pinchStretch(s: Float, zoom: Float): Float {
    val lo = 1f / zoom
    val hi = 3f / zoom
    return when {
        s > hi -> hi * Math.pow((s / hi).toDouble(), 0.2).toFloat()
        s < lo -> lo * Math.pow((s / lo).toDouble(), 0.2).toFloat()
        else -> s
    }
}

/** A copy of the stretched body from the screen (at [left], [top] in the body's box, taken at [stretch]). */
private class ZoomCover(val picture: android.graphics.Bitmap, val left: Float, val top: Float, val stretch: Float)

/** A toolbar button sized like the desktop phone toolbar (nine fit on a phone). */
@Composable
private fun ToolButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.size(width = 34.dp, height = 30.dp).clip(RoundedCornerShape(LocalTokens.current.radius * 0.55f)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalContentColor provides LocalTokens.current.muted) { content() }
    }
}

private val RESULT_LABEL = mapOf(
    "pass" to "pass", "fail" to "failed", "softfail" to "soft fail", "none" to "none",
    "neutral" to "neutral", "temperror" to "temporary error", "permerror" to "error",
)

/** Reader.svelte `.check`: a shield by the sender's name ("Verified" in green when it is). */
@Composable
private fun CheckBadge(v: dev.tern.core.mail.SenderVerdict, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val (icon, color, label) = when (v) {
        dev.tern.core.mail.SenderVerdict.VERIFIED -> Triple("shieldCheck", tk.ok, "Sender verified (DMARC / DKIM)")
        dev.tern.core.mail.SenderVerdict.FAILED -> Triple("shieldAlert", tk.danger, "Sender could not be verified: possibly forged")
        dev.tern.core.mail.SenderVerdict.UNVERIFIED -> Triple("shield", tk.faint, "Sender not verified")
    }
    Row(Modifier.clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(onClick = onClick).padding(horizontal = 0.35.rem, vertical = 0.1.rem),
        verticalAlignment = Alignment.CenterVertically) {
        TernIcon(icon, tr(label), size = 15.dp, tint = color)
        if (v == dev.tern.core.mail.SenderVerdict.VERIFIED) {
            Spacer(Modifier.width(0.2.rem))
            Text(tr("Verified"), fontSize = 0.78.remSp, fontWeight = FontWeight.SemiBold, color = color)
        }
    }
}

/** `{domain}` in bold inside a translated sentence. */
private fun boldDomain(sentence: String, domain: String): androidx.compose.ui.text.AnnotatedString {
    val i = sentence.indexOf("{domain}")
    return androidx.compose.ui.text.buildAnnotatedString {
        if (i < 0) { append(sentence); return@buildAnnotatedString }
        append(sentence.substring(0, i))
        pushStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold)); append(domain); pop()
        append(sentence.substring(i + "{domain}".length))
    }
}

/** `.banner.danger`: the From domain didn't confirm the message. */
@Composable
private fun ForgedBanner(domain: String?, links: Boolean, onDetails: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.8.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f))
            .background(lerp(tk.surface, tk.danger, 0.10f)).border(1.dp, lerp(tk.border, tk.danger, 0.45f), RoundedCornerShape(tk.radius * 0.55f))
            .padding(horizontal = 0.8.rem, vertical = 0.5.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem),
    ) {
        TernIcon("shieldAlert", null, size = 18.dp, tint = tk.danger)
        Text(boldDomain(tr("Be careful: this message says it's from {domain}, but that domain didn't confirm it. It may be forged; don't trust its links or requests."),
            domain ?: tr("this sender")).let { b ->
                if (!links) b else androidx.compose.ui.text.buildAnnotatedString {
                    append(b); append("\n"); append(tr("It also has links that don't go where they say (marked in the message)."))
                }
            }, fontSize = 0.87.remSp, lineHeight = 1.25.remSp, modifier = Modifier.weight(1f))
        Text(tr("Details"), fontSize = 0.77.remSp, fontWeight = FontWeight.Medium, color = tk.muted,
            modifier = Modifier.clip(RoundedCornerShape(tk.radius * 0.55f)).clickable(onClick = onDetails).padding(horizontal = 0.6.rem, vertical = 0.25.rem))
    }
}

/** `.checks`: what the server found (DMARC, DKIM, SPF) and its spam filter's verdict. */
@Composable
private fun CheckDetails(c: dev.tern.core.mail.SenderCheck, spam: dev.tern.core.mail.SpamInfo?) {
    val tk = LocalTokens.current
    Column(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.8.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f))
            .background(tk.surface2).border(1.dp, tk.border, RoundedCornerShape(tk.radius * 0.55f)).padding(horizontal = 0.9.rem, vertical = 0.7.rem),
        verticalArrangement = Arrangement.spacedBy(0.45.rem),
    ) {
        val d = c.fromDomain
        Text(
            when (c.verdict) {
                dev.tern.core.mail.SenderVerdict.VERIFIED -> boldDomain(tr("{domain} confirmed that it sent this message."), d ?: "")
                dev.tern.core.mail.SenderVerdict.FAILED -> boldDomain(tr("{domain} did not confirm this message: it may be forged."), d ?: "")
                else -> boldDomain(tr("Nothing confirms that {domain} sent this message. Many legitimate senders look like this, but be careful with requests for money or passwords."), d ?: tr("the sender"))
            },
            fontSize = 0.9.remSp, lineHeight = 1.3.remSp,
        )
        for ((name, r, what) in listOf(
            Triple("DMARC", c.dmarc, "the domain's policy for its From address"),
            Triple("DKIM", c.dkim, "a cryptographic signature"),
            Triple("SPF", c.spf, "the sending server is allowed"),
        )) {
            Row {
                Text(name, fontWeight = FontWeight.SemiBold, fontSize = 0.85.remSp, modifier = Modifier.width(4.rem))
                Column(Modifier.weight(1f)) {
                    val color = when {
                        r?.result == "pass" -> tk.ok
                        r != null && r.result in setOf("fail", "softfail", "permerror") -> tk.danger
                        else -> tk.fg
                    }
                    Text((r?.let { RESULT_LABEL[it.result]?.let(::tr) ?: it.result } ?: tr("not checked")) + (r?.domain?.let { " · $it" } ?: ""),
                        fontSize = 0.85.remSp, color = color, fontWeight = FontWeight.Medium)
                    Text(tr(what), fontSize = 0.75.remSp, color = tk.muted)
                }
            }
        }
        if (spam != null) {
            Text(androidx.compose.ui.text.buildAnnotatedString {
                pushStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold)); append(tr("Spam filter")); pop()
                append("  " + (if (spam.spam) tr("Marked as spam") else tr("Not spam")))
                spam.score?.let { append(" · " + tr("score {score}", "score" to it)) }
            }, fontSize = 0.85.remSp)
            for (rule in spam.rules) Row {
                Text(rule.name, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 0.75.remSp, color = tk.muted, modifier = Modifier.weight(1f))
                Text(rule.points, fontSize = 0.75.remSp, color = tk.muted)
            }
        }
        Text(tr("As checked by your mail server on arrival."), fontSize = 0.75.remSp, color = tk.muted)
    }
}
