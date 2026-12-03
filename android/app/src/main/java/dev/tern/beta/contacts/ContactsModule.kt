package dev.tern.beta.contacts

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.store.AccountRow
import dev.tern.beta.ui.*
import dev.tern.core.contact.AddressBook
import dev.tern.core.contact.Contact
import dev.tern.core.contact.duplicateGroups
import dev.tern.core.jmap.TernJson
import dev.tern.core.contact.DuplicateReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the list shows (ContactsView `scope`). */
internal data class Scope(val account: String? = null, val book: String? = null, val group: String? = null)

/** The module's own screens (phone layout: one at a time). */
internal sealed class CScreen {
    data object List : CScreen()
    data class Detail(val account: String, val id: String, val uid: String = "") : CScreen()
    data class Edit(val account: String, val draft: Contact, val isNew: Boolean) : CScreen()
    data object NewGroup : CScreen()
    data object Duplicates : CScreen()
}

/** A group of duplicates in one account. */
internal data class DupeGroup(val account: String, val contacts: List<Contact>, val reason: DuplicateReason) {
    val key get() = "$account|${contacts.map { it.id }.sorted().joinToString(",")}"
}

/** Everything the screens read, in one place. */
internal class ContactsState(
    val accounts: List<AccountRow>,
    /** Accounts whose server offers contacts (address books cached). */
    val contactAccounts: List<AccountRow>,
    val books: Map<String, List<AddressBook>>,
    val people: List<ContactItem>,
    val groups: List<ContactItem>,
) {
    val several get() = contactAccounts.size > 1
    fun account(key: String) = accounts.firstOrNull { it.key == key }
    fun label(key: String) = account(key)?.let { it.displayName.ifBlank { it.username } } ?: key
    fun color(key: String) = account(key)?.color?.let { parseColor(it) } ?: TernBlue
    fun find(account: String, id: String) = (people + groups).firstOrNull { it.account == account && it.contact.id == id }
    fun groupsOf(account: String) = groups.filter { it.account == account }
    fun byUid(account: String, uid: String) = people.firstOrNull { it.account == account && it.contact.uid == uid }
}

