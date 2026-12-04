package dev.tern.beta.files

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicTextField
import dev.tern.beta.contacts.BackToList
import dev.tern.beta.contacts.Dot
import dev.tern.beta.contacts.SideColumn
import dev.tern.beta.contacts.radiusSm
import dev.tern.beta.contacts.well
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.store.AccountRow
import dev.tern.beta.sync.AppEvent
import dev.tern.beta.sync.ConnState
import dev.tern.beta.ui.*
import dev.tern.core.misc.FileNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SortBy { NAME, SIZE, MODIFIED }

/** Per-device view choices (list/grid, sort). */
private object FilesPrefs {
    private val p get() = TernApp.instance.getSharedPreferences("tern.files", android.content.Context.MODE_PRIVATE)
    var grid: Boolean
        get() = p.getBoolean("grid", false)
        set(v) { p.edit().putBoolean("grid", v).apply() }
    var sort: SortBy
        get() = runCatching { SortBy.valueOf(p.getString("sort", "NAME")!!) }.getOrDefault(SortBy.NAME)
        set(v) { p.edit().putString("sort", v.name).apply() }
    var descending: Boolean
        get() = p.getBoolean("desc", false)
        set(v) { p.edit().putBoolean("desc", v).apply() }
}

private fun accountLabel(a: AccountRow) = a.displayName.ifBlank { a.username }

private fun kindOf(n: FileNode): String {
    if (n.isFolder) return tr("Folder")
    val ext = if ('.' in n.name) n.name.substringAfterLast('.').uppercase() else ""
    return if (ext.isNotEmpty()) tr("{ext} file", "ext" to ext) else n.mediaType ?: tr("File")
}

private fun errorText(e: Throwable): String =
    translateMessage((e as? dev.tern.core.jmap.JmapException.Rejected)?.description ?: e.message ?: e.javaClass.simpleName)

/**
 * The Files module (FilesView.svelte, phone layout): the folder, or a file's details
 * covering it. Accounts with files in a drawer when there are several.
 */
