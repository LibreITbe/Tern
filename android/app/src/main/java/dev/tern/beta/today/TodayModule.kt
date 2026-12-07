package dev.tern.beta.today

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.jmap.loadFilters
import dev.tern.core.jmap.attachmentPage
import androidx.compose.ui.graphics.graphicsLayer
import dev.tern.core.model.Address
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** "Back from being away": stamps while Tern is used, and when the away period began. */
object Away {
    private const val ACTIVE = "today:lastActive"
    private const val DONE = "today:welcomeDone"
    private const val AWAY = 3 * 86_400L

    /** Call while Tern is on screen (Today does it itself; the shell may too). */
    suspend fun stamp() = TernApp.instance.accounts.store.setSetting(ACTIVE, nowSecs().toString())

    /** The start of the away period worth a Welcome back, or null. */
    suspend fun since(): Long? {
        val s = TernApp.instance.accounts.store
        val last = s.setting(ACTIVE)?.toLongOrNull() ?: return null
        if (nowSecs() - last < AWAY) return null
        if ((s.setting(DONE)?.toLongOrNull() ?: 0) >= last) return null
        // Mail sent from another device while "away" means you weren't.
        val sent = Db.query(
            "SELECT MAX(e.receivedAt) FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'sent'",
        ) { if (it.isNull(0)) 0L else it.getLong(0) }.firstOrNull() ?: 0
        return if (sent > last + 86_400) null else last
    }

    private const val CHECKED = "today:vacationChecked"
    private const val VACATION = "today:vacationAway"

    /**
     * An out-of-office on the server that ended in the last two weeks (away.svelte.ts
     * `checkVacation`): its first day, once per away period. The server is asked once a
     * day; what it said is kept, so a restart the same day still offers it.
     */
    suspend fun vacationSince(): Long? {
        val s = TernApp.instance.accounts.store
        val done = s.setting(DONE)?.toLongOrNull() ?: 0
        val today = java.time.LocalDate.now().toString()
        if (s.setting(CHECKED) != today) {
            s.setSetting(CHECKED, today)
            val now = nowSecs()
            var found: Long? = null
            for (a in TernApp.instance.db.accounts().list().filter { it.sharedFrom == null }) {
                val client = TernApp.instance.accounts.engine(a.key)?.client ?: continue
                val v = runCatching {
                    val session = client.session ?: run { client.connect(); client.session }
                    if (session?.has(dev.tern.core.jmap.Cap.SIEVE) != true && session?.has(dev.tern.core.jmap.Cap.VACATION) != true) null
                    else client.loadFilters().filters.vacation
                }.getOrNull() ?: continue
                val from = utcDay(v.fromDate) ?: continue
                val to = utcDay(v.toDate) ?: continue
                if (to + 86_400 <= now && now - to <= 14 * 86_400) found = minOf(found ?: from, from)
            }
            s.setSetting(VACATION, found?.toString() ?: "")
        }
        return s.setting(VACATION)?.toLongOrNull()?.takeIf { it > done }
    }

    /** UTC midnight of "YYYY-MM-DD". */
    private fun utcDay(d: String?): Long? =
        d?.take(10)?.let { runCatching { java.time.LocalDate.parse(it).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }.getOrNull() }

    /** The welcome for this away period was seen (or dismissed). */
    suspend fun done(@Suppress("UNUSED_PARAMETER") since: Long) = TernApp.instance.accounts.store.setSetting(DONE, nowSecs().toString())
}

/** The Today module (entry point the app shell shows when "Today" is chosen in the bottom bar). */
@Composable
fun TodayModule(nav: Nav) {
    // Views opened from Today stay inside the module; back returns here.
    var sub by remember { mutableStateOf<String?>(null) }
    var awaySince by remember { mutableStateOf<Long?>(null) }
    // The meeting companion (from Today, the week in review, a space or the calendar) and
    // the module Back returns to; a prefilled new event over it.
    var meeting by remember { mutableStateOf<MeetingRef?>(null) }
    var meetingBack by remember { mutableStateOf<Module?>(null) }
    var plan by remember { mutableStateOf<PlanRequest?>(null) }
    LaunchedEffect(Unit) {
        awaySince = Away.since()
        launch {
            val v = runCatching { Away.vacationSince() }.getOrNull()
            if (v != null) awaySince = minOf(awaySince ?: v, v)
        }
        while (true) { Away.stamp(); delay(5 * 60_000L) }
    }
    // A space chip in mail asked for a space: show Spaces (SpacesScreen takes the id).
    LaunchedEffect(Unit) {
        SpaceNav.pending.collect { id -> if (id != null && sub != "spaces") { meeting = null; plan = null; sub = "spaces" } }
    }
    LaunchedEffect(Unit) {
        MeetingHost.pending.collect { p ->
            if (p != null) { meeting = p.ref; meetingBack = p.from; plan = null; MeetingHost.pending.value = null }
        }
    }
    fun closeMeeting() {
        meeting = null
        meetingBack?.takeIf { it != Module.TODAY }?.let { nav.module(it) }
        meetingBack = null
    }
    BackHandler(sub != null || meeting != null || plan != null) {
        when {
            plan != null -> plan = null
            meeting != null -> closeMeeting()
            else -> sub = null
        }
    }
    val inner = remember(nav) {
        object : Nav by nav {
            override fun back() { sub = null }
        }
    }
    val meetingNav = remember(nav) {
        object : Nav by nav {
            override fun back() { closeMeeting() }
        }
    }
    val openMeeting: (String, dev.tern.core.calendar.Occurrence) -> Unit = { account, occ -> meeting = MeetingRef(account, occ); meetingBack = null }
    val openSpace: (String) -> Unit = { id -> SpaceNav.pending.value = id; meeting = null; sub = "spaces" }

    plan?.let { p ->
        PlanEventScreen(nav, p.title, p.description, p.participants) { plan = null }
        return
    }
    meeting?.let { m ->
        MeetingScreen(m, meetingNav, onOpenSpace = openSpace) { t, d, people -> plan = PlanRequest(t, d, people) }
        return
    }
    when (val s = sub) {
        null -> TodayHome(nav, awaySince, onOpen = { sub = it }, onMeeting = openMeeting, onOpenSpace = openSpace, onWelcomeDismiss = {
            val a = awaySince
            awaySince = null
            if (a != null) TernApp.instance.scope.launch { Away.done(a) }
        })
        "welcome" -> CatchUpScreen(inner, awaySince ?: (nowSecs() - 3 * 86_400), onMeeting = openMeeting, onTriage = { sub = "triage" }) {
            awaySince?.let { a -> TernApp.instance.scope.launch { Away.done(a) } }
            awaySince = null
        }
        "review" -> WeekReviewScreen(inner, onMeeting = openMeeting, onOpenSpace = openSpace)
        else -> SmartViews.byKey(s)?.content?.invoke(inner) ?: LaunchedEffect(s) { sub = null }
    }
}

