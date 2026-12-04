package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import kotlinx.coroutines.launch
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.beta.today.Notes
import dev.tern.core.misc.Connectors
import dev.tern.core.misc.ConversationTree
import dev.tern.core.misc.ThreadMsg
import dev.tern.core.misc.connectors
import dev.tern.core.misc.conversationTree
import dev.tern.core.misc.documentKey
import dev.tern.core.model.FullEmail
import dev.tern.core.text.Digest
import dev.tern.core.text.DigestMessage
import dev.tern.core.text.digest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/*
 * The reader's conversation extras (Reader.svelte): the reply tree with its connectors,
 * collapsed rows, unsent replies, the conversation note, the digest of long conversations,
 * the thread map and "Show original".
 */

/** The conversation's reply tree, drawn newest first. */
class ConversationLayout(val tree: ConversationTree, val connectors: Connectors)

/** [oldestFirst]: the messages shown (drafts left out outside Drafts). */
fun conversationLayout(oldestFirst: List<FullEmail>): ConversationLayout {
    val tree = conversationTree(oldestFirst.map { ThreadMsg(it.id, it.messageId.firstOrNull(), it.references) })
    return ConversationLayout(tree, connectors(tree, oldestFirst.asReversed().map { it.id }))
}

/** "Save as .eml…": the subject as a file name. */
fun emlName(e: FullEmail): String = Attachments.safeName(e.subject.ifBlank { "message" }).take(110) + ".eml"

/** Emails of this conversation in the Drafts folder (unsent replies). */
fun FullEmail.isDraftIn(draftsBox: String?): Boolean = draftsBox != null && draftsBox in mailboxIds

/**
 * One message in the tree (`.item`): indented by its depth (the narrow reader's 1rem step),
 * with the connectors of replies passing by and its own hook down to its parent.
 */
@Composable
fun ThreadItem(layout: ConversationLayout, id: String, open: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val tk = LocalTokens.current
    val depth = layout.tree.depth[id] ?: 0
    val passing = layout.connectors.passing[id].orEmpty()
    val elbow = depth > 0 && id in layout.connectors.elbows
    val line = lerp(tk.border, tk.accent, 0.45f)
    val step = 1.rem
    // `.guide` / `.elbow` sit 0.7rem into the step, 0.35rem less in a narrow reader.
    val inset = 0.35.rem
    Box(
        modifier.fillMaxWidth().drawBehind {
            val w = 2.dp.toPx()
            for (level in passing) {
                val x = (step * level + inset).toPx()
                drawLine(line, Offset(x, 0f), Offset(x, size.height), w)
            }
            if (elbow) {
                val x0 = (step * (depth - 1) + inset).toPx()
                val width = (step - inset).toPx()
                val top = (if (open) 2.3.rem else 1.35.rem).toPx()
                val r = minOf(0.7.rem.toPx(), width)
                val p = Path().apply {
                    moveTo(x0 + width, top)
                    lineTo(x0 + r, top)
                    arcTo(Rect(x0, top, x0 + 2 * r, top + 2 * r), 270f, -90f, false)
                    lineTo(x0, size.height)
                }
                drawPath(p, line, style = Stroke(w))
            }
        }.padding(start = step * depth),
    ) { content() }
}

/** A message that isn't open: who, snippet (wide readers only), time; tap to open. */
@Composable
fun CollapsedRow(e: FullEmail, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val who = e.from.firstOrNull()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 0.8.rem, vertical = 0.22.rem)) {
        val wide = maxWidth >= 30.rem
        val whoMax = maxWidth * 0.3f
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius)).background(tk.surface)
                .border(1.dp, tk.border, RoundedCornerShape(tk.radius)).clickable(onClick = onClick)
                .padding(horizontal = 0.9.rem, vertical = 0.55.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.7.rem),
        ) {
            Avatar(who?.name, who?.email ?: "", 28)
            Text(
                e.from.joinToString(", ") { it.display }.ifBlank { tr("(no sender)") },
                fontWeight = if (e.seen) FontWeight.Medium else FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = if (wide) Modifier.widthIn(max = whoMax) else Modifier.weight(1f),
            )
            if (wide) Text(e.preview.replace(Regex("\\s+"), " "), color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(shortDate(e.receivedAt), color = tk.muted, fontSize = 0.82.remSp)
        }
    }
}