@Composable
fun FilesModule(nav: Nav) {
    val app = TernApp.instance
    val ctx = LocalContext.current
    val t = LocalTokens.current
    val scope = rememberCoroutineScope()
    val all by app.db.accounts().all().collectAsState(emptyList())
    val fileAccounts = remember(all) { Files.fileAccounts(all) }
    val several = fileAccounts.size > 1
    val statuses by app.accounts.status.collectAsState()

    var account by rememberSaveable { mutableStateOf("") }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var grid by remember { mutableStateOf(FilesPrefs.grid) }
    var sort by remember { mutableStateOf(FilesPrefs.sort) }
    var desc by remember { mutableStateOf(FilesPrefs.descending) }
    var newFolder by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var drawer by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }

    LaunchedEffect(fileAccounts) {
        if (account.isEmpty() || fileAccounts.none { it.key == account }) {
            account = fileAccounts.firstOrNull()?.key ?: ""
            folder = null
            selectedId = null
        }
    }
    // Another module asked to show a folder (a space's "Open in Files").
    LaunchedEffect(fileAccounts) {
        FilesNav.reveal.collect { r ->
            if (r != null && fileAccounts.any { it.key == r.first }) {
                account = r.first; folder = r.second; selectedId = null
                FilesNav.reveal.value = null
            }
        }
    }
    if (fileAccounts.isEmpty()) {
        Empty("cloud", tr("None of your accounts has file storage."), null, Modifier.fillMaxSize().statusBarsPadding())
        return
    }
    if (account.isEmpty()) return

    val nodes by remember(account) { Files.watch(account) }.collectAsState(null)
    val byId = remember(nodes) { nodes.orEmpty().associateBy { it.id } }
    val online = statuses[account]?.state == ConnState.ONLINE
    // The folder may be gone (deleted elsewhere): back to the top.
    LaunchedEffect(nodes, folder) { if (nodes != null && folder != null && folder !in byId) folder = null }
    val path = remember(byId, folder) { folder?.let { Files.pathOf(byId, it) }.orEmpty() }
    val items = remember(nodes, folder, sort, desc) {
        val list = nodes.orEmpty().filter { it.parentId == folder && !isHidden(it) }
        val cmp = when (sort) {
            SortBy.NAME -> compareBy<FileNode> { it.name.lowercase() }
            SortBy.SIZE -> compareBy<FileNode> { it.size }.thenBy { it.name.lowercase() }
            SortBy.MODIFIED -> compareBy<FileNode> { it.modified }.thenBy { it.name.lowercase() }
        }
        // Folders first, as on the desktop.
        list.sortedWith(compareBy<FileNode> { !it.isFolder }.then(if (desc) cmp.reversed() else cmp))
    }
    val selected = selectedId?.let { byId[it] }

    fun open(id: String?, acc: String = account) {
        account = acc; folder = id; selectedId = null; newFolder = null; error = null; notice = null
    }

    fun run(label: String, block: suspend () -> Unit) {
        busy = label; error = null; notice = null
        scope.launch {
            try { block() } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = errorText(e)
            } finally { busy = null }
        }
    }

    BackHandler(drawer || selected != null || folder != null || newFolder != null) {
        when {
            drawer -> drawer = false
            newFolder != null -> newFolder = null
            selected != null -> selectedId = null
            else -> open(path.dropLast(1).lastOrNull()?.id)
        }
    }

    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val acc = account; val parent = folder
        run(tr("Uploading…")) {
            val names = mutableListOf<String>()
            for (u in uris) names += Files.upload(ctx, acc, parent, u)
            notice = if (names.size == 1) tr("Uploaded {name}.", "name" to names[0])
            else tn("Uploaded {n} file.", "Uploaded {n} files.", names.size, "n" to names.size)
        }
    }

    if (selected != null) {
        Details(
            account = account, node = selected, online = online, nav = nav,
            onBack = { selectedId = null },
            onOpenFolder = { open(it) },
            onDeleted = { name -> selectedId = null; notice = tr("{name} was deleted.", "name" to name) },
        )
        return
    }

    var storage by remember(account) { mutableStateOf(Files.cachedStorage(account)) }
    LaunchedEffect(account, online) { storage = Files.storage(account) }
    fun onSort(s: SortBy) {
        if (s == sort) { desc = !desc; FilesPrefs.descending = desc } else { sort = s; desc = false; FilesPrefs.sort = s; FilesPrefs.descending = false }
    }

    Box(Modifier.fillMaxSize()) {
        // `.main`, edge to edge on a phone: the pane colour below the status bar.
        Column(Modifier.fillMaxSize().statusBarsPadding().background(t.paneBg)) {
            // `.bar`: crumbs, then New folder / Upload on the right (wrapping when the path is long).
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 0.9.rem, vertical = 0.7.rem),
                horizontalArrangement = Arrangement.spacedBy(0.5.rem),
                verticalArrangement = Arrangement.spacedBy(0.5.rem),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    if (several) TButton(null, { drawer = true }, kind = Kind.GHOST, icon = "menu", contentDescription = tr("Accounts"),
                        modifier = Modifier.offset(x = (-0.4).rem))
                    FlowRow(verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.1.rem)) {
                        Crumb(if (several) fileAccounts.firstOrNull { it.key == account }?.let(::accountLabel) ?: tr("Files") else tr("Files"), "cloud") { open(null) }
                        for (p in path) {
                            Text("/", color = t.faint)
                            Crumb(p.name, null) { open(p.id) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalAlignment = Alignment.CenterVertically) {
                    busy?.let { Text(it, color = t.muted, fontSize = 0.88.remSp) }
                    ViewMenu(grid, sort, desc, onGrid = { grid = it; FilesPrefs.grid = it }, onSort = ::onSort)
                    TButton(tr("New folder"), { newFolder = "" }, kind = Kind.SECONDARY, icon = "folderPlus", enabled = online)
                    TButton(tr("Upload"), { upload.launch(arrayOf("*/*")) }, icon = "upload", enabled = online)
                }
            }
            HorizontalDivider(color = t.border)
            if (!online) StatusLine("offline", tr("Offline: showing the saved list. Changes and downloads need a connection."))
            error?.let { Text(it, color = t.danger, modifier = Modifier.padding(start = 0.9.rem, end = 0.9.rem, top = 0.5.rem)) }
            notice?.let { Text(it, color = t.ok, modifier = Modifier.padding(start = 0.9.rem, end = 0.9.rem, top = 0.5.rem)) }

            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    app.accounts.wake(account)
                    scope.launch { delay(1500); refreshing = false }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                val creating = newFolder
                val wide = LocalConfiguration.current.screenWidthDp >= 600
                // `.table`: 0.4rem 0.5rem 1rem.
                if (grid) {
                    LazyVerticalGrid(GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 0.5.rem, end = 0.5.rem, top = 0.4.rem, bottom = 1.rem),
                        horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) { Head(wide, sort, desc, ::onSort) }
                        if (creating != null) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                            NewFolderField(creating, { newFolder = it }, { newFolder = null }) { name ->
                                newFolder = null
                                run(tr("Creating…")) { Files.createFolder(account, folder, name) }
                            }
                        }
                        if (items.isEmpty() && creating == null && nodes != null) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                            Empty("cloud", if (folder != null) tr("This folder is empty.") else tr("No files yet."), if (online) tr("Use Upload to add files.") else null, Modifier.fillMaxWidth())
                        }
                        items(items, key = { it.id }) { n -> Card(n) { if (n.isFolder) open(n.id) else selectedId = n.id } }
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 0.5.rem, end = 0.5.rem, top = 0.4.rem, bottom = 1.rem)) {
                        item { Head(wide, sort, desc, ::onSort) }
                        if (creating != null) item { NewFolderField(creating, { newFolder = it }, { newFolder = null }) { name ->
                            newFolder = null
                            run(tr("Creating…")) { Files.createFolder(account, folder, name) }
                        } }
                        if (items.isEmpty() && creating == null && nodes != null) item {
                            Empty("cloud", if (folder != null) tr("This folder is empty.") else tr("No files yet."), if (online) tr("Use Upload to add files.") else null, Modifier.fillMaxWidth())
                        }
                        items(items, key = { it.id }) { n -> Line(n, wide) { if (n.isFolder) open(n.id) else selectedId = n.id } }
                    }
                }
            }
            // `.quota`: "1.7 MB of 250 MB used" above a hairline.
            val q = storage
            if (q != null && !several) {
                HorizontalDivider(color = t.border)
                Text(
                    tr("{usage} used", "usage" to tr("{used} of {limit}", "used" to fileSize(q.used), "limit" to fileSize(q.limit))),
                    color = t.faint, fontSize = 0.8.remSp, lineHeight = 1.15.remSp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 1.rem, vertical = 0.5.rem),
                )
            }
        }

        if (drawer) {
            // `aside.accounts` as a drawer: min(86vw, 21rem), the surface (Business: light on ink).
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).clickable { drawer = false })
            SideColumn {
                val side = LocalTokens.current
                Column(
                    Modifier.fillMaxHeight().fillMaxWidth(0.86f).widthIn(max = 21.rem).shadow(20.dp, RectangleShape).background(side.surface)
                        .statusBarsPadding().padding(horizontal = 0.6.rem),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(tr("Files"), color = side.fg, fontWeight = FontWeight.Bold, fontSize = 1.1.remSp, lineHeight = 1.5.remSp,
                        modifier = Modifier.padding(start = 0.5.rem, end = 0.5.rem, top = 1.1.rem, bottom = 0.8.rem))
                    for (a in fileAccounts) {
                        val sel = a.key == account
                        var use by remember(a.key) { mutableStateOf(Files.cachedStorage(a.key)) }
                        LaunchedEffect(a.key) { use = Files.storage(a.key) }
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(side.radiusSm)).background(if (sel) side.accentSoft else Color.Transparent)
                                .clickable { open(null, a.key); drawer = false }.padding(horizontal = 0.7.rem + 1.dp, vertical = 0.5.rem + 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Dot(parseColor(a.color.ifBlank { "#4f46e5" }))
                            Spacer(Modifier.width(0.6.rem))
                            Column(Modifier.weight(1f)) {
                                Text(accountLabel(a), color = side.fg, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                use?.let { Text(tr("{used} of {limit}", "used" to fileSize(it.used), "limit" to fileSize(it.limit)), color = side.faint, fontSize = 0.8.remSp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A path part (`.crumb`): 0.3rem 0.5rem, 600, the cloud icon on the first. */
@Composable
private fun Crumb(label: String, icon: String?, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier.clip(RoundedCornerShape(t.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.5.rem + 1.dp, vertical = 0.3.rem + 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 16.dp, tint = t.fg); Spacer(Modifier.width(0.4.rem)) }
        Text(label, color = t.fg, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** View choices (Tern Beta's own: sort and list/grid), behind a ghost "…" in the bar. */
@Composable
private fun ViewMenu(grid: Boolean, sort: SortBy, desc: Boolean, onGrid: (Boolean) -> Unit, onSort: (SortBy) -> Unit) {
    val t = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    Box {
        TButton(null, { open = true }, kind = Kind.GHOST, icon = "more", contentDescription = tr("Sort"))
        DropdownMenu(open, { open = false }, containerColor = t.surface) {
            for ((s, label) in listOf(SortBy.NAME to tr("Name"), SortBy.SIZE to tr("Size"), SortBy.MODIFIED to tr("Modified"))) {
                DropdownMenuItem(
                    text = { Text(label + if (s == sort) (if (desc) "  ↓" else "  ↑") else "", color = t.fg, fontWeight = if (s == sort) FontWeight.SemiBold else FontWeight.Normal) },
                    onClick = { onSort(s); open = false },
                )
            }
            HorizontalDivider(color = t.border)
            DropdownMenuItem(
                text = { Text(if (grid) tr("Show as list") else tr("Show as grid"), color = t.fg) },
                onClick = { onGrid(!grid); open = false },
            )
        }
    }
}

/** `.status`: a quiet boxed line (offline). */
@Composable
private fun StatusLine(icon: String, text: String) {
    val t = LocalTokens.current
    val shape = RoundedCornerShape(t.radiusSm)
    Row(
        Modifier.padding(start = 0.9.rem, end = 0.9.rem, top = 0.5.rem).fillMaxWidth().clip(shape)
            .background(t.surface2).border(1.dp, t.border, shape).padding(horizontal = 0.75.rem, vertical = 0.45.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 14.dp, tint = t.muted)
        Spacer(Modifier.width(0.4.rem))
        Text(text, color = t.muted, fontSize = 0.85.remSp, lineHeight = 1.2.remSp)
    }
}

/** `.empty`: icon 44 (faint), the text (muted), a tip (faint, 0.85em). */
@Composable
private fun Empty(icon: String, text: String, tip: String?, modifier: Modifier) {
    val t = LocalTokens.current
    Column(modifier.padding(vertical = 4.rem, horizontal = 1.rem), horizontalAlignment = Alignment.CenterHorizontally) {
        TernIcon(icon, null, size = 44.dp, tint = t.faint)
        Spacer(Modifier.height(0.2.rem))
        Text(text, color = t.muted, textAlign = TextAlign.Center)
        if (tip != null) Text(tip, color = t.faint, fontSize = 0.85.remSp, textAlign = TextAlign.Center)
    }
}

/** The table head (`.row.head`): faint, 0.78em, 600, uppercase; tap a column to sort by it. */
@Composable
private fun Head(wide: Boolean, sort: SortBy, desc: Boolean, onSort: (SortBy) -> Unit) {
    val t = LocalTokens.current
    @Composable
    fun H(s: SortBy, label: String, m: Modifier) {
        val arrow = if (s == sort && (s != SortBy.NAME || desc)) (if (desc) " ↓" else " ↑") else ""
        Text((label + arrow).uppercase(), m.clickable { onSort(s) }, color = t.faint, fontSize = 0.78.remSp, lineHeight = 1.45.remSp,
            fontWeight = FontWeight.SemiBold, letterSpacing = (0.78 * 14 * 0.03).sp, maxLines = 1)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 0.6.rem, vertical = 0.45.rem), verticalAlignment = Alignment.CenterVertically) {
        H(SortBy.NAME, tr("Name"), Modifier.weight(1f))
        Spacer(Modifier.width(0.8.rem))
        H(SortBy.SIZE, tr("Size"), Modifier.width(5.rem))
        if (wide) { Spacer(Modifier.width(0.8.rem)); H(SortBy.MODIFIED, tr("Modified"), Modifier.width(7.rem)) }
    }
}

/** A row (`.row.item`): icon 18 (folders in the accent), the name, the size (muted, 0.88em) in a 5rem column. */
@Composable
private fun Line(n: FileNode, wide: Boolean, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(t.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.6.rem, vertical = 0.45.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(if (n.isFolder) "folder" else "file", null, size = 18.dp, tint = if (n.isFolder) t.accent else t.muted)
        Spacer(Modifier.width(0.6.rem))
        Text(n.name, Modifier.weight(1f), color = t.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(0.8.rem))
        Text(if (n.isFolder) "" else fileSize(n.size), Modifier.width(5.rem), color = t.muted, fontSize = 0.88.remSp, maxLines = 1)
        if (wide) {
            Spacer(Modifier.width(0.8.rem))
            Text(if (n.modified > 0) shortDate(n.modified) else "", Modifier.width(7.rem), color = t.muted, fontSize = 0.88.remSp, maxLines = 1)
        }
    }
}

/** A grid card (Tern Beta's grid view). */
@Composable
private fun Card(n: FileNode, onClick: () -> Unit) {
    val t = LocalTokens.current
    val shape = RoundedCornerShape(t.radiusSm)
    Column(
        Modifier.clip(shape).background(t.surface).border(1.dp, t.border, shape).clickable(onClick = onClick).padding(0.7.rem),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TernIcon(if (n.isFolder) "folder" else "file", null, size = 40.dp, tint = if (n.isFolder) t.accent else t.muted)
        Spacer(Modifier.height(0.4.rem))
        Text(n.name, color = t.fg, fontSize = 0.88.remSp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, lineHeight = 1.15.remSp)
        Text(if (n.isFolder) " " else fileSize(n.size), color = t.faint, fontSize = 0.78.remSp, maxLines = 1)
    }
}

/** The new folder row: folder icon + an input (`.name input`: 0.2rem 0.45rem), confirm / cancel. */
@Composable
private fun NewFolderField(value: String, onChange: (String) -> Unit, onCancel: () -> Unit, onDone: (String) -> Unit) {
    val t = LocalTokens.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val shape = RoundedCornerShape(t.radiusSm)
    Row(Modifier.fillMaxWidth().padding(horizontal = 0.6.rem, vertical = 0.3.rem), verticalAlignment = Alignment.CenterVertically) {
        TernIcon("folder", null, size = 18.dp, tint = t.accent)
        Spacer(Modifier.width(0.6.rem))
        BasicTextField(
            value, onChange, Modifier.weight(1f).focusRequester(focus), singleLine = true,
            textStyle = TextStyle(color = t.fg, fontSize = 1.remSp, lineHeight = 1.45.remSp), cursorBrush = SolidColor(t.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (value.isNotBlank()) onDone(value) else onCancel() }),
            decorationBox = { inner ->
                Box(Modifier.clip(shape).background(t.surface).border(1.dp, t.accent, shape).padding(horizontal = 0.45.rem, vertical = 0.2.rem)) {
                    if (value.isEmpty()) Text(tr("Folder name"), color = t.faint)
                    inner()
                }
            },
        )
        TButton(null, { if (value.isNotBlank()) onDone(value) else onCancel() }, kind = Kind.GHOST, icon = "check", contentDescription = tr("Create"))
        TButton(null, onCancel, kind = Kind.GHOST, icon = "close", contentDescription = tr("Cancel"))
    }
}

/** A file's (or folder's) details, covering the list on phones (`.details` with "Back to the list"). */
@Composable
private fun Details(
    account: String,
    node: FileNode,
    online: Boolean,
    nav: Nav,
    onBack: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onDeleted: (String) -> Unit,
) {
    val t = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember(node.id, node.blobId) { mutableStateOf<FilePreview?>(null) }
    var image by remember(node.id, node.blobId) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(node.id, node.blobId) { mutableStateOf(false) }
    var renaming by remember(node.id) { mutableStateOf<TextFieldValue?>(null) }
    var confirmDelete by remember(node.id) { mutableStateOf(false) }
    var moving by remember(node.id) { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember(node.id) { mutableStateOf<String?>(null) }
    var notice by remember(node.id) { mutableStateOf<String?>(null) }

    fun run(label: String, block: suspend () -> Unit) {
        busy = label; error = null; notice = null
        scope.launch {
            try { block() } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = errorText(e)
            } finally { busy = null }
        }
    }

    LaunchedEffect(node.id, node.blobId, online) {
        if (node.isFolder || !online || preview != null) return@LaunchedEffect
        loading = true
        val p = try { Files.preview(account, node) } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            FilePreview.None
        }
        if (p is FilePreview.Image) image = withContext(Dispatchers.Default) { decodeScaled(p.bytes) }
        preview = p
        loading = false
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data
        if (r.resultCode == Activity.RESULT_OK && uri != null) {
            run(tr("Downloading…")) {
                Files.saveTo(ctx, account, node, uri)
                notice = tr("{name} was saved.", "name" to node.name)
            }
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().background(t.well())) {
        BackToList(onBack)
        // `.info`: 1.1rem.
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(1.1.rem)) {
            // `.preview`: 9–22rem, surface, border, radius-sm.
            val shape = RoundedCornerShape(t.radiusSm)
            Box(
                Modifier.fillMaxWidth().heightIn(min = 9.rem, max = 22.rem).clip(shape).background(t.surface).border(1.dp, t.border, shape),
                contentAlignment = Alignment.Center,
            ) {
                val p = preview
                val img = image
                when {
                    node.isFolder -> TernIcon("folder", null, size = 64.dp, tint = t.faint)
                    loading -> Text(tr("Loading preview…"), color = t.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(1.5.rem))
                    img != null -> Image(img, tr("Preview of {name}", "name" to node.name), Modifier.fillMaxWidth().heightIn(max = 22.rem), contentScale = ContentScale.Fit)
                    p is FilePreview.Text -> SelectionContainer {
                        Text(p.text, Modifier.fillMaxWidth().heightIn(max = 22.rem).verticalScroll(rememberScrollState()).padding(0.7.rem),
                            color = t.fg, fontFamily = FontFamily.Monospace, fontSize = 0.8.remSp, lineHeight = 1.15.remSp)
                    }
                    else -> TernIcon("file", null, size = 64.dp, tint = t.faint)
                }
            }
            val r = renaming
            if (r != null) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                fun commit() {
                    renaming = null
                    val name = r.text.trim()
                    if (name.isNotEmpty() && name != node.name) run(tr("Renaming…")) { Files.rename(account, node.id, name) }
                }
                Row(Modifier.padding(top = 0.9.rem, bottom = 0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        r, { renaming = it }, Modifier.weight(1f).focusRequester(focus), singleLine = true,
                        textStyle = TextStyle(color = t.fg, fontSize = 1.remSp, lineHeight = 1.45.remSp), cursorBrush = SolidColor(t.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { commit() }),
                        decorationBox = { inner ->
                            Box(Modifier.clip(shape).background(t.surface).border(1.dp, t.accent, shape).padding(horizontal = 0.7.rem, vertical = 0.5.rem)) { inner() }
                        },
                    )
                    Spacer(Modifier.width(0.4.rem))
                    TButton(null, ::commit, kind = Kind.GHOST, icon = "check", contentDescription = tr("Rename"))
                }
            } else {
                // `h3`: 1.05rem, 0.9rem above, 0.4rem below.
                Text(node.name, color = t.fg, fontWeight = FontWeight.Bold, fontSize = 1.05.remSp, lineHeight = 1.4.remSp,
                    modifier = Modifier.padding(top = 0.9.rem, bottom = 0.4.rem))
            }
            Fact(tr("Kind"), kindOf(node))
            if (!node.isFolder) Fact(tr("Size"), fileSize(node.size))
            if (node.modified > 0) Fact(tr("Modified"), shortDate(node.modified))
            Spacer(Modifier.height(0.9.rem))

            // `.actions`: wrapping, 0.4rem apart.
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
                if (node.isFolder) {
                    TButton(tr("Open"), { onOpenFolder(node.id) })
                } else {
                    TButton(tr("Download"), {
                        val type = node.mediaType?.takeIf { it.isNotBlank() } ?: mimeFor(node.name)
                        save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
                            .putExtra(Intent.EXTRA_TITLE, safeFileName(node.name)))
                    }, icon = "download", enabled = online)
                    if (Files.mayOpen(node)) TButton(tr("Open with…"), {
                        run(tr("Opening…")) {
                            if (!Files.openWith(ctx, account, node)) error = tr("No app on this phone opens this kind of file. Save it instead.")
                        }
                    }, kind = Kind.SECONDARY, icon = "popOut", enabled = online)
                    TButton(tr("Send by mail"), {
                        val blob = node.blobId ?: return@TButton
                        nav.compose(account = account, attachBlobs = listOf(AttachBlob(account, blob, node.name, node.mediaType ?: mimeFor(node.name), node.size)))
                    }, kind = Kind.SECONDARY, icon = "mail")
                }
                TButton(tr("Rename"), {
                    val dot = node.name.lastIndexOf('.')
                    renaming = TextFieldValue(node.name, TextRange(0, if (dot > 0 && !node.isFolder) dot else node.name.length))
                }, kind = Kind.SECONDARY, enabled = online)
                TButton(tr("Move…"), { moving = true }, kind = Kind.SECONDARY, enabled = online)
                if (confirmDelete) {
                    TButton(if (node.isFolder) tr("Delete folder and contents?") else tr("Delete for good?"), {
                        confirmDelete = false
                        run(tr("Deleting…")) { Files.delete(account, listOf(node.id)); onDeleted(node.name) }
                    }, kind = Kind.DANGER)
                    TButton(tr("Cancel"), { confirmDelete = false }, kind = Kind.SECONDARY)
                } else {
                    TButton(null, { confirmDelete = true }, kind = Kind.GHOST, icon = "trash", enabled = online, contentDescription = tr("Delete"))
                }
            }
            if (confirmDelete) Text(tr("Files have no trash: this can't be undone."), color = t.danger, fontSize = 0.85.remSp, modifier = Modifier.padding(top = 0.6.rem))
            if (!online) Text(tr("Connect to change files"), color = t.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(top = 0.6.rem))
            busy?.let { Text(it, color = t.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(top = 0.6.rem)) }
            error?.let { Text(it, color = t.danger, modifier = Modifier.padding(top = 0.6.rem)) }
            notice?.let { Text(it, color = t.ok, modifier = Modifier.padding(top = 0.6.rem)) }
        }
    }

    if (moving) {
        FolderPicker(
            account = account,
            title = tr("Move {name}", "name" to node.name),
            action = tr("Move here"),
            exclude = if (node.isFolder) setOf(node.id) else emptySet(),
            onDismiss = { moving = false },
            onPick = { parent ->
                moving = false
                if (parent != node.parentId) run(tr("Moving…")) {
                    Files.move(account, listOf(node.id), parent)
                    notice = tr("{name} was moved.", "name" to node.name)
                }
            },
        )
    }
}

/** A `dl` line: the term (muted) in its own column, then the value; 0.88em. */
@Composable
private fun Fact(label: String, value: String) {
    val t = LocalTokens.current
    Row(Modifier.padding(vertical = 0.125.rem)) {
        Text(label, Modifier.widthIn(min = 4.5.rem), color = t.muted, fontSize = 0.88.remSp)
        Spacer(Modifier.width(0.8.rem))
        Text(value, color = t.fg, fontSize = 0.88.remSp)
    }
}

/** Decodes an image at most ~2048 px on its long side (previews only). */
private fun decodeScaled(bytes: ByteArray): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}

/** A folder to show when Files opens next: account and folder id (null = the top). */
object FilesNav {
    val reveal = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String?>?>(null)
}
