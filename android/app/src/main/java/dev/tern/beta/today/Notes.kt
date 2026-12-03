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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.ensureFileFolder
import dev.tern.core.jmap.putFile
import dev.tern.core.jmap.supportsFiles
import dev.tern.core.misc.FileNode
import dev.tern.core.misc.NOTES_FILE
import dev.tern.core.misc.NotesLocal
import dev.tern.core.settings.SETTINGS_FOLDER

/** A conversation note with its account and thread. */
data class ConversationNote(val account: String, val threadId: String, val note: Note)

/**
 * Conversation notes (port of `notes.rs`): the `setting` row `notes:<account>` holds this
 * device's [NotesLocal] (the account's [NotesFile] + sync state). Accounts with Files share
 * them with the desktop app through `.tern/notes.json`: merged per conversation, newest edit
 * wins; local edits upload after 3 s. Accounts without Files keep notes on the device.
 * Meeting notes (`event:` keys) are left out of the lists.
 */
object Notes {
    private val app get() = TernApp.instance
    private fun key(account: String) = "notes:$account"
    private const val DEBOUNCE_MS = 3_000L
    private const val RETRY_MS = 5 * 60_000L
    private const val MAX_FILE = 4 * 1024 * 1024

    /** Bumped on every change (the reader and the Notes view refresh on it). */
    private val _changed = MutableStateFlow(0)
    val changed: StateFlow<Int> = _changed
    private val mutex = Mutex()
    private val uploads = java.util.concurrent.ConcurrentHashMap<String, Job>()

    private suspend fun local(account: String): NotesLocal {
        val raw = app.db.settings().get(key(account)) ?: return NotesLocal()
        runCatching { TernJson.decodeFromString(NotesLocal.serializer(), raw) }.getOrNull()?.let { return it }
        // Kept before notes were synced: the bare file.
        return NotesLocal(file = NotesFile.parse(raw.toByteArray()) ?: NotesFile(), dirty = true)
    }

    private suspend fun saveLocal(account: String, l: NotesLocal) =
        app.db.settings().put(dev.tern.beta.store.SettingRow(key(account), TernJson.encodeToString(NotesLocal.serializer(), l)))

    suspend fun file(account: String): NotesFile = local(account).file

    suspend fun get(account: String, threadId: String): Note? = file(account).entries[threadId]?.takeIf { it.text.isNotEmpty() }

    /** Saves (or with "" deletes) a conversation's note; uploads after a pause. */
    suspend fun set(account: String, threadId: String, text: String, subject: String, emailId: String) {
        mutex.withLock {
            val l = local(account)
            l.file.set(threadId, text, subject, emailId, System.currentTimeMillis())
            l.file.prune(System.currentTimeMillis())
            saveLocal(account, l.copy(dirty = true))
        }
        _changed.value++
        uploads.remove(account)?.cancel()
        uploads[account] = app.scope.launch { delay(DEBOUNCE_MS); runCatching { check(account) } }
    }

    /** Every non-empty conversation note, newest first. */
    suspend fun all(): List<ConversationNote> = app.db.accounts().list().flatMap { a ->
        file(a.key).entries.filter { (k, n) -> n.text.isNotEmpty() && !k.startsWith("event:") }.map { (k, n) -> ConversationNote(a.key, k, n) }
    }.sortedByDescending { it.note.updated }

    /** Every own account (after syncs, and now and then). */
    suspend fun checkAll() {
        for (a in app.db.accounts().list()) if (a.sharedFrom == null) runCatching { check(a.key) }
            .onFailure { dev.tern.beta.sync.SyncEngine.log("notes sync: ${it.message}") }
    }

    /**
     * The account is online or its files changed (or a local edit waited): merge in the
     * server's notes when its file changed, and send ours when dirty (port of `notes::check`).
     */
    suspend fun check(account: String) {
        val acc = app.db.accounts().get(account) ?: return
        if (acc.sharedFrom != null) return
        val engine = app.accounts.engine(account) ?: return // offline: a dirty copy waits
        val client = engine.client
        if (!client.supportsFiles()) return
        // The tree must be cached first (else a file we haven't read would be replaced).
        if (app.db.mail().state(account, "FileNode") == null) return
        var changedHere = false
        mutex.withLock {
            val nodes = app.db.objects().list(account, "file").mapNotNull { r -> r.data?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() } }
            val folder = nodes.firstOrNull { it.parentId == null && it.isFolder && it.name == SETTINGS_FOLDER }
            val file = folder?.let { f -> nodes.firstOrNull { it.parentId == f.id && !it.isFolder && it.name == NOTES_FILE } }
            var l = local(account)
            val blob = file?.blobId
            if (blob != null && blob != l.seenBlob) {
                val bytes = client.download(blob, NOTES_FILE, "application/json")
                if (bytes.size > MAX_FILE) return
                NotesFile.parse(bytes)?.let { remote ->
                    changedHere = l.file.merge(remote)
                    // Ours has more than the server's when we changed something it lacks.
                    if (remote.copy().merge(l.file)) l = l.copy(dirty = true)
                }
                l = l.copy(seenBlob = blob)
            } else if (file == null && l.file.entries.isNotEmpty()) l = l.copy(dirty = true)
            if (l.dirty) {
                l.file.prune(System.currentTimeMillis())
                try {
                    val parent = folder?.id ?: client.ensureFileFolder(null, SETTINGS_FOLDER)
                    client.putFile(parent, NOTES_FILE, file?.id, l.file.toBytes(), "application/json")
                    // The new blob comes back with the next tree sync; the old one counts as seen.
                    l = l.copy(dirty = false)
                    app.accounts.wake(account)
                } catch (e: Exception) {
                    dev.tern.beta.sync.SyncEngine.log("notes sync: upload failed: ${e.message}")
                    app.scope.launch { delay(RETRY_MS); runCatching { check(account) } }
                }
            }
            saveLocal(account, l)
        }
        if (changedHere) _changed.value++
    }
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

    ViewScaffold(tr("Notes"), nav, subtitle = tr("Your private notes on conversations. Only you see them; they're kept in your Files.")) {
        item {
            Field(
                query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 10.dp), singleLine = true,
                placeholder = { Text(tr("Search notes")) }, leadingIcon = { TernIcon("search", null, size = 16.dp, tint = LocalTokens.current.faint) },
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
                Field(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 140.dp), placeholder = { Text(tr("A note for yourself about this conversation…")) })
                Spacer(Modifier.height(6.dp))
                Text(tr("Only you see this. It's kept in your Files, so your other devices have it too."), fontSize = 12.sp, color = LocalTokens.current.muted)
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

