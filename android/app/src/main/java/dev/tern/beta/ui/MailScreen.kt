package dev.tern.beta.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.shadow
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
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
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

/** Short date for list rows: time today, weekday this week, else date. */
fun shortDate(unix: Long): String {
    val zone = ZoneId.systemDefault()
    val t = Instant.ofEpochSecond(unix).atZone(zone)
    val now = ZonedDateTime.now(zone)
    val loc = I18n.locale
    return when {
        t.toLocalDate() == now.toLocalDate() -> t.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(loc))
        t.isAfter(now.minusDays(6)) -> t.format(DateTimeFormatter.ofPattern("EEE", loc))
        t.year == now.year -> t.format(DateTimeFormatter.ofPattern("d MMM", loc))
        else -> t.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(loc))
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
    val isInbox = place == Place.Inboxes || (place is Place.Folder && boxes.firstOrNull { it.account == place.account && it.id == place.mailboxId }?.role == "inbox")
    val tabs = prefs.splitInbox && isInbox
    var tab by rememberSaveable(place) { mutableStateOf<String?>(null) }
    var limit by remember(place, tab) { mutableIntStateOf(60) }
    val rows by remember(place, limit, tab, prefs.threaded) { MailData.rows(place, limit, prefs.threaded, if (tabs) tab else null) }.collectAsState(null)
    val counts by remember(place) {
        app.db.mail().inboxCounts((place as? Place.Folder)?.account)
    }.collectAsState(emptyList())
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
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
    val rowMailbox: (Row) -> String? = { r ->
        when (place) {
            is Place.Folder -> place.mailboxId
            else -> boxes.firstOrNull { it.account == r.account && it.role == "inbox" && it.id in r.summary.mailboxIds }?.id
        }
    }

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
    LaunchedEffect(rows) { rows?.let { MailData.shown = it } }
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
            )
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets.statusBars,
                floatingActionButton = { ComposeFab(onCompose) },
                bottomBar = bottomBar,
                snackbarHost = { SnackbarHost(snack) },
            ) { pad ->
                Column(Modifier.padding(pad).fillMaxSize()) {
                    if (place is Place.Smart) {
                        // Smart views draw their own header.
                        Box(Modifier.fillMaxSize()) { smart(place) }
                        return@Column
                    }
                    // Search pill, then the title row (like the phone layout of the desktop app).
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().height(48.dp)
                            .clip(RoundedCornerShape(50)).background(tk.paneBg).border(1.dp, tk.border, RoundedCornerShape(50))
                            .clickable(onClick = onSearch).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TernIcon("search", null, size = 20.dp, tint = tk.muted)
                        Spacer(Modifier.width(12.dp))
                        Text(if (multi) tr("Search all accounts") else tr("Search"), color = tk.muted)
                    }
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ scope.launch { drawer.open() } }) { TernIcon("menu", tr("Folders")) }
                        Text(title, fontSize = tk.titleSize, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (tabs) InboxTabs(tab, counts) { tab = it }
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshing = true
                            scope.launch { app.accounts.wakeAll(); delay(1200); refreshing = false }
                        },
                        modifier = Modifier.fillMaxSize().background(tk.paneBg),
                    ) {
                        val list = rows
                        if (list != null && list.isEmpty()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(if (isInbox) tr("Inbox zero. Nicely done.") else tr("No messages here."), color = tk.muted)
                            }
                        }
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            items(list.orEmpty(), key = { it.key }) { r ->
                                SwipeRow(
                                    r, prefs.swipeLeft, prefs.swipeRight,
                                    onSwipe = { action -> scope.launch { MailData.act(r, action, rowMailbox(r)) } },
                                ) {
                                    MessageRow(r, multi && place !is Place.Folder, accounts.firstOrNull { it.key == r.account }?.color) { onOpen(r) }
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

/** The inbox split: All / People / Newsletters / Notifications, with counts. */
@Composable
private fun InboxTabs(tab: String?, counts: List<dev.tern.beta.store.CategoryCount>, onTab: (String?) -> Unit) {
    val tk = LocalTokens.current
    val all = counts.sumOf { it.unread }
    val items = listOf(null to "All", "people" to "People", "newsletters" to "Newsletters", "notifications" to "Notifications")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
        for ((key, label) in items) {
            val n = if (key == null) all else counts.firstOrNull { it.category == key }?.unread ?: 0
            val on = tab == key
            Column(Modifier.clickable { onTab(key) }.padding(horizontal = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(label), fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, color = if (on) tk.fg else tk.muted)
                    if (n > 0) {
                        Spacer(Modifier.width(6.dp))
                        Text(n.toString(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = tk.countFg,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(tk.countBg).padding(horizontal = 7.dp, vertical = 1.dp))
                    }
                }
                Box(Modifier.height(3.dp).width(if (on) 48.dp else 0.dp).clip(RoundedCornerShape(2.dp)).background(tk.accent))
            }
        }
    }
    HorizontalDivider(color = tk.border)
}

/** The compose button: a rounded square in the primary gradient (the desktop phone FAB). */
@Composable
fun ComposeFab(onClick: () -> Unit) {
    val tk = LocalTokens.current
    Box(
        Modifier.size(64.dp).shadow(12.dp, RoundedCornerShape(20.dp), ambientColor = tk.accent, spotColor = tk.accent)
            .clip(RoundedCornerShape(20.dp)).background(primaryBrush()).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { TernIcon("compose", tr("New message"), size = 28.dp, tint = Color.White) }
}

fun parseColor(hex: String): Color = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(TernBlue)

private val UNIFIED_TILES = listOf("inboxes" to ("All inboxes" to "inbox"), "unread" to ("Unread" to "mail"), "flagged" to ("Flagged" to "star"))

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
) {
    val tk = LocalTokens.current
    val inboxUnread = boxes.filter { it.role == "inbox" }.sumOf { it.unreadEmails }
    var moreOpen by remember { mutableStateOf(false) }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    ModalDrawerSheet(Modifier.width(306.dp), drawerContainerColor = tk.ink ?: if (tk.dark) tk.surface else tk.canvasTop, drawerShape = RoundedCornerShape(0.dp)) {
        Column(Modifier.fillMaxHeight().statusBarsPadding()) {
            LazyColumn(Modifier.weight(1f)) {
                item {
                    Box(
                        Modifier.padding(12.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(50)).background(primaryBrush()).clickable(onClick = onCompose),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TernIcon("compose", null, tint = Color.White)
                            Spacer(Modifier.width(10.dp))
                            Text(tr("New message"), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        }
                    }
                }
                // View tiles: the unified views, Reply later, then More.
                item {
                    val tiles = buildList {
                        if (accounts.size > 1) for ((id, lt) in UNIFIED_TILES) add(Triple(id, lt.first, lt.second))
                        else add(Triple("inboxes", "Inbox", "inbox"))
                        if (accounts.size <= 1) { add(Triple("unread", "Unread", "mail")); add(Triple("flagged", "Flagged", "star")) }
                        add(Triple("later", "Reply later", "clock"))
                        add(Triple("more", "More", "more"))
                    }
                    FlowRow(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), maxItemsInEachRow = 4) {
                        for ((id, label, icon) in tiles) {
                            val selected = when (id) {
                                "inboxes" -> place == Place.Inboxes; "unread" -> place == Place.Unread; "flagged" -> place == Place.Flagged
                                "later" -> (place as? Place.Keyword)?.keyword == "\$replylater"; else -> false
                            }
                            Column(
                                Modifier.width(65.dp).height(80.dp).clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) tk.navSelectedBg else tk.paneBg.copy(alpha = if (tk.dark) 0.5f else 0.6f))
                                    .clickable {
                                        when (id) {
                                            "inboxes" -> onPlace(Place.Inboxes); "unread" -> onPlace(Place.Unread); "flagged" -> onPlace(Place.Flagged)
                                            "later" -> onPlace(Place.Keyword("\$replylater", tr("Reply later")))
                                            "more" -> moreOpen = !moreOpen
                                        }
                                    }.padding(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TernIcon(icon, null, size = 20.dp, tint = if (selected) tk.navSelectedFg else tk.muted)
                                    Spacer(Modifier.weight(1f))
                                    if (id == "inboxes" && inboxUnread > 0) Text(inboxUnread.toString(), style = MaterialTheme.typography.labelSmall, color = tk.countFg, softWrap = false, maxLines = 1,
                                        fontWeight = FontWeight.SemiBold, modifier = Modifier.clip(RoundedCornerShape(50)).background(tk.countBg).padding(horizontal = 7.dp, vertical = 1.dp))
                                }
                                Spacer(Modifier.weight(1f))
                                Text(tr(label), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (selected) tk.navSelectedFg else tk.fg, maxLines = 2, lineHeight = 14.sp, softWrap = true)
                            }
                        }
                    }
                }
                if (moreOpen) {
                    items(dev.tern.beta.today.SmartViews.all) { v ->
                        DrawerRow(v.icon, v.title, (place as? Place.Smart)?.id == v.key) { onPlace(Place.Smart(v.key, v.title)) }
                    }
                }
                if (prefs.labels.isNotEmpty()) {
                    item { SectionHeader(tr("Labels"), collapsed, "labels") }
                    if (collapsed["labels"] != true) items(prefs.labels) { l ->
                        DrawerRow(null, l.name, (place as? Place.Keyword)?.keyword == l.keyword, dot = parseColor(l.color)) {
                            onPlace(Place.Keyword(l.keyword.lowercase(), l.name))
                        }
                    }
                }
                if (prefs.savedSearches.isNotEmpty()) {
                    item { SectionHeader(tr("Saved searches"), collapsed, "searches") }
                    if (collapsed["searches"] != true) items(prefs.savedSearches) { s ->
                        DrawerRow("search", s.name, (place as? Place.Search)?.query == s.query) { onPlace(Place.Search(s.query, null, s.name)) }
                    }
                }
                for (a in accounts) {
                    item(key = "acc-${a.key}") {
                        HorizontalDivider(color = tk.border, modifier = Modifier.padding(top = 8.dp))
                        val st = status[a.key]?.state
                        Row(Modifier.fillMaxWidth().clickable { collapsed[a.key] = collapsed[a.key] != true }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            TernIcon(if (collapsed[a.key] == true) "right" else "chevron", null, size = 16.dp, tint = tk.muted)
                            Spacer(Modifier.width(8.dp))
                            Box(Modifier.size(10.dp).clip(CircleShape).background(parseColor(a.color)))
                            Spacer(Modifier.width(8.dp))
                            Text(a.displayName.ifBlank { a.username }.uppercase(), style = MaterialTheme.typography.labelLarge, letterSpacing = 1.sp,
                                color = tk.muted, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            when (st) {
                                ConnState.OFFLINE -> Text(tr("Offline"), style = MaterialTheme.typography.labelSmall, color = tk.muted)
                                ConnState.AUTH_FAILED -> Text(tr("Sign in again"), style = MaterialTheme.typography.labelSmall, color = tk.danger)
                                else -> Unit
                            }
                        }
                    }
                    if (collapsed[a.key] != true) items(folderTree(boxes.filter { it.account == a.key }), key = { "${a.key}/${it.first.id}" }) { (m, depth) ->
                        val count = when (m.role) {
                            "sent", "trash", "archive" -> 0
                            "drafts", "scheduled" -> m.totalEmails
                            else -> m.unreadEmails
                        }
                        DrawerRow(ICON_FOR_ROLE[m.role] ?: "folder", folderName(m), place == Place.Folder(a.key, m.id), count, depth) {
                            onPlace(Place.Folder(a.key, m.id))
                        }
                    }
                }
            }
            HorizontalDivider(color = tk.border)
            // Footer: the accounts and Settings.
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp).navigationBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClick = onAddAccount).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        accounts.take(3).forEachIndexed { i, a ->
                            Box(Modifier.padding(start = (i * 18).dp).size(34.dp).clip(CircleShape).background(parseColor(a.color)))
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(if (accounts.size == 1) accounts.first().username else tn("{n} account", "{n} accounts", accounts.size),
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onSettings) { TernIcon("settings", tr("Settings")) }
            }
        }
    }
}