/** The Contacts module (entry point the app shell shows when "Contacts" is chosen in the bottom bar). */
@Composable
fun ContactsModule(nav: Nav) {
    val app = TernApp.instance
    val db = app.db
    val accounts by db.accounts().all().collectAsState(emptyList())
    val books by remember {
        db.objects().watchAll(KIND_BOOK).map { rows ->
            rows.groupBy { it.account }.mapValues { (_, rs) ->
                rs.mapNotNull { r -> r.data?.let { runCatching { TernJson.decodeFromString(AddressBook.serializer(), it) }.getOrNull() } }
                    .sortedWith(compareBy<AddressBook>({ !it.isDefault }, { it.sortOrder }, { it.name }))
            }
        }
    }.collectAsState(emptyMap())
    val items by remember {
        db.objects().watchAll(KIND_CONTACT).map { rows -> withContext(Dispatchers.Default) { rows.map { ContactStore.item(it) } } }
    }.collectAsState(null)
    val all = items.orEmpty()
    val contactAccounts = accounts.filter { a -> books.containsKey(a.key) || all.any { it.account == a.key } }
    val state = ContactsState(
        accounts, contactAccounts, books,
        all.filter { !it.contact.isGroup }.sortedBy { it.contact.sortName() },
        all.filter { it.contact.isGroup }.sortedBy { it.contact.sortName() },
    )

    var screen by remember { mutableStateOf<CScreen>(CScreen.List) }
    var scope by remember { mutableStateOf(Scope()) }
    var importing by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(Unit) { dismissed = ContactsData.notDuplicates() }
    LaunchedEffect(Unit) { ContactsSync.refused.collect { nav.toast(translateMessage(it)) } }

    val dupes = remember(state.people, dismissed) {
        state.people.groupBy { it.account }.flatMap { (acc, list) ->
            duplicateGroups(list.map { it.contact }).map { g -> DupeGroup(acc, g.indexes.map { list[it].contact }, g.reason) }
        }.filter { it.key !in dismissed }
    }

    BackHandler(screen != CScreen.List || scope != Scope()) {
        screen = when (val s = screen) {
            is CScreen.Edit -> if (s.isNew) CScreen.List else CScreen.Detail(s.account, s.draft.id, s.draft.uid)
            CScreen.List -> { scope = Scope(); CScreen.List }
            else -> CScreen.List
        }
    }

    // Export goes through Android's save screen.
    val context = LocalContext.current
    val coroutines = rememberCoroutineScope()
    var exportItems by remember { mutableStateOf<List<ContactItem>>(emptyList()) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/vcard")) { uri: Uri? ->
        val list = exportItems
        if (uri == null || list.isEmpty()) return@rememberLauncherForActivityResult
        coroutines.launch {
            try {
                val text = ContactsData.vcard(list)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: error("no output")
                }
                nav.toast(tn("{n} contact exported.", "{n} contacts exported.", list.count { !it.contact.isGroup }))
            } catch (e: Exception) {
                nav.toast(tr("Couldn't save the file: {reason}", "reason" to translateMessage(e.message ?: "")))
            }
        }
    }
    fun export(list: List<ContactItem>, name: String) {
        if (list.isEmpty()) { nav.toast(tr("No contacts to export.")); return }
        exportItems = list
        exporter.launch(name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".vcf")
    }
    fun groupExport(g: ContactItem) =
        export(listOf(g) + g.contact.members.mapNotNull { state.byUid(g.account, it) }, g.contact.displayName.ifBlank { "group" })

    Box(Modifier.fillMaxSize()) {
        when (val s = screen) {
            CScreen.List -> ContactList(
                state, scope, dupes.size, items == null,
                onScope = { scope = it },
                onOpen = { screen = CScreen.Detail(it.account, it.contact.id, it.contact.uid) },
                onNew = { acc -> screen = CScreen.Edit(acc, Contact(addressBookIds = listOfNotNull(scope.book.takeIf { scope.account == acc })), true) },
                onNewGroup = { screen = CScreen.NewGroup },
                onDupes = { screen = CScreen.Duplicates },
                onImport = { importing = true },
                onExport = {
                    val g = scope.group?.let { id -> state.groups.firstOrNull { it.account == scope.account && it.contact.id == id } }
                    if (g != null) groupExport(g) else export(filtered(state, scope, ""), tr("Contacts"))
                },
            )
            is CScreen.Detail -> {
                // A contact created here gets its server id when it's pushed: follow it by uid.
                val item = state.find(s.account, s.id)
                    ?: s.uid.takeIf { it.isNotEmpty() }?.let { uid -> (state.people + state.groups).firstOrNull { it.account == s.account && it.contact.uid == uid } }
                if (item == null) {
                    LaunchedEffect(s) { if (items != null) screen = CScreen.List }
                } else if (item.contact.isGroup) {
                    GroupDetail(
                        state, item, nav,
                        onBack = { screen = CScreen.List },
                        onOpen = { screen = CScreen.Detail(it.account, it.contact.id, it.contact.uid) },
                        onExport = { groupExport(item) },
                    )
                } else {
                    ContactDetail(
                        state, item, nav,
                        onBack = { screen = CScreen.List },
                        onEdit = { screen = CScreen.Edit(item.account, item.contact, false) },
                        onGroup = { g -> scope = Scope(g.account, null, g.contact.id); screen = CScreen.List },
                    )
                }
            }
            is CScreen.Edit -> ContactEditor(
                state, s.account, s.draft, s.isNew,
                onCancel = { screen = if (s.isNew) CScreen.List else CScreen.Detail(s.account, s.draft.id, s.draft.uid) },
                onSaved = { acc, c -> screen = CScreen.Detail(acc, c.id, c.uid) },
            )
            CScreen.NewGroup -> NewGroupEditor(
                state,
                onCancel = { screen = CScreen.List },
                onCreated = { acc, g -> screen = CScreen.Detail(acc, g.id, g.uid) },
            )
            CScreen.Duplicates -> DuplicatesScreen(
                state, dupes,
                onBack = { screen = CScreen.List },
                onDismiss = { k -> coroutines.launch { ContactsData.addNotDuplicate(k); dismissed = dismissed + k } },
                onMerged = { nav.toast(tr("Contacts merged.")) },
            )
        }
        if (importing) ImportDialog(state, onClose = { importing = false }, onDone = { nav.toast(it) })
    }
}

/** The list's rows for a scope and a search. */
internal fun filtered(state: ContactsState, scope: Scope, query: String): List<ContactItem> {
    var list = state.people
    if (scope.account != null) list = list.filter { it.account == scope.account }
    if (scope.book != null) list = list.filter { it.contact.addressBookIds.isEmpty() || scope.book in it.contact.addressBookIds }
    if (scope.group != null) {
        val g = state.groups.firstOrNull { it.account == scope.account && it.contact.id == scope.group }
        val members = g?.contact?.members.orEmpty().toSet()
        list = list.filter { it.contact.uid in members }
    }
    val q = query.trim().lowercase()
    if (q.isNotEmpty()) {
        val digits = q.filter { it.isDigit() }
        list = list.filter { item ->
            val c = item.contact
            c.sortName().contains(q) || c.addresses().any { it.contains(q) } || c.organization.lowercase().contains(q) ||
                (digits.length >= 3 && c.phones.any { p -> p.value.filter { it.isDigit() }.contains(digits) })
        }
    }
    return list
}

