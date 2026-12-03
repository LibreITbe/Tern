package dev.tern.beta.contacts

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.ui.*
import dev.tern.core.contact.Contact
import dev.tern.core.contact.DuplicateReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Contacts › Duplicates (DuplicatesView.svelte) and the vCard import dialog.

private fun reasonText(r: DuplicateReason) = when (r) {
    DuplicateReason.EMAIL -> tr("Same email address")
    DuplicateReason.PHONE -> tr("Same phone number")
    DuplicateReason.NAME -> tr("Same name")
}

/** The most complete card is kept unless the user picks another. */
private fun score(c: Contact) = c.emails.size * 2 + c.phones.size * 2 + (if (c.organization.isNotEmpty()) 1 else 0) +
    (if (c.title.isNotEmpty()) 1 else 0) + (if (c.photo != null) 2 else 0) + (if (c.birthday.isNotEmpty()) 1 else 0) + (if (c.note.isNotEmpty()) 1 else 0)

@Composable
internal fun DuplicatesScreen(state: ContactsState, groups: List<DupeGroup>, onBack: () -> Unit, onDismiss: (String) -> Unit, onMerged: () -> Unit) {
    val tk = LocalTokens.current
    val co = rememberCoroutineScope()
    val keep = remember { mutableStateMapOf<String, String>() }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun kept(g: DupeGroup) = keep[g.key] ?: g.contacts.maxByOrNull { score(it) }!!.id

    DetailPane {
        BackToList(onBack)
        // `.dupes`: 1.2rem × 1.4rem, parts 0.9rem apart.
        LazyColumn(
            Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 1.4.rem, vertical = 1.2.rem),
            verticalArrangement = Arrangement.spacedBy(0.9.rem),
        ) {
            item {
                Text(tr("Duplicates"), fontSize = tk.titleSize, fontWeight = FontWeight.Bold)
                Text(
                    tr("Contacts that are probably the same person. Merging keeps one card and adds every address, number and detail of the others to it."),
                    color = tk.muted, modifier = Modifier.padding(top = 0.9.rem),
                )
                error?.let { Text(it, color = tk.danger, modifier = Modifier.padding(top = 0.9.rem)) }
            }
            if (groups.isEmpty()) item { Text(tr("No duplicates found."), color = tk.muted) }
            items(groups, key = { it.key }) { g ->
                // `.group`: a bordered box; `.card`s inside (one column on a phone).
                val shape = RoundedCornerShape(tk.radius)
                Column(
                    Modifier.fillMaxWidth().border(1.dp, tk.border, shape).padding(horizontal = 0.9.rem, vertical = 0.8.rem),
                    verticalArrangement = Arrangement.spacedBy(0.6.rem),
                ) {
                    Row {
                        Text(reasonText(g.reason), fontWeight = FontWeight.Bold)
                        if (state.several) Text(" · ${state.label(g.account)}", color = tk.muted)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        for (c in g.contacts) {
                            val isKept = kept(g) == c.id
                            val cs = RoundedCornerShape(tk.radiusSm)
                            Box(
                                Modifier.fillMaxWidth().clip(cs)
                                    .background(if (isKept) tk.accent.copy(alpha = 0.08f) else Color.Transparent)
                                    .border(1.dp, if (isKept) tk.accent else tk.border, cs)
                                    .selectable(isKept, role = Role.RadioButton) { keep[g.key] = c.id }
                                    .padding(horizontal = 0.7.rem, vertical = 0.6.rem),
                            ) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 0.2.rem, end = if (isKept) 3.rem else 0.dp)) {
                                        ContactAvatar(g.account, c, 32)
                                        Spacer(Modifier.width(0.5.rem))
                                        Text(c.displayName, fontWeight = FontWeight.Bold, fontSize = 0.9.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    val lines = c.emails.map { it.value } + c.phones.map { it.value } +
                                        listOf(listOf(c.title, c.organization).filter { it.isNotBlank() }.joinToString(" · ")).filter { it.isNotEmpty() }
                                    for (l in lines) Text(l, fontSize = 0.9.remSp, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (isKept) Text(tr("Kept"), color = tk.accent, fontSize = 0.72.remSp, fontWeight = FontWeight.SemiBold, modifier = Modifier.align(Alignment.TopEnd))
                            }
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        TButton(
                            if (busy == g.key) tr("Merging…") else tn("Merge {n} contact", "Merge {n} contacts", g.contacts.size),
                            {
                                busy = g.key
                                error = null
                                co.launch {
                                    try {
                                        val main = g.contacts.first { it.id == kept(g) }
                                        ContactsData.merge(g.account, main, g.contacts.filter { it.id != main.id }, state.groupsOf(g.account).map { it.contact })
                                        onMerged()
                                    } catch (e: Exception) {
                                        error = translateMessage(e.message ?: "")
                                    } finally {
                                        busy = null
                                    }
                                }
                            },
                            icon = "contacts", iconSize = 15.dp, enabled = busy == null,
                        )
                        TButton(tr("Not the same person"), { onDismiss(g.key) }, Btn.SECONDARY, enabled = busy == null)
                    }
                }
            }
        }
    }
}

private fun importActions() = listOf(
    ContactsData.ImportAction.SKIP to tr("Skip"),
    ContactsData.ImportAction.MERGE to tr("Update the existing contact"),
    ContactsData.ImportAction.IMPORT to tr("Import anyway"),
)

