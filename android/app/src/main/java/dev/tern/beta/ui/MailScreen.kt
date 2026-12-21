package dev.tern.beta.ui

import dev.tern.beta.ui.hintScroll
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.lerp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import kotlinx.coroutines.flow.map
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.store.MailboxRow
import dev.tern.beta.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The folder title for a place. */
fun folderName(m: MailboxRow): String {
    val en = when (m.role) {
        "inbox" -> "Inbox"; "sent" -> "Sent"; "drafts" -> "Drafts"; "trash" -> "Trash"; "junk" -> "Junk"
        "archive" -> "Archive"; "snoozed" -> "Snoozed"; "scheduled" -> "Scheduled"; else -> return m.name
    }
    return I18n.t("folder:$en").removePrefix("folder:")
}

private val ROLE_ORDER = listOf("inbox", "snoozed", "drafts", "scheduled", "sent", "archive", "junk", "trash")

/** Folders as a tree, depth-first, role folders first. */
fun folderTree(boxes: List<MailboxRow>): List<Pair<MailboxRow, Int>> {
    val children = boxes.groupBy { it.parentId }
    val out = mutableListOf<Pair<MailboxRow, Int>>()
    fun walk(parent: String?, depth: Int) {
        val kids = children[parent].orEmpty().sortedWith(compareBy({ ROLE_ORDER.indexOf(it.role).let { i -> if (i < 0) 99 else i } }, { it.sortOrder }, { it.name.lowercase() }))
        for (k in kids) { out += k to depth; walk(k.id, depth + 1) }
    }
    walk(null, 0)
    val seen = out.map { it.first.id }.toSet()
    boxes.filter { it.id !in seen }.forEach { out += it to 0 }
    return out
}

fun roleIcon(role: String?): ImageVector = TernIcons.forRole(role)

