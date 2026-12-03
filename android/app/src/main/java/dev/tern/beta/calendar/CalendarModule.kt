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

    fun newEvent(start: LocalDateTime? = null, allDay: Boolean = false, title: String = "", end: LocalDateTime? = null, location: String = "") {
        val target = defaultCalendar(snap) ?: run { nav.toast(tr("No calendar to add events to.")); return }
        val s = start ?: LocalDateTime.now().truncatedTo(ChronoUnit.HOURS).plusHours(1)
        val e = end ?: if (allDay) s.plusDays(1) else s.plusHours(1)
        val ev = Event(
            calendarIds = listOf(target.cal.id), title = title, location = location,
            start = s.format(dev.tern.beta.calendar.LOCAL), timeZone = if (allDay) null else java.time.ZoneId.systemDefault().id,
            allDay = allDay, durationSecs = ChronoUnit.SECONDS.between(s, e).coerceAtLeast(0), busy = true,
        )
        screen = CalScreen.Edit(target.account, ev, null, null, target.cal.id)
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
    LaunchedEffect(snap, days) {
        val from = dayStart(days.first())
        val to = dayStart(days.last().plusDays(1))
        occs = withContext(Dispatchers.Default) { CalendarData.occurrencesIn(snap, from, to) }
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
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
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
                Modifier.weight(1f).fillMaxWidth().background(tk.paneBg)
                    .pointerInput(view) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onDragEnd = { if (total < -swipe) move(1) else if (total > swipe) move(-1) },
                        ) { _, dx -> total += dx }
                    },
            ) {
                when (view) {
                    CalView.MONTH -> MonthView(anchor, days, occs, onDay = { anchor = it; view = CalView.DAY }, onOpen = { selected = it })
                    CalView.AGENDA -> AgendaView(days, occs, onOpen = { selected = it })
                    else -> TimeGrid(days, occs, onOpen = { selected = it }, onDayHeader = { anchor = it; view = CalView.DAY },
                        onEmpty = { day, minutes -> newEvent(day.atStartOfDay().plusMinutes(minutes.toLong())) },
                        onEmptyAllDay = { day -> newEvent(day.atStartOfDay(), allDay = true) })
                }
                if (snap.loaded && snap.calendars.isEmpty()) {
                    Hint(tr("No calendars yet. Calendars appear here once your server has synced them."), Modifier.align(Alignment.Center).padding(24.dp))
                }
            }
        }
        if (drawer) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).clickable { drawer = false })
            Drawer(
                snap, nav,
                onNew = { drawer = false; newEvent() },
                onTasks = { drawer = false; screen = CalScreen.Tasks },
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

/** The header: menu, title and arrows; Today and the views; quick add (the Tauri app's three phone rows). */
@Composable
private fun Bar(
    title: String, view: CalView, onDrawer: () -> Unit, onToday: () -> Unit, onMove: (Int) -> Unit,
    onView: (CalView) -> Unit, onQuickAdd: (String) -> Unit,
) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onDrawer) { TernIcon("menu", tr("Calendars"), size = 20.dp) }
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            IconButton({ onMove(-1) }) { TernIcon("left", tr("Previous")) }
            IconButton({ onMove(1) }) { TernIcon("right", tr("Next")) }
        }
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Secondary(tr("Today"), onClick = onToday)
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(tk.radius)).border(1.dp, tk.border, RoundedCornerShape(tk.radius)).background(tk.surface).padding(2.dp),
            ) {
                CalView.entries.forEach { v ->
                    val on = v == view
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(tk.radius - 2.dp)).background(if (on) tk.accent else Color.Transparent)
                            .clickable { onView(v) }.padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(tr(v.label), color = if (on) Color.White else tk.fg, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1) }
                }
            }
        }
        var text by remember { mutableStateOf("") }
        Row(
            Modifier.padding(horizontal = 4.dp).fillMaxWidth().clip(RoundedCornerShape(tk.radius)).border(1.dp, tk.border, RoundedCornerShape(tk.radius))
                .background(tk.surface).padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TernIcon("plus", null, size = 15.dp, tint = tk.muted)
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f)) {
                if (text.isEmpty()) Text(tr("Quick add: lunch with Carol friday 12:30"), color = tk.faint, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
}

/** The list of calendars (a drawer on phones): New event, calendars with toggles, world clock, import, subscribe. */
@Composable
private fun Drawer(snap: CalSnapshot, nav: Nav, onNew: () -> Unit, onTasks: () -> Unit, onClose: () -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var io by remember { mutableStateOf<IoDialog?>(null) }
    val exporter = rememberExporter(nav)
    Box(
        Modifier.fillMaxHeight().width(300.dp).background(tk.ink ?: tk.surface).statusBarsPadding()
            .verticalScroll(rememberScrollState()).padding(14.dp),
    ) {
        val fg = if (tk.ink != null) Color.White else tk.fg
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr("Calendar"), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = fg, modifier = Modifier.padding(bottom = 8.dp))
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius)).background(primaryBrush()).clickable(onClick = onNew).padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TernIcon("plus", null, size = 17.dp, tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                    Text(tr("New event"), color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(Modifier.height(8.dp))
            var lastAccount: String? = null
            snap.calendars.forEach { c ->
                if (snap.several && c.account != lastAccount) {
                    Text(snap.accountNames[c.account] ?: c.account, fontSize = 12.sp, color = tk.muted, modifier = Modifier.padding(top = 8.dp))
                }
                lastAccount = c.account
                CalToggle(c.color, calName(c), c.key !in snap.hidden, fg, feed = c.cal.subscription != null,
                    onToggle = { v -> scope.launch { CalendarData.setHidden(c.key, !v) } },
                    menu = { close -> CalMenu(c, nav, { io = it }, exporter, close) })
            }
            if (snap.birthdays.isNotEmpty() || BIRTHDAYS in snap.hidden) {
                CalToggle(BIRTHDAY_COLOR, tr("Birthdays"), BIRTHDAYS !in snap.hidden, fg, onToggle = { v -> scope.launch { CalendarData.setHidden(BIRTHDAYS, !v) } })
            }
            if (snap.tasks.isNotEmpty() || DUE in snap.hidden) {
                CalToggle(DUE_COLOR, tr("Due"), DUE !in snap.hidden, fg, onToggle = { v -> scope.launch { CalendarData.setHidden(DUE, !v) } })
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = tk.border)
            DrawerButton("check", tr("Tasks"), fg, onTasks)
            WorldClock(fg)
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = tk.border)
            DrawerButton("upload", tr("Import events…"), fg) { io = IoDialog.Import(null) }
            DrawerButton("cloud", tr("Subscribe to calendar…"), fg) { io = IoDialog.Subscribe }
        }
    }
    io?.let { d -> IoDialogs(d, snap, nav, onClose = { io = null }) }
}