/** `.draft-note`: an unsent reply in this conversation. */
@Composable
fun DraftNote(onContinue: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(horizontal = 0.8.rem, vertical = 0.3.rem).fillMaxWidth()
            .border(1.dp, tk.border, RoundedCornerShape(tk.radius)).padding(horizontal = 0.9.rem, vertical = 0.5.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem),
    ) {
        TernIcon("drafts", null, size = 16.dp, tint = tk.muted)
        Text(tr("You have an unsent reply in this conversation."), color = tk.muted, fontSize = 0.9.remSp, modifier = Modifier.weight(1f))
        Text(
            tr("Continue writing"), fontWeight = FontWeight.SemiBold, fontSize = 0.85.remSp,
            modifier = Modifier.clip(RoundedCornerShape(tk.radius * 0.55f)).background(tk.surface2)
                .border(1.dp, tk.border, RoundedCornerShape(tk.radius * 0.55f)).clickable(onClick = onContinue)
                .padding(horizontal = 0.7.rem, vertical = 0.35.rem),
        )
    }
}

private val NOTE_YELLOW = Color(0xFFEAB308)

/** NoteBox: the conversation's private note under the subject (tap to edit). */
@Composable
fun NoteBox(account: String, threadId: String, onEdit: () -> Unit) {
    val tk = LocalTokens.current
    val changed by Notes.changed.collectAsState()
    var note by remember(account, threadId) { mutableStateOf<dev.tern.core.misc.Note?>(null) }
    LaunchedEffect(account, threadId, changed) { note = runCatching { Notes.get(account, threadId) }.getOrNull() }
    val n = note ?: return
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Row(
        Modifier.padding(start = 1.rem, end = 1.rem, top = 0.6.rem).fillMaxWidth().clip(shape)
            .background(NOTE_YELLOW.copy(alpha = 0.12f)).border(1.dp, NOTE_YELLOW.copy(alpha = 0.45f), shape)
            .clickable(onClick = onEdit).padding(horizontal = 0.75.rem, vertical = 0.55.rem),
        horizontalArrangement = Arrangement.spacedBy(0.5.rem),
    ) {
        TernIcon("note", tr("Edit note"), size = 15.dp, tint = Color(0xFFCA8A04), modifier = Modifier.padding(top = 2.dp))
        Text(n.text, modifier = Modifier.weight(1f))
        Text(shortDate(n.updated / 1000), color = tk.muted, fontSize = 0.8.remSp)
    }
}

// --- digest ---------------------------------------------------------------------------

/** Own addresses (identities + logins), lower case; asked once per reader. */
@Composable
fun rememberOwnAddresses(): Set<String> {
    var own by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(Unit) { own = runCatching { dev.tern.beta.compose.Drafts.ownAddresses() }.getOrDefault(emptySet()) }
    return own
}

internal fun digestOf(oldestFirst: List<FullEmail>, own: Set<String>): Digest {
    val msgs = oldestFirst.map { e ->
        val f = e.from.firstOrNull()
        DigestMessage(
            id = e.id, at = e.receivedAt, fromName = f?.name, fromEmail = f?.email?.lowercase() ?: "",
            people = (e.from + e.to + e.cc).map { it.name to it.email.lowercase() },
            mine = e.from.any { it.email.lowercase() in own },
            text = dev.tern.beta.today.textOf(e).ifBlank { e.preview },
        )
    }
    return digest(msgs, own, System.currentTimeMillis() / 1000)
}

private const val DIGEST_OPEN = "digest_open"

/**
 * ThreadDigest: where a long conversation stands (open questions to you, promises, dates,
 * who joined, latest documents), folded to one line until opened (remembered on this device).
 */
