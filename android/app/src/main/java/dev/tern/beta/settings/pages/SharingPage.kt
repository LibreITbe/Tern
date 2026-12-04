package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.jmap.*
import kotlinx.coroutines.launch

/*
 * Settings › Sharing (port of SharingPane.svelte): share a mail folder or a calendar of
 * an own account with people on the same server (read / read and organise), change or
 * stop sharing, and list what is shared with you. Online only.
 */

private data class CalendarInfo(val id: String, val name: String, val isDefault: Boolean)

private fun hasCap(capabilities: String, cap: String): Boolean =
    runCatching { TernJson.decodeFromString<List<String>>(capabilities) }.getOrDefault(emptyList()).contains(cap)

private suspend fun calendars(key: String): List<CalendarInfo> = online(key) { e ->
    val c = e.client
    val s = c.session ?: c.connect()
    val account = s.primary(Cap.CALENDARS) ?: s.mailAccountId ?: return@online emptyList()
    val r = c.call("Calendar/get", jsonOf("accountId" to account, "properties" to listOf("name", "isDefault")), listOf(Cap.CORE, Cap.CALENDARS))
    r.a("list").orEmpty().mapNotNull { it.obj() }.mapNotNull { o ->
        CalendarInfo(o.s("id") ?: return@mapNotNull null, o.s("name") ?: "", o.b("isDefault") ?: false)
    }
}

