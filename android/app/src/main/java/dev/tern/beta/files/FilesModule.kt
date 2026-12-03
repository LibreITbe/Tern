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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.ViewList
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

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(t.paneBg).statusBarsPadding()) {
            // The bar: breadcrumbs, then New folder / Upload (wraps on phones, as on the desktop).
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (several) TButton(null, { drawer = true }, kind = Kind.GHOST, icon = "menu", contentDescription = tr("Accounts"))
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Crumb(if (several) fileAccounts.firstOrNull { it.key == account }?.let(::accountLabel) ?: tr("Files") else tr("Files"), "cloud") { open(null) }
                        for (p in path) {
                            Text("/", color = t.faint)
                            Crumb(p.name, null) { open(p.id) }
                        }
                    }
                    ViewMenu(grid, sort, desc,
                        onGrid = { grid = it; FilesPrefs.grid = it },
                        onSort = { s -> if (s == sort) { desc = !desc; FilesPrefs.descending = desc } else { sort = s; desc = false; FilesPrefs.sort = s; FilesPrefs.descending = false } },
                    )
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    busy?.let { Text(it, color = t.muted, fontSize = 13.sp) }
                    Spacer(Modifier.weight(1f))
                    TButton(tr("New folder"), { newFolder = "" }, kind = Kind.SECONDARY, icon = "folderPlus", enabled = online)
                    TButton(tr("Upload"), { upload.launch(arrayOf("*/*")) }, icon = "upload", enabled = online)
                }
            }
            HorizontalDivider(color = t.border)
            if (!online) StatusLine("offline", tr("Offline: showing the saved list. Changes and downloads need a connection."))
            error?.let { Text(it, color = t.danger, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) }
            notice?.let { Text(it, color = t.ok, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) }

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
                if (items.isEmpty() && creating == null && nodes != null) {
                    Empty("cloud", if (folder != null) tr("This folder is empty.") else tr("No files yet."),
                        if (online) tr("Use Upload to add files.") else null, Modifier.fillMaxSize().verticalScroll(rememberScrollState()))
                } else if (grid) {
                    LazyVerticalGrid(GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (creating != null) item { NewFolderField(creating, { newFolder = it }, { newFolder = null }) { name ->
                            newFolder = null
                            run(tr("Creating…")) { Files.createFolder(account, folder, name) }
                        } }
                        items(items, key = { it.id }) { n -> Card(n) { if (n.isFolder) open(n.id) else selectedId = n.id } }
                    }
                } else {
                    val wide = LocalConfiguration.current.screenWidthDp >= 600
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 24.dp)) {
                        item { Head(wide, sort, desc) { s -> if (s == sort) { desc = !desc; FilesPrefs.descending = desc } else { sort = s; desc = false; FilesPrefs.sort = s; FilesPrefs.descending = false } } }
                        if (creating != null) item { NewFolderField(creating, { newFolder = it }, { newFolder = null }) { name ->
                            newFolder = null
                            run(tr("Creating…")) { Files.createFolder(account, folder, name) }
                        } }
                        items(items, key = { it.id }) { n -> Line(n, wide) { if (n.isFolder) open(n.id) else selectedId = n.id } }
                    }
                }
            }
        }

        if (drawer) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).clickable { drawer = false })
            Column(
                Modifier.fillMaxHeight().width(280.dp).background(t.ink ?: t.surface).statusBarsPadding().padding(horizontal = 10.dp),
            ) {
                Text(tr("Files"), color = t.fg, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.padding(start = 8.dp, top = 16.dp, bottom = 12.dp))
                for (a in fileAccounts) {
                    val sel = a.key == account
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(t.radius * 0.6f)).background(if (sel) t.accentSoft else Color.Transparent)
                            .clickable { open(null, a.key); drawer = false }.padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(parseColor(a.color.ifBlank { "#4f46e5" })))
                        Spacer(Modifier.width(10.dp))
                        Text(accountLabel(a), color = t.fg, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun Crumb(label: String, icon: String?, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier.clip(RoundedCornerShape(t.radius * 0.6f)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { TernIcon(icon, null, size = 16.dp, tint = t.fg); Spacer(Modifier.width(6.dp)) }
        Text(label, color = t.fg, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun ViewMenu(grid: Boolean, sort: SortBy, desc: Boolean, onGrid: (Boolean) -> Unit, onSort: (SortBy) -> Unit) {
    val t = LocalTokens.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.AutoMirrored.Outlined.Sort, tr("Sort"), tint = t.muted) }
        DropdownMenu(open, { open = false }, containerColor = t.surface) {
            for ((s, label) in listOf(SortBy.NAME to tr("Name"), SortBy.SIZE to tr("Size"), SortBy.MODIFIED to tr("Modified"))) {
                DropdownMenuItem(
                    text = { Text(label + if (s == sort) (if (desc) "  ↓" else "  ↑") else "", color = t.fg, fontWeight = if (s == sort) FontWeight.SemiBold else FontWeight.Normal) },
                    onClick = { onSort(s); open = false },
                )
            }
        }
    }
    IconButton({ onGrid(!grid) }) {
        Icon(if (grid) Icons.Outlined.ViewList else Icons.Outlined.GridView, if (grid) tr("Show as list") else tr("Show as grid"), tint = t.muted)
    }
}

@Composable
private fun StatusLine(icon: String, text: String) {
    val t = LocalTokens.current
    Row(
        Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(t.radius * 0.6f))
            .background(t.surface2).border(1.dp, t.border, RoundedCornerShape(t.radius * 0.6f)).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 14.dp, tint = t.muted)
        Spacer(Modifier.width(6.dp))
        Text(text, color = t.muted, fontSize = 13.sp)
    }
}