@Composable
private fun DrawerButton(icon: String, label: String, fg: Color, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TernIcon(icon, null, size = 16.dp, tint = fg)
        Spacer(Modifier.width(10.dp))
        Text(label, color = fg)
    }
}

@Composable
private fun CalToggle(color: String, name: String, on: Boolean, fg: Color, feed: Boolean = false, onToggle: (Boolean) -> Unit, menu: (@Composable (close: () -> Unit) -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { onToggle(!on) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(on, onToggle, colors = CheckboxDefaults.colors(checkedColor = parseColor(color), uncheckedColor = parseColor(color)))
        Text(name, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (feed) TernIcon("cloud", tr("Subscribed: read-only, refreshed every 12 hours"), size = 13.dp, tint = LocalTokens.current.muted)
        if (menu != null) {
            Box {
                IconButton({ open = true }, Modifier.size(32.dp)) { TernIcon("more", tr("More for {name}", "name" to name), size = 14.dp, tint = fg) }
                DropdownMenu(open, { open = false }) { menu { open = false } }
            }
        }
    }
}

/** The world clocks from Settings › Calendar. */
@Composable
private fun WorldClock(fg: Color) {
    val s by Prefs.value.collectAsState()
    if (s.worldClocks.isEmpty()) return
    var now by remember { mutableStateOf(java.time.Instant.now()) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(30_000); now = java.time.Instant.now() } }
    Column(Modifier.padding(top = 8.dp)) {
        Text(tr("World clock"), fontSize = 12.sp, color = LocalTokens.current.muted)
        s.worldClocks.forEach { z ->
            val zid = runCatching { java.time.ZoneId.of(z) }.getOrNull() ?: return@forEach
            val t = now.atZone(zid)
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Text(zoneCity(z), color = fg, modifier = Modifier.weight(1f))
                Text(timeLabel(t) + otherDay(t), color = fg, fontWeight = FontWeight.Medium)
            }
        }
    }
}

internal fun zoneCity(z: String): String = z.substringAfterLast('/').replace('_', ' ')

private fun otherDay(t: java.time.ZonedDateTime): String {
    val d = ChronoUnit.DAYS.between(LocalDate.now(), t.toLocalDate())
    return when { d > 0 -> " +1"; d < 0 -> " −1"; else -> "" }
}