/** A new event to plan (prefilled editor). */
data class PlanRequest(val title: String, val description: String, val participants: List<dev.tern.core.calendar.Participant>)

/** What Today showed last (this run of the app), so coming back to it is instant. */
private object TodayMemory {
    var loaded = false
    var meetings = emptyList<Meeting>()
    var tasks = emptyList<DueTask>()
    var people = emptyList<Row>()
    var peopleTotal = 0
    var followUps = emptyList<Row>()
    var flagged = emptyList<Row>()
    var nudges = Nudges(emptyList(), emptyList())
    var dismissed = emptyList<String>()
    var promises = emptyList<FoundPromise>()
    var kept = emptyList<String>()
    var touch = emptyList<TouchItem>()
    var touchLater = emptyList<String>()
    var money: Money? = null
    var moneyHidden = emptyList<String>()
    fun remember(
        meetings: List<Meeting>, tasks: List<DueTask>, people: List<Row>, peopleTotal: Int, followUps: List<Row>, flagged: List<Row>,
        nudges: Nudges, dismissed: List<String>, promises: List<FoundPromise>, kept: List<String>, touch: List<TouchItem>,
        touchLater: List<String>, money: Money?, moneyHidden: List<String>,
    ) {
        this.meetings = meetings; this.tasks = tasks; this.people = people; this.peopleTotal = peopleTotal; this.followUps = followUps
        this.flagged = flagged; this.nudges = nudges; this.dismissed = dismissed; this.promises = promises; this.kept = kept
        this.touch = touch; this.touchLater = touchLater; this.money = money; this.moneyHidden = moneyHidden; loaded = true
    }
}

/** Opens a space's page from elsewhere in Today (week in review, the meeting page). */
object SpaceNav {
    val pending = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
}