/** Short date for list rows (format.ts `shortDate`): 2-digit time today, day + month this year, else the date. */
fun shortDate(unix: Long): String {
    val zone = ZoneId.systemDefault()
    val t = Instant.ofEpochSecond(unix).atZone(zone)
    val now = ZonedDateTime.now(zone)
    val loc = I18n.locale
    fun pattern(skeleton: String) = android.text.format.DateFormat.getBestDateTimePattern(loc, skeleton)
    return when {
        t.toLocalDate() == now.toLocalDate() -> {
            // Intl's hour: "2-digit" pads the hour in 12- and 24-hour locales alike.
            val p = pattern("jjmm").replace(Regex("(?<![hHkK])([hHkK])(?![hHkK])"), "$1$1")
            t.format(DateTimeFormatter.ofPattern(p, loc))
        }
        t.year == now.year -> t.format(DateTimeFormatter.ofPattern(pattern("MMMd"), loc))
        else -> t.format(DateTimeFormatter.ofPattern(pattern("yMMMd"), loc))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MailScreen(
    place: Place,
    onPlace: (Place) -> Unit,
    onOpen: (Row) -> Unit,
    onCompose: () -> Unit,
    onAddAccount: () -> Unit,
    onSettings: () -> Unit,
    onSearch: () -> Unit,
    smart: @Composable (Place.Smart) -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val prefs by dev.tern.beta.settings.Prefs.value.collectAsState()
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val boxes by app.db.mail().allMailboxes().collectAsState(emptyList())
    val status by app.accounts.status.collectAsState()
    val currentBox = (place as? Place.Folder)?.let { p -> boxes.firstOrNull { it.account == p.account && it.id == p.mailboxId } }
    val outgoing = currentBox?.role in setOf("sent", "drafts", "scheduled")
    /** The Screener folder (top level, no role, by name like the drawer): one row per sender. */
    val screenerHere = currentBox != null && currentBox.parentId == null && currentBox.role == null &&
        currentBox.name.equals(dev.tern.core.filters.SCREENER_FOLDER, ignoreCase = true)
    /** An own Stalwart account's Trash: the header offers "Recover deleted items". */
    val recoverHere = if (currentBox?.role == "trash") accounts.firstOrNull { it.key == currentBox.account }?.takeIf(::recoverable)?.key else null
    var recoverFor by remember { mutableStateOf<String?>(null) }
    recoverFor?.let { dev.tern.beta.settings.pages.RecoverDialog(it) { recoverFor = null } }
    RefreshAccountInfo(accounts, status)
    val isInbox = place == Place.Inboxes || (place is Place.Folder && boxes.firstOrNull { it.account == place.account && it.id == place.mailboxId }?.role == "inbox")
    val tabs = prefs.splitInbox && isInbox
    // Coming back from a message (or another module): the list as it was left (ListMemory).
    val back = remember { ListMemory.take(place) }
    var tab by rememberSaveable(place) { mutableStateOf(back?.tab) }
    var limit by remember(place, tab) { mutableIntStateOf(back?.takeIf { it.place == place && it.tab == tab }?.limit ?: 60) }
    // Rows carry the place they were read for: right after switching folders the previous
    // folder's rows (or an empty list) must not show for a moment.
    val listKey = Triple(place, if (tabs) tab else null, prefs.threaded)
    val keyed by remember(place, limit, tab, prefs.threaded) {
        MailData.rows(place, limit, prefs.threaded, if (tabs) tab else null).map { listKey to it }
    }.collectAsState(null)
    val rows = keyed?.takeIf { it.first == listKey }?.second
    val counts by remember(place) {
        app.db.mail().inboxCounts((place as? Place.Folder)?.account)
    }.collectAsState(emptyList())
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    // Back closes the folder drawer first (Tauri: backLayer for the drawer).
    androidx.activity.compose.BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
    var refreshing by remember { mutableStateOf(false) }
    var caught by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val leaving by rememberUpdatedState(ListMemory.Pos(place, tab, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, limit))
    DisposableEffect(Unit) {
        onDispose { ListMemory.last = leaving.copy(index = listState.firstVisibleItemIndex, offset = listState.firstVisibleItemScrollOffset) }
    }
    // New mail at the top: a lazy list keeps the row that was first in place, so the new one
    // landed just above the screen. When the list was at its top, stay there.
    var lastFirst by remember(place, tab) { mutableStateOf<String?>(null) }
    val firstKey = rows?.firstOrNull()?.key
    LaunchedEffect(firstKey) {
        val old = lastFirst
        lastFirst = firstKey
        if (old == null || firstKey == null || old == firstKey) return@LaunchedEffect
        // Where the old first row is now: the list may already show the new layout (old row
        // anchored at its new index) or not yet (still index 0).
        val oldAt = rows?.indexOfFirst { it.key == old } ?: -1
        val idx = listState.firstVisibleItemIndex
        if (listState.firstVisibleItemScrollOffset < 40 && (idx == 0 || idx == oldAt)) listState.scrollToItem(0)
    }
    // The rows load again after the screen comes back: scroll to where it was once they're there
    // (an empty first measure would have put the list at its top).
    var restored by remember { mutableStateOf(back == null || back.index == 0) }
    LaunchedEffect(rows != null) {
        val b = back ?: return@LaunchedEffect
        val list = rows ?: return@LaunchedEffect
        if (!restored && b.place == place && b.tab == tab && list.isNotEmpty()) listState.scrollToItem(minOf(b.index, list.lastIndex), b.offset)
        restored = true
    }
    val snack = remember { SnackbarHostState() }
    val multi = accounts.size > 1

    val title = when (place) {
        is Place.Folder -> boxes.firstOrNull { it.account == place.account && it.id == place.mailboxId }?.let(::folderName) ?: ""
        Place.Inboxes -> if (multi) tr("All inboxes") else tr("Inbox")
        Place.Unread -> tr("Unread")
        Place.Flagged -> tr("Flagged")
        is Place.Keyword -> place.title
        is Place.Search -> place.title ?: place.query
        is Place.Smart -> place.title
    }
    val rowMailbox: (Row) -> String? = { r -> MailData.actionMailbox(r, place, boxes) }
    LaunchedEffect(place) { MailData.currentPlace = place }

    // Long-press selection (MessageList `touchSelect`): taps then toggle, back clears.
    var checked by remember(place, tab) { mutableStateOf(emptySet<String>()) }
    androidx.activity.compose.BackHandler(enabled = checked.isNotEmpty() && !drawer.isOpen) { checked = emptySet() }
    var snoozeFor by remember { mutableStateOf<Row?>(null) }

    // Batched delivery: mail after the last delivery time waits (VIPs don't), until "Show now".
    var clock by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); clock = System.currentTimeMillis() / 1000 } }
    var showHeldUntil by rememberSaveable { mutableLongStateOf(0L) }
    val holds = place == Place.Inboxes || place == Place.Unread || (place is Place.Folder && isInbox)
    val release = if (holds && clock >= showHeldUntil) dev.tern.core.text.lastSlot(prefs.deliveryTimes, clock) else null
    val isVip: (Row) -> Boolean = { r -> r.summary.from.any { f -> prefs.vips.any { it.equals(f.email.trim(), true) } } }
    val visible = rows?.let { list -> if (release == null) list else list.filter { it.summary.receivedAt <= release || isVip(it) } }
    val heldCount = (rows?.size ?: 0) - (visible?.size ?: 0)
    val nextDelivery = if (heldCount > 0) dev.tern.core.text.nextSlot(prefs.deliveryTimes, clock) else null

    LaunchedEffect(listState, rows?.size) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
            val n = rows?.size ?: return@collect
            if (n > 0 && last >= n - 10 && n >= limit - 5) {
                MailData.ensure(place, limit + 60)
                limit += 60
            }
        }
    }
    LaunchedEffect(place) { MailData.ensure(place, 60) }
    LaunchedEffect(visible) {
        visible?.let { list -> MailData.shown = list; if (checked.isNotEmpty()) checked = checked.filter { k -> list.any { it.key == k } }.toSet() }
    }
    val searchOffline by MailData.searchOffline.collectAsState()
    var destroyFor by remember { mutableStateOf<Row?>(null) }
    destroyFor?.let { r ->
        AlertDialog(
            onDismissRequest = { destroyFor = null },
            containerColor = tk.surface,
            title = { Text(tr("Delete forever?")) },
            text = { Text(tr("This conversation is deleted for good. It can't be undone.")) },
            confirmButton = { TextButton({ destroyFor = null; dev.tern.beta.TernApp.instance.scope.launch { MailData.act(r, "trash", rowMailbox(r)) } }) { Text(tr("Delete forever"), color = tk.danger) } },
            dismissButton = { TextButton({ destroyFor = null }) { Text(tr("Cancel")) } },
        )
    }
    snoozeFor?.let { r ->
        SnoozeSheet(r.summary.subject, onPick = { t -> snoozeFor = null; dev.tern.beta.TernApp.instance.scope.launch { MailData.snooze(r, rowMailbox(r), t) } }, onDismiss = { snoozeFor = null })
    }
    LaunchedEffect(Unit) {
        app.accounts.events.collect { e ->
            if (e is dev.tern.beta.sync.AppEvent.ActionFailed) snack.showSnackbar(tr("Couldn't do that: {reason}", "reason" to translateMessage(e.reason)))
        }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            MailDrawer(
                place, accounts, boxes, status, prefs,
                onPlace = { onPlace(it); scope.launch { drawer.close() } },
                onCompose = { onCompose(); scope.launch { drawer.close() } },
                onAddAccount = { onAddAccount(); scope.launch { drawer.close() } },
                onSettings = { onSettings(); scope.launch { drawer.close() } },
                onClose = { scope.launch { drawer.close() } },
            )
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = Color.Transparent,
                contentColor = LocalTokens.current.fg,
                contentWindowInsets = WindowInsets.statusBars,
                floatingActionButton = { if (checked.isEmpty()) Box(Modifier.tourTarget("compose")) { ComposeFab(onCompose) } },
                bottomBar = bottomBar,
                snackbarHost = { SnackbarHost(snack) },
            ) { pad ->
                Column(Modifier.padding(pad).consumeWindowInsets(pad).fillMaxSize().background(if (place is Place.Smart) Color.Transparent else tk.paneBg)) {
                    if (place is Place.Smart) {
                        // Smart views draw their own header.
                        Box(Modifier.fillMaxSize()) { smart(place) }
                        return@Column
                    }
                    val selected = visible.orEmpty().filter { it.key in checked }
                    if (selected.isNotEmpty()) {
                        // The selection bar in place of the search field and the title.
                        SelectBar(
                            selected, visible.orEmpty(), accounts, boxes, rowMailbox,
                            onClear = { checked = emptySet() },
                            onSelectAll = { checked = visible.orEmpty().map { it.key }.toSet() },
                        )
                    } else {
                    // Search pill, then the title row (MailView's phone layout: all inside the list pane).
                    Row(
                        Modifier.padding(start = 0.75.rem, end = 0.75.rem, top = 0.75.rem, bottom = 0.2.rem).fillMaxWidth().height(36.dp).tourTarget("search")
                            .clip(RoundedCornerShape(50)).background(tk.surface2).border(1.dp, tk.border, RoundedCornerShape(50))
                            .clickable(onClick = onSearch).padding(start = 0.75.rem, end = 0.4.rem),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TernIcon("search", null, size = 16.dp, tint = tk.faint)
                        Spacer(Modifier.width(0.6.rem))
                        Text(if (multi) tr("Search all accounts") else tr("Search"), color = tk.faint)
                    }
                    Row(Modifier.fillMaxWidth().padding(start = 0.7.rem, end = 0.75.rem, top = 0.55.rem, bottom = 0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(32.dp).tourTarget("menu").clip(RoundedCornerShape(tk.radius / 2)).clickable { scope.launch { drawer.open() } }, contentAlignment = Alignment.Center) {
                            TernIcon("menu", tr("Folders"), size = 20.dp, tint = tk.fg)
                        }
                        Spacer(Modifier.width(0.5.rem))
                        Text(title, fontSize = tk.titleSize, fontWeight = FontWeight(750), letterSpacing = (tk.titleSize.value * -0.02f).sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                            style = androidx.compose.ui.text.TextStyle(brush = if (Looks.style.value == Style.AURORA) auroraTitleBrush() else null))
                        if (recoverHere != null) {
                            Box(Modifier.size(32.dp).clip(RoundedCornerShape(tk.radius / 2)).clickable { recoverFor = recoverHere }, contentAlignment = Alignment.Center) {
                                TernIcon("undo", tr("Recover deleted items"), size = 16.dp, tint = tk.muted)
                            }
                        }
                    }
                    }
                    if (tabs) Box(Modifier.tourTarget("tabs")) { InboxTabs(tab, counts, onRead = { onPlace(Place.Smart("newsletters", tr("Newsletters"))) }) { tab = it } }
                    OfflineBanner(accounts, status)
                    if (place is Place.Search && searchOffline) {
                        Text(tr("Some results come from mail saved on this device only."), color = tk.muted, fontSize = 0.88.remSp,
                            modifier = Modifier.padding(horizontal = 0.75.rem, vertical = 0.3.rem))
                    }
                    if (heldCount > 0 && nextDelivery != null) HeldBanner(heldCount, nextDelivery) { showHeldUntil = nextDelivery }
                    val pullState = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
                    val visibleNow by rememberUpdatedState(visible)
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshing = true
                            val before = visibleNow?.take(30)?.map { it.key }?.toSet().orEmpty()
                            scope.launch {
                                app.accounts.wakeAll(); delay(1200)
                                // New mail at the top: the tern comes back with a fish.
                                caught = visibleNow?.take(5)?.any { it.key !in before } == true
                                refreshing = false
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        state = pullState,
                        indicator = {
                            if (animationsOff()) androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.Indicator(
                                state = pullState, isRefreshing = refreshing, modifier = Modifier.align(Alignment.TopCenter))
                            else TernPullIndicator(pullState, refreshing, caught, Modifier.align(Alignment.TopCenter))
                        },
                    ) {
                        if (screenerHere && currentBox != null) {
                            ScreenerView(currentBox.account, currentBox.id, onOpen)
                            return@PullToRefreshBox
                        }
                        val list = visible
                        // A folder the server says has mail, but nothing cached yet: its first page is on its way.
                        val coming = list != null && list.isEmpty() && place is Place.Folder && tab == null &&
                            (boxes.firstOrNull { it.account == place.account && it.id == place.mailboxId }?.totalEmails ?: 0) > 0
                        if (coming) LaunchedEffect(place) { MailData.ensure(place, 60) }
                        if (coming) Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 3.rem), contentAlignment = Alignment.TopCenter) {
                            CircularProgressIndicator(Modifier.size(28.dp), color = tk.accent, strokeWidth = 2.5.dp)
                        } else if (list != null && list.isEmpty()) {
                            // Scrollable, so pull to refresh works on an empty list too.
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                when {
                                    place is Place.Search -> NothingHere(tr("Nothing found"))
                                    isInbox -> InboxZero()
                                    else -> NothingHere()
                                }
                            }
                        }
                        val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 0.15.rem, end = 0.15.rem, top = 0.2.rem),
                            verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            items(list.orEmpty(), key = { it.key }) { r ->
                                val isChecked = r.key in checked
                                SwipeRow(
                                    // Settings › Reading "Swipe messages with your finger" (swipeActions) off = no swipes.
                                    r, if (checked.isEmpty() && prefs.swipeActions) prefs.swipeLeft else "none", if (checked.isEmpty() && prefs.swipeActions) prefs.swipeRight else "none",
                                    onSwipe = { action ->
                                        val box = rowMailbox(r)
                                        val forever = boxes.firstOrNull { it.account == r.account && it.id == box }?.role == "trash" ||
                                            accounts.firstOrNull { it.key == r.account }?.sharedFrom != null
                                        when {
                                            action == "snooze" -> snoozeFor = r
                                            action == "trash" && forever -> destroyFor = r
                                            else -> dev.tern.beta.TernApp.instance.scope.launch { MailData.act(r, action, box) }
                                        }
                                    },
                                ) {
                                    MessageRow(
                                        r, multi && place !is Place.Folder, accounts.firstOrNull { it.key == r.account }?.color,
                                        checked = isChecked,
                                        outgoing = outgoing,
                                        onLongClick = {
                                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                            checked = checked + r.key
                                        },
                                    ) {
                                        if (checked.isNotEmpty()) checked = if (isChecked) checked - r.key else checked + r.key
                                        else onOpen(r)
                                    }
                                }
                            }
                            item { Spacer(Modifier.height(96.dp)) }
                        }
                    }
                }
            }
        }
    }
}