@Composable
private fun Empty(icon: String, text: String, tip: String?, modifier: Modifier) {
    val t = LocalTokens.current
    Column(modifier.padding(top = 64.dp, start = 16.dp, end = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TernIcon(icon, null, size = 44.dp, tint = t.faint)
        Spacer(Modifier.height(6.dp))
        Text(text, color = t.muted, textAlign = TextAlign.Center)
        if (tip != null) Text(tip, color = t.faint, fontSize = 13.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Head(wide: Boolean, sort: SortBy, desc: Boolean, onSort: (SortBy) -> Unit) {
    val t = LocalTokens.current
    @Composable
    fun H(s: SortBy, label: String, m: Modifier) {
        val arrow = if (s == sort) (if (desc) " ↓" else " ↑") else ""
        Text((label + arrow).uppercase(), m.clickable { onSort(s) }.padding(vertical = 6.dp), color = t.faint, fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 0.4.sp, maxLines = 1)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        H(SortBy.NAME, tr("Name"), Modifier.weight(1f))
        H(SortBy.SIZE, tr("Size"), Modifier.width(80.dp))
        if (wide) H(SortBy.MODIFIED, tr("Modified"), Modifier.width(112.dp))
    }
}

@Composable
private fun Line(n: FileNode, wide: Boolean, onClick: () -> Unit) {
    val t = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(t.radius * 0.6f)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(if (n.isFolder) "folder" else "file", null, size = 18.dp, tint = if (n.isFolder) t.accent else t.muted)
        Spacer(Modifier.width(10.dp))
        Text(n.name, Modifier.weight(1f), color = t.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (n.isFolder) "" else fileSize(n.size), Modifier.width(80.dp), color = t.muted, fontSize = 13.sp, maxLines = 1)
        if (wide) Text(if (n.modified > 0) shortDate(n.modified) else "", Modifier.width(112.dp), color = t.muted, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun Card(n: FileNode, onClick: () -> Unit) {
    val t = LocalTokens.current
    Column(
        Modifier.clip(RoundedCornerShape(t.radius * 0.7f)).background(t.surface.copy(alpha = 0.6f))
            .border(1.dp, t.border, RoundedCornerShape(t.radius * 0.7f)).clickable(onClick = onClick).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TernIcon(if (n.isFolder) "folder" else "file", null, size = 40.dp, tint = if (n.isFolder) t.accent else t.muted)
        Spacer(Modifier.height(6.dp))
        Text(n.name, color = t.fg, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, lineHeight = 16.sp)
        Text(if (n.isFolder) " " else fileSize(n.size), color = t.faint, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun NewFolderField(value: String, onChange: (String) -> Unit, onCancel: () -> Unit, onDone: (String) -> Unit) {
    val t = LocalTokens.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TernIcon("folder", null, size = 18.dp, tint = t.accent)
        Spacer(Modifier.width(10.dp))
        OutlinedTextField(
            value, onChange, Modifier.weight(1f).focusRequester(focus),
            placeholder = { Text(tr("Folder name")) }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (value.isNotBlank()) onDone(value) else onCancel() }),
        )
        TButton(null, { if (value.isNotBlank()) onDone(value) else onCancel() }, kind = Kind.GHOST, icon = "check", contentDescription = tr("Create"))
        TButton(null, onCancel, kind = Kind.GHOST, icon = "close", contentDescription = tr("Cancel"))
    }
}

/** A file's (or folder's) details, covering the list on phones ("Back to the list"). */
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

    Column(Modifier.fillMaxSize().background(t.paneBg).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
            TButton(tr("Back to the list"), onBack, kind = Kind.GHOST, icon = "left")
        }
        HorizontalDivider(color = t.border)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
            // Preview box.
            Box(
                Modifier.fillMaxWidth().heightIn(min = 144.dp, max = 420.dp).clip(RoundedCornerShape(t.radius * 0.6f))
                    .background(t.surface).border(1.dp, t.border, RoundedCornerShape(t.radius * 0.6f)),
                contentAlignment = Alignment.Center,
            ) {
                val p = preview
                val img = image
                when {
                    node.isFolder -> TernIcon("folder", null, size = 64.dp, tint = t.accent)
                    loading -> Text(tr("Loading preview…"), color = t.muted, modifier = Modifier.padding(24.dp))
                    img != null -> Image(img, tr("Preview of {name}", "name" to node.name), Modifier.fillMaxWidth().heightIn(max = 420.dp), contentScale = ContentScale.Fit)
                    p is FilePreview.Text -> SelectionContainer {
                        Text(p.text, Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                            color = t.fg, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    else -> TernIcon("file", null, size = 64.dp, tint = t.faint)
                }
            }
            Spacer(Modifier.height(14.dp))
            val r = renaming
            if (r != null) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                fun commit() {
                    renaming = null
                    val name = r.text.trim()
                    if (name.isNotEmpty() && name != node.name) run(tr("Renaming…")) { Files.rename(account, node.id, name) }
                }
                OutlinedTextField(
                    r, { renaming = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text(tr("New name")) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { commit() }),
                    trailingIcon = { IconButton(::commit) { TernIcon("check", tr("Rename"), size = 20.dp) } },
                )
            } else {
                Text(node.name, color = t.fg, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            }
            Spacer(Modifier.height(8.dp))
            Fact(tr("Kind"), kindOf(node))
            if (!node.isFolder) Fact(tr("Size"), fileSize(node.size))
            if (node.modified > 0) Fact(tr("Modified"), shortDate(node.modified))
            Spacer(Modifier.height(14.dp))

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                TButton(tr("Move…"), { moving = true }, kind = Kind.SECONDARY, icon = "move", enabled = online)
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
            if (confirmDelete) Text(tr("Files have no trash: this can't be undone."), color = t.danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            if (!online) Text(tr("Connect to change files"), color = t.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            busy?.let { Text(it, color = t.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp)) }
            error?.let { Text(it, color = t.danger, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp)) }
            notice?.let { Text(it, color = t.ok, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp)) }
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

@Composable
private fun Fact(label: String, value: String) {
    val t = LocalTokens.current
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(label, Modifier.width(96.dp), color = t.muted, fontSize = 14.sp)
        Text(value, color = t.fg, fontSize = 14.sp)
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