@Composable
private fun TodayHome(nav: Nav, awaySince: Long?, onOpen: (String) -> Unit, onMeeting: (String, dev.tern.core.calendar.Occurrence) -> Unit, onOpenSpace: (String) -> Unit, onWelcomeDismiss: () -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    val wide = radarFits()
    // Today shows what it found last time at once (TodayMemory) and refreshes in the background.
    val c = TodayMemory
    var loaded by remember { mutableStateOf(c.loaded) }
    var meetings by remember { mutableStateOf(c.meetings) }
    var tasks by remember { mutableStateOf(c.tasks) }
    var people by remember { mutableStateOf(c.people) }
    var peopleTotal by remember { mutableIntStateOf(c.peopleTotal) }
    var followUps by remember { mutableStateOf(c.followUps) }
    var flagged by remember { mutableStateOf(c.flagged) }
    var nudges by remember { mutableStateOf(c.nudges) }
    var dismissed by remember { mutableStateOf(c.dismissed) }
    var promises by remember { mutableStateOf(c.promises) }
    var kept by remember { mutableStateOf(c.kept) }
    var touch by remember { mutableStateOf(c.touch) }
    var touchLater by remember { mutableStateOf(c.touchLater) }
    var money by remember { mutableStateOf(c.money) }
    var moneyHidden by remember { mutableStateOf(c.moneyHidden) }
    var now by remember { mutableLongStateOf(nowSecs()) }
    var refreshing by remember { mutableStateOf(false) }

    // Each source on its own: one slow or failing source must not keep Today loading forever.
    suspend fun step(name: String, f: suspend () -> Unit) {
        val t0 = System.currentTimeMillis()
        try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { f() } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { dev.tern.beta.sync.SyncEngine.log("today $name: ${e.message}") }
        val ms = System.currentTimeMillis() - t0
        if (ms > 300) dev.tern.beta.sync.SyncEngine.log("today $name took $ms ms")
    }
    suspend fun load() {
        now = nowSecs()
        val day = startOfToday()
        // All at once: the quick cache reads show while the slower ones (promises, bills) still work.
        kotlinx.coroutines.coroutineScope {
            launch { step("meetings") { meetings = TodayData.meetings(day, day + 86_400) } }
            launch { step("tasks") { tasks = TodayData.dueTasks() } }
            launch { step("people") { TodayData.unreadPeople(8).let { people = it.first; peopleTotal = it.second } } }
            launch { step("followUps") { followUps = TodayData.followUps() } }
            launch { step("flagged") { flagged = TodayData.flagged() } }
            launch { step("nudges") { nudges = TodayData.nudges() } }
            launch { step("lists") { dismissed = Db.strings("today:nudgesDismissed"); kept = Db.strings(PROMISES_DONE); touchLater = Db.strings("today:touchSnoozed"); moneyHidden = Db.strings(MoneyData.HIDDEN) } }
            launch { step("promises") { promises = TodayData.promises() } }
            launch { step("touch") { touch = TodayData.keepInTouch() } }
            launch { step("money") { money = runCatching { MoneyData.load() }.getOrNull() } }
        }
        loaded = true
        c.remember(meetings, tasks, people, peopleTotal, followUps, flagged, nudges, dismissed, promises, kept, touch, touchLater, money, moneyHidden)
        dev.tern.beta.sync.SyncEngine.log("today loaded")
    }
    LaunchedEffect(Unit) { load() }
    OnSynced { load() }

    val nudgeKey = { r: Row -> "${r.account}|${r.summary.id}" }
    fun dismiss(r: Row) {
        dismissed = (dismissed + nudgeKey(r)).takeLast(300)
        scope.launch { Db.putStrings("today:nudgesDismissed", dismissed) }
    }
    val shownWaiting = nudges.waiting.filter { nudgeKey(it) !in dismissed }.take(6)
    val shownFrequent = nudges.frequent.filter { nudgeKey(it.latest) !in dismissed }.take(4)
    val tomorrowEnd = startOfToday() + 2 * 86_400
    val shownPromises = promises.filter { p ->
        val due = p.promise.due
        !p.followed && p.key !in kept && due != null &&
            (if (p.mine) due < tomorrowEnd && due > now - 14 * 86_400 else due < now && due > now - 30 * 86_400)
    }.sortedBy { !it.mine }.take(6)
    val shownTouch = touch.filter { t -> Db.snoozedOk(touchLater, t.id, now) }.take(4)
    val upcoming = meetings.filter { it.occ.allDay || it.occ.endUtc > now }
    // MoneyCard: unpaid bills due within a week (or overdue up to two months), contracts to cancel within 30 days.
    val today0 = startOfToday()
    val bills = money?.bills.orEmpty().filter { b ->
        val due = b.dueAt
        !b.paid && due != null && due < today0 + 8 * 86_400 && due >= today0 - 60 * 86_400 && b.key !in moneyHidden
    }
    val renewals = money?.renewals.orEmpty().filter { r ->
        val d = ymdDay(r.renewal.cancelBy ?: r.renewal.date)
        d != null && d < today0 + 31 * 86_400 && d >= today0 - 7 * 86_400 && r.key !in moneyHidden && "${r.row.account}|${r.row.summary.id}" !in moneyHidden
    }
    val nothing = loaded && upcoming.isEmpty() && tasks.isEmpty() && people.isEmpty() && followUps.isEmpty() && flagged.isEmpty() &&
        shownWaiting.isEmpty() && shownFrequent.isEmpty() && shownPromises.isEmpty() && shownTouch.isEmpty() && bills.isEmpty() && renewals.isEmpty()
    val hour = java.time.LocalTime.now().hour
    val greeting = if (hour < 12) tr("Good morning") else if (hour < 18) tr("Good afternoon") else tr("Good evening")

    // A wide view on the phone: the pane fills the screen (app.css `.module > section.wide-view`).
    Column(Modifier.fillMaxSize().background(tk.paneBg).statusBarsPadding()) {
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { refreshing = true; scope.launch { TernApp.instance.accounts.wakeAll(); load(); delay(600); refreshing = false } },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 1.8.rem, end = 1.8.rem, top = 1.6.rem, bottom = 2.rem)) {
                item {
                    Column(Modifier.padding(bottom = 1.4.rem)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(longDay(now).replaceFirstChar { it.titlecase(I18n.locale) }, color = tk.muted, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            // TodayView's `.review-link` (top right).
                            Ghost(tr("Week in review"), "chart") { onOpen("review") }
                        }
                        Text(
                            greeting, Modifier.padding(top = 0.1.rem, bottom = 0.3.rem),
                            fontSize = tk.titleSize * 1.15f, lineHeight = tk.titleSize * 1.4f, fontWeight = FontWeight.Bold,
                            letterSpacing = (tk.titleSize.value * 1.15f * -0.02f).sp,
                        )
                        if (loaded) Text(
                            tn("{n} meeting", "{n} meetings", upcoming.size) + " · " + tn("{n} task due", "{n} tasks due", tasks.size) + " · " +
                                tn("{n} unread from people", "{n} unread from people", peopleTotal),
                            color = tk.muted,
                        )
                    }
                }
                if (nothing) item { Calm("sparkle", tr("Nothing needs you right now. Enjoy the quiet.")) }
                if (awaySince != null) item { WelcomeBanner(awaySince, { onOpen("welcome") }, onWelcomeDismiss) }
                if (reviewTime()) item { ReviewBanner { onOpen("review") } }
                item { MeetingSoonCard { onMeeting(it.account, it.occ) } }
                // Too small to read on a phone (tablets keep it; TodayView `!compact.on`).
                if (wide) item { InboxRadarCard(nav, onMeeting) }
                if (!loaded) item { Loading() }
                item { FocusTimeCard(shownWaiting.size + shownFrequent.size + shownPromises.size + people.size, nav) }
                item { ArrivingTodayCard(nav) }
                item { BackTodayCard(nav) }
                item { BirthdaysCard(nav) }

                if (shownPromises.isNotEmpty()) item {
                    TodayCard(tr("Promises"), "pin", border = androidx.compose.ui.graphics.lerp(tk.border, Color(0xFFF59E0B), 0.45f)) {
                        Column(verticalArrangement = Arrangement.spacedBy(0.25.rem)) {
                            fun markKept(p: FoundPromise) {
                                kept = kept + p.key
                                scope.launch { Db.putStrings(PROMISES_DONE, kept.takeLast(500)) }
                            }
                            for (p in shownPromises) PromiseLine(
                                p, onOpen = { nav.openMail(p.row.account, p.row.summary.id, p.row.summary.threadId) },
                                onKept = { markKept(p) },
                                onNudge = {
                                    // PromiseKeeper `nudge`: a reply with a friendly reminder.
                                    val intro = tr("Hi {name},<br><br>Just checking in: you wrote “{promise}” Any news on that?", "name" to firstName(p.who), "promise" to p.promise.text)
                                    scope.launch {
                                        runCatching { startReply(nav, p.row.account, p.row.summary.id, p.row.summary.threadId, intro.replace("<br>", "\n")) }
                                            .onFailure { nav.toast(translateMessage(it.message ?: "error")) }
                                    }
                                },
                                onTask = {
                                    // PromiseKeeper `toTask`.
                                    scope.launch {
                                        val account = Db.ownAccounts().firstOrNull() ?: return@launch
                                        val due = p.promise.due?.let { java.time.Instant.ofEpochSecond(it).atZone(java.time.ZoneId.systemDefault()).toLocalDate().atStartOfDay().toString() + ":00" }
                                        runCatching {
                                            dev.tern.beta.calendar.CalendarData.saveTask(account, dev.tern.core.calendar.Task(
                                                title = if (p.promise.text.length > 120) p.promise.text.take(117) + "…" else p.promise.text,
                                                due = due,
                                                description = tr("You promised") + ": \"" + p.promise.text + "\"\nEmail: \"" + p.row.summary.subject + "\"",
                                            ))
                                        }.onSuccess { markKept(p); nav.toast(tr("Added to your tasks.")) }
                                            .onFailure { nav.toast(translateMessage(it.message ?: "error")) }
                                    }
                                },
                            )
                        }
                    }
                }
                if (shownTouch.isNotEmpty()) item {
                    TodayCard(tr("Keep in touch"), "contacts") {
                        Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                            for (t in shownTouch) TouchLine(t, now,
                                onWrite = {
                                    // KeepInTouch `write`: a space without a known person opens the space.
                                    if (t.email.isEmpty()) { t.spaceId?.let(onOpenSpace); return@TouchLine }
                                    val to = if (t.spaceId != null) t.last?.summary?.let { it.from + it.to }?.firstOrNull { it.email.equals(t.email, true) } ?: Address(null, t.email)
                                    else Address(t.name?.takeIf { it != t.email }, t.email)
                                    val subject = t.last?.summary?.subject?.replace(Regex("^((re|fwd?|aw|antw|tr)\\s*:\\s*)+", RegexOption.IGNORE_CASE), "")?.trim().orEmpty()
                                    val intro = if (subject.isNotEmpty()) tr("Hi {name},<br><br>It's been a while! How are things going since “{subject}”?", "name" to firstName(to), "subject" to subject)
                                    else tr("Hi {name},<br><br>It's been a while! How are things going?", "name" to firstName(to))
                                    nav.compose(t.account, listOf(to), "", intro.replace("<br>", "\n"))
                                },
                                onLater = {
                                    touchLater = touchLater.filterNot { it.substringBefore('|') == t.id } + "${t.id}|${now + 7 * 86_400}"
                                    scope.launch { Db.putStrings("today:touchSnoozed", touchLater) }
                                },
                                onOpenSpace = t.spaceId?.let { id -> { onOpenSpace(id) } },
                            )
                        }
                    }
                }
                if (bills.isNotEmpty() || renewals.isNotEmpty()) item {
                    TodayCard(tr("Bills & renewals"), "file", link = tr("All"), onLink = { onOpen("bills") }, quietLink = true) {
                        if (bills.isNotEmpty()) {
                            val total = bills.filter { it.bill.currency == "EUR" }.sumOf { it.bill.amount ?: 0 }
                            Text(
                                tn("{n} bill due this week", "{n} bills due this week", bills.size) + if (total > 0) " · " + money(total, "EUR") else "",
                                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 0.4.rem),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                            for (b in bills) {
                                val due = b.dueAt ?: today0
                                val days = ((due - today0) / 86_400).toInt()
                                val whenText = when {
                                    days < 0 -> tn("{n} day overdue", "{n} days overdue", -days)
                                    days == 0 -> tr("due today")
                                    else -> moneyDay(due)
                                }
                                MoneyLine(b.row, if (b.bill.amount != null) money(b.bill.amount, b.bill.currency) else "", whenText, days < 0) {
                                    nav.openMail(b.row.account, b.row.summary.id, b.row.summary.threadId)
                                }
                            }
                            for (r in renewals) {
                                val cancel = r.renewal.cancelBy?.let(::ymdDay)
                                val end = ymdDay(r.renewal.date) ?: today0
                                MoneyLine(
                                    r.row, if (r.renewal.automatic) tr("renews") else tr("ends"),
                                    if (cancel != null) tr("Cancel by {date}", "date" to moneyDay(cancel)) else tr("Ends {date}", "date" to moneyDay(end)),
                                    ((cancel ?: end) - today0) / 86_400 <= 7,
                                ) { nav.openMail(r.row.account, r.row.summary.id, r.row.summary.threadId) }
                            }
                        }
                    }
                }
                if (upcoming.isNotEmpty()) item {
                    TodayCard(tr("Meetings"), "calendar") {
                        Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                            for (m in upcoming) MeetingLine(m, now) { onMeeting(m.account, m.occ) }
                        }
                    }
                }
                if (tasks.isNotEmpty()) item {
                    TodayCard(tr("Tasks due"), "check") {
                        Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                            for (t in tasks) Row(verticalAlignment = Alignment.Top) {
                                TickBox(false, tr("Done: {task}", "task" to t.task.title)) {
                                    tasks = tasks - t
                                    scope.launch {
                                        runCatching { dev.tern.beta.calendar.CalendarData.saveTask(t.account, t.task.copy(done = true)) }
                                            .onFailure { e -> nav.toast(translateMessage(e.message ?: "")); load() }
                                    }
                                }
                                Spacer(Modifier.width(0.3.rem))
                                Column(Modifier.weight(1f).clickable { nav.module(Module.CALENDAR) }.padding(top = 4.dp)) {
                                    Text(t.task.title.ifBlank { tr("(no title)") }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if ((t.dueAt ?: now) < startOfToday()) Text(tr("Overdue"), color = tk.danger, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
                if (shownWaiting.isNotEmpty() || shownFrequent.isNotEmpty()) item {
                    TodayCard(tr("Waiting for your answer"), "reply") {
                        Column(verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                            for (f in shownFrequent) NudgeLine(
                                Address(f.name, f.email), f.latest.summary.subject, tn("{n}× this week", "{n}× this week", f.count), hot = true,
                                onOpen = { nav.openMail(f.latest.account, f.latest.summary.id, f.latest.summary.threadId) },
                                onDismiss = { dismiss(f.latest) },
                            )
                            for (r in shownWaiting) {
                                val days = ((now - r.summary.receivedAt) / 86_400).toInt().coerceAtLeast(1)
                                NudgeLine(
                                    r.summary.from.first(), r.summary.subject, tn("{n} day", "{n} days", days), hot = false,
                                    onOpen = { nav.openMail(r.account, r.summary.id, r.summary.threadId) },
                                    onDismiss = { dismiss(r) },
                                )
                            }
                        }
                    }
                }
                if (people.isNotEmpty()) item {
                    TodayCard(tr("Unread from people"), "mail", link = if (peopleTotal > people.size) tr("All {n}", "n" to peopleTotal) else null, onLink = { nav.openPlace(Place.Unread) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                            for (r in people) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                        }
                    }
                }
                if (followUps.isNotEmpty()) item {
                    TodayCard(tr("No reply yet"), "clock") {
                        Column(verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                            for (r in followUps) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                        }
                    }
                }
                if (flagged.isNotEmpty()) item {
                    TodayCard(tr("Flagged"), "star", link = tr("All"), onLink = { nav.openPlace(Place.Flagged) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
                            for (r in flagged) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                        }
                    }
                }
            }
        }
    }
}

internal const val PROMISES_DONE = "today:promisesDone"

/** "email|until" entries: hidden until then. */
internal fun Db.snoozedOk(list: List<String>, email: String, now: Long): Boolean =
    list.none { it.substringBefore('|') == email && (it.substringAfter('|').toLongOrNull() ?: 0) > now }

private fun ymdDay(ymd: String): Long? =
    runCatching { java.time.LocalDate.parse(ymd.take(10)).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond() }.getOrNull()

/** "Sun, Dec 13" (MoneyCard's `day`). */
private fun moneyDay(unix: Long): String =
    java.time.Instant.ofEpochSecond(unix).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", I18n.locale))

/** A bill or renewal on Today's card (MoneyCard's row: 28px avatar, name + amount, a date line). */
@Composable
private fun MoneyLine(row: Row, main: String, sub: String, late: Boolean, onOpen: () -> Unit) {
    val tk = LocalTokens.current
    val who = row.summary.from.firstOrNull()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Avatar(who?.name, who?.email ?: "", 28)
        Spacer(Modifier.width(0.6.rem))
        Column(Modifier.weight(1f).clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onOpen).padding(horizontal = 0.4.rem, vertical = 0.3.rem)) {
            Row {
                Text(who?.display ?: row.summary.subject, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(0.5.rem))
                Text(main, fontWeight = FontWeight.Bold)
            }
            Text(sub, color = if (late) tk.danger else tk.muted, fontSize = 11.9.sp, fontWeight = if (late) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}

@Composable
private fun WelcomeBanner(since: Long, onCatchUp: () -> Unit, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius)
    Row(
        Modifier.fillMaxWidth().padding(bottom = 1.rem).clip(shape)
            .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(androidx.compose.ui.graphics.lerp(tk.surface, tk.accent, 0.18f), tk.surface.copy(alpha = tk.surface.alpha * 0.85f))))
            .border(1.dp, androidx.compose.ui.graphics.lerp(tk.border, tk.accent, 0.5f), shape)
            .padding(start = 1.rem, top = 0.9.rem, bottom = 0.9.rem, end = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon("sparkle", null, size = 20.dp, tint = tk.fg)
        Spacer(Modifier.width(0.8.rem))
        Column(Modifier.weight(1f)) {
            Text(tr("Welcome back!"), fontWeight = FontWeight.Bold)
            Text(tr("Tern sorted what came in since {day}: what needs you, and what got solved without you.", "day" to longDay(since)), color = tk.muted, fontSize = 12.6.sp)
            Spacer(Modifier.height(0.5.rem))
            PrimaryButton(tr("Catch up"), onClick = onCatchUp)
        }
        IconAction("close", tr("Not now"), onClick = onDismiss)
    }
}

@Composable
private fun MeetingLine(m: Meeting, now: Long, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val color = remember(m.account) { mutableStateOf<String?>(null) }
    LaunchedEffect(m.account) { color.value = TernApp.instance.db.accounts().get(m.account)?.color }
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(color.value?.let(::parseColor) ?: tk.accent))
        Spacer(Modifier.width(0.6.rem))
        Text(if (m.occ.allDay) tr("All day") else timeLabel(m.occ.startUtc), Modifier.widthIn(min = 3.6.rem), color = tk.muted, softWrap = false, maxLines = 1)
        Spacer(Modifier.width(0.8.rem))
        Column(Modifier.weight(1f)) {
            Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.Bold, modifier = Modifier.clickable(onClick = onClick))
            if (m.occ.location.isNotBlank()) Muted(m.occ.location, maxLines = 1)
        }
        val link = m.occ.meeting
        if (link != null) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val joinable = now >= m.occ.startUtc - 600 && now < m.occ.endUtc
            Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.Center) {
                if (joinable) PrimaryButton(tr("Join"), "video") {
                    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link.url))) }
                } else TernIcon("video", tr("Video call"), size = 15.dp, tint = tk.muted)
            }
        }
    }
}