/** The inbox split: All / People / Newsletters / Notifications, with counts (InboxTabs.svelte). */
@Composable
private fun InboxTabs(tab: String?, counts: List<dev.tern.beta.store.CategoryCount>, onRead: () -> Unit, onTab: (String?) -> Unit) {
    val tk = LocalTokens.current
    val all = counts.sumOf { it.unread }
    val items = listOf(null to "All", "people" to "People", "newsletters" to "Newsletters", "notifications" to "Notifications")
    Column(Modifier.fillMaxWidth().padding(start = 0.75.rem, end = 0.75.rem, bottom = 0.4.rem)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(0.1.rem), verticalAlignment = Alignment.CenterVertically) {
          Row(Modifier.weight(1f).hintScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(0.1.rem)) {
            for ((key, label) in items) {
                val n = if (key == null) all else counts.firstOrNull { it.category == key }?.unread ?: 0
                val on = tab == key
                Box(Modifier.clip(RoundedCornerShape(topStart = tk.radius / 2, topEnd = tk.radius / 2)).clickable { onTab(key) }) {
                    Row(Modifier.padding(start = 0.55.rem, end = 0.55.rem, top = 0.45.rem, bottom = 0.5.rem), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(label), fontSize = 0.88.remSp, fontWeight = FontWeight(if (on) 650 else 550), color = if (on) tk.fg else tk.muted, maxLines = 1)
                        if (n > 0) {
                            Spacer(Modifier.width(4.dp))
                            Text(if (n > 999) "999+" else n.toString(), fontSize = 9.2.sp, lineHeight = 13.sp, fontWeight = FontWeight.SemiBold, color = if (on) tk.fg else tk.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.widthIn(min = 14.dp).clip(RoundedCornerShape(50)).background(tk.accent.copy(alpha = 0.16f)).padding(horizontal = 3.7.dp))
                        }
                    }
                    if (on) Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = 0.4.rem).fillMaxWidth().height(2.dp).clip(RoundedCornerShape(2.dp)).background(tk.accent))
                }
            }
          }
            // Newsletters: read them one after another (NewsletterView).
            if (tab == "newsletters") {
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(tk.radius / 2)).clickable(onClick = onRead), contentAlignment = Alignment.Center) {
                    TernIcon("book", tr("Read as a list"), size = 15.dp, tint = tk.accent)
                }
            }
        }
        HorizontalDivider(color = tk.border.copy(alpha = tk.border.alpha * 0.7f))
    }
}

/** The compose button: a rounded square in the primary gradient (the desktop phone FAB). */
@Composable
fun ComposeFab(onClick: () -> Unit) {
    val tk = LocalTokens.current
    Box(
        // MailView `.fab` box-shadow (0 8px 22px -6px accent 70 %), painted in the button's own layer
        // instead of a system elevation shadow: those were redrawn unevenly on phones (flicker).
        Modifier.size(3.6.rem).drawBehind {
            val r = 1.2.rem.toPx()
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.TRANSPARENT
                setShadowLayer(11.dp.toPx(), 0f, 8.dp.toPx(), tk.accent.copy(alpha = 0.7f).toArgb())
            }
            val inset = 6.dp.toPx()
            drawContext.canvas.nativeCanvas.drawRoundRect(inset, inset, size.width - inset, size.height - inset, r, r, paint)
        }
            .clip(RoundedCornerShape(1.2.rem)).background(primaryBrush()).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { TernIcon("compose", tr("New message"), size = 22.dp, tint = Color.White) }
}

fun parseColor(hex: String): Color = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(TernBlue)

/** A view in the drawer (Sidebar.svelte `views`): a tile when pinned, else a row under "More". */
private class DrawerView(val id: String, val label: String, val icon: String, val count: Int, val active: Boolean, val open: () -> Unit)

