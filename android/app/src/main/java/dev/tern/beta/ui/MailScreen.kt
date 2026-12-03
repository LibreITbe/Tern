package dev.tern.beta.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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

fun roleIcon(role: String?): ImageVector = when (role) {
    "inbox" -> Icons.Outlined.Inbox; "sent" -> Icons.AutoMirrored.Outlined.Send; "drafts" -> Icons.Outlined.Drafts
    "trash" -> Icons.Outlined.Delete; "junk" -> Icons.Outlined.Report; "archive" -> Icons.Outlined.Archive
    "snoozed" -> Icons.Outlined.Snooze; "scheduled" -> Icons.Outlined.Schedule
    else -> Icons.Outlined.Folder
}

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
) {
    val app = TernApp.instance
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val boxes by app.db.mail().allMailboxes().collectAsState(emptyList())
    val status by app.accounts.status.collectAsState()
    var limit by remember(place) { mutableIntStateOf(60) }
    val rows by remember(place, limit) { MailData.rows(place, limit) }.collectAsState(null)
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val snack = remember { SnackbarHostState() }

    val title = when (place) {
        is Place.Folder -> boxes.firstOrNull { it.account == place.account && it.id == place.mailboxId }?.let(::folderName) ?: ""
        Place.Inboxes -> if (accounts.size > 1) tr("All inboxes") else tr("Inbox")
        Place.Unread -> tr("Unread")
        Place.Flagged -> tr("Flagged")
        is Place.Keyword -> place.title
        is Place.Search -> place.query
    }
    val rowMailbox: (Row) -> String? = { r ->
        when (place) {
            is Place.Folder -> place.mailboxId
            else -> boxes.firstOrNull { it.account == r.account && it.role == "inbox" && it.id in r.summary.mailboxIds }?.id
        }
    }

    // Scrolling near the end asks for more.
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
    LaunchedEffect(Unit) {
        app.accounts.events.collect { e ->
            if (e is dev.tern.beta.sync.AppEvent.ActionFailed) snack.showSnackbar(tr("Couldn't do that: {reason}", "reason" to translateMessage(e.reason)))
        }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            val dk = LocalTokens.current
            ModalDrawerSheet(Modifier.width(300.dp), drawerContainerColor = dk.ink ?: dk.surface) {
                LazyColumn(Modifier.fillMaxHeight()) {
                    item { Spacer(Modifier.height(12.dp)) }
                    if (accounts.size > 1) {
                        item { DrawerItem(Icons.Outlined.AllInbox, tr("All inboxes"), place == Place.Inboxes) { onPlace(Place.Inboxes); scope.launch { drawer.close() } } }
                    }
                    item { DrawerItem(Icons.Outlined.MarkEmailUnread, tr("Unread"), place == Place.Unread) { onPlace(Place.Unread); scope.launch { drawer.close() } } }
                    item { DrawerItem(Icons.Outlined.Flag, tr("Flagged"), place == Place.Flagged) { onPlace(Place.Flagged); scope.launch { drawer.close() } } }
                    item { DrawerItem(Icons.Outlined.WatchLater, tr("Reply later"), (place as? Place.Keyword)?.keyword == "\$replylater") { onPlace(Place.Keyword("\$replylater", tr("Reply later"))); scope.launch { drawer.close() } } }
                    for (a in accounts) {
                        item(key = "acc-${a.key}") {
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            val st = status[a.key]?.state
                            Row(Modifier.padding(horizontal = 24.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(10.dp).clip(CircleShape).background(parseColor(a.color)))
                                Spacer(Modifier.width(10.dp))
                                Text(a.displayName.ifBlank { a.username }, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                when (st) {
                                    ConnState.OFFLINE -> Text(tr("Offline"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    ConnState.AUTH_FAILED -> Text(tr("Sign in again"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    ConnState.CONNECTING -> Text(tr("Connecting…"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    else -> Unit
                                }
                            }
                        }
                        items(folderTree(boxes.filter { it.account == a.key }), key = { "${a.key}/${it.first.id}" }) { (m, depth) ->
                            DrawerItem(
                                roleIcon(m.role), folderName(m),
                                place == Place.Folder(a.key, m.id),
                                badge = m.unreadEmails.takeIf { it > 0 && m.role != "sent" && m.role != "trash" && m.role != "drafts" }?.toString()
                                    ?: m.totalEmails.takeIf { it > 0 && m.role == "drafts" }?.toString(),
                                indent = depth,
                            ) { onPlace(Place.Folder(a.key, m.id)); scope.launch { drawer.close() } }
                        }
                    }
                    item {
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        DrawerItem(Icons.Outlined.PersonAdd, tr("Add account"), false) { onAddAccount(); scope.launch { drawer.close() } }
                        DrawerItem(Icons.Outlined.Settings, tr("Settings"), false) { onSettings(); scope.launch { drawer.close() } }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        },
    ) {
        val tk = LocalTokens.current
        Canvas(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            // The bottom bar below handles the navigation-bar inset.
            contentWindowInsets = WindowInsets.statusBars,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = tk.titleSize, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp) },
                    navigationIcon = { IconButton({ scope.launch { drawer.open() } }) { Icon(Icons.Default.Menu, tr("Folders")) } },
                    actions = { IconButton(onSearch) { Icon(Icons.Default.Search, tr("Search")) } },
                )
            },
            floatingActionButton = { PrimaryFab(tr("New message"), Icons.Default.Edit, onCompose) },
            snackbarHost = { SnackbarHost(snack) },
        ) { pad ->
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    scope.launch {
                        app.accounts.wakeAll()
                        delay(1200)
                        refreshing = false
                    }
                },
                modifier = Modifier.padding(pad).fillMaxSize(),
            ) {
                val list = rows
                if (list != null && list.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(tr("No messages here."), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().background(tk.paneBg)) {
                    items(list.orEmpty(), key = { it.key }) { r ->
                        SwipeRow(
                            r,
                            onSwipe = { dir ->
                                scope.launch {
                                    val action = when (dir) {
                                        SwipeToDismissBoxValue.EndToStart -> "archive"
                                        else -> if (r.summary.seen) "unread" else "read"
                                    }
                                    MailData.act(r, action, rowMailbox(r))
                                }
                            },
                        ) {
                            MessageRow(r, accounts.size > 1, accounts.firstOrNull { it.key == r.account }?.color) { onOpen(r) }
                        }
                    }
                }
            }
        }
        }
    }
}

fun parseColor(hex: String): Color = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(TernBlue)

@Composable
private fun DrawerItem(icon: ImageVector, label: String, selected: Boolean, badge: String? = null, indent: Int = 0, onClick: () -> Unit) {
    NavigationDrawerItem(
        icon = { Icon(icon, null) },
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        selected = selected,
        badge = badge?.let { { Text(it) } },
        onClick = onClick,
        modifier = Modifier.padding(start = 12.dp + (16 * indent).dp, end = 12.dp).height(48.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(r: Row, onSwipe: (SwipeToDismissBoxValue) -> Unit, content: @Composable () -> Unit) {
    val state = rememberSwipeToDismissBoxState()
    LaunchedEffect(state.currentValue) {
        if (state.currentValue != SwipeToDismissBoxValue.Settled) {
            onSwipe(state.currentValue)
            state.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }
    SwipeToDismissBox(
        state = state,
        backgroundContent = {
            val dir = state.dismissDirection
            val (color, icon, align) = when (dir) {
                SwipeToDismissBoxValue.EndToStart -> Triple(Color(0xFF16A34A), Icons.Outlined.Archive, Alignment.CenterEnd)
                SwipeToDismissBoxValue.StartToEnd -> Triple(TernBlue, if (r.summary.seen) Icons.Outlined.MarkEmailUnread else Icons.Outlined.Drafts, Alignment.CenterStart)
                else -> Triple(Color.Transparent, Icons.Outlined.Archive, Alignment.Center)
            }
            val scale by animateFloatAsState(if (state.targetValue == SwipeToDismissBoxValue.Settled) 0.8f else 1.1f, label = "swipe")
            Box(Modifier.fillMaxSize().background(color).padding(horizontal = 24.dp), contentAlignment = align) {
                if (dir != SwipeToDismissBoxValue.Settled) Icon(icon, null, tint = Color.White, modifier = Modifier.scale(scale))
            }
        },
    ) { content() }
}

@Composable
fun Avatar(name: String?, email: String, size: Int = 40) {
    val t = LocalTokens.current
    val h = avatarHue(email)
    val style = Looks.style.value
    val (bg, fg) = when {
        style == Style.AURORA -> null to Color.White
        t.dark -> Color.hsl(h, 0.35f, 0.28f) to Color.hsl(h, 0.70f, 0.85f)
        else -> Color.hsl(h, 0.70f, 0.88f) to Color.hsl(h, 0.45f, 0.32f)
    }
    val m = Modifier.size(size.dp).clip(CircleShape).let {
        if (bg != null) it.background(bg)
        else it.background(Brush.linearGradient(listOf(Color.hsl(h, 0.75f, 0.62f), Color.hsl((h + 45) % 360, 0.70f, 0.52f))))
    }
    Box(m, contentAlignment = Alignment.Center) {
        Text(initials(name, email), color = fg, fontSize = (size / 2.6).sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun MessageRow(r: Row, showAccount: Boolean, accountColor: String?, onClick: () -> Unit) {
    val s = r.summary
    val unread = !s.seen
    val who = s.from.firstOrNull()
    Surface(color = Color.Transparent, modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Box {
                Avatar(who?.name, who?.email ?: "")
                if (showAccount && accountColor != null) {
                    Box(Modifier.align(Alignment.BottomEnd).size(12.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface).padding(2.dp).clip(CircleShape).background(parseColor(accountColor)))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        s.from.joinToString(", ") { it.display }.ifBlank { tr("(no sender)") } + if (s.threadSize > 1) "  ${s.threadSize}" else "",
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    if (s.hasAttachment) Icon(Icons.Default.AttachFile, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (s.flagged) Icon(Icons.Default.Flag, null, Modifier.size(14.dp), tint = Color(0xFFDC2626))
                    Spacer(Modifier.width(4.dp))
                    Text(shortDate(s.receivedAt), style = MaterialTheme.typography.labelSmall,
                        color = if (unread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.subject.ifBlank { tr("(no subject)") }, fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal,
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (unread) Box(Modifier.padding(start = 6.dp).size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                }
                Text(s.preview.replace(Regex("\\s+"), " ").trim(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The primary action (New message): the look's gradient, like the desktop's button. */
@Composable
fun PrimaryFab(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Box(
        Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(LocalTokens.current.radius))
            .background(primaryBrush()).clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Color.White)
            Spacer(Modifier.width(10.dp))
            Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
        }
    }
}