@Composable
private fun NudgeLine(who: Address, subject: String, age: String, hot: Boolean, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onOpen).padding(horizontal = 0.5.rem, vertical = 0.45.rem), verticalAlignment = Alignment.CenterVertically) {
            Avatar(who.name, who.email, 30)
            Spacer(Modifier.width(0.65.rem))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(who.display, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(0.5.rem))
                    Text(age, color = if (hot) tk.accent else tk.muted, fontSize = 11.5.sp, fontWeight = if (hot) FontWeight.SemiBold else FontWeight.Normal)
                }
                Text(subject.ifBlank { tr("(no subject)") }, color = tk.muted, fontSize = 12.9.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconAction("close", tr("Not needed"), tint = tk.muted.copy(alpha = 0.6f), onClick = onDismiss)
    }
}

/** PromiseKeeper's row: a "kept" box, who promised and when, the quoted text, Nudge for theirs. */
@Composable
private fun PromiseLine(p: FoundPromise, onOpen: () -> Unit, onKept: () -> Unit, onNudge: () -> Unit, onTask: () -> Unit) {
    val tk = LocalTokens.current
    val name = p.who?.display ?: ""
    val due = p.promise.due
    val day = startOfToday()
    val whenText = when {
        due == null -> ""
        !p.mine -> tr("by {day} · nothing since", "day" to moneyDay(due))
        due < day -> tn("{n} day late", "{n} days late", ((day - due) / 86_400 + 1).toInt().coerceAtLeast(1))
        due < day + 86_400 -> tr("due today")
        else -> tr("due tomorrow")
    }
    val late = due != null && (due < day || !p.mine)
    val edge = if (p.mine) tk.accent else tk.fg.copy(alpha = 0.15f)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(RoundedCornerShape(tk.radiusSm))) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(edge))
        Row(Modifier.weight(1f).padding(horizontal = 0.4.rem, vertical = 0.35.rem), verticalAlignment = Alignment.Top) {
            Box(Modifier.offset(x = (-6).dp, y = (-4).dp)) { TickBox(false, tr("Kept"), { onKept() }) }
            Column(Modifier.weight(1f)) {
                Column(Modifier.clickable(onClick = onOpen), verticalArrangement = Arrangement.spacedBy(0.1.rem)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!p.mine && p.who != null) { Avatar(p.who.name, p.who.email, 20); Spacer(Modifier.width(0.4.rem)) }
                        Text(if (p.mine) tr("You promised") else tr("{name} promised", "name" to name), fontSize = 11.9.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(0.4.rem))
                        Text(whenText, color = if (late) tk.amber else tk.muted, fontSize = 10.7.sp, fontWeight = if (late) FontWeight.SemiBold else FontWeight.Normal)
                    }
                    Text("“${p.promise.text}”", maxLines = 2, overflow = TextOverflow.Ellipsis, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)
                }
                Row(Modifier.padding(top = 0.25.rem)) {
                    if (p.mine) Ghost(tr("Make it a task"), "check", onClick = onTask)
                    else SecondaryButton(tr("Nudge"), "reply", onClick = onNudge)
                }
            }
        }
    }
}