/** Business: the drawer is part of the ink column, light text on ink (app.css `aside.sidebar` rule). */
private fun drawerTokens(t: Tokens): Tokens {
    if (t.ink == null) return t
    val white = Color.White
    return t.copy(
        fg = hex("#e8ebf0"), muted = hex("#a3abb9"), faint = hex("#8e97a6"), border = white.copy(alpha = 0.08f),
        surface = hex("#1a2131"), surface2 = hex("#151b29"), countBg = t.accent, countFg = white,
        navSelectedBg = white.copy(alpha = 0.09f), navSelectedFg = white,
    )
}

/** `--radius-sm`. */
private val Tokens.radiusSm get() = radius * 0.55f

/** `color-mix(in srgb, var(--fg) N%, transparent)`: `--hover`, the tiles. */
private fun Tokens.fgMix(p: Float) = fg.copy(alpha = p)

/** `--nav-selected-shadow`: a soft lift in Glass and Aurora (light). */
private fun Modifier.navSelectedShadow(t: Tokens, selected: Boolean, shape: androidx.compose.ui.graphics.Shape): Modifier {
    val style = Looks.style.value
    return if (selected && !t.dark && t.ink == null && (style == Style.GLASS || style == Style.AURORA))
        this.shadow(3.dp, shape, clip = false, ambientColor = Color(0x22101828), spotColor = Color(0x22101828)) else this
}