@Composable
fun SharingPage(nav: Nav) {
    val all by TernApp.instance.db.accounts().all().collectAsState(emptyList())
    val own = all.filter { it.sharedFrom == null && (hasCap(it.capabilities, Cap.SHARE) || it.capabilities == "[]") }
    val sharedWithMe = all.filter { it.sharedFrom != null }
    var key by rememberAccount(own)
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(ShareKind.MAILBOX) }
    var target by remember { mutableStateOf("") }
    var cals by remember { mutableStateOf<List<CalendarInfo>>(emptyList()) }
    var canCalendars by remember { mutableStateOf(false) }
    var shares by remember { mutableStateOf<List<Share>?>(null) }
    var email by remember { mutableStateOf("") }
    var access by remember { mutableStateOf(Access.READ) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val boxes by (key?.let { TernApp.instance.db.mail().mailboxes(it) } ?: kotlinx.coroutines.flow.flowOf(emptyList()))
        .collectAsState(emptyList())
    // Folders you can share (not Drafts: it holds unsent work).
    val folders = remember(boxes) { flattenFolders(boxes).filter { it.first.role != "drafts" } }

    LaunchedEffect(key) {
        val k = key ?: return@LaunchedEffect
        cals = emptyList()
        canCalendars = own.firstOrNull { it.key == k }?.let { hasCap(it.capabilities, Cap.CALENDARS) } == true
        if (canCalendars) cals = runCatching { calendars(k) }.getOrDefault(emptyList())
        if (!canCalendars) kind = ShareKind.MAILBOX
    }
    // Pick the first shareable folder (or calendar).
    LaunchedEffect(kind, folders, cals) {
        if (kind == ShareKind.MAILBOX && folders.none { it.first.id == target }) target = folders.firstOrNull()?.first?.id ?: ""
        if (kind == ShareKind.CALENDAR && cals.none { it.id == target }) target = cals.firstOrNull()?.id ?: ""
    }
    LaunchedEffect(key, kind, target) {
        shares = null; error = null
        val k = key ?: return@LaunchedEffect
        if (target.isEmpty()) return@LaunchedEffect
        try { shares = online(k) { it.client.shares(kind, target) } } catch (e: Exception) { error = errorText(e) }
    }

    val accessOptions = if (kind == ShareKind.CALENDAR) listOf(Access.READ to tr("Can see events"), Access.ORGANIZE to tr("Can add and change events"))
    else listOf(Access.READ to tr("Can read"), Access.ORGANIZE to tr("Can read and organise"))

    fun change(s: Share, to: Access?) {
        val k = key ?: return
        busy = true; error = null
        scope.launch {
            try {
                shares = online(k) { e -> e.client.setShare(kind, target, s.principalId, to); e.client.shares(kind, target) }
            } catch (e: Exception) { error = errorText(e) } finally { busy = false }
        }
    }

    PageColumn {
        if (own.isEmpty()) {
            Empty(tr("Your mail server doesn't support sharing folders."))
        } else {
            Hint(tr("Share a mail folder or a calendar with people who have an account on the same mail server. It appears in their app as a separate section."))
            AccountPicker(own, key) { key = it }
            if (canCalendars) {
                LabeledRow(tr("Share")) {
                    Segmented(listOf(ShareKind.MAILBOX to tr("A mail folder"), ShareKind.CALENDAR to tr("A calendar")), kind, { kind = it })
                }
            }
            LabeledRow(if (kind == ShareKind.CALENDAR) tr("Calendar") else tr("Folder")) {
                val opts = if (kind == ShareKind.CALENDAR) cals.map { c -> c.id to (if (c.isDefault && c.name.startsWith("Stalwart")) tr("Calendar") else c.name) }
                else folders.map { (m, depth) -> m.id to " ".repeat(depth) + folderName(m) }
                Select(opts, target, { target = it }, Modifier.fillMaxWidth())
            }
            Label(tr("Shared with"))
            when {
                shares == null && error == null -> Empty(tr("Loading…"))
                shares?.isEmpty() == true -> Empty(tr("Nobody yet."))
                else -> shares?.forEach { s ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text(s.name, color = LocalTokens.current.fg, fontWeight = FontWeight.Medium)
                        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Select(accessOptions, s.access, { change(s, it) }, Modifier.weight(1f), description = tr("Access for {name}", "name" to s.name))
                            Btn(tr("Stop sharing"), { change(s, null) }, kind = Kind.GHOST, small = true, enabled = !busy)
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Field(email, { email = it }, placeholder = tr("Their email address"), keyboard = KeyboardType.Email)
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Select(accessOptions, access, { access = it }, Modifier.weight(1f), description = tr("Access"))
                Btn(tr("Share"), {
                    val k = key ?: return@Btn
                    val who = email.trim()
                    busy = true; error = null
                    scope.launch {
                        try {
                            // Own addresses are refused before asking the server (its directory may be closed).
                            val mine = buildSet {
                                own.firstOrNull { it.key == k }?.username?.lowercase()?.let(::add)
                                TernApp.instance.db.mail().identities(k).forEach { row ->
                                    runCatching { TernJson.decodeFromString(dev.tern.core.model.Identity.serializer(), row.data).email.lowercase() }.getOrNull()?.let(::add)
                                }
                            }
                            if (who.lowercase() in mine) throw IllegalArgumentException("that's you")
                            shares = online(k) { e ->
                                val pid = e.client.findPrincipal(who) ?: throw JmapException.Rejected("notFound", "no account with that address on this server: $who")
                                // Sharing with yourself (sharing.rs: principal == own mail account).
                                if (pid == (e.client.session ?: e.client.connect()).mailAccountId) throw IllegalArgumentException("that's you")
                                e.client.setShare(kind, target, pid, access)
                                e.client.shares(kind, target)
                            }
                            email = ""
                        } catch (e: Exception) { error = errorText(e) } finally { busy = false }
                    }
                }, enabled = !busy && email.contains('@') && target.isNotEmpty())
            }
            ErrorLine(error)
        }
        if (sharedWithMe.isNotEmpty()) {
            Label(tr("Shared with you"))
            sharedWithMe.forEach { a ->
                Column(Modifier.padding(vertical = 5.dp)) {
                    Text(accountLabel(a), color = LocalTokens.current.fg, fontWeight = FontWeight.Medium)
                    all.firstOrNull { it.key == a.sharedFrom }?.let {
                        Text(tr("via {account}", "account" to accountLabel(it)), color = LocalTokens.current.muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Hint(tr("These appear in the sidebar. They go away when their owner stops sharing."), Modifier.padding(top = 6.dp))
        }
    }
}
