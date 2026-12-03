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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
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
    // A contact opened from elsewhere (the reader's sender).
    val wanted by dev.tern.beta.ui.ShellRequests.contact.collectAsState()
    LaunchedEffect(wanted) {
        val (acc, id) = wanted ?: return@LaunchedEffect
        dev.tern.beta.ui.ShellRequests.contact.value = null
        screen = CScreen.Detail(acc, id)
    }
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
    // First row of each letter (for the jump strip).
    val letters = remember(rows) {
        val m = LinkedHashMap<String, Int>()
        rows.forEachIndexed { i, r -> m.getOrPut(sectionOf(r.contact)) { i } }
        m
    }
    val listState = rememberLazyListState()
    val newAccount = scope.account ?: state.contactAccounts.firstOrNull()?.key
    BackHandler(drawer.isOpen) { co.launch { drawer.close() } }

    val title = when {
        scope.group != null -> state.groups.firstOrNull { it.account == scope.account && it.contact.id == scope.group }?.contact?.displayName ?: tr("Contacts")
        scope.book != null -> state.books[scope.account]?.firstOrNull { it.id == scope.book }?.let { bookName(it) } ?: tr("Contacts")
        else -> tr("Contacts")
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        scrimColor = Color.Black.copy(alpha = 0.35f),
        drawerContent = {
            SideColumn {
                val side = LocalTokens.current
                // `aside.books` on a phone: min(86vw, 21rem), the surface, square, a soft shadow.
                ModalDrawerSheet(
                    Modifier.width(21.rem), drawerContainerColor = side.surface, drawerContentColor = side.fg,
                    drawerShape = RectangleShape, drawerTonalElevation = 0.dp, windowInsets = WindowInsets(0),
                ) {
                    BooksDrawer(state, scope, dupes, onScope = { onScope(it); co.launch { drawer.close() } },
                        onNew = { co.launch { drawer.close() }; newAccount?.let(onNew) },
                        onNewGroup = { co.launch { drawer.close() }; onNewGroup() },
                        onDupes = { co.launch { drawer.close() }; onDupes() },
                        onImport = { co.launch { drawer.close() }; onImport() },
                        onExport = { co.launch { drawer.close() }; onExport() })
                }
            }
        },
    ) {
        // `.list-pane`, edge to edge on a phone: the pane colour below the status bar.
        Column(Modifier.fillMaxSize().statusBarsPadding().background(tk.paneBg)) {
            PhoneHead(title, "menu", tr("Address books"), { co.launch { drawer.open() } })
            Input(
                query, { query = it }, pill = true, placeholder = tr("Search contacts"),
                modifier = Modifier.padding(start = 0.75.rem, end = 0.75.rem, top = 0.75.rem, bottom = 0.3.rem),
                leading = { TernIcon("search", null, size = 16.dp, tint = tk.faint) },
                trailing = if (query.isNotEmpty()) ({ TernIcon("close", tr("Clear"), Modifier.clickable { query = "" }, size = 16.dp, tint = tk.faint) }) else null,
            )
            Text(
                if (loading) tr("Loading…") else tn("{n} contact", "{n} contacts", rows.size),
                color = tk.faint, fontSize = 0.8.remSp, lineHeight = 1.15.remSp,
                modifier = Modifier.padding(start = 1.1.rem, end = 1.1.rem, top = 0.2.rem, bottom = 0.4.rem),
            )
            if (state.contactAccounts.isEmpty() && !loading) {
                Empty(tr("None of your accounts' servers offer contacts."))
                return@Column
            }
            if (rows.isEmpty() && !loading) {
                Empty(if (query.isNotBlank()) tr("No contacts match.") else tr("No contacts yet."))
                return@Column
            }
            val strip = letters.size > 1 && query.isEmpty()
            Box(Modifier.weight(1f)) {
                LazyColumn(
                    state = listState, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 0.5.rem, end = if (strip) 22.dp else 0.5.rem, bottom = 0.6.rem),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(rows, key = { it.key }) { item -> ContactRow(state, item) { onOpen(item) } }
                }
                // Jump to a letter (Tern Beta's own addition; quiet, at the edge).
                if (strip) {
                    Column(
                        Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).width(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        for ((l, index) in letters) {
                            Text(
                                l, fontSize = 10.sp, lineHeight = 13.sp, color = tk.faint, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().clickable { co.launch { listState.scrollToItem(index) } }.padding(vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The empty list (`.empty`: icon 40, faint, 3rem padding). */
@Composable
private fun Empty(text: String) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 3.rem, horizontal = 1.rem), horizontalAlignment = Alignment.CenterHorizontally) {
        TernIcon("contacts", null, size = 40.dp, tint = tk.faint)
        Spacer(Modifier.height(0.5.rem))
        Text(text, color = tk.faint, textAlign = TextAlign.Center)
    }
}

internal fun primaryAddress(c: Contact) = c.emails.firstOrNull()?.value ?: ""

/** A list row (`.row`): avatar 34, name (600) over the address (muted, 0.86em); the account's colour as a 3px edge. */
@Composable
internal fun ContactRow(state: ContactsState, item: ContactItem, avatar: Int = 34, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val c = item.contact
    val accColor = state.color(item.account)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onClick)
            .drawBehind { if (state.several) drawRect(accColor, Offset.Zero, Size(3.dp.toPx(), size.height)) }
            .padding(horizontal = 0.7.rem + 1.dp, vertical = 0.45.rem + 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ContactAvatar(item.account, c, avatar)
        Spacer(Modifier.width(0.7.rem))
        Column(Modifier.weight(1f)) {
            Text(c.displayName.ifBlank { tr("(no name)") }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = primaryAddress(c).takeIf { it.isNotEmpty() && it != c.displayName } ?: c.organization.takeIf { it.isNotEmpty() }
            if (sub != null) Text(sub, color = tk.muted, fontSize = 0.86.remSp, lineHeight = 1.25.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (c.id.startsWith("local-")) Text("●", color = Color(0xFFF59E0B), fontSize = 0.7.remSp, modifier = Modifier.padding(start = 0.7.rem))
        if (trailing != null) { Spacer(Modifier.width(0.7.rem)); trailing() }
    }
}

internal fun bookName(b: AddressBook) = if (b.isDefault && b.name.startsWith("Stalwart")) tr("Personal") else b.name

/** The drawer (ContactsView `aside.books`): title, New contact, the books and groups, import/export at the bottom. */
@Composable
private fun BooksDrawer(
    state: ContactsState, scope: Scope, dupes: Int, onScope: (Scope) -> Unit, onNew: () -> Unit, onNewGroup: () -> Unit,
    onDupes: () -> Unit, onImport: () -> Unit, onExport: () -> Unit,
) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxHeight().statusBarsPadding().navigationBarsPadding().padding(bottom = 0.6.rem)) {
        Text(tr("Contacts"), fontSize = 1.1.remSp, lineHeight = 1.5.remSp, fontWeight = FontWeight.Bold, color = tk.fg,
            modifier = Modifier.padding(start = 1.1.rem, end = 1.1.rem, top = 1.1.rem, bottom = 0.8.rem))
        // `.new`: the primary button with the look's radius and an accent glow.
        val shape = RoundedCornerShape(tk.radius)
        Row(
            Modifier.padding(start = 0.75.rem, end = 0.75.rem, bottom = 0.8.rem).fillMaxWidth()
                .shadow(7.dp, shape, ambientColor = tk.accent.copy(alpha = 0.3f), spotColor = tk.accent.copy(alpha = 0.3f))
                .alpha(if (state.contactAccounts.isEmpty()) 0.55f else 1f)
                .clip(shape).background(primaryBrush()).clickable(enabled = state.contactAccounts.isNotEmpty(), onClick = onNew)
                .padding(horizontal = 1.rem, vertical = 0.65.rem + 1.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TernIcon("plus", null, size = 17.dp, tint = Color.White)
            Spacer(Modifier.width(0.4.rem))
            Text(tr("New contact"), color = Color.White, fontWeight = FontWeight.SemiBold)
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 0.6.rem), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            item { BookItem("contacts", tr("All contacts"), scope.account == null && scope.group == null) { onScope(Scope()) } }
            if (dupes > 0) item { BookItem("copy", tr("Duplicates"), false, dupes.toString(), onDupes) }
            for (a in state.contactAccounts) {
                if (state.several) {
                    item(key = "acc-${a.key}") {
                        Row(Modifier.padding(start = 0.2.rem, end = 0.2.rem, top = 0.6.rem, bottom = 0.1.rem), verticalAlignment = Alignment.CenterVertically) {
                            Dot(state.color(a.key))
                            Spacer(Modifier.width(0.45.rem))
                            FactsHead(state.label(a.key), color = tk.muted, size = 0.75, spacing = 0.03)
                        }
                    }
                }
                items(state.books[a.key].orEmpty(), key = { "${a.key}/${it.id}" }) { b ->
                    BookItem("book", bookName(b), scope.account == a.key && scope.book == b.id && scope.group == null) { onScope(Scope(a.key, b.id)) }
                }
            }
            if (state.contactAccounts.isNotEmpty()) {
                item {
                    // `.section-head`: "Groups" + a ghost plus.
                    Row(Modifier.fillMaxWidth().padding(start = 0.7.rem, end = 0.2.rem, top = 0.9.rem, bottom = 0.1.rem), verticalAlignment = Alignment.CenterVertically) {
                        FactsHead(tr("Groups"), Modifier.weight(1f), color = tk.muted, size = 0.75, spacing = 0.03)
                        Box(Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onNewGroup).padding(0.2.rem + 1.dp)) {
                            TernIcon("plus", tr("New group"), size = 15.dp, tint = tk.muted)
                        }
                    }
                    if (state.groups.isEmpty()) Text(tr("No groups yet."), color = tk.muted, fontSize = 0.82.remSp,
                        modifier = Modifier.padding(horizontal = 0.7.rem, vertical = 0.2.rem))
                }
                items(state.groups, key = { "g-${it.key}" }) { g ->
                    BookItem("contacts", g.contact.displayName, scope.account == g.account && scope.group == g.contact.id, g.contact.members.size.toString()) {
                        onScope(Scope(g.account, null, g.contact.id))
                    }
                }
            }
        }
        if (state.contactAccounts.isEmpty()) {
            Text(tr("None of your accounts' servers offer contacts."), color = tk.muted, fontSize = 0.88.remSp,
                modifier = Modifier.padding(horizontal = 1.1.rem, vertical = 0.5.rem))
        } else {
            // `.transfer`: small ghost buttons at the bottom.
            Column(Modifier.fillMaxWidth().padding(start = 0.6.rem, end = 0.6.rem, top = 0.6.rem), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TransferButton("upload", tr("Import contacts…"), onImport)
                TransferButton("download", if (scope.group != null) tr("Export group…") else tr("Export contacts…"), onExport)
            }
        }
    }
}

@Composable
private fun TransferButton(icon: String, label: String, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.7.rem + 1.dp, vertical = 0.3.rem + 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 15.dp, tint = tk.muted)
        Spacer(Modifier.width(0.5.rem))
        Text(label, color = tk.muted, fontSize = 0.88.remSp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A book / group in the drawer (`.book`): icon 17 (muted, accent when chosen), the name, a faint count. */
@Composable
private fun BookItem(icon: String, label: String, selected: Boolean, badge: String? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
            .background(if (selected) tk.accentSoft else Color.Transparent).clickable(onClick = onClick)
            .padding(horizontal = 0.7.rem + 1.dp, vertical = 0.45.rem + 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 17.dp, tint = if (selected) tk.accent else tk.muted)
        Spacer(Modifier.width(0.65.rem))
        Text(label, color = tk.fg, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (badge != null) Text(badge, color = tk.faint, fontSize = 0.8.remSp)
    }
}