@Composable
private fun MailDrawer(
    place: Place,
    accounts: List<dev.tern.beta.store.AccountRow>,
    boxes: List<MailboxRow>,
    status: Map<String, dev.tern.beta.sync.AccountStatus>,
    prefs: dev.tern.core.settings.Settings,
    onPlace: (Place) -> Unit,
    onCompose: () -> Unit,
    onAddAccount: () -> Unit,
    onSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val nav = LocalNav.current
    val outer = LocalTokens.current
    val tk = drawerTokens(outer)
    val bg = outer.ink ?: outer.surface
    val several = accounts.size > 1
    val inboxUnread = boxes.filter { it.role == "inbox" }.sumOf { it.unreadEmails }
    var moreOpen by remember { mutableStateOf(false) }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    val pinnedIds by PinnedViews.value.collectAsState()
    LaunchedEffect(Unit) { PinnedViews.load() }
    val storage by StorageState.value.collectAsState()
    val away by AwayState.value.collectAsState()
    val notes = rememberNotesIndex()
    var accountsOpen by remember { mutableStateOf(false) }
    var signInFor by remember { mutableStateOf<dev.tern.beta.store.AccountRow?>(null) }
    signInFor?.let { a -> SignInAgainDialog(a) { signInFor = null } }
    val cleanUp = { onPlace(Place.Smart("cleanup", tr("Clean up"))) }
    // Width: min(86vw, 21rem) (MailView's compact sidebar).
    val width = minOf(androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * 0.86f, 21f * 14f).dp

    val views = buildList {
        if (several && prefs.unifiedViews) {
            add(DrawerView("inboxes", "All inboxes", "inbox", inboxUnread, place == Place.Inboxes) { onPlace(Place.Inboxes) })
            add(DrawerView("unread", "Unread", "mail", 0, place == Place.Unread) { onPlace(Place.Unread) })
            add(DrawerView("flagged", "Flagged", "star", 0, place == Place.Flagged) { onPlace(Place.Flagged) })
        }
        if (prefs.vips.isNotEmpty()) add(DrawerView("vip", "VIP", "star", 0, (place as? Place.Search)?.query == "is:vip") {
            onPlace(Place.Search("is:vip", null, tr("VIP")))
        })
        add(DrawerView("replyLater", "Reply later", "clock", 0, (place as? Place.Keyword)?.keyword == "\$replylater") {
            onPlace(Place.Keyword("\$replylater", tr("Reply later")))
        })
        // Team inbox: conversations assigned to me (when a shared account exists).
        assignedToMeKeyword(accounts)?.let { k -> add(DrawerView("assigned", "Assigned to me", "user", 0, (place as? Place.Keyword)?.keyword == k) { onPlace(Place.Keyword(k, tr("Assigned to me"))) }) }
        for (v in dev.tern.beta.today.SmartViews.all) {
            // Notes only when there are some, with their count.
            if (v.key == "notes" && notes.isEmpty()) continue
            add(DrawerView(v.key, v.title, v.icon, if (v.key == "notes") notes.size else 0, (place as? Place.Smart)?.id == v.key) { onPlace(Place.Smart(v.key, v.title)) })
        }
    }
    // Pinned tiles in the order they were pinned.
    val pinned = pinnedIds.mapNotNull { id -> views.firstOrNull { it.id == id } }
    val activeView = views.firstOrNull { it.active }
    val moreActive = activeView != null && activeView.id !in pinnedIds

    CompositionLocalProvider(LocalTokens provides tk, LocalContentColor provides tk.fg) {
    ModalDrawerSheet(Modifier.width(width), drawerContainerColor = bg, drawerContentColor = tk.fg, drawerShape = RoundedCornerShape(0.dp)) {
        Column(Modifier.fillMaxHeight().statusBarsPadding()) {
            // "New message": margin 0.9rem 0.75rem 0.8rem, padding 0.65rem 1rem, radius --radius, --primary-glow.
            Row(
                Modifier.padding(start = 0.75.rem, end = 0.75.rem, top = 0.9.rem, bottom = 0.8.rem).fillMaxWidth()
                    .shadow(10.dp, RoundedCornerShape(tk.radius), ambientColor = tk.accent, spotColor = tk.accent)
                    .clip(RoundedCornerShape(tk.radius)).background(primaryBrush()).clickable(onClick = onCompose)
                    .padding(horizontal = 1.rem, vertical = 0.65.rem),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
            ) {
                TernIcon("compose", null, size = 17.dp, tint = Color.White)
                Spacer(Modifier.width(0.4.rem))
                Text(tr("New message"), color = Color.White, fontWeight = FontWeight.SemiBold)
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 0.5.rem)) {
                // View tiles: icon and count on top, the name below; four per row.
                item(key = "tiles") {
                    val more = DrawerView("more", "More", "more", 0, moreActive) { moreOpen = !moreOpen }
                    val tiles = pinned + more
                    Column(Modifier.padding(bottom = if (moreOpen) 0.dp else 0.4.rem)) {
                        FlowRow(
                            Modifier.fillMaxWidth().padding(start = 0.6.rem, end = 0.6.rem, top = 0.2.rem, bottom = if (moreOpen) 0.3.rem else 0.6.rem),
                            horizontalArrangement = Arrangement.spacedBy(0.3.rem), verticalArrangement = Arrangement.spacedBy(0.3.rem), maxItemsInEachRow = 4,
                        ) {
                            for (v in tiles) key(v.id) {
                                // "More" carries the open view when that has no tile.
                                val carry = v === more && moreActive && !moreOpen && activeView != null
                                // Long press on a tile: Open / Remove from the tiles / More views….
                                var tileMenu by remember { mutableStateOf(false) }
                                Box(Modifier.weight(1f)) {
                                    ViewTile(
                                        if (carry) activeView!!.icon else v.icon, tr(if (carry) activeView!!.label else v.label),
                                        v.count, v.active, Modifier.fillMaxWidth(), onLongClick = if (v === more) null else ({ tileMenu = true }), onClick = v.open,
                                    )
                                    DropdownMenu(tileMenu, { tileMenu = false }, containerColor = outer.surface) {
                                        CompositionLocalProvider(LocalTokens provides outer, LocalContentColor provides outer.fg) {
                                            Text(tr(v.label), color = outer.muted, fontSize = 0.8.remSp, fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 1.rem, vertical = 0.3.rem))
                                            DropdownMenuItem({ Text(tr("Open")) }, { tileMenu = false; v.open() },
                                                leadingIcon = { TernIcon(v.icon, null, size = 16.dp, tint = outer.muted) })
                                            DropdownMenuItem({ Text(tr("Remove from the tiles")) }, { tileMenu = false; PinnedViews.toggle(v.id) },
                                                leadingIcon = { TernIcon("close", null, size = 16.dp, tint = outer.muted) })
                                            DropdownMenuItem({ Text(tr("More views…")) }, { tileMenu = false; moreOpen = true },
                                                leadingIcon = { TernIcon("more", null, size = 16.dp, tint = outer.muted) })
                                        }
                                    }
                                }
                            }
                            // Empty cells keep the last row's tiles as wide as the others.
                            repeat((4 - tiles.size % 4) % 4) { Spacer(Modifier.weight(1f)) }
                        }
                        if (!moreOpen) HorizontalDivider(color = tk.border)
                    }
                }
                if (moreOpen) item(key = "more") {
                    NavList {
                        for (v in views) Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) { NavRow(v.icon, tr(v.label), v.active, v.count) { moreOpen = false; v.open() } }
                            // The pin: show as a tile, or take the tile away.
                            val on = v.id in pinnedIds
                            Box(
                                Modifier.size(34.dp).clip(RoundedCornerShape(tk.radiusSm)).clickable { PinnedViews.toggle(v.id) },
                                contentAlignment = Alignment.Center,
                            ) {
                                TernIcon(
                                    "pin",
                                    if (on) tr("Remove {view} from the tiles", "view" to tr(v.label)) else tr("Add {view} to the tiles", "view" to tr(v.label)),
                                    size = 14.dp, filled = on, tint = if (on) tk.accent else tk.faint,
                                )
                            }
                        }
                        Text(tr("Pin the views you use most; press and hold a tile to remove it."), color = tk.muted, fontSize = 0.78.remSp,
                            modifier = Modifier.padding(horizontal = 0.7.rem, vertical = 0.35.rem))
                    }
                }
                if (prefs.labels.isNotEmpty()) {
                    item(key = "labels-head") { SectionHeader(tr("Labels"), collapsed, "labels") }
                    if (collapsed["labels"] != true) item(key = "labels") {
                        NavList {
                            for (l in prefs.labels) NavRow(null, l.name, (place as? Place.Keyword)?.keyword == l.keyword.lowercase(), swatch = parseColor(l.color)) {
                                onPlace(Place.Keyword(l.keyword.lowercase(), l.name))
                            }
                        }
                    }
                }
                if (prefs.savedSearches.isNotEmpty()) {
                    item(key = "saved-head") { SectionHeader(tr("Saved searches"), collapsed, "saved") }
                    if (collapsed["saved"] != true) item(key = "saved") {
                        NavList {
                            for (s in prefs.savedSearches) key(s.name + "|" + s.query) {
                                // Long press: "Remove saved search".
                                var menu by remember { mutableStateOf(false) }
                                Box {
                                    NavRow("search", s.name, (place as? Place.Search)?.query == s.query, iconSize = 16.dp, onLongClick = { menu = true }) {
                                        onPlace(Place.Search(s.query, s.account, s.name))
                                    }
                                    DropdownMenu(menu, { menu = false }, containerColor = outer.surface) {
                                        DropdownMenuItem({ Text(tr("Remove saved search"), color = outer.fg) }, {
                                            menu = false
                                            dev.tern.beta.settings.Prefs.update { st -> st.copy(savedSearches = st.savedSearches.filterNot { it == s }) }
                                        }, leadingIcon = { TernIcon("trash", null, size = 16.dp, tint = outer.muted) })
                                    }
                                }
                            }
                        }
                    }
                }
                for (a in accounts) {
                    val own = boxes.filter { it.account == a.key }
                    if (a.sharedFrom != null && own.isEmpty()) continue
                    val st = status[a.key]?.state
                    if (several) item(key = "acc-${a.key}") {
                        var accountMenu by remember { mutableStateOf(false) }
                        Box { FolderMenu(a, null, boxes, accountMenu, onDismiss = { accountMenu = false }, onGone = {}) }
                        Row(
                            Modifier.padding(start = 0.6.rem, end = 0.6.rem, top = 0.35.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
                                .combinedClickable(onLongClick = { if (a.sharedFrom == null) accountMenu = true }) { collapsed[a.key] = collapsed[a.key] != true }
                                .padding(horizontal = 0.5.rem, vertical = 0.3.rem),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.45.rem),
                        ) {
                            TernIcon("chevron", null, size = 13.dp, tint = tk.muted, modifier = Modifier.rotate(if (collapsed[a.key] == true) -90f else 0f))
                            AccountIcon(a, 0.95.rem) { Box(Modifier.size(0.55.rem).clip(CircleShape).background(parseColor(a.color))) }
                            Text(accountLabel(a).uppercase(), fontSize = (0.78 * 14).sp, fontWeight = FontWeight.Bold, letterSpacing = (0.78 * 14 * 0.03).sp,
                                color = tk.muted, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (a.sharedFrom != null) Text(tr("shared"), fontSize = (0.72 * 14).sp, fontWeight = FontWeight.SemiBold, color = tk.muted,
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(tk.fgMix(0.06f)).padding(horizontal = 0.4.rem))
                            when (st) {
                                ConnState.AUTH_FAILED -> Box(Modifier.size(1.rem).clip(CircleShape).background(tk.danger), contentAlignment = Alignment.Center) {
                                    Text("!", color = Color.White, fontSize = (0.7 * 14).sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold)
                                }
                                ConnState.OFFLINE -> TernIcon("offline", tr("offline"), size = 13.dp, tint = tk.faint)
                                else -> Unit
                            }
                        }
                    }
                    val quota = storage[a.key]
                    if (quota != null && a.sharedFrom == null) item(key = "quota-${a.key}") { StorageBar(quota, cleanUp) }
                    if (st == ConnState.AUTH_FAILED) item(key = "signin-${a.key}") {
                        Column(
                            Modifier.padding(horizontal = 0.9.rem, vertical = 0.3.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm))
                                .background(tk.danger.copy(alpha = 0.1f)).padding(horizontal = 0.7.rem, vertical = 0.55.rem),
                            verticalArrangement = Arrangement.spacedBy(0.4.rem),
                        ) {
                            Text(if (several) tr("Sign-in expired.") else translateMessage(status[a.key]?.message ?: "sign in again"), fontSize = (0.85 * 14).sp)
                            Text(tr("Sign in again"), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (0.88 * 14).sp,
                                modifier = Modifier.clip(RoundedCornerShape(tk.radiusSm)).background(primaryBrush()).clickable { signInFor = a }
                                    .padding(horizontal = 0.65.rem, vertical = 0.25.rem))
                        }
                    }
                    if (away[a.key] == true && a.sharedFrom == null) item(key = "away-${a.key}") {
                        AwayLine { onClose(); nav?.openSettings("vacation") }
                    }
                    if (!several || collapsed[a.key] != true) {
                        // The Screener folder (top level, no role) gets its own entry first, counting what waits.
                        val screener = own.firstOrNull { it.parentId == null && it.role == null && it.name.equals(dev.tern.core.filters.SCREENER_FOLDER, ignoreCase = true) }
                        if (screener != null) item(key = "screener-${a.key}") {
                            NavList(Modifier.padding(bottom = 0.1.rem), border = false) {
                                NavRow("shield", tr("Screener"), place == Place.Folder(a.key, screener.id), screener.totalEmails) {
                                    onPlace(Place.Folder(a.key, screener.id))
                                }
                            }
                        }
                        item(key = "folders-${a.key}") {
                            // MailboxList.svelte: padding 0.25rem 0.6rem, rows 1px apart.
                            Column(Modifier.fillMaxWidth().padding(horizontal = 0.6.rem, vertical = 0.25.rem), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                val leave: (Set<String>) -> Unit = { gone ->
                                    // Don't stay in a folder that's gone.
                                    if (place is Place.Folder && place.account == a.key && place.mailboxId in gone) {
                                        own.firstOrNull { it.role == "inbox" }?.let { onPlace(Place.Folder(a.key, it.id)) }
                                    }
                                }
                                for ((m, depth) in folderTree(own.filter { it.id != screener?.id })) key(m.id) {
                                    // Long press: the folder menu (new subfolder, rename, mark all as read, delete).
                                    var menu by remember { mutableStateOf(false) }
                                    Box {
                                        NavRow(ICON_FOR_ROLE[m.role] ?: "folder", folderName(m), place == Place.Folder(a.key, m.id), m.unreadEmails,
                                            start = (0.7 + depth * 0.9).rem, onLongClick = { menu = true }) { onPlace(Place.Folder(a.key, m.id)) }
                                        FolderMenu(a, m, boxes, menu, onDismiss = { menu = false }, onGone = leave)
                                    }
                                }
                                if (a.sharedFrom == null) {
                                    var menu by remember { mutableStateOf(false) }
                                    Box {
                                        NavRow("plus", tr("New folder…"), false, iconSize = 15.dp, start = 0.7.rem) { menu = true }
                                        FolderMenu(a, null, boxes, menu, onDismiss = { menu = false }, onGone = leave)
                                    }
                                }
                            }
                        }
                    }
                }
                item { UnsyncedDrafts(accounts) { account, id -> onClose(); nav?.openDraft(account, id) } }
            }
            // Footer: the account button (stacked circles, or the one account) and Settings.
            HorizontalDivider(color = tk.border)
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(0.6.rem), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.25.rem)) {
                if (accountsOpen) CompositionLocalProvider(LocalTokens provides outer, LocalContentColor provides outer.fg) {
                    AccountMenu(
                        accounts, status, storage,
                        onAccount = { a -> boxes.firstOrNull { it.account == a.key && it.role == "inbox" }?.let { onPlace(Place.Folder(a.key, it.id)) } },
                        onSignInAgain = { signInFor = it },
                        onAddAccount = onAddAccount, onSettings = onSettings, onDismiss = { accountsOpen = false },
                    )
                }
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(tk.radiusSm)).clickable { accountsOpen = true }.padding(horizontal = 0.5.rem, vertical = 0.35.rem),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem),
                ) {
                    if (several) {
                        // `.stack`: 1.3rem circles overlapping by 0.35rem, ringed in the drawer's colour.
                        Row(Modifier.padding(start = 0.3.rem), horizontalArrangement = Arrangement.spacedBy((-0.35).rem)) {
                            accounts.take(3).forEach { a ->
                                Box(Modifier.size(1.3.rem).clip(CircleShape).background(bg).padding(2.dp).clip(CircleShape).background(parseColor(a.color)))
                            }
                        }
                    } else accounts.firstOrNull()?.let { Avatar(it.displayName, it.username, size = 30) }
                    Text(
                        if (several) tn("{n} account", "{n} accounts", accounts.size) else accounts.firstOrNull()?.let(::accountLabel).orEmpty(),
                        color = tk.fg, fontWeight = FontWeight.SemiBold, fontSize = (0.92 * 14).sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    TernIcon("chevron", null, size = 15.dp, tint = tk.muted)
                }
                Box(Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onSettings).padding(horizontal = 0.55.rem, vertical = 0.4.rem)) {
                    TernIcon("settings", tr("Settings"), size = 18.dp, tint = tk.muted)
                }
            }
        }
    }
    }
}

