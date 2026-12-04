package dev.tern.beta.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.pages.Field
import dev.tern.beta.store.AccountRow
import dev.tern.beta.store.MailboxRow
import dev.tern.beta.sync.ConnState
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.createMailbox
import dev.tern.core.jmap.destroyMailboxes
import dev.tern.core.jmap.renameMailbox
import dev.tern.core.model.MailboxRights
import kotlinx.coroutines.launch

/**
 * Folder management (port of src-tauri/src/folders.rs + Sidebar.svelte's folder menu): online
 * `Mailbox/set` calls, then the folder list is pulled again. Role folders can't be renamed or
 * deleted; a deleted folder takes its subfolders (deepest first) and their mail along.
 */
object Folders {
    private val app get() = TernApp.instance

    /** Known rights decide; unknown ones mean read-only in a shared account. */
    fun rights(account: AccountRow?, m: MailboxRow): MailboxRights =
        m.rights?.let { runCatching { TernJson.decodeFromString<MailboxRights>(it) }.getOrNull() }
            ?: if (account?.sharedFrom != null) MailboxRights(maySetSeen = true, mayCreateChild = false, mayRename = false, mayDelete = false) else MailboxRights()

    /** The folder and everything below it, deepest first. */
    fun subtree(boxes: List<MailboxRow>, id: String): List<String> {
        val out = mutableListOf<Pair<String, Int>>()
        fun walk(x: String, depth: Int) {
            out += x to depth
            boxes.filter { it.parentId == x }.forEach { walk(it.id, depth + 1) }
        }
        walk(id, 0)
        return out.sortedByDescending { it.second }.map { it.first }
    }

    private suspend fun <T> online(account: String, block: suspend (dev.tern.beta.sync.SyncEngine) -> T): T {
        val engine = app.accounts.engine(account) ?: throw dev.tern.core.jmap.JmapException.Network("the account isn't connected")
        val r = block(engine)
        // The session pulls the folders (the engine's sync lock may be held by a running sync).
        runCatching { app.accounts.withEngine(account) { it.syncMailboxes() } }
        app.accounts.wake(account)
        return r
    }

    suspend fun create(account: String, parent: String?, name: String): String = online(account) { it.client.createMailbox(parent, name.trim()) }
    suspend fun rename(account: String, id: String, name: String) = online(account) { it.client.renameMailbox(id, name.trim()) }
    suspend fun delete(account: String, ids: List<String>) = online(account) { it.client.destroyMailboxes(ids, removeEmails = true) }
}

/** What the folder menu asks next. */
private sealed class FolderAsk {
    data class Name(val title: String, val initial: String, val action: String, val run: suspend (String) -> Unit) : FolderAsk()
    data class Confirm(val title: String, val message: String, val run: suspend () -> Unit) : FolderAsk()
}

/**
 * The long-press menu of a folder ([folder] set) or an account header ([folder] null: only
 * "New folder…"), with its dialogs. [onGone]: the folders that were deleted (leave them).
 */
