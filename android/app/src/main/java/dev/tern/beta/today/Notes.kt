package dev.tern.beta.today

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import dev.tern.beta.ui.*
import dev.tern.core.misc.Note
import dev.tern.core.misc.NotesFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** A conversation note with its account and thread. */
data class ConversationNote(val account: String, val threadId: String, val note: Note)

/**
 * Conversation notes (port of `notes.rs`), kept on this device for now: the `setting`
 * row `notes:<account>` holds the account's [NotesFile] JSON (`.tern/notes.json` in Files
 * is the desktop's; syncing it comes later). Meeting notes (`event:` keys) are left out.
 */
object Notes {
    private val app get() = TernApp.instance
    private fun key(account: String) = "notes:$account"

    /** Bumped on every change (the reader and the Notes view refresh on it). */
    private val _changed = MutableStateFlow(0)
    val changed: StateFlow<Int> = _changed

    suspend fun file(account: String): NotesFile =
        app.db.settings().get(key(account))?.let { NotesFile.parse(it.toByteArray()) } ?: NotesFile()

    suspend fun get(account: String, threadId: String): Note? = file(account).entries[threadId]?.takeIf { it.text.isNotEmpty() }

    /** Saves (or with "" deletes) a conversation's note. */
    suspend fun set(account: String, threadId: String, text: String, subject: String, emailId: String) {
        val f = file(account)
        f.set(threadId, text, subject, emailId, System.currentTimeMillis())
        f.prune(System.currentTimeMillis())
        app.db.settings().put(dev.tern.beta.store.SettingRow(key(account), f.toBytes().toString(Charsets.UTF_8)))
        _changed.value++
    }

    /** Every non-empty conversation note, newest first. */
    suspend fun all(): List<ConversationNote> = app.db.accounts().list().flatMap { a ->
        file(a.key).entries.filter { (k, n) -> n.text.isNotEmpty() && !k.startsWith("event:") }.map { (k, n) -> ConversationNote(a.key, k, n) }
    }.sortedByDescending { it.note.updated }
}

/** Mail › Notes: every conversation note, searchable. */
@Composable
fun NotesScreen(nav: Nav) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var notes by remember { mutableStateOf<List<ConversationNote>?>(null) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<ConversationNote?>(null) }
    val changed by Notes.changed.collectAsState()
    LaunchedEffect(changed) { notes = Notes.all() }

    ViewScaffold(tr("Notes"), nav, subtitle = tr("Your private notes on conversations. Only you see them; they're kept on this device.")) {
        item {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 10.dp), singleLine = true,
                placeholder = { Text(tr("Search notes")) }, leadingIcon = { TernIcon("search", null, size = 18.dp) },
                shape = RoundedCornerShape(tk.radius),
            )
        }
        val list = notes
        if (list == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val shown = list.filter { n -> words.all { w -> n.note.text.lowercase().contains(w) || n.note.subject.lowercase().contains(w) } }
        if (list.isEmpty()) item { Calm("note", tr("No notes yet. Open a conversation and use the note button to add one.")) }
        else if (shown.isEmpty()) item { Calm("search", tr("No notes match.")) }
        else item { Muted(tn("{n} note", "{n} notes", shown.size), Modifier.padding(start = 4.dp, bottom = 6.dp)) }
        for (n in shown) item(key = n.account + n.threadId) {
            Column(
                Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(tk.radius)).background(tk.paneBg)
                    .clickable { editing = n }.padding(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TernIcon("note", null, size = 16.dp, tint = tk.accent)
                    Spacer(Modifier.width(8.dp))
                    Text(n.note.subject.ifBlank { tr("(no subject)") }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Muted(shortDate(n.note.updated / 1000))
                }
                Text(n.note.text, Modifier.padding(top = 4.dp), maxLines = 6, overflow = TextOverflow.Ellipsis)
                Row {
                    Ghost(tr("Open conversation"), "mail") {
                        scope.launch {
                            val email = n.note.emailId.takeIf { it.isNotEmpty() }
                                ?: TernApp.instance.db.mail().threadEmails(n.account, n.threadId).lastOrNull()?.id
                            if (email == null) nav.toast(tr("This conversation isn't on this device yet"))
                            else nav.openMail(n.account, email, n.threadId)
                        }
                    }
                    Ghost(tr("Edit note"), "compose", color = tk.muted) { editing = n }
                }
            }
        }
    }

    editing?.let { n -> NoteDialog(n.note.text, onDismiss = { editing = null }) { text ->
        editing = null
        scope.launch { Notes.set(n.account, n.threadId, text, n.note.subject, n.note.emailId) }
    } }
}

/** Edit a note ("" deletes it). Public so the reader can use it too. */
@Composable
fun NoteDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Note")) },
        text = {
            Column {
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 140.dp), placeholder = { Text(tr("A note for yourself about this conversation…")) })
                Spacer(Modifier.height(6.dp))
                Text(tr("Only you see this. It's kept on this device."), fontSize = 12.sp, color = LocalTokens.current.muted)
            }
        },
        confirmButton = { TextButton({ onSave(text) }) { Text(tr("Save")) } },
        dismissButton = {
            Row {
                if (initial.isNotEmpty()) TextButton({ onSave("") }) { Text(tr("Delete note"), color = LocalTokens.current.danger) }
                TextButton(onDismiss) { Text(tr("Cancel")) }
            }
        },
    )
}