/** accounts.svelte.ts `accountLabel`: the display name when it differs from the login. */
private fun accountLabel(a: dev.tern.beta.store.AccountRow): String =
    a.displayName.takeIf { it.isNotBlank() && it != a.username } ?: a.username

/** Smart views under "More" (drawn by the Today package). */
val SMART_PLACES = listOf(
    Triple("orders", "Orders & trips", "archive"), Triple("bills", "Bills & renewals", "file"),
    Triple("attachments", "Attachments", "paperclip"), Triple("triage", "Triage", "sparkle"),
    Triple("newsletters", "Newsletters", "book"), Triple("notes", "Notes", "note"), Triple("cleanup", "Clean up", "broom"),
)

/** A view tile (Sidebar.svelte `.tile`): icon + count on top, the name (≤ 2 lines) at the bottom. */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun ViewTile(icon: String, label: String, count: Int, selected: Boolean, modifier: Modifier, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    Column(
        modifier.height(62.5.dp).navSelectedShadow(tk, selected, shape).clip(shape)
            .background(if (selected) tk.navSelectedBg else tk.fgMix(0.04f)).combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 0.55.rem, end = 0.55.rem, top = 0.45.rem, bottom = 0.4.rem),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 1.3.rem), verticalAlignment = Alignment.CenterVertically) {
            TernIcon(icon, null, size = 17.dp, filled = icon == "star" && selected, tint = if (selected) tk.navSelectedFg else tk.muted)
            Spacer(Modifier.weight(1f))
            if (count > 0) CountPill(count)
        }
        Spacer(Modifier.weight(1f))
        Text(label, fontSize = (0.78 * 14).sp, lineHeight = (0.78 * 14 * 1.2).sp, fontWeight = FontWeight(if (selected) 600 else 500),
            color = if (selected) tk.navSelectedFg else tk.fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** `.count`: a pill, 0.75em bold, 1.35rem tall. */
@Composable
private fun CountPill(n: Int) {
    val tk = LocalTokens.current
    Text(
        n.toString(), fontSize = 10.5.sp, lineHeight = 1.35.remSp, fontWeight = FontWeight.Bold, color = tk.countFg, maxLines = 1, softWrap = false,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.widthIn(min = 1.4.rem).clip(RoundedCornerShape(50)).background(tk.countBg).padding(horizontal = 0.4.rem),
    )
}

/** `.unified` list: padding 0.25rem 0.6rem 0.5rem, rows 1px apart, a line under it. */
@Composable
private fun NavList(modifier: Modifier = Modifier, border: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    Column(modifier.fillMaxWidth().padding(bottom = if (border) 0.4.rem else 0.dp)) {
        Column(Modifier.fillMaxWidth().padding(start = 0.6.rem, end = 0.6.rem, top = 0.25.rem, bottom = if (border) 0.5.rem else 0.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp), content = content)
        if (border) HorizontalDivider(color = tk.border)
    }
}

/** "LABELS" / "SAVED SEARCHES" (`.smart-head`): small uppercase, a chevron that folds the section. */
@Composable
private fun SectionHeader(title: String, collapsed: MutableMap<String, Boolean>, key: String) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(start = 0.6.rem, end = 0.6.rem, top = 0.2.rem).fillMaxWidth().clickable { collapsed[key] = collapsed[key] != true }
            .padding(horizontal = 0.5.rem, vertical = 0.25.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.35.rem),
    ) {
        TernIcon("chevron", null, size = 13.dp, tint = tk.muted, modifier = Modifier.rotate(if (collapsed[key] == true) -90f else 0f))
        Text(title.uppercase(), fontSize = (0.72 * 14).sp, fontWeight = FontWeight.Bold, letterSpacing = (0.72 * 14 * 0.06).sp, color = tk.muted)
    }
}

