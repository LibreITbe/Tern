package dev.tern.beta.compose

import dev.tern.beta.ui.hintScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.contacts.Btn
import dev.tern.beta.contacts.TButton
import dev.tern.beta.contacts.radiusSm
import dev.tern.beta.files.Files
import dev.tern.beta.files.fileSize
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.hex
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.remSp
import dev.tern.beta.ui.tn
import dev.tern.beta.ui.tr
import dev.tern.core.mail.SendWarning
import dev.tern.core.misc.FileNode
import dev.tern.core.text.Ask
import dev.tern.core.text.AskKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** `button.ghost` (app.css): transparent, muted, padding 0.4rem 0.55rem. */
@Composable
internal fun ComposeGhost(onClick: () -> Unit, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.alpha(if (enabled) 1f else 0.55f).clip(RoundedCornerShape(tk.radiusSm)).clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 0.55.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
    ) { CompositionLocalProvider(LocalContentColor provides tk.muted) { content() } }
}

/** A dialog box like the desktop's `.box` (surface, border, 16px corners, title on top). */
@Composable
internal fun ComposeDialog(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier.fillMaxWidth(0.92f).widthIn(max = 28.rem).clip(shape).background(tk.surface).border(1.dp, tk.border, shape)
                .padding(horizontal = 1.4.rem, vertical = 1.3.rem),
            verticalArrangement = Arrangement.spacedBy(0.7.rem),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = tk.fg, fontWeight = FontWeight.Bold, fontSize = 1.1.remSp, modifier = Modifier.weight(1f))
                ComposeGhost(onDismiss) { TernIcon("close", tr("Close"), size = 18.dp) }
            }
            content()
        }
    }
}

/** A tinted notice (the reader's banner style: margin 0 1.1rem, radius-sm). */
@Composable
private fun Notice(color: Color, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 1.1.rem, vertical = 0.3.rem).clip(shape)
            .background(color.copy(alpha = 0.08f)).border(1.dp, color.copy(alpha = 0.35f), shape)
            .padding(horizontal = 0.8.rem, vertical = 0.6.rem),
        verticalArrangement = Arrangement.spacedBy(0.4.rem),
    ) { content() }
}

/**
 * Composer.svelte's `.warnings` bar: what the send checks found, with fixes where there
 * are any, then "Go back" / "Send anyway".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SendWarnings(
    list: List<SendWarning>,
    senderName: String?,
    onFix: (SendWarning.Typo) -> Unit,
    onOnlySender: (SendWarning) -> Unit,
    onBack: () -> Unit,
    onSendAnyway: () -> Unit,
) {
    val tk = LocalTokens.current
    val amber = hex("#d97706")
    Notice(amber) {
        val icon = when {
            // The reply icon only when every warning is about unanswered questions.
            list.all { it is SendWarning.Asks } -> "reply"
            list.any { it is SendWarning.Typo || it is SendWarning.Big || it is SendWarning.External } -> "contacts"
            else -> "paperclip"
        }
        Row(horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
            TernIcon(icon, null, size = 17.dp, tint = amber)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.35.rem)) {
                list.forEach { w ->
                    val text = when (w) {
                        SendWarning.Attachment -> tr("You mention an attachment, but nothing is attached.")
                        is SendWarning.Typo -> tr("“{address}” looks like a typo.", "address" to w.address)
                        is SendWarning.Big -> tr("You're replying to all {n} people.", "n" to w.count)
                        is SendWarning.External -> tn(
                            "{address} is outside your organisation, and this conversation was internal so far.",
                            "{n} people are outside your organisation, like {address}, and this conversation was internal so far.",
                            w.addresses.size, "address" to w.addresses.firstOrNull(),
                        )
                        is SendWarning.Asks -> tn("You haven't answered: “{ask}”", "You haven't answered {n} things, like “{ask}”", w.asks.size, "ask" to w.asks.firstOrNull())
                        is SendWarning.Name -> tr("You greet {name}, but {name} isn't among the recipients.", "name" to w.name)
                    }
                    Text(text, color = tk.fg, fontSize = 0.9.remSp)
                    when {
                        w is SendWarning.Typo -> TButton(tr("Use {address}", "address" to w.fix), { onFix(w) }, kind = Btn.GHOST, small = true)
                        w is SendWarning.Big && senderName != null ->
                            TButton(tr("Reply to {name} only", "name" to senderName), { onOnlySender(w) }, kind = Btn.GHOST, small = true)
                    }
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(0.5.rem, Alignment.End), modifier = Modifier.fillMaxWidth()) {
            TButton(tr("Go back"), onBack, kind = Btn.SECONDARY, small = true)
            TButton(tr("Send anyway"), onSendAnyway, small = true)
        }
    }
}

/**
 * ReplyCoach.svelte: the questions and requests of the message being answered, ticked off
 * as the reply covers them. "Answer here" quotes one at the caret.
 */
