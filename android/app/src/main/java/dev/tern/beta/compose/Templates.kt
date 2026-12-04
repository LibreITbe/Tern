package dev.tern.beta.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.contacts.Btn
import dev.tern.beta.contacts.Input
import dev.tern.beta.contacts.TButton
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.remSp
import dev.tern.beta.ui.tr
import dev.tern.beta.ui.translateMessage
import dev.tern.core.jmap.Template
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.deleteTemplate
import dev.tern.core.jmap.saveTemplate
import dev.tern.core.jmap.templates
import dev.tern.core.mail.shortcutName
import dev.tern.core.render.sanitizeCompose
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import org.jsoup.Jsoup

/**
 * Templates ("quick replies", port of src-tauri `templates.rs`): emails in the server's
 * "Templates" folder, cached per account (setting `templates:<account>`) for offline use.
 * Saving and deleting need a connection. HTML is sanitized on the way in and out.
 */
object Templates {
    private val app get() = TernApp.instance
    private val serializer = ListSerializer(Template.serializer())
    private fun key(account: String) = "templates:$account"

    /** Longest template name (it is the email's subject). */
    private const val MAX_NAME = 200

    private fun clean(t: Template) = t.copy(html = sanitizeCompose(t.html))

    suspend fun cached(account: String): List<Template>? =
        app.db.settings().get(key(account))?.let { s -> runCatching { TernJson.decodeFromString(serializer, s) }.getOrNull() }?.map(::clean)

    private suspend fun store(account: String, list: List<Template>) =
        app.db.settings().put(SettingRow(key(account), TernJson.encodeToString(serializer, list)))

    /** Fresh from the server (stored in the cache), or null when offline. */
    suspend fun refresh(account: String): List<Template>? {
        val engine = app.accounts.engine(account) ?: return null
        val list = runCatching { engine.client.templates() }.getOrNull() ?: return null
        store(account, list)
        return list.map(::clean)
    }

    private fun online(account: String) = app.accounts.engine(account) ?: throw dev.tern.core.jmap.JmapException.Network("Templates can be changed when you're online")

    /** Save composer HTML as template [name]; one of the same name is replaced. */
    suspend fun save(account: String, name: String, html: String): Template {
        val n = name.trim()
        if (n.isEmpty() || n.codePointCount(0, n.length) > MAX_NAME) error("give the template a name (up to 200 characters)")
        val c = online(account).client
        // The signature is added per message.
        val body = Jsoup.parse(html).body().apply { select(".tern-signature").remove() }.html()
        val list = c.templates()
        val same = list.filter { it.name.lowercase() == n.lowercase() }.map { it.id }
        val saved = c.saveTemplate(n, sanitizeCompose(body), same)
        store(account, (list.filter { it.id !in same } + saved).sortedBy { it.name.lowercase() })
        app.accounts.wake(account) // the Templates folder changed
        return clean(saved)
    }

    suspend fun delete(account: String, id: String) {
        online(account).client.deleteTemplate(id)
        store(account, (cached(account) ?: emptyList()).filter { it.id != id })
        app.accounts.wake(account)
    }
}

/**
 * The composer's "Templates" button (TemplatesMenu.svelte): insert a template at the caret,
 * save the current text as one, or delete templates. [templates] is the composer's list
 * (also used for `;name` shortcuts); [onChanged] gets the new list after a save or delete.
 */