/** "every 3 weeks", "every 2 months", "every 10 days" (KeepInTouch `rhythm`). */
private fun rhythm(days: Int): String = when {
    days > 0 && days % 30 == 0 -> tn("every month", "every {n} months", days / 30)
    days > 0 && days % 7 == 0 -> tn("every week", "every {n} weeks", days / 7)
    else -> tn("every day", "every {n} days", days)
}

/** KeepInTouch's row: avatar, name, how long it's been (amber), the last subject, Write / Later. */
@Composable
private fun TouchLine(t: TouchItem, now: Long, onWrite: () -> Unit, onLater: () -> Unit, onOpenSpace: (() -> Unit)? = null) {
    val tk = LocalTokens.current
    val rhythm = rhythm(t.days)
    val last = t.last
    val space = t.spaceId?.let { id -> dev.tern.beta.settings.Prefs.current.spaces.firstOrNull { it.id == id } }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        if (space != null) {
            // KeepInTouch's `.badge`: the space's first letter in its colour.
            val c = if (space.color.isNotEmpty()) hex(space.color) else tk.accent
            Box(
                Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(c.copy(alpha = 0.16f))
                    .border(1.dp, c.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .then(if (onOpenSpace != null) Modifier.clickable(onClick = onOpenSpace) else Modifier),
                contentAlignment = Alignment.Center,
            ) { Text(space.name.take(1).uppercase(I18n.locale), color = androidx.compose.ui.graphics.lerp(tk.fg, c, 0.75f), fontWeight = FontWeight.Bold) }
        } else Avatar(t.name, t.email, 30)
        Spacer(Modifier.width(0.6.rem))
        Column(Modifier.weight(1f)) {
            Text(
                t.name ?: t.email, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (space != null && onOpenSpace != null) tk.accent else Color.Unspecified,
                modifier = if (space != null && onOpenSpace != null) Modifier.clickable(onClick = onOpenSpace) else Modifier,
            )
            Text(
                if (last == null) tr("No mail with them on this device (you wanted {rhythm})", "rhythm" to rhythm)
                else tn("No mail for {n} day (you wanted {rhythm})", "No mail for {n} days (you wanted {rhythm})", ((now - last.summary.receivedAt) / 86_400).toInt(), "rhythm" to rhythm),
                color = tk.amber, fontSize = 11.5.sp,
            )
            if (last != null) Text(tr("Last: {subject}", "subject" to last.summary.subject.ifBlank { tr("(no subject)") }), color = tk.muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 0.3.rem), horizontalArrangement = Arrangement.spacedBy(0.25.rem)) {
                PrimaryButton(tr("Write"), onClick = onWrite)
                Ghost(tr("Later"), onClick = onLater)
            }
        }
    }
}

