package dev.tern.beta.calendar

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.Event
import dev.tern.core.text.parseQuickEventNow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

enum class CalView(val label: String) { DAY("Day"), WEEK("Week"), MONTH("Month"), AGENDA("Agenda") }

/** What the module shows over its views. */
internal sealed class CalScreen {
    /** The editor: a new event (no base), the whole series, or one instance. */
    data class Edit(val account: String, val event: Event, val base: kotlinx.serialization.json.JsonObject?, val recurrenceId: String?, val calendarId: String?) : CalScreen()
    data object Tasks : CalScreen()
}

/** The Calendar module (entry point the app shell shows when "Calendar" is chosen in the bottom bar). */
@Composable
fun CalendarModule(nav: Nav) {
    val snap by CalendarData.snapshot.collectAsState()
    var screen by remember { mutableStateOf<CalScreen?>(null) }
    // Phones start in the day view, like the Tauri app.
    var view by rememberSaveableView()
    var anchor by remember { mutableStateOf(LocalDate.now()) }
    var drawer by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Occ?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Reminders need the permission to notify (Android 13+); asked once here.
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        Reminders.ensurePeriodic(context)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            TernApp.instance.db.settings().get("calendar_asked_notify") == null
        ) {
            TernApp.instance.db.settings().put(dev.tern.beta.store.SettingRow("calendar_asked_notify", "1"))
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun newEvent(start: LocalDateTime? = null, allDay: Boolean = false, title: String = "", end: LocalDateTime? = null, location: String = "", description: String = "") {
        val target = defaultCalendar(snap) ?: run { nav.toast(tr("No calendar to add events to.")); return }
        val s = start ?: LocalDateTime.now().truncatedTo(ChronoUnit.HOURS).plusHours(1)
        val e = end ?: if (allDay) s.plusDays(1) else s.plusHours(1)
        val ev = Event(
            calendarIds = listOf(target.cal.id), title = title, location = location, description = description,
            start = s.format(dev.tern.beta.calendar.LOCAL), timeZone = if (allDay) null else java.time.ZoneId.systemDefault().id,
            allDay = allDay, durationSecs = ChronoUnit.SECONDS.between(s, e).coerceAtLeast(0), busy = true,
        )
        screen = CalScreen.Edit(target.account, ev, null, null, target.cal.id)
    }

    // "Add to calendar" from elsewhere (the reader's cards and date chips): the editor prefilled.
    val wanted by dev.tern.beta.ui.ShellRequests.event.collectAsState()
    LaunchedEffect(wanted, snap.loaded) {
        val h = wanted ?: return@LaunchedEffect
        if (!snap.loaded) return@LaunchedEffect
        dev.tern.beta.ui.ShellRequests.event.value = null
        val zone = java.time.ZoneId.systemDefault()
        fun local(t: Long) = LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(t), zone)
        newEvent(local(h.start), h.allDay, h.title, h.end?.let(::local), h.location, h.description)
    }

    when (val sc = screen) {
        is CalScreen.Edit -> {
            BackHandler { screen = null }
            EventEditor(sc, snap, nav, onDone = { screen = null })
            return
        }
        CalScreen.Tasks -> {
            BackHandler { screen = null }
            TasksScreen(snap, nav, onBack = { screen = null })
            return
        }
        null -> {}
    }

    BackHandler(drawer) { drawer = false }

    // The window shown and its occurrences (computed off the main thread).
    val days = remember(view, anchor) { daysFor(view, anchor) }
    var occs by remember { mutableStateOf<List<Occ>>(emptyList()) }
    // The Due calendar's rows from mail (promises, follow-ups, bills, renewals), from the cache.
    var due by remember { mutableStateOf<List<DueItem>>(emptyList()) }
    var dueLoaded by remember { mutableLongStateOf(0L) }
    val dueHidden = DUE in snap.hidden
    LaunchedEffect(days, dueHidden) {
        if (dueHidden) { due = emptyList(); return@LaunchedEffect }
        dueLoaded = System.currentTimeMillis()
        due = withContext(Dispatchers.Default) { DueData.load(days.first(), days.last()) }
    }
    // New mail can bring promises or change follow-ups: at most once a minute.
    LaunchedEffect(days, dueHidden) {
        if (dueHidden) return@LaunchedEffect
        TernApp.instance.accounts.events.collect { e ->
            if (e is dev.tern.beta.sync.AppEvent.Synced && System.currentTimeMillis() - dueLoaded > 60_000) {
                dueLoaded = System.currentTimeMillis()
                due = withContext(Dispatchers.Default) { DueData.load(days.first(), days.last()) }
            }
        }
    }
    LaunchedEffect(snap, days, due) {
        val from = dayStart(days.first())
        val to = dayStart(days.last().plusDays(1))
        occs = withContext(Dispatchers.Default) { CalendarData.occurrencesIn(snap, from, to, due) }
    }
    // Due rows from mail open the conversation; everything else its details.
    fun open(o: Occ) {
        val m = o.mail
        if (m != null) nav.openMail(m.account, m.emailId, m.threadId) else selected = o
    }

    fun move(dir: Int) {
        anchor = when (view) {
            CalView.DAY -> anchor.plusDays(dir.toLong())
            CalView.WEEK -> anchor.plusWeeks(dir.toLong())
            CalView.MONTH -> anchor.plusMonths(dir.toLong())
            CalView.AGENDA -> anchor.plusDays(30L * dir)
        }
    }

    val tk = LocalTokens.current
    Box(Modifier.fillMaxSize()) {
        // `.main` on a phone: one pane edge to edge (app.css `.layout > .main`).
        Column(Modifier.fillMaxSize().background(tk.paneBg).statusBarsPadding()) {
            Bar(
                title = when (view) {
                    CalView.DAY -> shortDay(anchor)
                    CalView.WEEK -> weekTitle(days.first(), days.last())
                    else -> monthTitle(anchor)
                },
                view = view,
                onDrawer = { drawer = true },
                onToday = { anchor = LocalDate.now() },
                onMove = ::move,
                onView = { view = it },
                onQuickAdd = { text ->
                    val q = parseQuickEventNow(text)
                    newEvent(q.start, q.allDay, q.title, q.end, q.location ?: "")
                },
            )
            val density = LocalDensity.current
            val swipe = with(density) { 90.dp.toPx() }
            Box(
                Modifier.weight(1f).fillMaxWidth()
                    .pointerInput(view) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onDragEnd = { if (total < -swipe) move(1) else if (total > swipe) move(-1) },
                        ) { _, dx -> total += dx }
                    },
            ) {
                when (view) {
                    CalView.MONTH -> MonthView(anchor, days, occs, onDay = { anchor = it; view = CalView.DAY }, onOpen = ::open)
                    CalView.AGENDA -> AgendaView(days, occs, onOpen = ::open)
                    else -> TimeGrid(days, occs, onOpen = ::open, onDayHeader = { anchor = it; view = CalView.DAY },
                        onEmpty = { day, minutes -> newEvent(day.atStartOfDay().plusMinutes(minutes.toLong())) },
                        onEmptyAllDay = { day -> newEvent(day.atStartOfDay(), allDay = true) },
                        canDrag = { draggable(snap, it) },
                        onMove = { o, s, e ->
                            scope.launch {
                                runCatching { moveOccurrence(snap, o, s, e) }.onFailure { if (it !is kotlinx.coroutines.CancellationException) nav.toast(translateMessage(it.message ?: "error")) }
                            }
                        },
                        onRange = { day, a, b -> newEvent(day.atStartOfDay().plusMinutes(a.toLong()), end = day.atStartOfDay().plusMinutes(b.toLong())) })
                }
                if (snap.loaded && snap.calendars.isEmpty()) {
                    Hint(tr("No calendars yet. Calendars appear here once your server has synced them."), Modifier.align(Alignment.Center).padding(24.dp))
                }
            }
        }
        if (drawer) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).clickable(interactionSource = null, indication = null) { drawer = false })
            Drawer(
                snap, nav, anchor,
                onPick = { anchor = it; drawer = false },
                onNew = { drawer = false; newEvent() },
                onTasks = { drawer = false; screen = CalScreen.Tasks },
                hasDue = due.isNotEmpty(),
                onClose = { drawer = false },
            )
        }
    }

    selected?.let { o ->
        EventDetails(o, snap, nav, onClose = { selected = null }, onEdit = { base, rid ->
            selected = null
            val inst = if (rid != null) CalendarData.instanceJson(base, rid) else base
            val ev = dev.tern.core.calendar.eventFromJson(inst).let { e ->
                if (rid != null) e.copy(recurrence = dev.tern.core.calendar.eventFromJson(base).recurrence) else e
            }
            screen = CalScreen.Edit(o.account, ev, base, rid, o.calendarId)
        })
    }
}

