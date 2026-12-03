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

    suspend fun done(since: Long) = TernApp.instance.accounts.store.setSetting(DONE, since.toString())
}

/** The Today module (entry point the app shell shows when "Today" is chosen in the bottom bar). */
@Composable
fun TodayModule(nav: Nav) {
    // Views opened from Today stay inside the module; back returns here.
    var sub by remember { mutableStateOf<String?>(null) }
    var awaySince by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        awaySince = Away.since()
        while (true) { Away.stamp(); delay(5 * 60_000L) }
    }
    BackHandler(sub != null) { sub = null }
    val inner = remember(nav) {
        object : Nav by nav {
            override fun back() { sub = null }
        }
    }
    when (val s = sub) {
        null -> TodayHome(nav, awaySince, onOpen = { sub = it }, onWelcomeDismiss = {
            val a = awaySince
            awaySince = null
            if (a != null) TernApp.instance.scope.launch { Away.done(a) }
        })
        "welcome" -> CatchUpScreen(inner, awaySince ?: (nowSecs() - 3 * 86_400)) {
            awaySince?.let { a -> TernApp.instance.scope.launch { Away.done(a) } }
            awaySince = null
        }
        else -> SmartViews.byKey(s)?.content?.invoke(inner) ?: LaunchedEffect(s) { sub = null }
    }
}