@Composable
fun ThreadDigestCard(account: String, subject: String, oldestFirst: List<FullEmail>, own: Set<String>, onJump: (String) -> Unit) {
    val tk = LocalTokens.current
    val nav = LocalNav.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // "Save" for a document: the same save screen as the reader's attachments.
    var saving by remember { mutableStateOf<dev.tern.core.model.Attachment?>(null) }
    val save = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val a = saving ?: return@rememberLauncherForActivityResult
        if (uri != null) TernApp.instance.scope.launch {
            val m = runCatching { Attachments.saveTo(ctx, account, a, uri); tr("Saved.") }.getOrElse { translateMessage(it.message ?: "error") }
            nav?.toast(m)
        }
    }
    val settings = TernApp.instance.db.settings()
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { open = settings.get(DIGEST_OPEN) == "1" }
    var d by remember(oldestFirst) { mutableStateOf<Digest?>(null) }
    LaunchedEffect(oldestFirst, own) { d = withContext(Dispatchers.Default) { runCatching { digestOf(oldestFirst, own) }.getOrNull() } }
    val documents = remember(oldestFirst) {
        val newest = LinkedHashMap<String, Pair<FullEmail, dev.tern.core.model.Attachment>>()
        for (e in oldestFirst) for (a in e.attachments) {
            val name = a.name ?: continue
            if (a.cid != null && a.disposition != "attachment") continue
            val k = documentKey(name)
            val known = newest[k]
            if (known == null || e.receivedAt > known.first.receivedAt) newest[k] = e to a
        }
        newest.values.sortedByDescending { it.first.receivedAt }
    }
    val digest = d ?: return
    val openPromises = digest.promises.filter { it.followed == null }
    val parts = buildList {
        if (digest.questions.isNotEmpty()) add(tn("{n} open question", "{n} open questions", digest.questions.size))
        if (openPromises.isNotEmpty()) add(tn("{n} open promise", "{n} open promises", openPromises.size))
        if (digest.dates.isNotEmpty()) add(tn("{n} date", "{n} dates", digest.dates.size))
        if (digest.joined.isNotEmpty()) add(tn("{n} joined later", "{n} joined later", digest.joined.size))
        if (documents.isNotEmpty()) add(tn("{n} document", "{n} documents", documents.size))
    }
    if (parts.isEmpty()) return
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    fun who(w: String) = w.ifEmpty { tr("You") }
    val dayFmt = remember { DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, "EEEdMMM"), I18n.locale) }
    fun day(at: Long) = Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()).format(dayFmt)
    Column(Modifier.padding(start = 1.rem, end = 1.rem, top = 0.7.rem).fillMaxWidth().clip(shape).background(tk.accent.copy(alpha = 0.06f)).border(1.dp, tk.border, shape)) {
        Row(
            Modifier.fillMaxWidth().clickable {
                open = !open
                val v = if (open) "1" else "0"
                TernApp.instance.scope.launch { settings.put(dev.tern.beta.store.SettingRow(DIGEST_OPEN, v)) }
            }.padding(horizontal = 0.8.rem, vertical = 0.55.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.45.rem),
        ) {
            TernIcon("sparkle", null, size = 14.dp, tint = tk.accent)
            Text(tr("Where it stands"), fontWeight = FontWeight.Bold, fontSize = 0.88.remSp)
            Text(parts.joinToString(" · "), color = tk.muted, fontSize = 0.82.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            TernIcon("chevron", null, size = 14.dp, tint = tk.muted, modifier = Modifier.rotate(if (open) 180f else 0f))
        }
        if (!open) return@Column
        Column(Modifier.padding(start = 0.8.rem, end = 0.8.rem, bottom = 0.7.rem), verticalArrangement = Arrangement.spacedBy(0.6.rem)) {
            @Composable
            fun block(title: String, content: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                Text(title.uppercase(), fontSize = 0.72.remSp, fontWeight = FontWeight.SemiBold, color = tk.muted, letterSpacing = 0.4.remSp * 0.1f)
                content()
            }
            @Composable
            fun line(who: String, text: String, tag: String? = null, ok: Boolean = false, onClick: () -> Unit) =
                Row(Modifier.fillMaxWidth().clip(shape).clickable(onClick = onClick).padding(vertical = 0.2.rem), horizontalArrangement = Arrangement.spacedBy(0.45.rem)) {
                    Text(who, fontWeight = FontWeight.SemiBold, fontSize = 0.85.remSp, maxLines = 1, modifier = Modifier.widthIn(max = 7.rem))
                    Text(text, fontSize = 0.85.remSp, modifier = Modifier.weight(1f))
                    if (tag != null) Text(tag, fontSize = 0.75.remSp, color = if (ok) tk.ok else tk.muted)
                }
            if (digest.questions.isNotEmpty()) block(tr("Open questions to you")) {
                for (q in digest.questions) line(who(q.who), q.text) { onJump(q.emailId) }
            }
            if (digest.promises.isNotEmpty()) block(tr("Promises")) {
                for (p in digest.promises) line(
                    who(p.who), "“${p.text}”",
                    tag = p.followed?.let { tr("wrote again {date}", "date" to shortDate(it)) } ?: p.due?.let { tr("due {date}", "date" to day(it)) },
                    ok = p.followed != null,
                ) { onJump(p.emailId) }
            }
            if (digest.dates.isNotEmpty()) block(tr("Dates mentioned")) {
                // Chips: tapping one starts an event in the calendar (ThreadDigest.svelte `onEventFrom`).
                FlowRow(horizontalArrangement = Arrangement.spacedBy(0.35.rem), verticalArrangement = Arrangement.spacedBy(0.3.rem)) {
                    for (x in digest.dates) Row(
                        Modifier.clip(RoundedCornerShape(50)).border(1.dp, tk.border, RoundedCornerShape(50))
                            .clickable { addToCalendar(nav, EventHint(subject, "", x.at, null, false)) }
                            .padding(horizontal = 0.55.rem, vertical = 0.2.rem),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.3.rem),
                    ) {
                        TernIcon("calendar", tr("Add to calendar"), size = 12.dp, tint = tk.muted)
                        Text(day(x.at), fontSize = 0.8.remSp, fontWeight = FontWeight.Medium)
                        Text("“${x.text}”", fontSize = 0.8.remSp, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 12.rem))
                    }
                }
            }
            if (digest.joined.isNotEmpty()) block(tr("Joined along the way")) {
                Text(digest.joined.joinToString(", ") { "${it.name ?: it.email} (${shortDate(it.at)})" }, fontSize = 0.85.remSp)
            }
            if (documents.isNotEmpty()) block(tr("Latest documents")) {
                for ((e, a) in documents.take(6)) Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        line(a.name ?: "", "", tag = (e.from.firstOrNull()?.display ?: "") + " · " + shortDate(e.receivedAt)) { onJump(e.id) }
                    }
                    Box(Modifier.size(30.dp).clip(RoundedCornerShape(50)).clickable { saving = a; save.launch(Attachments.safeName(a.name)) }, contentAlignment = Alignment.Center) {
                        TernIcon("download", tr("Save"), size = 15.dp, tint = tk.muted)
                    }
                }
            }
            if (digest.unreadTexts > 0) Text(
                tn("{n} message isn't on this device yet; open it to include it.", "{n} messages aren't on this device yet; open them to include them.", digest.unreadTexts),
                fontSize = 0.78.remSp, color = tk.muted,
            )
        }
    }
}

