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
import dev.tern.core.misc.NotesLocal
import dev.tern.core.misc.NOTES_FILE
import dev.tern.core.misc.FileNode
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.ensureFileFolder
import dev.tern.core.jmap.putFile
import dev.tern.core.jmap.supportsFiles
import dev.tern.core.settings.SETTINGS_FOLDER
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** A conversation note with its account and thread. */
data class ConversationNote(val account: String, val threadId: String, val note: Note)

/**
 * Conversation notes (port of `notes.rs`): the `setting` row `notes:<account>` holds this
 * device's [NotesLocal] (the account's [NotesFile], whether it changed here, the server
 * blob last seen); [NotesSync] keeps it in step with `.tern/notes.json` in the account's
 * Files, like the desktop. Meeting notes (`event:` keys) live here too, hidden from lists.
 */
object Notes {
    private val app get() = TernApp.instance
    private fun key(account: String) = "notes:$account"

    /** Bumped on every change (the reader and the Notes view refresh on it). */
    private val _changed = MutableStateFlow(0)
    val changed: StateFlow<Int> = _changed

    private val localJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** This device's copy (older beta versions stored the bare [NotesFile]). */
    suspend fun local(account: String): NotesLocal {
        val raw = app.db.settings().get(key(account)) ?: return NotesLocal()
        val isLocal = runCatching { (TernJson.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject)?.containsKey("file") == true }.getOrDefault(false)
        if (isLocal) runCatching { localJson.decodeFromString(NotesLocal.serializer(), raw) }.getOrNull()?.let { return it }
        return NotesFile.parse(raw.toByteArray())?.let { NotesLocal(it, dirty = it.entries.isNotEmpty()) } ?: NotesLocal()
    }

    internal suspend fun putLocal(account: String, l: NotesLocal) =
        app.db.settings().put(dev.tern.beta.store.SettingRow(key(account), localJson.encodeToString(NotesLocal.serializer(), l)))

    internal fun bump() { _changed.value++ }

    suspend fun file(account: String): NotesFile = local(account).file

    suspend fun get(account: String, threadId: String): Note? = file(account).entries[threadId]?.takeIf { it.text.isNotEmpty() }

    /** Saves (or with "" deletes) a conversation's (or meeting's) note; uploaded 3 s later. */
    suspend fun set(account: String, threadId: String, text: String, subject: String, emailId: String) {
        NotesSync.mutex.withLock {
            val l = local(account)
            l.file.set(threadId, text, subject, emailId, System.currentTimeMillis())
            l.file.prune(System.currentTimeMillis())
            putLocal(account, l.copy(dirty = true))
        }
        bump()
        NotesSync.schedule(account)
    }

    /** Every non-empty conversation note, newest first. */
    suspend fun all(): List<ConversationNote> = app.db.accounts().list().filter { it.sharedFrom == null }.flatMap { a ->
        file(a.key).entries.filter { (k, n) -> n.text.isNotEmpty() && !k.startsWith("event:") }.map { (k, n) -> ConversationNote(a.key, k, n) }
    }.sortedByDescending { it.note.updated }
}

/**
 * Notes sync with the desktop (port of `notes::check`): when the server file's blob
 * changed, download and merge (newest edit per conversation wins); when this device
 * changed something, upload the merged file. Run after file syncs, with the settings
 * sync, and 3 s after an edit (debounced per account).
 */
object NotesSync {
    private const val MAX_FILE = 4 * 1024 * 1024
    private val app get() = TernApp.instance
    internal val mutex = kotlinx.coroutines.sync.Mutex()
    private val jobs = HashMap<String, kotlinx.coroutines.Job>()

    /** Upload after 3 s without further edits. */
    fun schedule(account: String) {
        synchronized(jobs) {
            jobs[account]?.cancel()
            jobs[account] = app.scope.launch {
                kotlinx.coroutines.delay(3000)
                runCatching { check(account) }.onFailure { dev.tern.beta.sync.SyncEngine.log("notes sync: ${it.message}") }
            }
        }
    }

    /** Every own account (called from the app's settings-sync loop and after file syncs). */
    suspend fun checkAll() {
        for (a in app.db.accounts().list().filter { it.sharedFrom == null }) {
            runCatching { check(a.key) }.onFailure { dev.tern.beta.sync.SyncEngine.log("notes sync: ${it.message}") }
        }
    }

    suspend fun check(account: String) {
        val row = app.db.accounts().get(account) ?: return
        if (row.sharedFrom != null) return
        val engine = app.accounts.engine(account) ?: return
        val client = engine.client
        if (!client.supportsFiles()) return
        // The tree must be cached first (else "no file" would mean "not synced yet").
        if (app.db.mail().state(account, "FileNode") == null) return
        val nodes = app.db.objects().list(account, "file").mapNotNull { r ->
            r.data?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() }
        }
        val folder = nodes.firstOrNull { it.parentId == null && it.isFolder && it.name == SETTINGS_FOLDER }
        val file = folder?.let { f -> nodes.firstOrNull { it.parentId == f.id && !it.isFolder && it.name == NOTES_FILE } }
        var merged = false
        mutex.withLock {
            var l = Notes.local(account)
            val blob = file?.blobId
            if (blob != null && blob != l.seenBlob) {
                val bytes = client.download(blob, NOTES_FILE, "application/json")
                if (bytes.size > MAX_FILE) return
                var dirty = l.dirty
                NotesFile.parse(bytes)?.let { remote ->
                    merged = l.file.merge(remote)
                    // Ours has something the server's file lacks: upload.
                    if (remote.copy().merge(l.file)) dirty = true
                }
                l = l.copy(seenBlob = blob, dirty = dirty)
            } else if (file == null && l.file.entries.isNotEmpty()) l = l.copy(dirty = true)
            if (l.dirty) {
                l.file.prune(System.currentTimeMillis())
                val parent = folder?.id ?: client.ensureFileFolder(null, SETTINGS_FOLDER)
                client.putFile(parent, NOTES_FILE, file?.id, l.file.toBytes(), "application/json")
                // The new blob comes with the next tree refresh; merging it then changes nothing.
                l = l.copy(dirty = false)
                app.accounts.wake(account)
            }
            Notes.putLocal(account, l)
        }
        if (merged) Notes.bump()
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