@Composable
private fun TodayHome(nav: Nav, awaySince: Long?, onOpen: (String) -> Unit, onWelcomeDismiss: () -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var meetings by remember { mutableStateOf(emptyList<Meeting>()) }
    var tasks by remember { mutableStateOf(emptyList<DueTask>()) }
    var people by remember { mutableStateOf(emptyList<Row>()) }
    var peopleTotal by remember { mutableIntStateOf(0) }
    var followUps by remember { mutableStateOf(emptyList<Row>()) }
    var flagged by remember { mutableStateOf(emptyList<Row>()) }
    var nudges by remember { mutableStateOf(Nudges(emptyList(), emptyList())) }
    var dismissed by remember { mutableStateOf(emptyList<String>()) }
    var promises by remember { mutableStateOf(emptyList<FoundPromise>()) }
    var kept by remember { mutableStateOf(emptyList<String>()) }
    var touch by remember { mutableStateOf(emptyList<TouchItem>()) }
    var touchLater by remember { mutableStateOf(emptyList<String>()) }
    var money by remember { mutableStateOf<Money?>(null) }
    var now by remember { mutableLongStateOf(nowSecs()) }
    var refreshing by remember { mutableStateOf(false) }

    suspend fun load() {
        now = nowSecs()
        val day = startOfToday()
        meetings = TodayData.meetings(day, day + 86_400)
        tasks = TodayData.dueTasks()
        TodayData.unreadPeople(8).let { people = it.first; peopleTotal = it.second }
        followUps = TodayData.followUps()
        flagged = TodayData.flagged()
        nudges = TodayData.nudges()
        dismissed = Db.strings("today:nudgesDismissed")
        kept = Db.strings(PROMISES_DONE)
        promises = TodayData.promises()
        touchLater = Db.strings("today:touchSnoozed")
        touch = TodayData.keepInTouch()
        money = runCatching { MoneyData.load() }.getOrNull()
        loaded = true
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
    }.take(6)
    val shownTouch = touch.filter { t -> Db.snoozedOk(touchLater, t.email, now) }.take(4)
    val upcoming = meetings.filter { it.occ.allDay || it.occ.endUtc > now }
    val bills = money?.bills?.filter { it.dueSoon(now) }.orEmpty().take(3)
    val nothing = loaded && upcoming.isEmpty() && tasks.isEmpty() && people.isEmpty() && followUps.isEmpty() && flagged.isEmpty() &&
        shownWaiting.isEmpty() && shownFrequent.isEmpty() && shownPromises.isEmpty() && shownTouch.isEmpty() && bills.isEmpty()
    val hour = java.time.LocalTime.now().hour
    val greeting = if (hour < 12) tr("Good morning") else if (hour < 18) tr("Good afternoon") else tr("Good evening")

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { refreshing = true; scope.launch { TernApp.instance.accounts.wakeAll(); load(); delay(600); refreshing = false } },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 18.dp, bottom = 24.dp)) {
                item {
                    Column(Modifier.padding(start = 4.dp, bottom = 16.dp)) {
                        Text(longDay(now).replaceFirstChar { it.titlecase(I18n.locale) }, color = tk.muted, fontWeight = FontWeight.SemiBold)
                        Text(greeting, fontSize = tk.titleSize * 1.15f, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp)
                        if (loaded) Muted(
                            tn("{n} meeting", "{n} meetings", upcoming.size) + " · " + tn("{n} task due", "{n} tasks due", tasks.size) + " · " +
                                tn("{n} unread from people", "{n} unread from people", peopleTotal),
                        )
                    }
                }
                if (awaySince != null) item { WelcomeBanner(awaySince, { onOpen("welcome") }, onWelcomeDismiss) }
                if (nothing) item { Calm("sparkle", tr("Nothing needs you right now. Enjoy the quiet.")) }
                if (!loaded) item { Loading() }

                if (shownPromises.isNotEmpty()) item {
                    TodayCard(tr("Promises"), "check") {
                        for (p in shownPromises) PromiseLine(p, now, onOpen = { nav.openMail(p.row.account, p.row.summary.id, p.row.summary.threadId) }) {
                            kept = kept + p.key
                            scope.launch { Db.putStrings(PROMISES_DONE, kept.takeLast(500)) }
                        }
                    }
                }
                if (shownTouch.isNotEmpty()) item {
                    TodayCard(tr("Keep in touch"), "user") {
                        for (t in shownTouch) TouchLine(t, now,
                            onWrite = {
                                val name = (t.name ?: t.email.substringBefore('@')).substringBefore(' ')
                                nav.compose(t.account, listOf(Address(t.name, t.email)), "", tr("Hi {name},<br><br>It's been a while! How are things going?", "name" to name).replace("<br>", "\n"))
                            },
                            onLater = {
                                touchLater = touchLater.filterNot { it.startsWith("${t.email}|") } + "${t.email}|${now + 7 * 86_400}"
                                scope.launch { Db.putStrings("today:touchSnoozed", touchLater) }
                            },
                        )
                    }
                }
                if (bills.isNotEmpty()) item {
                    TodayCard(tr("Bills & renewals"), "file", link = tr("All"), onLink = { onOpen("bills") }) {
                        for (b in bills) BillLine(b, now) { nav.openMail(b.row.account, b.row.summary.id, b.row.summary.threadId) }
                    }
                }
                if (upcoming.isNotEmpty()) item {
                    TodayCard(tr("Meetings"), "calendar") {
                        for (m in upcoming) MeetingLine(m, now) { nav.module(Module.CALENDAR) }
                    }
                }
                if (tasks.isNotEmpty()) item {
                    TodayCard(tr("Tasks due"), "check") {
                        for (t in tasks) Row(Modifier.fillMaxWidth().clickable { nav.module(Module.CALENDAR) }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            TernIcon("check", null, size = 16.dp, tint = tk.muted)
                            Spacer(Modifier.width(10.dp))
                            Text(t.task.title.ifBlank { tr("(no title)") }, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if ((t.dueAt ?: now) < startOfToday()) Text(tr("Overdue"), color = tk.danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (shownWaiting.isNotEmpty() || shownFrequent.isNotEmpty()) item {
                    TodayCard(tr("Waiting for your answer"), "reply") {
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
                if (people.isNotEmpty()) item {
                    TodayCard(tr("Unread from people"), "mail", link = if (peopleTotal > people.size) tr("All {n}", "n" to peopleTotal) else null, onLink = { nav.openPlace(Place.Unread) }) {
                        for (r in people) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                    }
                }
                if (followUps.isNotEmpty()) item {
                    TodayCard(tr("No reply yet"), "clock") {
                        for (r in followUps) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                    }
                }
                if (flagged.isNotEmpty()) item {
                    TodayCard(tr("Flagged"), "star", link = tr("All"), onLink = { nav.openPlace(Place.Flagged) }) {
                        for (r in flagged) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                    }
                }
                // The smart views (the desktop's sidebar tiles; on a phone they live here and in Mail's drawer).
                item { ViewTiles(onOpen) }
            }
        }
    }
}

internal const val PROMISES_DONE = "today:promisesDone"

/** "email|until" entries: hidden until then. */
internal fun Db.snoozedOk(list: List<String>, email: String, now: Long): Boolean =
    list.none { it.substringBefore('|') == email && (it.substringAfter('|').toLongOrNull() ?: 0) > now }

@Composable
private fun WelcomeBanner(since: Long, onCatchUp: () -> Unit, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(tk.radius))
            .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(tk.accent.copy(alpha = 0.18f), tk.surface.copy(alpha = 0.85f))))
            .border(1.dp, tk.accent.copy(alpha = 0.5f), RoundedCornerShape(tk.radius))
            .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon("sparkle", null, size = 20.dp, tint = tk.accent)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(tr("Welcome back!"), fontWeight = FontWeight.Bold)
            Muted(tr("Tern sorted what came in since {day}: what needs you, and what got solved without you.", "day" to longDay(since)))
            Spacer(Modifier.height(8.dp))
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
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 5.dp).height(IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(color.value?.let(::parseColor) ?: tk.accent))
        Spacer(Modifier.width(10.dp))
        Text(if (m.occ.allDay) tr("All day") else timeLabel(m.occ.startUtc), Modifier.width(76.dp), color = tk.muted, softWrap = false, maxLines = 1)
        Column(Modifier.weight(1f)) {
            Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.Bold)
            if (m.occ.location.isNotBlank()) Muted(m.occ.location, maxLines = 1)
        }
        val link = m.occ.meeting
        if (link != null) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val joinable = now >= m.occ.startUtc - 600 && now < m.occ.endUtc
            if (joinable) Ghost(tr("Join"), "video") {
                runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link.url))) }
            } else TernIcon("video", tr("Video call"), size = 15.dp, tint = tk.muted)
        }
    }
}