/** The first letter a contact is filed under ("#" for digits and others). */
private fun sectionOf(c: Contact): String {
    val ch = java.text.Normalizer.normalize(c.sortName().take(1), java.text.Normalizer.Form.NFD).firstOrNull() ?: return "#"
    return if (ch.isLetter()) ch.uppercase() else "#"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContactList(
    state: ContactsState, scope: Scope, dupes: Int, loading: Boolean,
    onScope: (Scope) -> Unit, onOpen: (ContactItem) -> Unit, onNew: (String) -> Unit, onNewGroup: () -> Unit,
    onDupes: () -> Unit, onImport: () -> Unit, onExport: () -> Unit,
) {
    val tk = LocalTokens.current
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val co = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    val rows = remember(state.people, state.groups, scope, query) { filtered(state, scope, query) }
    val sections = remember(rows) { rows.groupBy { sectionOf(it.contact) } }
    val listState = rememberLazyListState()
    val newAccount = scope.account ?: state.contactAccounts.firstOrNull()?.key

    val title = when {
        scope.group != null -> state.groups.firstOrNull { it.account == scope.account && it.contact.id == scope.group }?.contact?.displayName ?: tr("Contacts")
        scope.book != null -> state.books[scope.account]?.firstOrNull { it.id == scope.book }?.let { bookName(it) } ?: tr("Contacts")
        else -> tr("Contacts")
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(Modifier.width(300.dp), drawerContainerColor = tk.ink ?: tk.surface) {
                BooksDrawer(state, scope, dupes, onScope = { onScope(it); co.launch { drawer.close() } },
                    onNew = { co.launch { drawer.close() }; newAccount?.let(onNew) },
                    onNewGroup = { co.launch { drawer.close() }; onNewGroup() },
                    onDupes = { co.launch { drawer.close() }; onDupes() },
                    onImport = { co.launch { drawer.close() }; onImport() },
                    onExport = { co.launch { drawer.close() }; onExport() })
            }
        },
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0),
            topBar = {
                PhoneHead(title, "menu", tr("Address books"), { co.launch { drawer.open() } })
            },
            floatingActionButton = {
                if (newAccount != null) PrimaryFab(tr("New contact"), TernIcons.get("userPlus")) { onNew(newAccount) }
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().background(tk.paneBg)) {
                Input(
                    query, { query = it }, pill = true, placeholder = tr("Search contacts"),
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
                    leading = { TernIcon("search", null, size = 16.dp, tint = tk.faint) },
                    trailing = if (query.isNotEmpty()) ({ TernIcon("close", tr("Clear"), Modifier.clickable { query = "" }, size = 16.dp, tint = tk.faint) }) else null,
                )
                Text(
                    if (loading) tr("Loading…") else tn("{n} contact", "{n} contacts", rows.size),
                    color = tk.faint, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                )
                if (dupes > 0 && scope == Scope() && query.isEmpty()) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(tk.radius))
                            .background(tk.accentSoft).clickable(onClick = onDupes).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TernIcon("copy", null, size = 16.dp, tint = tk.accent)
                        Spacer(Modifier.width(10.dp))
                        Text(tn("{n} possible duplicate", "{n} possible duplicates", dupes), color = tk.accent, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        TernIcon("right", null, size = 14.dp, tint = tk.accent)
                    }
                }
                if (state.contactAccounts.isEmpty() && !loading) {
                    Empty(tr("None of your accounts' servers offer contacts."))
                    return@Column
                }
                if (rows.isEmpty() && !loading) {
                    Empty(if (query.isNotBlank()) tr("No contacts match.") else tr("No contacts yet."))
                    return@Column
                }
                Box(Modifier.weight(1f)) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 6.dp, end = 26.dp, bottom = 96.dp)) {
                        for ((letter, list) in sections) {
                            stickyHeader(key = "h-$letter") {
                                Text(
                                    letter, color = tk.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                                    modifier = Modifier.fillMaxWidth().background(tk.paneBg).padding(start = 14.dp, top = 8.dp, bottom = 2.dp),
                                )
                            }
                            items(list, key = { it.key }) { item -> ContactRow(state, item) { onOpen(item) } }
                        }
                    }
                    // Alphabet strip: jump to a letter.
                    if (sections.size > 1 && query.isEmpty()) {
                        val letters = sections.keys.toList()
                        Column(
                            Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).width(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            for (l in letters) {
                                Text(
                                    l, fontSize = 11.sp, color = tk.muted, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        var index = 0
                                        for ((k, v) in sections) { if (k == l) break; index += 1 + v.size }
                                        co.launch { listState.scrollToItem(index) }
                                    }.padding(vertical = 1.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Empty(text: String) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(top = 64.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TernIcon("contacts", null, size = 40.dp, tint = tk.faint)
        Spacer(Modifier.height(8.dp))
        Text(text, color = tk.faint, textAlign = TextAlign.Center)
    }
}

internal fun primaryAddress(c: Contact) = c.emails.firstOrNull()?.value ?: ""

@Composable
internal fun ContactRow(state: ContactsState, item: ContactItem, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val c = item.contact
    val accColor = state.color(item.account)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick)
            .drawBehind { if (state.several) drawRect(accColor, Offset.Zero, Size(3.dp.toPx(), size.height)) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ContactAvatar(item.account, c, 38)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(c.displayName.ifBlank { tr("(no name)") }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = primaryAddress(c).takeIf { it.isNotEmpty() && it != c.displayName } ?: c.organization.takeIf { it.isNotEmpty() }
            if (sub != null) Text(sub, color = tk.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (c.id.startsWith("local-")) Text("●", color = Color(0xFFF59E0B), fontSize = 10.sp, modifier = Modifier.padding(start = 6.dp))
        trailing?.invoke()
    }
}

internal fun bookName(b: AddressBook) = if (b.isDefault && b.name.startsWith("Stalwart")) tr("Personal") else b.name

/** The drawer (ContactsView `aside.books`). */
@Composable
private fun BooksDrawer(
    state: ContactsState, scope: Scope, dupes: Int, onScope: (Scope) -> Unit, onNew: () -> Unit, onNewGroup: () -> Unit,
    onDupes: () -> Unit, onImport: () -> Unit, onExport: () -> Unit,
) {
    val tk = LocalTokens.current
    LazyColumn(Modifier.fillMaxHeight().statusBarsPadding()) {
        item {
            Text(tr("Contacts"), fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 18.dp, top = 18.dp, bottom = 12.dp))
            if (state.contactAccounts.isNotEmpty()) {
                TButton(tr("New contact"), onNew, icon = "plus", modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp).fillMaxWidth())
            }
            BookItem("contacts", tr("All contacts"), scope == Scope()) { onScope(Scope()) }
            if (dupes > 0) BookItem("copy", tr("Duplicates"), false, dupes.toString(), onDupes)
        }
        for (a in state.contactAccounts) {
            if (state.several) {
                item(key = "acc-${a.key}") {
                    Row(Modifier.padding(start = 18.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Dot(state.color(a.key))
                        Spacer(Modifier.width(8.dp))
                        FactsHead(state.label(a.key))
                    }
                }
            }
            items(state.books[a.key].orEmpty(), key = { "${a.key}/${it.id}" }) { b ->
                BookItem("book", bookName(b), scope.account == a.key && scope.book == b.id && scope.group == null) { onScope(Scope(a.key, b.id)) }
            }
        }
        if (state.contactAccounts.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    FactsHead(tr("Groups"), Modifier.weight(1f))
                    IconButton(onNewGroup) { TernIcon("plus", tr("New group"), size = 16.dp, tint = tk.muted) }
                }
                if (state.groups.isEmpty()) Text(tr("No groups yet."), color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 18.dp))
            }
            items(state.groups, key = { "g-${it.key}" }) { g ->
                BookItem("contacts", g.contact.displayName, scope.account == g.account && scope.group == g.contact.id, g.contact.members.size.toString()) {
                    onScope(Scope(g.account, null, g.contact.id))
                }
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 10.dp), color = tk.border)
                BookItem("upload", tr("Import contacts…"), false, onClick = onImport)
                BookItem("download", if (scope.group != null) tr("Export group…") else tr("Export contacts…"), false, onClick = onExport)
                Spacer(Modifier.height(24.dp))
            }
        } else {
            item { Text(tr("None of your accounts' servers offer contacts."), color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(18.dp)) }
        }
    }
}

@Composable
private fun BookItem(icon: String, label: String, selected: Boolean, badge: String? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(horizontal = 10.dp, vertical = 1.dp).fillMaxWidth().clip(RoundedCornerShape(tk.radius))
            .background(if (selected) tk.navSelectedBg else Color.Transparent).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 18.dp, tint = if (selected) tk.navSelectedFg else tk.muted)
        Spacer(Modifier.width(12.dp))
        Text(label, color = if (selected) tk.navSelectedFg else tk.fg, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (badge != null) Text(badge, color = tk.faint, fontSize = 12.sp)
    }
}