@Composable
internal fun TemplatesButton(
    account: String,
    templates: List<Template>,
    subject: String,
    enabled: Boolean,
    /** The account is connected: saving and deleting templates are online only. */
    online: Boolean,
    getHtml: suspend () -> String?,
    onInsert: (String) -> Unit,
    onChanged: (List<Template>) -> Unit,
    onError: (String) -> Unit,
) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }
    var managing by remember { mutableStateOf(false) }
    Box {
        ComposeGhost({ menu = true; scope.launch { Templates.refresh(account)?.let(onChanged) } }, enabled = enabled) {
            TernIcon("book", null, size = 16.dp)
            Text(tr("Templates"), fontWeight = FontWeight.Medium, maxLines = 1)
        }
        DropdownMenu(menu, { menu = false }) {
            if (templates.isEmpty()) DropdownMenuItem(text = { Text(tr("No templates yet"), color = tk.faint) }, enabled = false, onClick = {})
            templates.forEach { t ->
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(t.name.ifBlank { tr("(no name)") }, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            Spacer(Modifier.width(0.8.rem))
                            Text(";" + shortcutName(t.name), color = tk.faint, fontSize = 0.85.remSp, maxLines = 1)
                        }
                    },
                    leadingIcon = { TernIcon("file", null) },
                    onClick = { menu = false; onInsert(t.html) },
                )
            }
            DropdownMenuItem(
                text = { Text(if (online) tr("Save as template…") else tr("Templates can be changed when you're online")) },
                leadingIcon = { TernIcon("plus", null) }, enabled = online,
                onClick = { menu = false; naming = subject },
            )
            if (templates.isNotEmpty()) DropdownMenuItem(
                text = { Text(tr("Manage templates…")) }, leadingIcon = { TernIcon("settings", null) },
                onClick = { menu = false; managing = true },
            )
        }
    }
    naming?.let { initial ->
        var name by remember { mutableStateOf(initial) }
        var busy by remember { mutableStateOf(false) }
        ComposeDialog(tr("Save as template"), onDismiss = { naming = null }) {
            Text(
                tr("Saves the text of this message (not its recipients or attachments) so you can insert it into any message. A template with the same name is replaced."),
                color = tk.muted, fontSize = 0.9.remSp,
            )
            Input(name, { name = it }, placeholder = tr("template"))
            Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                TButton(tr("Save"), {
                    busy = true
                    scope.launch {
                        try {
                            val html = getHtml() ?: return@launch
                            Templates.save(account, name, html)
                            Templates.cached(account)?.let(onChanged)
                            naming = null
                        } catch (e: Exception) {
                            onError(e.message ?: e.javaClass.simpleName)
                        } finally { busy = false }
                    }
                }, enabled = !busy && name.isNotBlank())
                TButton(tr("Cancel"), { naming = null }, kind = Btn.SECONDARY)
            }
        }
    }
    if (managing) {
        var confirm by remember { mutableStateOf<String?>(null) }
        ComposeDialog(tr("Templates"), onDismiss = { managing = false }) {
            if (!online) Text(tr("Templates can be changed when you're online"), color = tk.muted, fontSize = 0.9.remSp)
            Text(tr("Type this in the message, then a space"), color = tk.faint, fontSize = 0.85.remSp)
            LazyColumn(Modifier.heightIn(max = 22.rem)) {
                items(templates, key = { it.id }) { t ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 0.3.rem), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        Column(Modifier.weight(1f)) {
                            Text(t.name.ifBlank { tr("(no name)") }, color = tk.fg, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(";" + shortcutName(t.name), color = tk.faint, fontSize = 0.85.remSp)
                        }
                        if (confirm == t.id) {
                            TButton(tr("Delete"), {
                                scope.launch {
                                    try {
                                        Templates.delete(account, t.id)
                                        val left = templates.filter { it.id != t.id }
                                        onChanged(left)
                                        confirm = null
                                        if (left.isEmpty()) managing = false
                                    } catch (e: Exception) { onError(e.message ?: e.javaClass.simpleName) }
                                }
                            }, kind = Btn.DANGER, small = true)
                            TButton(tr("Keep"), { confirm = null }, kind = Btn.SECONDARY, small = true)
                        } else {
                            TButton("", { confirm = t.id }, kind = Btn.GHOST, icon = "trash", enabled = online,
                                contentDescription = tr("Delete {name}", "name" to t.name))
                        }
                    }
                }
            }
            TButton(tr("Close"), { managing = false }, kind = Btn.SECONDARY)
        }
    }
}

/** A translated error line for composer dialogs. */
internal fun composeError(e: Throwable) = translateMessage(e.message ?: e.javaClass.simpleName)