// --- show original -----------------------------------------------------------------------

private const val SOURCE_MAX = 2 * 1024 * 1024

/** Show original: the email blob's first 2 MB as text, headers apart from the body. */
@Composable
fun SourceDialog(account: String, e: FullEmail, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    var text by remember(e.id) { mutableStateOf<Pair<String, String>?>(null) }
    var error by remember(e.id) { mutableStateOf<String?>(null) }
    var truncated by remember(e.id) { mutableStateOf(false) }
    LaunchedEffect(e.id) {
        try {
            val blob = e.blobId ?: throw IllegalStateException("this message has no source")
            val engine = TernApp.instance.accounts.engine(account) ?: throw IllegalStateException("the account isn't connected")
            val bytes = engine.blob(blob, "message.eml", "message/rfc822")
            truncated = bytes.size > SOURCE_MAX
            val s = withContext(Dispatchers.Default) { String(if (truncated) bytes.copyOf(SOURCE_MAX) else bytes, Charsets.UTF_8) }
            val m = Regex("\\r?\\n\\r?\\n").find(s)
            text = if (m == null) s to "" else s.substring(0, m.range.first) to s.substring(m.range.last + 1)
        } catch (ex: Exception) {
            error = ex.message ?: ex.javaClass.simpleName
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(16.dp)
        Column(Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.9f).clip(shape).background(tk.surface).border(1.dp, tk.border, shape).padding(1.rem)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Original message"), fontWeight = FontWeight.Bold, fontSize = 1.1.remSp, modifier = Modifier.weight(1f))
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(50)).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                    TernIcon("close", tr("Close"), tint = tk.muted)
                }
            }
            Spacer(Modifier.height(0.6.rem))
            val t = text
            when {
                error != null -> Text(translateMessage(error!!), color = tk.danger)
                t == null -> Text(tr("Loading…"), color = tk.muted)
                else -> SelectionContainer(Modifier.weight(1f)) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                        Text(t.first, fontFamily = FontFamily.Monospace, fontSize = 0.75.remSp, color = tk.muted, softWrap = false)
                        Spacer(Modifier.height(0.8.rem))
                        Text(t.second, fontFamily = FontFamily.Monospace, fontSize = 0.75.remSp, softWrap = false)
                        if (truncated) Text(tr("Only the first 2 MB are shown. Save the message to see all of it."), color = tk.muted, fontSize = 0.8.remSp, modifier = Modifier.padding(top = 0.6.rem))
                    }
                }
            }
        }
    }
}
