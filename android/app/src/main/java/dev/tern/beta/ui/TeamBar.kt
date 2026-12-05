package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.pages.Btn
import dev.tern.beta.settings.pages.ErrorLine
import dev.tern.beta.settings.pages.Field
import dev.tern.beta.settings.pages.Kind
import dev.tern.core.jmap.*
import dev.tern.core.mail.ASSIGNED_PREFIX
import dev.tern.core.mail.REPLYING_PREFIX
import dev.tern.core.mail.TEAM_NOTE
import dev.tern.core.mail.assignedKeyword
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.launch

/*
 * Team inbox (port of TeamBar.svelte + team.rs + the "is replying" marks of MailView):
 * who a conversation is assigned to (`$assigned:<address>`, one at a time), internal team
 * notes (messages imported into the conversation, shown dashed), and "X started replying".
 * Shown in shared accounts, or wherever a conversation is assigned or has notes.
 */

/** A team note: Tern's own message in the conversation (`$tern-note`). */
fun isTeamNote(e: FullEmail) = e.has(TEAM_NOTE)

object Team {
    private val app get() = TernApp.instance

    /** "is replying" marks are ignored after this long (seconds): a crash leaves them behind. */
    const val REPLYING_FRESH = 30 * 60

    /** My address: the login of the account (its parent's, for a shared one). */
    suspend fun me(account: String): String {
        val a = app.db.accounts().get(account) ?: return ""
        val p = a.sharedFrom?.let { app.db.accounts().get(it) } ?: a
        return p.username
    }

    /** Own login addresses, lower case (my own marks aren't shown). */
    suspend fun ownLogins(): List<String> = app.db.accounts().list().filter { it.sharedFrom == null }.map { it.username.lowercase() }

    /** Someone else writing a reply (fresh marks only): their address and when they started. */
    fun replyingBy(keywords: Collection<String>, mine: List<String>, now: Long = System.currentTimeMillis() / 1000): Pair<String, Long>? {
        for (k in keywords) {
            if (!k.lowercase().startsWith(REPLYING_PREFIX)) continue
            val rest = k.substring(REPLYING_PREFIX.length)
            val stamp = rest.substringBefore(':').toLongOrNull() ?: continue
            val who = rest.substringAfter(':', "")
            if (who.isNotEmpty() && now - stamp < REPLYING_FRESH && who.lowercase() !in mine) return who to stamp
        }
        return null
    }

    /** Adds an internal note to the conversation [threadId] in [mailboxId] (online only). */
    suspend fun addNote(account: String, threadId: String, mailboxId: String, text: String) {
        val t = text.trim()
        if (t.isEmpty() || t.length > 20_000) throw JmapException.Rejected("invalidInput", "a team note needs some text (at most 20,000 characters)")
        val acc = app.db.accounts().get(account) ?: throw JmapException.Network("you're offline: connect to add a team note")
        val client = app.accounts.engine(account)?.client ?: throw JmapException.Network("you're offline: connect to add a team note")
        val cached = app.db.mail().threadEmails(account, threadId)
        val assigned = cached.flatMap { it.labels.split(',') }.filter { it.lowercase().startsWith(ASSIGNED_PREFIX) }.distinct()
        val ctx = client.noteContext(cached.map { it.id })
        val bytes = java.security.SecureRandom().let { r -> ByteArray(12).also(r::nextBytes) }
        val raw = teamNoteMessage(me(account), t, ctx, System.currentTimeMillis() / 1000, bytes.joinToString("") { "%02x".format(it) })
        // No uploads into another user's account: upload through my own, import into the shared one.
        val uploader = acc.sharedFrom?.let { app.accounts.engine(it)?.client ?: throw JmapException.Network("you're offline: connect to add a team note") } ?: client
        val blob = uploader.upload(raw.toByteArray(Charsets.UTF_8), "message/rfc822", uploader.accountId)
        client.importTeamNote(blob.blobId, mailboxId, assigned, ctx.newestReceivedAt.takeIf { it > 0 }?.minus(1))
        app.accounts.wake(account)
    }

    private data class Mark(val row: Row, val mailbox: String?, val keyword: String)
    private var mark: Mark? = null