@Composable
internal fun ReplyCoachPanel(asks: List<Ask>, done: (Ask) -> Boolean, who: String, compact: Boolean = false, onToggle: (Ask) -> Unit, onAnswerHere: (Ask) -> Unit) {
    val tk = LocalTokens.current
    val amber = hex("#d97706")
    // Open or folded is remembered (ReplyCoach.svelte's localStorage `KEY`).
    val prefs = remember { dev.tern.beta.TernApp.instance.getSharedPreferences("tern.compose", android.content.Context.MODE_PRIVATE) }
    var open by remember { mutableStateOf(prefs.getBoolean("replyCoachOpen", true)) }
    val turn by androidx.compose.animation.core.animateFloatAsState(if (open) 180f else 0f, label = "chevron")
    val answered = asks.count(done)
    val all = answered == asks.size
    val shape = RoundedCornerShape(tk.radiusSm)
    // While writing: one line with the next open ask (Answer here), the count, and a tap to see all.
    var peek by remember(compact) { mutableStateOf(false) }
    if (compact && !peek) {
        val next = asks.firstOrNull { !done(it) }
        Row(
            Modifier.fillMaxWidth().padding(start = 1.rem, end = 1.rem, bottom = 0.3.rem).clip(shape)
                .background((if (all) tk.ok else amber).copy(alpha = 0.05f)).border(1.dp, (if (all) tk.ok else amber).copy(alpha = 0.35f), shape)
                .clickable { peek = true }.padding(start = 0.75.rem, end = 0.3.rem, top = 0.15.rem, bottom = 0.15.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem),
        ) {
            TernIcon(if (all) "check" else "sparkle", tr("Reply coach"), size = 14.dp, tint = if (all) tk.ok else amber)
            Text(next?.text ?: tr("all answered"), color = if (next == null) tk.muted else tk.fg, fontSize = 0.85.remSp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(vertical = 0.3.rem))
            Text("$answered/${asks.size}", color = tk.muted, fontSize = 0.8.remSp)
            if (next != null) TButton(tr("Answer here"), { onAnswerHere(next) }, kind = Btn.GHOST, small = true)
        }
        return
    }
    Column(
        Modifier.fillMaxWidth().padding(start = 1.rem, end = 1.rem, top = 0.2.rem, bottom = 0.4.rem).clip(shape)
            .background((if (all) tk.ok else amber).copy(alpha = 0.05f)).border(1.dp, (if (all) tk.ok else amber).copy(alpha = 0.35f), shape),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open; prefs.edit().putBoolean("replyCoachOpen", open).apply() }.padding(horizontal = 0.75.rem, vertical = 0.5.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem),
        ) {
            TernIcon(if (all) "check" else "sparkle", null, size = 15.dp, tint = if (all) tk.ok else amber)
            Text(tr("Reply coach"), color = tk.fg, fontWeight = FontWeight.Bold, fontSize = 0.88.remSp)
            Text(
                tn("{name} asked {n} thing", "{name} asked {n} things", asks.size, "name" to who) + " · " +
                    (if (all) tr("all answered") else tn("{n} answered", "{n} answered", answered)),
                color = tk.muted, fontSize = 0.85.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Box(Modifier.graphicsLayer { rotationZ = turn }) { TernIcon("chevron", null, size = 14.dp, tint = tk.muted) }
        }
        if (open) {
            Column(Modifier.padding(start = 0.75.rem, end = 0.75.rem, bottom = 0.5.rem), verticalArrangement = Arrangement.spacedBy(0.35.rem)) {
                asks.forEach { a ->
                    val ok = done(a)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        Box(
                            Modifier.size(18.dp).clip(RoundedCornerShape(5.dp))
                                .then(if (ok) Modifier.background(tk.ok) else Modifier.border(1.dp, tk.muted.copy(alpha = 0.6f), RoundedCornerShape(5.dp)))
                                .clickable { onToggle(a) },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (ok) TernIcon("check", tr("Answered: {ask}", "ask" to a.text), size = 12.dp, tint = Color.White)
                        }
                        Text(
                            if (a.kind == AskKind.QUESTION) tr("Question") else tr("Request"),
                            color = tk.faint, fontSize = 0.75.remSp, fontWeight = FontWeight.SemiBold,
                        )
                        Text(a.text, color = if (ok) tk.muted else tk.fg, fontSize = 0.88.remSp, modifier = Modifier.weight(1f))
                        if (!ok) TButton(tr("Answer here"), { onAnswerHere(a) }, kind = Btn.GHOST, small = true)
                    }
                }
            }
        }
    }
}