internal val LOCAL: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")

@Composable
private fun rememberSaveableView(): MutableState<CalView> = remember { mutableStateOf(CalView.DAY) }

internal fun defaultCalendar(s: CalSnapshot): CalInfo? {
    val writable = s.calendars.filter { it.cal.mayWrite }
    return writable.firstOrNull { it.cal.isDefault } ?: writable.firstOrNull()
}

private fun daysFor(view: CalView, anchor: LocalDate): List<LocalDate> = when (view) {
    CalView.DAY -> listOf(anchor)
    CalView.WEEK -> weekStart(anchor).let { s -> (0L until 7L).map { s.plusDays(it) } }
    CalView.MONTH -> weekStart(anchor.withDayOfMonth(1)).let { s -> (0L until 42L).map { s.plusDays(it) } }
    CalView.AGENDA -> (0L until 30L).map { anchor.plusDays(it) }
}

private fun weekTitle(a: LocalDate, b: LocalDate): String =
    if (a.month == b.month) monthTitle(a) else "${fmt("MMM").format(a)} – ${fmt("MMM yyyy").format(b)}"

/** The header (`.bar`, phone layout): menu, title and arrows; Today and the views; quick add. */
@Composable
private fun Bar(
    title: String, view: CalView, onDrawer: () -> Unit, onToday: () -> Unit, onMove: (Int) -> Unit,
    onView: (CalView) -> Unit, onQuickAdd: (String) -> Unit,
) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 0.9.rem, vertical = 0.65.rem), verticalArrangement = Arrangement.spacedBy(0.45.rem)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GhostIcon("menu", tr("Calendars"), size = 20.dp, modifier = Modifier.offset(x = (-0.4).rem), onClick = onDrawer)
                Text(
                    title, fontSize = 1.1.remSp, fontWeight = FontWeight.Bold, letterSpacing = (-0.15).sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 0.4.rem - 0.4.rem),
                )
                GhostIcon("left", tr("Previous")) { onMove(-1) }
                Spacer(Modifier.width(0.4.rem))
                GhostIcon("right", tr("Next")) { onMove(1) }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
                Secondary(tr("Today"), onClick = onToday)
                Segmented(CalView.entries.map { it to tr(it.label) }, view, Modifier.weight(1f), onView)
            }
            var text by remember { mutableStateOf("") }
            Row(
                Modifier.padding(horizontal = 0.5.rem).fillMaxWidth().clip(RoundedCornerShape(50)).border(1.dp, tk.border, RoundedCornerShape(50))
                    .background(tk.surface2).padding(horizontal = 0.6.rem),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TernIcon("plus", null, size = 15.dp, tint = tk.muted)
                Spacer(Modifier.width(0.4.rem))
                Box(Modifier.weight(1f).padding(vertical = 0.4.rem + 1.dp)) {
                    if (text.isEmpty()) Text(tr("Quick add: lunch with Carol friday 12:30"), color = tk.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BasicTextField(
                        text, { text = it }, singleLine = true,
                        textStyle = TextStyle(color = tk.fg, fontSize = 14.sp), cursorBrush = SolidColor(tk.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (text.isNotBlank()) { onQuickAdd(text.trim()); text = "" } }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        HorizontalDivider(color = tk.border)
    }
}

/** The list of calendars (`aside.side`, a drawer on phones): New event, a small month, calendars, world clock, import, subscribe. */
@Composable
private fun Drawer(snap: CalSnapshot, nav: Nav, anchor: LocalDate, onPick: (LocalDate) -> Unit, onNew: () -> Unit, onTasks: () -> Unit, hasDue: Boolean, onClose: () -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var io by remember { mutableStateOf<IoDialog?>(null) }
    val exporter = rememberExporter(nav)
    val ink = tk.ink
    // Business: the side column is ink with light text.
    val fg = if (ink != null) Color(0xFFE6E9EF) else tk.fg
    val muted = if (ink != null) Color.White.copy(alpha = 0.62f) else tk.muted
    val line = if (ink != null) Color.White.copy(alpha = 0.1f) else tk.border
    Box(
        Modifier.fillMaxHeight().width(minOf(LocalConfiguration.current.screenWidthDp.dp * 0.86f, 21.rem))
            .shadow(20.dp).background(ink ?: tk.surface).statusBarsPadding()
            .verticalScroll(rememberScrollState()).padding(start = 0.75.rem, end = 0.75.rem, bottom = 1.rem),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(0.8.rem)) {
            Text(tr("Calendar"), fontSize = 1.1.remSp, fontWeight = FontWeight.Bold, color = fg, modifier = Modifier.padding(start = 0.4.rem, top = 1.1.rem))
            Row(
                Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(tk.radius), ambientColor = tk.accent, spotColor = tk.accent)
                    .clip(RoundedCornerShape(tk.radius)).background(primaryBrush()).clickable(onClick = onNew).padding(horizontal = 1.rem, vertical = 0.65.rem),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
            ) {
                TernIcon("plus", null, size = 17.dp, tint = Color.White)
                Spacer(Modifier.width(0.4.rem))
                Text(tr("New event"), color = Color.White, fontWeight = FontWeight.SemiBold)
            }
            MiniMonth(snap, anchor, fg, muted, onPick)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                var lastAccount: String? = null
                snap.calendars.forEach { c ->
                    if (snap.several && c.account != lastAccount) {
                        Text(
                            (snap.accountNames[c.account] ?: c.account).uppercase(I18n.locale), fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.3.sp,
                            color = muted, modifier = Modifier.padding(start = 0.4.rem, top = 0.5.rem, bottom = 0.1.rem),
                        )
                    }
                    lastAccount = c.account
                    CalToggle(c.color, calName(c), c.key !in snap.hidden, fg, muted, feed = c.cal.subscription != null,
                        onToggle = { v -> scope.launch { CalendarData.setHidden(c.key, !v) } },
                        menu = { close -> CalMenu(c, nav, { io = it }, exporter, close) })
                }
                if (snap.birthdays.isNotEmpty() || BIRTHDAYS in snap.hidden) {
                    CalToggle(BIRTHDAY_COLOR, tr("Birthdays"), BIRTHDAYS !in snap.hidden, fg, muted, onToggle = { v -> scope.launch { CalendarData.setHidden(BIRTHDAYS, !v) } })
                }
                if (hasDue || snap.tasks.isNotEmpty() || DUE in snap.hidden) {
                    CalToggle(DUE_COLOR, tr("Due"), DUE !in snap.hidden, fg, muted, onToggle = { v -> scope.launch { CalendarData.setHidden(DUE, !v) } })
                }
            }
            WorldClock(fg, muted)
            Column(verticalArrangement = Arrangement.spacedBy(0.15.rem)) {
                DrawerButton("check", tr("Tasks"), muted, onTasks)
                DrawerButton("upload", tr("Import events…"), muted) { io = IoDialog.Import(null) }
                DrawerButton("cloud", tr("Subscribe to calendar…"), muted) { io = IoDialog.Subscribe }
            }
            HorizontalDivider(color = line.copy(alpha = 0f))
        }
    }
    io?.let { d -> IoDialogs(d, snap, nav, onClose = { io = null }) }
}