/** A document that came in while away (WelcomeBack's "What changed"). */
private data class NewDocument(val account: String, val item: dev.tern.core.jmap.AttachmentItem)

/**
 * Welcome back (WelcomeBack.svelte): what came in while away, sorted into needs you /
 * solved / for your information. One button archives the last two (Undo; "Keep" leaves a
 * conversation in the Inbox); plus what changed: promises to you, meetings, documents.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CatchUpScreen(
    nav: Nav,
    initialSince: Long,
    onMeeting: (String, dev.tern.core.calendar.Occurrence) -> Unit = { _, _ -> },
    onTriage: () -> Unit = {},
    onDone: () -> Unit,
) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var since by remember { mutableLongStateOf(initialSince) }
    var items by remember { mutableStateOf<List<Pair<Row, dev.tern.core.text.Verdict>>?>(null) }
    var meetings by remember { mutableStateOf(emptyList<Meeting>()) }
    var promised by remember { mutableStateOf(emptyList<FoundPromise>()) }
    var documents by remember { mutableStateOf(emptyList<NewDocument>()) }
    var keep by remember { mutableStateOf(emptySet<String>()) }
    /** Archived just now: how many, and the undo for them. */
    var archived by remember { mutableStateOf<Pair<Int, UndoOffer?>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var openFyi by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(since, reload) {
        items = null
        val s = since
        items = TodayData.catchUp(s)
        meetings = runCatching { TodayData.changedMeetings(s) }.getOrDefault(emptyList())
        promised = runCatching { TodayData.promises() }.getOrDefault(emptyList()).filter { !it.mine && !it.followed && it.row.summary.receivedAt >= s }.take(6)
        // Real documents only: no pictures, invitations or unnamed parts.
        documents = runCatching {
            val app = TernApp.instance
            Db.ownAccounts().flatMap { a ->
                val roles = Db.roles()[a].orEmpty()
                val page = runCatching {
                    app.accounts.engine(a)?.client?.let { c -> c.attachmentPage(listOfNotNull(roles["trash"], roles["junk"]), 0, 40) }
                }.getOrNull()
                page?.items.orEmpty().map { NewDocument(a, it) }
            }.filter {
                it.item.name != null && it.item.receivedAt >= s &&
                    it.item.kind in setOf(dev.tern.core.jmap.AttachmentKind.PDF, dev.tern.core.jmap.AttachmentKind.DOCUMENT, dev.tern.core.jmap.AttachmentKind.SPREADSHEET)
            }.sortedByDescending { it.item.receivedAt }.take(8)
        }.getOrDefault(emptyList())
    }

    if (picking) {
        val zone = java.time.ZoneId.systemDefault()
        val state = rememberDatePickerState(
            initialSelectedDateMillis = java.time.Instant.ofEpochSecond(since).atZone(zone).toLocalDate().atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= System.currentTimeMillis()
            },
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton({
                    picking = false
                    state.selectedDateMillis?.let { ms ->
                        since = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneOffset.UTC).toLocalDate().atStartOfDay(zone).toEpochSecond()
                        archived = null
                    }
                }) { Text(tr("Done")) }
            },
            dismissButton = { TextButton({ picking = false }) { Text(tr("Cancel")) } },
        ) { DatePicker(state) }
    }

    val key = { r: Row -> "${r.account}/${r.summary.threadId}" }
    ViewScaffold(tr("Welcome back"), nav) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 0.2.rem, bottom = 0.8.rem)) {
                Text(tr("Since {day}", "day" to longDay(since)), color = tk.muted, modifier = Modifier.weight(1f))
                SecondaryButton(tr("Since"), "calendar") { picking = true }
            }
        }
        val list = items
        if (list == null) { item { Loading(tr("Sorting what came in…")) }; return@ViewScaffold }
        if (list.isEmpty()) { item { Calm("sparkle", tr("Nothing came in while you were away. Enjoy!")) }; return@ViewScaffold }
        val needs = list.filter { it.second.bucket == dev.tern.core.text.Bucket.NEEDS }
        val solved = list.filter { it.second.bucket == dev.tern.core.text.Bucket.SOLVED }
        val fyi = list.filter { it.second.bucket == dev.tern.core.text.Bucket.FYI }
        val toArchive = (solved + fyi).filter { key(it.first) !in keep }
        item {
            Column(Modifier.padding(start = 4.dp, bottom = 12.dp)) {
                Text(
                    tn("{n} of {total} conversation needs you.", "{n} of {total} conversations need you.", needs.size, "total" to list.size),
                    fontWeight = FontWeight.Bold, fontSize = 1.15.remSp,
                )
                Muted(
                    tn("{n} got solved without you", "{n} got solved without you", solved.size) + " · " +
                        tn("{n} was only for your information", "{n} were only for your information", fyi.size),
                )
                Spacer(Modifier.height(0.6.rem))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val done = archived
                    if (done != null) {
                        Text(tn("{n} conversation archived.", "{n} conversations archived.", done.first), modifier = Modifier.align(Alignment.CenterVertically))
                        done.second?.let { offer ->
                            SecondaryButton(tr("Undo")) {
                                archived = null
                                scope.launch { MailData.undo(offer); reload++ }
                            }
                        }
                    } else if (toArchive.isNotEmpty()) {
                        PrimaryButton(tn("Archive the solved and FYI one ({n})", "Archive the solved and FYI ones ({n})", toArchive.size), "archive") {
                            if (busy) return@PrimaryButton
                            busy = true
                            scope.launch {
                                val tokens = toArchive.mapNotNull { (r, _) -> runCatching { MailData.act(r, "archive", inboxOf(r), quiet = true) }.getOrNull() }
                                val gone = toArchive.map { key(it.first) }.toSet()
                                items = items?.filter { (r, v) -> v.bucket == dev.tern.core.text.Bucket.NEEDS || key(r) !in gone }
                                archived = toArchive.size to tokens.takeIf { it.isNotEmpty() }?.let { UndoOffer(tr("Archived."), it) }
                                busy = false
                            }
                        }
                    }
                    if (needs.isNotEmpty()) SecondaryButton(tr("Go through them one by one"), "sparkle") { onDone(); onTriage() }
                }
            }
        }
        fun row(r: Row, v: dev.tern.core.text.Verdict, keepable: Boolean): @Composable () -> Unit = {
            val kept = key(r) in keep
            val sp = spaceFor(r.summary.from.map { it.email })
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = if (kept) 0.6f else 1f }) {
                Column(Modifier.weight(1f)) {
                    MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                    Row(Modifier.padding(start = 46.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (sp != null) { SpaceRowChip(sp); Spacer(Modifier.width(6.dp)) }
                        Text(reasonText(v), color = if (v.reason == "question") tk.accent else tk.muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (keepable) Text(
                    if (kept) tr("Kept") else tr("Keep"),
                    color = if (kept) tk.accent else tk.muted, fontWeight = FontWeight.Medium, fontSize = 0.85.remSp,
                    modifier = Modifier.clip(RoundedCornerShape(tk.radiusSm))
                        .background(if (kept) tk.accentSoft else Color.Transparent)
                        .clickable { keep = if (kept) keep - key(r) else keep + key(r) }
                        .padding(horizontal = 0.6.rem, vertical = 0.35.rem),
                )
            }
        }
        item {
            TodayCard(tr("Needs you") + " · " + needs.size, "reply") {
                if (needs.isEmpty()) Muted(tr("Nothing waits for you."), Modifier.padding(6.dp))
                for ((r, v) in needs) row(r, v, false)()
            }
        }
        if (meetings.isNotEmpty() || promised.isNotEmpty() || documents.isNotEmpty()) item {
            TodayCard(tr("What changed"), "sparkle") {
                for (p in promised) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.openMail(p.row.account, p.row.summary.id, p.row.summary.threadId) }.padding(0.4.rem),
                    verticalAlignment = Alignment.Top,
                ) {
                    TernIcon("pin", null, size = 13.dp, tint = tk.muted)
                    Spacer(Modifier.width(6.dp))
                    Text(tr("{name} promised", "name" to (p.who?.display ?: tr("They"))) + " “${p.promise.text}”", fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                for (m in meetings) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { onMeeting(m.account, m.occ) }.padding(0.4.rem),
                    verticalAlignment = Alignment.Top,
                ) {
                    TernIcon("calendar", null, size = 13.dp, tint = tk.muted)
                    Spacer(Modifier.width(6.dp))
                    Column {
                        Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Muted((if (m.occ.allDay) dayLabel(m.occ.startUtc) else dayLabel(m.occ.startUtc) + " " + timeLabel(m.occ.startUtc)) + " · " + tr("planned or moved"))
                    }
                }
                for (d in documents) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.openMail(d.account, d.item.emailId, d.item.threadId) }.padding(0.4.rem),
                    verticalAlignment = Alignment.Top,
                ) {
                    TernIcon("paperclip", null, size = 13.dp, tint = tk.muted)
                    Spacer(Modifier.width(6.dp))
                    Column {
                        Text(d.item.name ?: "", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Muted(listOfNotNull(d.item.from?.display, shortDate(d.item.receivedAt)).joinToString(" · "), maxLines = 1)
                    }
                }
            }
        }
        item {
            TodayCard(tr("Solved without you") + " · " + solved.size, "check") {
                if (solved.isEmpty()) Muted(tr("None this time."), Modifier.padding(6.dp))
                for ((r, v) in solved) row(r, v, true)()
            }
        }
        item {
            TodayCard(tr("For your information") + " · " + fyi.size, "inbox") {
                if (fyi.isEmpty()) Muted(tr("None this time."), Modifier.padding(6.dp))
                // Grouped by reason, biggest group first; a group opens to its conversations.
                val groups = fyi.groupBy { it.second.reason }.entries.sortedByDescending { it.value.size }
                for ((reason, group) in groups) {
                    val open = openFyi == reason
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { openFyi = if (open) null else reason }
                            .padding(horizontal = 0.5.rem, vertical = 0.5.rem),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(reasonText(group.first().second), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                        Text(group.size.toString(), color = tk.muted, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(6.dp))
                        TernIcon(if (open) "chevron" else "right", null, size = 13.dp, tint = tk.muted)
                    }
                    if (open) for ((r, v) in group) row(r, v, true)()
                }
            }
        }
        item { Muted(tr("Sorted on this device from the mail it has; nothing leaves your computer."), Modifier.padding(4.dp)) }
        item { Spacer(Modifier.height(4.dp)); Ghost(tr("Back to the inbox"), "inbox") { onDone(); nav.openPlace(Place.Inboxes) } }
    }
}

private fun reasonText(v: dev.tern.core.text.Verdict): String = when (v.reason) {
    "question" -> tr("Asks you something") + (v.detail?.let { ": “$it”" } ?: "")
    "onlyYou" -> tr("Only to you")
    "youReplied" -> tr("You already replied")
    "sorted" -> tr("{name} says it's sorted", "name" to (v.detail ?: ""))
    "answeredBy" -> tr("{name} answered", "name" to (v.detail ?: ""))
    "notYou" -> tr("You were in Cc")
    "group" -> tr("Sent to a group")
    "newsletters" -> tr("Newsletters")
    "notifications" -> tr("Notifications")
    else -> ""
}

/** The inbox the row lives in (for archive / move actions). */
internal suspend fun inboxOf(r: Row): String? {
    val inbox = TernApp.instance.db.mail().mailboxByRole(r.account, "inbox")?.id
    return inbox?.takeIf { it in r.summary.mailboxIds } ?: r.summary.mailboxIds.firstOrNull()
}