@Composable
private fun NudgeLine(who: Address, subject: String, age: String, hot: Boolean, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable(onClick = onOpen).padding(horizontal = 6.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(who.name, who.email, 30)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(who.display, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(age, color = if (hot) tk.accent else tk.muted, fontSize = 12.sp, fontWeight = if (hot) FontWeight.SemiBold else FontWeight.Normal)
                }
                Text(subject.ifBlank { tr("(no subject)") }, color = tk.muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconAction("close", tr("Not needed"), onClick = onDismiss)
    }
}

@Composable
private fun PromiseLine(p: FoundPromise, now: Long, onOpen: () -> Unit, onKept: () -> Unit) {
    val tk = LocalTokens.current
    val name = p.who?.display ?: ""
    val due = p.promise.due
    val day = startOfToday()
    val whenText = when {
        due == null -> ""
        due < day -> tn("{n} day overdue", "{n} days overdue", ((day - due) / 86_400 + 1).toInt())
        due < day + 86_400 -> tr("due today")
        else -> tr("due tomorrow")
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onOpen).padding(horizontal = 6.dp, vertical = 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (p.mine) tr("You promised") else tr("{name} promised", "name" to name), color = tk.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(whenText, color = if (due != null && due < day) tk.danger else tk.muted, fontSize = 12.sp)
        }
        Text("“${p.promise.text}”", maxLines = 3, overflow = TextOverflow.Ellipsis)
        Row {
            Ghost(tr("Kept"), "check", onClick = onKept)
            if (!p.mine) Ghost(tr("Nudge"), "reply", onClick = onOpen)
        }
    }
}