/** The drawer's small month (`.mini`): arrows, weekday letters, days (today, the chosen day, days with something). */
@Composable
private fun MiniMonth(snap: CalSnapshot, anchor: LocalDate, fg: Color, muted: Color, onPick: (LocalDate) -> Unit) {
    val tk = LocalTokens.current
    var month by remember { mutableStateOf(anchor.withDayOfMonth(1)) }
    val days = remember(month) { weekStart(month).let { s -> (0L until 42L).map { s.plusDays(it) } } }
    var busy by remember { mutableStateOf(emptySet<LocalDate>()) }
    LaunchedEffect(snap, days) {
        busy = withContext(Dispatchers.Default) {
            val list = CalendarData.occurrencesIn(snap, dayStart(days.first()), dayStart(days.last().plusDays(1)))
            days.filter { d -> onDay(list, d).isNotEmpty() }.toSet()
        }
    }
    val today = LocalDate.now()
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GhostIcon("left", tr("Previous month"), size = 14.dp, tint = muted) { month = month.minusMonths(1) }
            Text(monthTitle(month), Modifier.weight(1f), color = fg, fontWeight = FontWeight.SemiBold, fontSize = 12.3.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            GhostIcon("right", tr("Next month"), size = 14.dp, tint = muted) { month = month.plusMonths(1) }
        }
        Row(Modifier.fillMaxWidth()) {
            days.take(7).forEach { d ->
                Text(weekdayShort(d).take(2), Modifier.weight(1f).padding(vertical = 0.2.rem), color = if (tk.ink != null) muted else tk.faint, fontSize = 10.9.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
        days.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { d ->
                    val chosen = d == anchor
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).background(if (chosen) tk.accentSoft else Color.Transparent)
                            .clickable { onPick(d) }.padding(vertical = 0.28.rem),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${d.dayOfMonth}", fontSize = 10.9.sp,
                            fontWeight = if (d == today) FontWeight.ExtraBold else FontWeight.Medium,
                            color = when { d == today -> tk.accent; d.month != month.month -> if (tk.ink != null) muted else tk.faint; else -> fg },
                        )
                        if (d in busy) Box(Modifier.align(Alignment.BottomCenter).offset(y = 3.dp).size(3.dp).clip(CircleShape).background(muted))
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerButton(icon: String, label: String, color: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(LocalTokens.current.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.55.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon(icon, null, size = 15.dp, tint = color)
        Spacer(Modifier.width(0.5.rem))
        Text(label, color = color, fontSize = 0.85.remSp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun CalToggle(color: String, name: String, on: Boolean, fg: Color, muted: Color, feed: Boolean = false, onToggle: (Boolean) -> Unit, menu: (@Composable (close: () -> Unit) -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    val c = parseColor(color)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(LocalTokens.current.radiusSm)).clickable { onToggle(!on) }.padding(horizontal = 0.4.rem, vertical = 0.3.rem),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A native checkbox in the calendar's colour (`accent-color: var(--c)`).
            Box(
                Modifier.size(15.dp).clip(RoundedCornerShape(3.dp)).background(if (on) c else Color.Transparent).border(1.5.dp, c, RoundedCornerShape(3.dp)),
                contentAlignment = Alignment.Center,
            ) { if (on) TernIcon("check", null, size = 11.dp, tint = Color.White) }
            Spacer(Modifier.width(0.5.rem))
            Text(name, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (feed) { Spacer(Modifier.width(0.5.rem)); TernIcon("cloud", tr("Subscribed: read-only, refreshed every 12 hours"), size = 13.dp, tint = muted) }
        }
        if (menu != null) {
            Box {
                GhostIcon("more", tr("More for {name}", "name" to name), size = 14.dp, tint = muted) { open = true }
                DropdownMenu(open, { open = false }) { menu { open = false } }
            }
        }
    }
}

/** The world clocks from Settings › Calendar (WorldClock.svelte). */
@Composable
private fun WorldClock(fg: Color, muted: Color) {
    val s by Prefs.value.collectAsState()
    if (s.worldClocks.isEmpty()) return
    var now by remember { mutableStateOf(java.time.Instant.now()) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(30_000); now = java.time.Instant.now() } }
    Column(Modifier.padding(horizontal = 0.2.rem, vertical = 0.4.rem), verticalArrangement = Arrangement.spacedBy(0.15.rem)) {
        Text(tr("World clock").uppercase(I18n.locale), fontSize = 11.2.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.45.sp, color = muted)
        s.worldClocks.forEach { z ->
            val zid = runCatching { java.time.ZoneId.of(z) }.getOrNull() ?: return@forEach
            val t = now.atZone(zid)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(zoneCity(z), color = fg, fontSize = 12.6.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(timeLabel(t), color = fg, fontSize = 12.6.sp, fontWeight = FontWeight.SemiBold)
                val day = otherDay(t)
                if (day.isNotEmpty()) Text(day, color = muted, fontSize = 12.6.sp)
            }
        }
    }
}

internal fun zoneCity(z: String): String = z.substringAfterLast('/').replace('_', ' ')

private fun otherDay(t: java.time.ZonedDateTime): String {
    val d = ChronoUnit.DAYS.between(LocalDate.now(), t.toLocalDate())
    return when { d > 0 -> " +1"; d < 0 -> " −1"; else -> "" }
}