/** Composer.svelte's `.merge-bar`: placeholders to insert, and where first names come from. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MergeBar(count: Int, onInsert: (String) -> Unit) {
    val tk = LocalTokens.current
    val fields = if (I18n.lang.value == "nl") listOf("{voornaam}" to "First name", "{naam}" to "Name", "{e-mail}" to "Email address")
    else listOf("{first name}" to "First name", "{name}" to "Name", "{email}" to "Email address")
    Column(Modifier.fillMaxWidth().padding(vertical = 0.4.rem), verticalArrangement = Arrangement.spacedBy(0.3.rem)) {
        FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(0.3.rem)) {
            Text(tn("{n} personal copy: insert", "{n} personal copies: insert", count), color = tk.muted, fontSize = 0.88.remSp,
                modifier = Modifier.align(Alignment.CenterVertically))
            fields.forEach { (f, label) -> TButton(f, { onInsert(f) }, kind = Btn.GHOST, small = true, contentDescription = tr(label)) }
        }
        Text(tr("First names come from your contacts or the name in the address; when unknown, the placeholder stays empty."),
            color = tk.faint, fontSize = 0.8.remSp)
    }
}

/** ProposeTimes.svelte: free times from my calendars, the chosen ones inserted as a list. */
@Composable
internal fun ProposeTimesDialog(onInsert: (String) -> Unit, onClose: () -> Unit) {
    val tk = LocalTokens.current
    val lengths = listOf(30, 60, 90, 120)
    var minutes by remember { mutableStateOf(60) }
    var slots by remember { mutableStateOf<List<Long>?>(null) }
    var picked by remember { mutableStateOf<List<Long>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(minutes) {
        slots = null
        try {
            val s = ComposeExtras.freeTimes(minutes * 60L, 6)
            slots = s
            picked = s.take(3)
        } catch (e: Exception) { error = composeError(e) }
    }
    val zone = ZoneId.systemDefault()
    val day = DateTimeFormatter.ofPattern("EEEE d MMMM", I18n.locale)
    val hm = DateTimeFormatter.ofPattern("HH:mm", I18n.locale)
    fun at(s: Long) = Instant.ofEpochSecond(s).atZone(zone)
    fun label(s: Long) = tr("{day}, {start} – {end}", "day" to at(s).format(day), "start" to at(s).format(hm), "end" to at(s + minutes * 60L).format(hm))
    fun esc(s: String) = org.jsoup.nodes.Entities.escape(s)
    ComposeDialog(tr("Propose times"), onClose) {
        Text(tr("Free times in your calendar (working hours, next three weeks). Pick the ones to offer."), color = tk.muted, fontSize = 0.9.remSp)
        Row(Modifier.hintScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(0.3.rem)) {
            lengths.forEach { m ->
                val text = when {
                    m < 60 -> "$m min"
                    m % 60 != 0 -> tr("{h} h {m} min", "h" to m / 60, "m" to m % 60)
                    else -> tn("{n} hour", "{n} hours", m / 60)
                }
                TButton(text, { minutes = m }, kind = if (minutes == m) Btn.PRIMARY else Btn.SECONDARY, small = true)
            }
        }
        when {
            error != null -> Text(error!!, color = tk.danger, fontSize = 0.9.remSp)
            slots == null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(tr("Looking for free times…"), color = tk.muted)
            }
            slots!!.isEmpty() -> Text(tr("No free time found in the next three weeks."), color = tk.muted)
            else -> Column {
                slots!!.forEach { s ->
                    val on = s in picked
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable {
                            picked = if (on) picked - s else (picked + s).sorted()
                        }.padding(vertical = 0.45.rem, horizontal = 0.3.rem),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem),
                    ) {
                        Box(
                            Modifier.size(18.dp).clip(RoundedCornerShape(4.dp))
                                .then(if (on) Modifier.background(tk.accent) else Modifier.border(1.dp, tk.muted.copy(alpha = 0.6f), RoundedCornerShape(4.dp))),
                            contentAlignment = Alignment.Center,
                        ) { if (on) TernIcon("check", null, size = 12.dp, tint = Color.White) }
                        Text(label(s), color = tk.fg)
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            TButton(tn("Insert {n} time", "Insert {n} times", picked.size), {
                if (picked.isEmpty()) return@TButton
                val items = picked.joinToString("") { "<li>${esc(label(it))}</li>" }
                val intro = if (picked.size == 1) tr("Would this time suit you?") else tr("Would one of these times suit you?")
                onInsert("<p>${esc(intro)}</p><ul>$items</ul><p>${esc(tr("Times in {zone}.", "zone" to zone.id))}</p>")
                onClose()
            }, enabled = picked.isNotEmpty())
            TButton(tr("Cancel"), onClose, kind = Btn.SECONDARY)
        }
    }
}

/**
 * FilePicker.svelte: files from the cached Files tree of an own account to attach.
 * [onPick] gets the account and the chosen files.
 */
@Composable
internal fun FilesPickerDialog(initialAccount: String, onPick: (String, List<FileNode>) -> Unit, onCancel: () -> Unit) {
    val tk = LocalTokens.current
    val app = dev.tern.beta.TernApp.instance
    val accountsList by app.db.accounts().all().collectAsState(emptyList())
    val accounts = remember(accountsList) { Files.fileAccounts(accountsList) }
    var account by remember { mutableStateOf<String?>(null) }
    val acc = account ?: accounts.firstOrNull { it.key == initialAccount }?.key ?: accounts.firstOrNull()?.key
    val nodes by remember(acc) { if (acc == null) kotlinx.coroutines.flow.flowOf(emptyList()) else Files.watch(acc) }.collectAsState(emptyList())
    var folder by remember(acc) { mutableStateOf<String?>(null) }
    var chosen by remember(acc) { mutableStateOf<Set<String>>(emptySet()) }
    val byId = remember(nodes) { nodes.associateBy { it.id } }
    val here = remember(nodes, folder) {
        nodes.filter { it.parentId == folder && !(it.parentId == null && it.isFolder && it.name == dev.tern.core.settings.SETTINGS_FOLDER) }
            .sortedWith(compareBy({ !it.isFolder }, { it.name.lowercase() }))
    }
    ComposeDialog(tr("Attach from Files"), onCancel) {
        if (accounts.size > 1) {
            Row(Modifier.hintScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(0.3.rem)) {
                accounts.forEach { a ->
                    TButton(a.displayName.ifBlank { a.username }, { account = a.key }, kind = if (a.key == acc) Btn.PRIMARY else Btn.SECONDARY, small = true)
                }
            }
        }
        if (folder != null) {
            val path = Files.pathOf(byId, folder!!)
            Row(Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable { folder = byId[folder!!]?.parentId }.padding(0.3.rem),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
                TernIcon("left", null, size = 15.dp, tint = tk.muted)
                Text(path.joinToString(" / ") { it.name }, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val listShape = RoundedCornerShape(tk.radiusSm)
        LazyColumn(Modifier.heightIn(max = 22.rem).fillMaxWidth().border(1.dp, tk.border, listShape).padding(0.3.rem)) {
            if (here.isEmpty()) item { Text(tr("This folder is empty."), color = tk.faint, modifier = Modifier.padding(0.6.rem)) }
            items(here, key = { it.id }) { n ->
                val on = n.id in chosen
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).background(if (on) tk.accentSoft else Color.Transparent)
                        .clickable { if (n.isFolder) folder = n.id else chosen = if (on) chosen - n.id else chosen + n.id }
                        .padding(horizontal = 0.6.rem, vertical = 0.45.rem),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.55.rem),
                ) {
                    TernIcon(if (n.isFolder) "folder" else if (on) "check" else "file", null, size = 17.dp, tint = if (on) tk.accent else tk.fg)
                    Text(n.name, color = tk.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (!n.isFolder) Text(fileSize(n.size), color = tk.muted, fontSize = 0.85.remSp)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            TButton(tr("Attach"), { if (acc != null) onPick(acc, chosen.mapNotNull { byId[it] }) }, enabled = chosen.isNotEmpty())
            TButton(tr("Cancel"), onCancel, kind = Btn.SECONDARY)
        }
    }
}