    /** A reply started in a shared folder: tell colleagues (`$tern-replying:<unix>:<me>`). */
    suspend fun startReply(row: Row, mailbox: String?, mode: String) {
        endReply()
        if (mode != "reply" && mode != "replyAll" || mailbox == null) return
        if (app.db.accounts().get(row.account)?.sharedFrom == null) return
        val me = me(row.account).lowercase().ifEmpty { return }
        val keyword = "$REPLYING_PREFIX${System.currentTimeMillis() / 1000}:$me"
        mark = Mark(row, mailbox, keyword)
        runCatching { MailData.act(row, "label", mailbox, target = keyword) }
    }

    /** The reply is sent or closed: take the mark off. */
    suspend fun endReply() {
        val m = mark ?: return
        mark = null
        runCatching { MailData.act(m.row, "unlabel", m.mailbox, target = m.keyword) }
    }

    /** One assignee at a time: the old ones off, then the new one on (null = unassign). */
    suspend fun assign(row: Row, mailbox: String?, current: List<String>, to: String?) {
        for (k in current.filter { it.lowercase().startsWith(ASSIGNED_PREFIX) }) MailData.act(row, "unlabel", mailbox, target = k)
        to?.let(::assignedKeyword)?.let { MailData.act(row, "label", mailbox, target = it) }
    }
}

/**
 * The team part of the reader, under the subject: the assignment bar (shared accounts, or
 * when assigned / noted), someone else replying, and the team notes.
 */
@Composable
fun TeamSection(row: Row, mailbox: String?, emails: List<FullEmail>) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    // Back from the composer: a reply mark of mine is taken off.
    LaunchedEffect(Unit) { Team.endReply() }
    val shared by produceState(false, row.account) { value = app.db.accounts().get(row.account)?.sharedFrom != null }
    val me by produceState("", row.account) { value = Team.me(row.account) }
    val mine by produceState(emptyList<String>()) { value = Team.ownLogins() }
    val keywords = remember(emails) { emails.flatMap { it.keywords }.distinct() }
    var assignee by remember(emails) {
        mutableStateOf(keywords.firstNotNullOfOrNull { k -> k.lowercase().takeIf { it.startsWith(ASSIGNED_PREFIX) }?.removePrefix(ASSIGNED_PREFIX) })
    }
    val notes = remember(emails) { emails.filter(::isTeamNote).sortedBy { it.receivedAt } }
    val replying = remember(keywords, mine) { Team.replyingBy(keywords, mine) }
    var picking by remember { mutableStateOf(false) }
    var who by remember { mutableStateOf("") }
    var writing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var added by remember(emails) { mutableStateOf<List<String>>(emptyList()) }

    fun assignTo(to: String?) {
        val current = keywords.filter { it.lowercase().startsWith(ASSIGNED_PREFIX) } + listOfNotNull(assignee?.let(::assignedKeyword))
        assignee = to?.trim()?.lowercase()
        scope.launch { Team.assign(row, mailbox, current.distinct(), to) }
    }

    val show = (shared || assignee != null || notes.isNotEmpty()) && mailbox != null
    Column(Modifier.fillMaxWidth().padding(top = 0.5.rem)) {
        if (show) Column(Modifier.padding(horizontal = 1.rem).padding(bottom = 0.6.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(0.2.rem), verticalArrangement = Arrangement.spacedBy(0.2.rem), itemVerticalAlignment = Alignment.CenterVertically) {
                TernIcon("user", null, size = 15.dp, tint = tk.muted)
                Spacer(Modifier.width(0.3.rem))
                val isMine = assignee != null && assignee.equals(me, ignoreCase = true)
                Text(
                    when {
                        assignee == null -> tr("Not assigned")
                        isMine -> tr("Assigned to you")
                        else -> tr("Assigned to {name}", "name" to assignee)
                    },
                    fontSize = 0.88.remSp, modifier = Modifier.padding(end = 0.3.rem),
                )
                if (!isMine && me.isNotEmpty()) Btn(tr("Assign to me"), { assignTo(me) }, kind = Kind.GHOST, small = true)
                Btn(tr("Assign…"), { picking = !picking }, kind = Kind.GHOST, small = true)
                if (assignee != null) Btn(tr("Unassign"), { assignTo(null) }, kind = Kind.GHOST, small = true)
                Btn(tr("Team note"), { writing = !writing }, kind = Kind.GHOST, small = true, icon = "note")
            }
            if (picking) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
                Field(who, { who = it }, Modifier.weight(1f), placeholder = tr("Colleague's address"), keyboard = androidx.compose.ui.text.input.KeyboardType.Email)
                Btn(tr("Assign"), { if (who.contains('@')) { assignTo(who); picking = false; who = "" } }, enabled = who.contains('@'), small = true)
            }
            if (writing) Column(verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
                Field(note, { note = it }, Modifier.fillMaxWidth(), placeholder = tr("A note for your team (everyone with access to this folder sees it)…"), singleLine = false, minLines = 3)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.3.rem), itemVerticalAlignment = Alignment.CenterVertically) {
                    Btn(tr("Add note"), {
                        val text = note
                        busy = true; error = null
                        scope.launch {
                            try {
                                Team.addNote(row.account, row.summary.threadId, mailbox!!, text)
                                added = added + text.trim()
                                note = ""; writing = false
                            } catch (e: Exception) {
                                error = translateMessage(e.message ?: e.javaClass.simpleName)
                            } finally {
                                busy = false
                            }
                        }
                    }, enabled = !busy && note.isNotBlank(), small = true)
                    Btn(tr("Cancel"), { writing = false; note = "" }, kind = Kind.SECONDARY, small = true)
                    Text(tr("Other mail programs show it as a message from you."), color = tk.muted, fontSize = 0.82.remSp)
                }
            }
            ErrorLine(error)
        }
        replying?.let { (name, at) ->
            val n = maxOf(1, ((System.currentTimeMillis() / 1000 - at) / 60.0).let(Math::round).toInt())
            Row(
                Modifier.padding(horizontal = 1.1.rem).padding(bottom = 0.6.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f))
                    .background(Color(0xFFD97706).copy(alpha = 0.12f)).padding(horizontal = 0.8.rem, vertical = 0.4.rem),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem),
            ) {
                TernIcon("compose", null, size = 15.dp, tint = Color(0xFFD97706))
                Text(tr("{name} started replying {n} minutes ago.", "name" to name, "n" to n), fontSize = 0.87.remSp)
            }
        }
        for (n in notes) TeamNote(n.from.firstOrNull()?.display ?: "", n.preview, shortDate(n.sentAt ?: n.receivedAt))
        // Just added (the sync brings the real one into the conversation).
        for (t in added) TeamNote(me, t, "")
    }
}