/** Smart views under "More" (drawn by the Today package). */
val SMART_PLACES = listOf(
    Triple("orders", "Orders & trips", "archive"), Triple("bills", "Bills & renewals", "file"),
    Triple("attachments", "Attachments", "paperclip"), Triple("triage", "Triage", "sparkle"),
    Triple("newsletters", "Newsletters", "book"), Triple("notes", "Notes", "note"), Triple("cleanup", "Clean up", "broom"),
)

@Composable
private fun SectionHeader(title: String, collapsed: MutableMap<String, Boolean>, key: String) {
    val tk = LocalTokens.current
    HorizontalDivider(color = tk.border, modifier = Modifier.padding(top = 8.dp))
    Row(Modifier.fillMaxWidth().clickable { collapsed[key] = collapsed[key] != true }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        TernIcon(if (collapsed[key] == true) "right" else "chevron", null, size = 16.dp, tint = tk.muted)
        Spacer(Modifier.width(8.dp))
        Text(title.uppercase(), style = MaterialTheme.typography.labelLarge, letterSpacing = 1.sp, color = tk.muted, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun DrawerRow(icon: String?, label: String, selected: Boolean, count: Int = 0, indent: Int = 0, dot: Color? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) tk.navSelectedBg else Color.Transparent).clickable(onClick = onClick)
            .padding(start = 12.dp + (20 * indent).dp, end = 12.dp).height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            dot != null -> Box(Modifier.padding(horizontal = 4.dp).size(12.dp).clip(CircleShape).background(dot))
            icon != null -> TernIcon(icon, null, tint = if (selected) tk.navSelectedFg else tk.muted)
        }
        Spacer(Modifier.width(14.dp))
        Text(label, modifier = Modifier.weight(1f), color = if (selected) tk.navSelectedFg else tk.fg, fontSize = 17.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count > 0) Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = tk.countFg, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(50)).background(tk.countBg).padding(horizontal = 9.dp, vertical = 2.dp))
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
    LaunchedEffect(state.currentValue) {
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

@Composable
fun Avatar(name: String?, email: String, size: Int = 40, ring: Color? = null) {
    val t = LocalTokens.current
    val h = avatarHue(email)
    val style = Looks.style.value
    val (bg, fg) = when {
        style == Style.AURORA -> null to Color.White
        t.dark -> Color.hsl(h, 0.35f, 0.28f) to Color.hsl(h, 0.70f, 0.85f)
        else -> Color.hsl(h, 0.70f, 0.88f) to Color.hsl(h, 0.45f, 0.32f)
    }
    val outer = Modifier.size(size.dp).let { if (ring != null) it.border(2.dp, ring, CircleShape).padding(4.dp) else it }
    val m = outer.clip(CircleShape).let {
        if (bg != null) it.background(bg)
        else it.background(Brush.linearGradient(listOf(Color.hsl(h, 0.75f, 0.62f), Color.hsl((h + 45) % 360, 0.70f, 0.52f))))
    }
    Box(m, contentAlignment = Alignment.Center) {
        Text(initials(name, email), color = fg, fontSize = (size / 2.7).sp, fontWeight = FontWeight.Bold)
    }
}

/** A message row as on the desktop phone layout. */
@Composable
fun MessageRow(r: Row, showAccount: Boolean, accountColor: String?, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val s = r.summary
    val unread = !s.seen
    val who = s.from.firstOrNull()
    val prefs = dev.tern.beta.settings.Prefs.current
    val vip = s.from.any { f -> prefs.vips.any { it.equals(f.email, true) } }
    val fresh = System.currentTimeMillis() / 1000 - s.receivedAt < 24 * 3600
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 10.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
        Avatar(who?.name, who?.email ?: "", 44, ring = if (showAccount && accountColor != null) parseColor(accountColor) else null)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (unread) { Box(Modifier.size(8.dp).clip(CircleShape).background(tk.accent)); Spacer(Modifier.width(8.dp)) }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        s.from.joinToString(", ") { it.display }.ifBlank { tr("(no sender)") },
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium, fontSize = 16.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    if (s.threadSize > 1) Text("  ${s.threadSize}", color = tk.muted, fontSize = 14.sp)
                }
                Spacer(Modifier.width(8.dp))
                if (vip) {
                    Text("VIP", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFD97706),
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xFFD97706).copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 1.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(shortDate(s.receivedAt), fontSize = 14.sp, color = if (unread) tk.accent else tk.muted)
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                Text(s.subject.ifBlank { tr("(no subject)") }, fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal, fontSize = 16.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                val code = s.code
                if (code != null && fresh) {
                    Spacer(Modifier.width(6.dp))
                    Row(Modifier.clip(RoundedCornerShape(50)).background(tk.surface2).padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        TernIcon("key", null, size = 14.dp, tint = tk.accent)
                        Spacer(Modifier.width(4.dp))
                        Text(code, fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                    }
                }
                if (s.followUp) Text(" ${tr("Follow up")}", fontSize = 12.sp, color = tk.accent)
                if (s.hasAttachment) { Spacer(Modifier.width(6.dp)); TernIcon("paperclip", null, size = 18.dp, tint = tk.muted) }
                if (s.flagged) { Spacer(Modifier.width(6.dp)); TernIcon("star", tr("Flagged"), size = 18.dp, filled = true, tint = Color(0xFFF59E0B)) }
            }
            val preview = s.preview.replace(Regex("\\s+"), " ").trim()
            if (preview.isNotEmpty() && prefs.previewLines > 0) {
                Text(preview, fontSize = 14.5.sp, color = tk.muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp), lineHeight = 19.sp)
            }
            // Labels as small chips.
            val shown = s.labels.filter { k -> prefs.labels.any { it.keyword.equals(k, true) } }
            if (shown.isNotEmpty()) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                shown.take(3).forEach { k ->
                    val def = prefs.labels.first { it.keyword.equals(k, true) }
                    val c = parseColor(def.color)
                    Text(def.name, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = c,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(c.copy(alpha = 0.15f)).padding(horizontal = 6.dp, vertical = 1.dp))
                }
            }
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