@Composable
private fun TouchLine(t: TouchItem, now: Long, onWrite: () -> Unit, onLater: () -> Unit) {
    val tk = LocalTokens.current
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(t.name, t.email, 30)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(t.name ?: t.email, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val last = t.last
            if (last != null) {
                Muted(tr("Last: {subject}", "subject" to last.summary.subject.ifBlank { tr("(no subject)") }) + " · " + shortDate(last.summary.receivedAt), maxLines = 1)
            } else Muted(tr("No mail with them on this device (you wanted {rhythm})", "rhythm" to tn("{n} day", "{n} days", t.days)), maxLines = 2)
        }
        Ghost(tr("Write"), onClick = onWrite)
        IconAction("clock", tr("Remind me in a week"), tint = tk.muted, onClick = onLater)
    }
}

/** Tiles to the smart views (the desktop's sidebar tiles). */
@Composable
private fun ViewTiles(onOpen: (String) -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.padding(top = 8.dp)) {
        SectionTitle(tr("More views…").trimEnd('…', '.'))
        val views = SmartViews.all
        views.chunked(3).forEach { rowViews ->
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (v in rowViews) {
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(tk.radius)).background(tk.surface.copy(alpha = 0.7f))
                            .border(1.dp, tk.border, RoundedCornerShape(tk.radius)).clickable { onOpen(v.key) }.padding(vertical = 12.dp, horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        TernIcon(v.icon, null, size = 20.dp, tint = tk.accent)
                        Spacer(Modifier.height(6.dp))
                        Text(v.title, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
                repeat(3 - rowViews.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Welcome back: what came in while away, sorted into needs you / solved / for your information. */
@Composable
internal fun CatchUpScreen(nav: Nav, since: Long, onDone: () -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<Pair<Row, dev.tern.core.text.Verdict>>?>(null) }
    var archived by remember { mutableStateOf(false) }
    LaunchedEffect(since) { items = TodayData.catchUp(since) }
    ViewScaffold(tr("Welcome back"), nav, subtitle = tr("Since {day}", "day" to longDay(since))) {
        val list = items
        if (list == null) { item { Loading(tr("Sorting what came in…")) }; return@ViewScaffold }
        if (list.isEmpty()) { item { Calm("sparkle", tr("Nothing came in while you were away. Enjoy!")) }; return@ViewScaffold }
        val needs = list.filter { it.second.bucket == dev.tern.core.text.Bucket.NEEDS }
        val solved = list.filter { it.second.bucket == dev.tern.core.text.Bucket.SOLVED }
        val fyi = list.filter { it.second.bucket == dev.tern.core.text.Bucket.FYI }
        item {
            Text(tn("{n} of {total} conversation needs you.", "{n} of {total} conversations need you.", needs.size, "total" to list.size), fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
            val rest = solved + fyi
            if (rest.isNotEmpty() && !archived) PrimaryButton(
                tn("Archive the solved and FYI one ({n})", "Archive the solved and FYI ones ({n})", rest.size), "archive", Modifier.padding(bottom = 12.dp),
            ) {
                archived = true
                scope.launch {
                    for ((r, _) in rest) MailData.act(r, "archive", inboxOf(r))
                    nav.toast(tn("{n} message archived.", "{n} messages archived.", rest.size))
                }
            }
        }
        fun section(title: String, icon: String, rows: List<Pair<Row, dev.tern.core.text.Verdict>>, empty: String) {
            item {
                TodayCard(title, icon) {
                    if (rows.isEmpty()) Muted(empty, Modifier.padding(6.dp))
                    for ((r, v) in rows) Column {
                        MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                        Text(reasonText(v), color = tk.muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 46.dp, bottom = 4.dp))
                    }
                }
            }
        }
        section(tr("Needs you"), "reply", needs, tr("Nothing waits for you."))
        if (!archived) {
            section(tr("Solved without you"), "check", solved, tr("None this time."))
            section(tr("For your information"), "mail", fyi, tr("None this time."))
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