/** The keyword of the "Assigned to me" view (null without shared accounts). */
fun assignedToMeKeyword(accounts: List<dev.tern.beta.store.AccountRow>): String? {
    if (accounts.none { it.sharedFrom != null }) return null
    return accounts.firstOrNull { it.sharedFrom == null }?.username?.let(::assignedKeyword)
}

/** A team note: dashed amber box, "Team note by X" and its text. */
@Composable
private fun TeamNote(by: String, text: String, date: String) {
    val tk = LocalTokens.current
    val amber = Color(0xFFEAB308)
    val r = tk.radius * 0.55f
    Row(
        Modifier.padding(horizontal = 1.rem).padding(bottom = 0.6.rem).fillMaxWidth()
            .drawBehind {
                val cr = CornerRadius(r.toPx())
                drawRoundRect(amber.copy(alpha = 0.08f), cornerRadius = cr)
                drawRoundRect(
                    amber.copy(alpha = 0.55f), cornerRadius = cr,
                    style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
                )
            }
            .padding(horizontal = 0.75.rem, vertical = 0.5.rem),
        horizontalArrangement = Arrangement.spacedBy(0.5.rem),
    ) {
        TernIcon("note", null, size = 15.dp, tint = Color(0xFFCA8A04), modifier = Modifier.padding(top = 0.15.rem))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(tr("Team note by {name}", "name" to by)) }
                append(" ")
                append(text)
            },
            modifier = Modifier.weight(1f),
        )
        if (date.isNotEmpty()) Text(date, color = tk.muted, fontSize = 0.8.remSp)
    }
}