@Composable
fun FolderMenu(
    account: AccountRow, folder: MailboxRow?, boxes: List<MailboxRow>, expanded: Boolean,
    onDismiss: () -> Unit, onGone: (Set<String>) -> Unit,
) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    val status by app.accounts.status.collectAsState()
    val up = status[account.key]?.state == ConnState.ONLINE
    var ask by remember { mutableStateOf<FolderAsk?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    /** "Mark all as read" failed on the server: why. */
    var readFailed by remember { mutableStateOf<String?>(null) }
    readFailed?.let { why ->
        AlertDialog(
            onDismissRequest = { readFailed = null },
            containerColor = tk.surface,
            title = { Text(tr("Couldn't mark the folder as read")) },
            text = { Text(why) },
            confirmButton = { TextButton({ readFailed = null }) { Text(tr("Close")) } },
        )
    }

    fun newFolder(parent: MailboxRow?) {
        ask = FolderAsk.Name(
            if (parent != null) tr("New folder in “{name}”", "name" to folderName(parent)) else tr("New folder"), "", tr("Create"),
        ) { name -> Folders.create(account.key, parent?.id, name) }
    }

    @Composable
    fun Item(label: String, icon: String, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
        DropdownMenuItem(
            text = { Text(label, color = if (danger) tk.danger else tk.fg) },
            leadingIcon = { TernIcon(icon, null, size = 17.dp, tint = if (danger) tk.danger else tk.muted) },
            enabled = enabled, onClick = { onDismiss(); onClick() },
        )
    }

    DropdownMenu(expanded, onDismiss, containerColor = tk.surface) {
        val offline = if (up) null else tr("Connect to change folders")
        if (folder == null) {
            if (account.sharedFrom == null) Item(tr("New folder…"), "plus", up) { newFolder(null) }
        } else {
            val rights = Folders.rights(account, folder)
            val name = folderName(folder)
            Text(tr("Folder “{name}”", "name" to name), color = tk.muted, fontSize = 0.8.remSp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 1.rem, vertical = 0.3.rem))
            if (rights.mayCreateChild) Item(tr("New subfolder…"), "plus", up) { newFolder(folder) }
            if (account.sharedFrom == null) Item(tr("New top-level folder…"), "plus", up) { newFolder(null) }
            if (folder.role == null && rights.mayRename) Item(tr("Rename…"), "compose", up) {
                ask = FolderAsk.Name(tr("Rename “{name}”", "name" to name), folder.name, tr("Rename")) { n -> Folders.rename(account.key, folder.id, n) }
            }
            if (rights.maySetSeen) Item(tr("Mark all as read"), "check", folder.unreadEmails > 0) {
                dev.tern.beta.TernApp.instance.scope.launch {
                    try {
                        MailData.markFolderRead(account.key, folder.id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        readFailed = translateMessage(e.message ?: e.javaClass.simpleName)
                    }
                }
            }
            if (folder.role == null && rights.mayDelete) Item(tr("Delete…"), "trash", up, danger = true) {
                val below = Folders.subtree(boxes.filter { it.account == account.key }, folder.id)
                val subs = below.size - 1
                ask = FolderAsk.Confirm(
                    tr("Delete “{name}”?", "name" to name),
                    if (subs == 0) tr("The folder and the mail in it will be deleted. This can't be undone.")
                    else tn("The folder, its subfolder and the mail in them will be deleted. This can't be undone.",
                        "The folder, its {n} subfolders and the mail in them will be deleted. This can't be undone.", subs),
                ) {
                    Folders.delete(account.key, below)
                    onGone(below.toSet())
                }
            }
            if (offline != null) Text(offline, color = tk.faint, fontSize = 0.8.remSp, modifier = Modifier.padding(horizontal = 1.rem, vertical = 0.3.rem))
        }
    }

    fun run(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                block()
                ask = null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = translateMessage(e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
            }
        }
    }

    when (val a = ask) {
        is FolderAsk.Name -> {
            var name by remember(a) { mutableStateOf(a.initial) }
            AlertDialog(
                onDismissRequest = { ask = null; error = null },
                containerColor = tk.surface,
                title = { Text(a.title) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        Field(name, { name = it }, placeholder = tr("New folder name"))
                        error?.let { Text(it, color = tk.danger, fontSize = 0.88.remSp) }
                    }
                },
                confirmButton = { TextButton({ run { a.run(name) } }, enabled = !busy && name.isNotBlank() && name.trim() != a.initial) { Text(a.action) } },
                dismissButton = { TextButton({ ask = null; error = null }) { Text(tr("Cancel")) } },
            )
        }
        is FolderAsk.Confirm -> AlertDialog(
            onDismissRequest = { ask = null; error = null },
            containerColor = tk.surface,
            title = { Text(a.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                    Text(a.message)
                    error?.let { Text(it, color = tk.danger, fontSize = 0.88.remSp) }
                }
            },
            confirmButton = { TextButton({ run { a.run() } }, enabled = !busy) { Text(tr("Delete"), color = tk.danger) } },
            dismissButton = { TextButton({ ask = null; error = null }) { Text(tr("Cancel")) } },
        )
        null -> Unit
    }
}