/** A folder / view / label row (MailboxList.svelte `button`, Sidebar `.unified button`). */
@Composable
private fun NavRow(
    icon: String?, label: String, selected: Boolean, count: Int = 0, swatch: Color? = null, iconSize: androidx.compose.ui.unit.Dp = 17.dp,
    start: androidx.compose.ui.unit.Dp = 0.7.rem, onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radiusSm)
    Row(
        Modifier.fillMaxWidth().navSelectedShadow(tk, selected, shape).clip(shape)
            .background(if (selected) tk.navSelectedBg else Color.Transparent).combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = start, end = 0.7.rem, top = 0.45.rem, bottom = 0.45.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.65.rem),
    ) {
        val tint = if (selected) tk.navSelectedFg else tk.muted
        when {
            swatch != null -> Box(Modifier.padding(horizontal = 0.2.rem).size(0.65.rem).clip(CircleShape).background(swatch))
            icon != null -> TernIcon(icon, null, size = iconSize, tint = tint)
        }
        Text(label, modifier = Modifier.weight(1f), color = if (selected) tk.navSelectedFg else tk.fg,
            fontWeight = FontWeight(if (selected) 600 else 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count > 0) CountPill(count)
    }
}

/** What a swipe does, as on the desktop (Settings › Reading › Swipe). */
private fun swipeLook(action: String, seen: Boolean, flagged: Boolean): Triple<Color, String, String> = when (action) {
    "archive" -> Triple(Color(0xFF16A34A), "archive", "archive")
    "delete" -> Triple(Color(0xFFDC2626), "trash", "trash")
    "read" -> Triple(Color(0xFF2563EB), "mail", if (seen) "unread" else "read")
    "flag" -> Triple(Color(0xFFF59E0B), "star", if (flagged) "unflag" else "flag")
    "snooze" -> Triple(Color(0xFF7C3AED), "snooze", "snooze")
    "later" -> Triple(Color(0xFF0D9488), "clock", "later")
    else -> Triple(Color.Transparent, "close", "none")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(r: Row, left: String, right: String, onSwipe: (String) -> Unit, content: @Composable () -> Unit) {
    val state = rememberSwipeToDismissBoxState()
    val leftLook = swipeLook(left, r.summary.seen, r.summary.flagged)
    val rightLook = swipeLook(right, r.summary.seen, r.summary.flagged)
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(state.currentValue) {
        if (state.currentValue != SwipeToDismissBoxValue.Settled) Haptics.tick(view)
        when (state.currentValue) {
            SwipeToDismissBoxValue.EndToStart -> onSwipe(leftLook.third)
            SwipeToDismissBoxValue.StartToEnd -> onSwipe(rightLook.third)
            else -> return@LaunchedEffect
        }
        state.snapTo(SwipeToDismissBoxValue.Settled)
    }
    SwipeToDismissBox(
        state = state,
        enableDismissFromEndToStart = left != "none",
        enableDismissFromStartToEnd = right != "none",
        backgroundContent = {
            val dir = state.dismissDirection
            val (color, icon) = when (dir) {
                SwipeToDismissBoxValue.EndToStart -> leftLook.first to leftLook.second
                SwipeToDismissBoxValue.StartToEnd -> rightLook.first to rightLook.second
                else -> Color.Transparent to "close"
            }
            val scale by animateFloatAsState(if (state.targetValue == SwipeToDismissBoxValue.Settled) 0.8f else 1.1f, label = "swipe")
            Box(Modifier.fillMaxSize().background(color).padding(horizontal = 28.dp),
                contentAlignment = if (dir == SwipeToDismissBoxValue.EndToStart) Alignment.CenterEnd else Alignment.CenterStart) {
                if (dir != SwipeToDismissBoxValue.Settled) TernIcon(icon, null, tint = Color.White, modifier = Modifier.scale(scale))
            }
        },
    ) { content() }
}

/**
 * Avatar.svelte: initials on a hue hashed from the address (a soft gradient with white
 * initials in Glass and Aurora). [ring] = the account's colour when several accounts are
 * shown: a mark on the avatar's corner in every look (Classic also keeps its bar on the row).
 */
@Composable
fun Avatar(
    name: String?, email: String, size: Int = 36, ring: Color? = null, unreadRing: Boolean = false,
    /** The From domain when this message's DMARC check passed: its verified logo (BIMI) may show, after a contact photo. */
    brand: String? = null,
) {
    val t = LocalTokens.current
    val h = avatarHue(email)
    val style = Looks.style.value
    val gradient = style == Style.GLASS || style == Style.AURORA
    val fg = when {
        gradient -> Color.White
        t.dark -> Color.hsl(h, 0.70f, 0.85f)
        else -> Color.hsl(h, 0.45f, 0.32f)
    }
    Box(Modifier.size(size.dp), contentAlignment = Alignment.Center) {
        if (unreadRing && style == Style.AURORA) {
            Box(Modifier.size((size + 6).dp).clip(CircleShape).background(Brush.sweepGradient(listOf(t.accent, hex("#22d3ee"), hex("#e879f9"), t.accent))))
            Box(Modifier.size((size + 2).dp).clip(CircleShape).background(t.surface.copy(alpha = if (t.dark) 0.9f else 1f)))
        }
        val m = Modifier.size(size.dp).clip(CircleShape).let {
            if (gradient) it.background(Brush.linearGradient(listOf(Color.hsl(h, 0.75f, 0.62f), Color.hsl((h + 45) % 360, 0.70f, 0.52f))))
            else it.background(if (t.dark) Color.hsl(h, 0.35f, 0.28f) else Color.hsl(h, 0.70f, 0.88f))
        }
        Box(m, contentAlignment = Alignment.Center) {
            // Only the sender's own domain (a row may show a recipient instead).
            val ownBrand = brand?.takeIf { email.trim().lowercase().endsWith("@" + it.lowercase()) }
            val photo = Photos.forEmail(email, ownBrand)
            if (photo != null) androidx.compose.foundation.Image(photo, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
            else Text(initials(name, email), color = fg, fontSize = Math.round(size * 0.38f).sp, lineHeight = Math.round(size * 0.38f).sp, fontWeight = FontWeight.SemiBold)
        }
        // The account's colour in mixed lists, in every look (MessageList `.acct`): a dot on the
        // corner; Business is angular, so a rounded square there.
        if (ring != null) {
            val mark = if (style == Style.BUSINESS) RoundedCornerShape(30) else CircleShape
            Box(Modifier.align(Alignment.BottomEnd).offset(1.dp, 1.dp).size(11.dp).clip(mark).background(t.surface).padding(2.dp).clip(mark).background(ring))
        }
    }
}

/** A message row (MessageList.svelte on the phone layout). */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun MessageRow(
    r: Row, showAccount: Boolean, accountColor: String?,
    /** Selected for a bulk action (a tick on the avatar, an accent tint). */
    checked: Boolean = false,
    /** Long press: start or extend the selection. */
    onLongClick: (() -> Unit)? = null,
    /** Sent / Drafts / Scheduled: show who it went to (MessageList `outgoing`). */
    outgoing: Boolean = false,
    /** Under the preview (search results: where the words were found inside an attachment). */
    below: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val tk = LocalTokens.current
    val s = r.summary
    val unread = !s.seen
    val who = if (outgoing) s.to.firstOrNull() ?: s.from.firstOrNull() else s.from.firstOrNull()
    val prefs = dev.tern.beta.settings.Prefs.current
    val mine = ownAddresses()
    val notes = rememberNotesIndex()
    val assignee = s.labels.firstOrNull { it.lowercase().startsWith(dev.tern.core.mail.ASSIGNED_PREFIX) }?.substring(dev.tern.core.mail.ASSIGNED_PREFIX.length)
    val replying = remember(s.labels, mine) { Team.replyingBy(s.labels, mine.toList()) }
    val vip = !outgoing && s.from.any { f -> prefs.vips.any { it.equals(f.email, true) } }
    val fresh = System.currentTimeMillis() / 1000 - s.receivedAt < 24 * 3600
    val acc = if (showAccount && accountColor != null) parseColor(accountColor) else null
    val shape = RoundedCornerShape(if (Looks.style.value == Style.GLASS) 12.dp else if (Looks.style.value == Style.AURORA) 14.dp else 10.dp)
    val bar = acc != null && Looks.style.value == Style.CLASSIC
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (checked) tk.accent.copy(alpha = 0.16f) else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .drawBehind { if (bar) drawRect(acc!!, size = androidx.compose.ui.geometry.Size(3.dp.toPx(), size.height)) }
            .padding(horizontal = 0.6.rem, vertical = if (Looks.compact.value) 0.4.rem else 0.7.rem),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Avatar(who?.name, who?.email ?: "", 36, ring = acc, unreadRing = unread, brand = if (outgoing) null else s.brand)
            // MessageList `.tick`: the avatar becomes an accent circle with a check.
            if (checked) Box(Modifier.size(36.dp).clip(CircleShape).background(tk.accent), contentAlignment = Alignment.Center) {
                TernIcon("check", tr("Selected"), size = 14.dp, tint = Color.White)
            }
        }
        Spacer(Modifier.width(0.75.rem))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (unread) { Box(Modifier.size(0.5.rem).clip(CircleShape).background(tk.accent)); Spacer(Modifier.width(0.4.rem)) }
                Text(
                    if (outgoing) (if (s.to.isEmpty()) tr("(no recipients)") else tr("To {names}", "names" to s.to.joinToString(", ") { it.display }))
                    else s.from.joinToString(", ") { it.display }.ifBlank { tr("(no sender)") },
                    fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (vip) {
                    Spacer(Modifier.width(0.4.rem))
                    Text("VIP", fontSize = 8.7.sp, lineHeight = 14.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.35.sp,
                        color = lerp(Color(0xFFB45309), tk.fg, 0.3f),
                        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Color(0xFFF59E0B).copy(alpha = 0.22f)).padding(horizontal = 0.35.rem))
                }
                if (s.threadSize > 1 && prefs.threaded) {
                    Spacer(Modifier.width(0.4.rem))
                    Text(s.threadSize.toString(), fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, color = tk.muted,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(tk.surface2).border(1.dp, tk.border, RoundedCornerShape(50)).padding(horizontal = 0.4.rem))
                }
                Spacer(Modifier.width(0.4.rem))
                Text(shortDate(s.receivedAt), fontSize = 11.2.sp, color = if (unread) tk.accent else tk.muted, fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.subject.ifBlank { tr("(no subject)") }, fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
                    color = lerp(tk.muted, tk.fg, 0.85f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                val code = s.code
                if (code != null && fresh) {
                    Spacer(Modifier.width(0.4.rem))
                    Row(Modifier.clip(RoundedCornerShape(50)).background(tk.accent.copy(alpha = 0.14f)).padding(horizontal = 0.45.rem), verticalAlignment = Alignment.CenterVertically) {
                        TernIcon("key", null, size = 12.dp, tint = tk.fg)
                        Spacer(Modifier.width(3.5.dp))
                        Text(code, fontSize = 10.9.sp, lineHeight = 15.sp, fontWeight = FontWeight(650), letterSpacing = 0.65.sp)
                    }
                }
                if (s.followUp) {
                    Spacer(Modifier.width(0.4.rem))
                    Text(tr("Follow up"), fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.border(1.dp, tk.accent, RoundedCornerShape(50)).padding(horizontal = 0.45.rem))
                }
                if (assignee != null) {
                    Spacer(Modifier.width(0.4.rem))
                    Row(Modifier.clip(RoundedCornerShape(50)).background(tk.accent.copy(alpha = 0.14f)).padding(horizontal = 0.45.rem), verticalAlignment = Alignment.CenterVertically) {
                        TernIcon("user", null, size = 11.dp, tint = tk.fg)
                        Spacer(Modifier.width(3.dp))
                        Text(assignee.substringBefore('@'), fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
                if (replying != null) {
                    val amber = Color(0xFFD97706)
                    Spacer(Modifier.width(0.4.rem))
                    Row(Modifier.clip(RoundedCornerShape(50)).background(amber.copy(alpha = 0.18f)).padding(horizontal = 0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                        TernIcon("compose", null, size = 11.dp, tint = lerp(tk.fg, amber, 0.75f))
                        Spacer(Modifier.width(3.dp))
                        Text(tr("{name} is replying", "name" to replying.first.substringBefore('@')), fontSize = 10.sp, lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold, color = lerp(tk.fg, amber, 0.75f), maxLines = 1)
                    }
                }
                rowSpace(s.from.map { it.email }, s.to.map { it.email }, outgoing)?.let { sp ->
                    Spacer(Modifier.width(0.4.rem))
                    SpaceRowChip(sp)
                }
                val shown = s.labels.filter { k -> prefs.labels.any { it.keyword.equals(k, true) } }
                shown.take(3).forEach { k ->
                    val def = prefs.labels.first { it.keyword.equals(k, true) }
                    val c = parseColor(def.color)
                    Spacer(Modifier.width(0.4.rem))
                    Text(def.name, fontSize = 10.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold, color = lerp(tk.fg, c, 0.75f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 7.rem).clip(RoundedCornerShape(50)).background(c.copy(alpha = 0.18f)).padding(horizontal = 0.45.rem))
                }
                if (r.account + "|" + s.threadId in notes) { Spacer(Modifier.width(0.4.rem)); TernIcon("note", tr("has a note"), size = 14.dp, tint = Color(0xFFCA8A04)) }
                if (s.hasAttachment) { Spacer(Modifier.width(0.4.rem)); TernIcon("paperclip", null, size = 14.dp, tint = tk.muted) }
                if (s.flagged) { Spacer(Modifier.width(0.4.rem)); TernIcon("star", tr("Flagged"), size = 14.dp, filled = true, tint = Color(0xFFF59E0B)) }
            }
            val preview = s.preview.replace(Regex("\\s+"), " ").trim()
            if (preview.isNotEmpty() && prefs.previewLines > 0) {
                Text(preview, fontSize = 12.2.sp, color = tk.muted, maxLines = maxOf(2, prefs.previewLines), overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
            }
            below?.invoke()
        }
    }
}

/** A primary action with a label (New contact, New event…): the look's gradient. */
@Composable
fun PrimaryFab(label: String, icon: ImageVector, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(LocalTokens.current.radius))
            .background(primaryBrush()).clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Color.White)
            Spacer(Modifier.width(10.dp))
            Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
        }
    }
}

/**
 * Where the mail list was when it left the screen (a message, the composer or another module
 * opened over it): the list is rebuilt on return, and started again at the newest message.
 */
internal object ListMemory {
    data class Pos(val place: Place, val tab: String?, val index: Int, val offset: Int, val limit: Int)
    @Volatile var last: Pos? = null

    /** The remembered position if it is for [place] (once). */
    fun take(place: Place): Pos? = last?.takeIf { it.place == place }.also { last = null }
}