private fun displayName(context: android.content.Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: "contacts.vcf"

/** Import contacts (online): account → file → review duplicates → done. */
@Composable
internal fun ImportDialog(state: ContactsState, onClose: () -> Unit, onDone: (String) -> Unit) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    val co = rememberCoroutineScope()
    var account by remember { mutableStateOf(state.contactAccounts.firstOrNull()?.key ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<ContactsData.ImportPreview?>(null) }
    var summary by remember { mutableStateOf<ContactsData.ImportSummary?>(null) }
    var all by remember { mutableStateOf(ContactsData.ImportAction.SKIP) }
    val actions = remember { mutableStateMapOf<Int, ContactsData.ImportAction>() }
    var book by remember { mutableStateOf("") }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        error = null
        co.launch {
            try {
                val name = displayName(context, uri)
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { ContactsData.readMax(it, ContactsData.MAX_IMPORT) }
                } ?: throw IllegalStateException(tr("The file is too big (at most 10 MB)."))
                val p = ContactsData.importOpen(account, name, bytes)
                val books = state.books[account].orEmpty().filter { it.mayWrite }
                book = (books.firstOrNull { it.isDefault } ?: books.firstOrNull())?.id ?: ""
                preview = p
            } catch (e: Exception) {
                error = translateMessage(e.message ?: "")
            } finally {
                busy = false
            }
        }
    }

    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(tk.radius)
        Column(
            // `.dialog`: min(34rem, 100vw − 2rem), 1.4rem × 1.6rem inside, h2 1.15rem.
            Modifier.padding(1.rem).widthIn(max = 34.rem).fillMaxWidth().heightIn(max = 640.dp).clip(shape).background(tk.surface).border(1.dp, tk.border, shape)
                .padding(horizontal = 1.6.rem, vertical = 1.4.rem).verticalScroll(rememberScrollState()),
        ) {
            Text(tr("Import contacts"), fontSize = 1.15.remSp, lineHeight = 1.5.remSp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(0.8.rem))
            val p = preview
            val s = summary
            when {
                s != null -> {
                    Text(tn("{n} contact added", "{n} contacts added", s.created))
                    if (s.merged > 0) Text(tn("{n} contact updated", "{n} contacts updated", s.merged))
                    if (s.skipped > 0) Text(tn("{n} skipped", "{n} skipped", s.skipped))
                    if (s.failed.isNotEmpty()) {
                        Text(tn("{n} contact couldn't be imported:", "{n} contacts couldn't be imported:", s.failed.size), color = tk.danger, modifier = Modifier.padding(top = 8.dp))
                        for (f in s.failed) Text(translateMessage(f), fontSize = 13.sp, color = tk.muted)
                    }
                    Spacer(Modifier.height(16.dp))
                    TButton(tr("Close"), onClose)
                }
                p == null -> {
                    if (state.several) {
                        FieldLabel(tr("Account"))
                        Spacer(Modifier.height(4.dp))
                        Select(account, state.contactAccounts.map { it.key to state.label(it.key) }, { account = it })
                        Spacer(Modifier.height(10.dp))
                    }
                    Text(tr("Choose a vCard file (.vcf). It may hold many contacts."), color = tk.muted)
                    error?.let { Text(it, color = tk.danger, modifier = Modifier.padding(top = 8.dp)) }
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TButton(if (busy) tr("Reading…") else tr("Choose file…"), { picker.launch(arrayOf("text/vcard", "text/x-vcard", "text/directory", "*/*")) }, enabled = !busy && account.isNotEmpty())
                        TButton(tr("Cancel"), onClose, Btn.SECONDARY, enabled = !busy)
                    }
                }
                else -> {
                    Text(tn("{n} contact found in {file}.", "{n} contacts found in {file}.", p.items.size, "file" to p.fileName))
                    val books = state.books[p.account].orEmpty().filter { it.mayWrite }
                    if (books.size > 1) {
                        Spacer(Modifier.height(10.dp))
                        FieldLabel(tr("Address book"))
                        Spacer(Modifier.height(4.dp))
                        Select(book, books.map { it.id to bookName(it) }, { book = it })
                    }
                    val dups = p.items.filter { it.duplicate != null }
                    if (dups.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(tn("{n} of them is already in your contacts (same email address).", "{n} of them are already in your contacts (same email address).", dups.size))
                        Spacer(Modifier.height(8.dp))
                        FieldLabel(tr("For all of them"))
                        Spacer(Modifier.height(4.dp))
                        Select(all, importActions(), { all = it; actions.clear() })
                        for (d in dups) {
                            Column(Modifier.padding(top = 10.dp)) {
                                Text(d.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${d.emails.firstOrNull() ?: ""} · ${tr("matches {name}", "name" to (d.duplicate?.name ?: ""))}", color = tk.muted, fontSize = 13.sp)
                                Spacer(Modifier.height(4.dp))
                                Select(actions[d.index] ?: all, importActions(), { actions[d.index] = it })
                            }
                        }
                    }
                    error?.let { Text(it, color = tk.danger, modifier = Modifier.padding(top = 8.dp)) }
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TButton(if (busy) tr("Importing…") else tr("Import"), {
                            busy = true
                            error = null
                            co.launch {
                                try {
                                    val chosen = p.items.filter { it.duplicate != null }.associate { it.index to (actions[it.index] ?: all) }
                                    val r = ContactsData.importRun(p, book, chosen)
                                    summary = r
                                } catch (e: Exception) {
                                    error = translateMessage(e.message ?: "")
                                } finally {
                                    busy = false
                                }
                            }
                        }, enabled = !busy && book.isNotEmpty())
                        TButton(tr("Cancel"), onClose, Btn.SECONDARY, enabled = !busy)
                    }
                }
            }
        }
    }
}
