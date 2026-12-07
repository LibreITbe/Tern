package dev.tern.beta.today

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.calendar.defaultCalendar
import dev.tern.beta.contacts.ContactItem
import dev.tern.beta.contacts.ContactStore
import dev.tern.beta.files.FolderPicker
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.Participant
import dev.tern.core.calendar.Task
import dev.tern.core.jmap.TernJson
import dev.tern.core.misc.FileNode
import dev.tern.core.misc.SHARED_MAIL_DOMAINS
import dev.tern.core.model.Address
import dev.tern.core.settings.Space
import dev.tern.core.settings.SpaceFolder
import dev.tern.core.text.SpacePulse
import dev.tern.core.text.meetingNoteKey
import dev.tern.core.text.yearStartLocal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SpaceOverview(
    /** Newest message per conversation, newest first (≤ 60). */
    val conversations: List<Row>,
    val total: Int,
    val thisYear: Int,
    val last: Long?,
    val waiting: List<Row>,
    /** Meetings with them, 90 days back to 90 days ahead. */
    val meetings: List<Meeting>,
    val contacts: List<ContactItem>,
)

/** Port of `spaces.rs` (overview, suggestions) over the cache. */
internal object SpacesData {
    private fun involves(s: Space, r: Row) = (r.summary.from + r.summary.to).any { s.matches(it.email) }

    suspend fun overview(s: Space): SpaceOverview {
        val terms = s.domains + s.addresses
        if (terms.isEmpty()) return SpaceOverview(emptyList(), 0, 0, null, emptyList(), emptyList(), emptyList())
        val now = nowSecs()
        val yearStart = yearStartLocal(now)
        val seen = HashSet<String>()
        val threads = MailScan.mail(0, Long.MAX_VALUE / 2, terms, 20000)
            .filter { m -> (m.summary.from + m.summary.to).any { s.matches(it.email) } }
            .filter { seen.add(it.thread) }
        val waiting = TodayData.nudges(minDays = 1).let { n -> n.waiting + n.frequent.map { it.latest } }
            .filter { involves(s, it) }
        val meetings = TodayData.meetings(now - 90 * 86_400, now + 90 * 86_400).filter { m ->
            val e = runCatching { TernAppObjects.event(m.account, m.occ.eventId) }.getOrNull() ?: return@filter false
            e.participants.any { s.matches(it.email) } || (e.organizer?.let(s::matches) == true)
        }
        val own = Db.ownAccounts().toSet()
        val contacts = TernApp.instance.db.objects().listAll("contact").filter { it.account in own }.map { ContactStore.item(it) }
            .filter { c -> !c.contact.isGroup && c.contact.emails.any { s.matches(it.value) } }
        return SpaceOverview(
            threads.take(60).map { Row(it.account, it.summary) }, threads.size, threads.count { it.at >= yearStart },
            threads.firstOrNull()?.at, waiting, meetings, contacts,
        )
    }

    /** Domains in People mail of the last 180 days with ≥ 3 conversations, not yet a space. */
    suspend fun suggestions(): List<Pair<String, Int>> {
        val own = Db.ownAddresses()
        val ownDomains = own.map { it.substringAfterLast('@') }.toSet()
        val taken = Prefs.current.spaces.flatMap { it.domains }.toSet()
        val rows = Db.rows(
            """SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email e
               JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
               WHERE e.category = 'people' AND e.receivedAt >= ? LIMIT 5000""",
            nowSecs() - 180 * 86_400,
        )
        return rows.flatMap { r -> r.summary.from.map { it.email.lowercase() to (r.account + r.summary.threadId) } }
            .filter { (a, _) -> a !in own && !a.substringBefore('@').let { l -> l.contains("noreply") || l.contains("no-reply") || l.startsWith("notification") } }
            .groupBy { it.first.substringAfterLast('@') }
            .filter { (d, _) -> d.contains('.') && d !in SHARED_MAIL_DOMAINS && d !in ownDomains && d !in taken }
            .map { (d, l) -> d to l.map { it.second }.distinct().size }
            .filter { it.second >= 3 }.sortedByDescending { it.second }.take(6)
    }
}

/** Reads a cached event. */
internal object TernAppObjects {
    suspend fun event(account: String, id: String): dev.tern.core.calendar.Event? {
        val row = dev.tern.beta.TernApp.instance.db.objects().get(account, "event", id) ?: return null
        val json = row.data?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) } ?: return null
        return dev.tern.core.calendar.eventFromJson(json)
    }
}

private const val FLOCK = "flock"

/** Spaces: a page per client or project (phone: list → page with tabs; Flock for everyone). */
@Composable
fun SpacesScreen(nav: Nav) {
    val tk = LocalTokens.current
    val settings by Prefs.value.collectAsState()
    var open by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<Space?>(null) }
    var suggested by remember { mutableStateOf(emptyList<Pair<String, Int>>()) }
    // A meeting page or a prefilled new event opened from a space.
    var meeting by remember { mutableStateOf<MeetingRef?>(null) }
    var plan by remember { mutableStateOf<PlanRequest?>(null) }
    LaunchedEffect(settings.spaces.size) { suggested = SpacesData.suggestions() }
    LaunchedEffect(Unit) {
        SpaceNav.pending.collect { id -> if (id != null) { open = id; SpaceNav.pending.value = null } }
    }
    BackHandler(open != null || meeting != null || plan != null) {
        when {
            plan != null -> plan = null
            meeting != null -> meeting = null
            else -> open = null
        }
    }

    plan?.let { p -> PlanEventScreen(nav, p.title, p.description, p.participants) { plan = null }; return }
    meeting?.let { m ->
        val inner = remember(m) { object : Nav by nav { override fun back() { meeting = null } } }
        MeetingScreen(m, inner, onOpenSpace = { meeting = null; open = it }) { t, d, people -> plan = PlanRequest(t, d, people) }
        return
    }

    val space = settings.spaces.firstOrNull { it.id == open }
    if (open == FLOCK) {
        val inner = remember { object : Nav by nav { override fun back() { open = null } } }
        ViewScaffold(tr("Flock"), inner, subtitle = tr("Everyone you mail with")) {
            item { FlockView(nav, null, onOpenSpace = { open = it }) }
        }
    } else if (space != null) {
        val inner = remember(space.id) { object : Nav by nav { override fun back() { open = null } } }
        SpacePage(
            space, inner, onEdit = { editing = space },
            onMeeting = { meeting = it }, onPlan = { plan = it },
            onSave = { s -> Prefs.update { st -> st.copy(spaces = st.spaces.map { if (it.id == s.id) s else it }) } },
        )
    } else ViewScaffold(tr("Spaces"), nav, actions = {
        IconButton({ editing = Space(id = "s" + System.currentTimeMillis().toString(36), created = nowSecs()) }) { TernIcon("plus", tr("New space")) }
    }) {
        item {
            Pane {
                Row(Modifier.fillMaxWidth().clickable { open = FLOCK }.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(26.dp).clip(CircleShape).background(tk.accentSoft), contentAlignment = Alignment.Center) { TernIcon("sparkle", null, size = 15.dp, tint = tk.accent) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(tr("Flock"), fontWeight = FontWeight.SemiBold)
                        Muted(tr("Everyone you mail with"))
                    }
                    TernIcon("right", null, size = 16.dp, tint = tk.muted)
                }
            }
        }
        if (settings.spaces.isEmpty()) item {
            Muted(tr("A space gathers everything about the people of one client or project: conversations, meetings, notes, tasks, attachments and their folder in Files, on one timeline. You only tell Tern who belongs to it (their email domain, or single addresses)."), Modifier.padding(4.dp))
            Spacer(Modifier.height(10.dp))
            PrimaryButton(tr("New space"), "plus") { editing = Space(id = "s" + System.currentTimeMillis().toString(36), created = nowSecs()) }
        } else item {
            Pane {
                for (s in settings.spaces) Row(Modifier.fillMaxWidth().clickable { open = s.id }.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(if (s.color.isNotEmpty()) parseColor(s.color) else tk.accent))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(s.name, fontWeight = FontWeight.SemiBold)
                        Muted((s.domains + s.addresses).joinToString(", "), maxLines = 1)
                    }
                    TernIcon("right", null, size = 16.dp, tint = tk.muted)
                }
            }
        }
        if (suggested.isNotEmpty()) {
            item { SectionTitle(tr("Suggested")) }
            item {
                Pane {
                    for ((d, n) in suggested) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d, fontWeight = FontWeight.SemiBold)
                            Muted(tn("{n} conversation", "{n} conversations", n))
                        }
                        Ghost(tr("Create"), "plus") {
                            val name = d.substringBeforeLast('.').substringAfterLast('.').replace(Regex("[-_]"), " ")
                                .split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
                            editing = Space(id = "s" + System.currentTimeMillis().toString(36), name = name, domains = listOf(d), created = nowSecs())
                        }
                    }
                }
            }
        }
    }

    editing?.let { s ->
        SpaceEditor(s, isNew = settings.spaces.none { it.id == s.id }, onDismiss = { editing = null }, onDelete = {
            Prefs.update { st -> st.copy(spaces = st.spaces.filter { it.id != s.id }) }
            editing = null; open = null
        }) { saved ->
            Prefs.update { st -> st.copy(spaces = st.spaces.filter { it.id != saved.id } + saved) }
            editing = null
        }
    }
}

private enum class SpaceTab(val label: String, val icon: String) { OVERVIEW("Overview", "inbox"), FLOCK("Flock", "sparkle"), PULSE("Pulse", "chart"), DOCUMENTS("Documents", "file") }

/** When each space was last opened on this device ("id|unix"), for "Since you were last here". */
private const val SEEN = "today:spaceSeen"

private data class Person(
    val name: String?,
    val email: String,
    val account: String,
    val contact: Boolean,
    val title: String = "",
    val organization: String = "",
    val phone: String = "",
    /** Conversations they're in (of the ones loaded). */
    val count: Int = 0,
)

@Composable
private fun SpacePage(s: Space, nav: Nav, onEdit: () -> Unit, onMeeting: (MeetingRef) -> Unit, onPlan: (PlanRequest) -> Unit, onSave: (Space) -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var tab by remember(s.id) { mutableStateOf(SpaceTab.OVERVIEW) }
    var ov by remember(s.id) { mutableStateOf<SpaceOverview?>(null) }
    var pulse by remember(s.id) { mutableStateOf<SpacePulse?>(null) }
    var pulseFailed by remember(s.id) { mutableStateOf(false) }
    var docs by remember(s.id) { mutableStateOf<List<DocRow>?>(null) }
    var promises by remember(s.id) { mutableStateOf<List<FoundPromise>?>(null) }
    var agreements by remember(s.id) { mutableStateOf<List<FoundAgreement>?>(null) }
    var moneyData by remember(s.id) { mutableStateOf<Money?>(null) }
    var tasks by remember(s.id) { mutableStateOf(emptyList<DueTask>()) }
    var files by remember(s.id) { mutableStateOf<List<FileNode>?>(null) }
    var lastVisit by remember(s.id) { mutableStateOf<Long?>(null) }
    var sinceDismissed by remember(s.id) { mutableStateOf(false) }
    var writeMenu by remember { mutableStateOf(false) }
    var planning by remember { mutableStateOf(false) }
    var newTask by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val snap by CalendarData.snapshot.collectAsState()
    val taskAccount = defaultCalendar(snap)?.account
    val notesChanged by Notes.changed.collectAsState()
    var notes by remember { mutableStateOf(emptyMap<String, String>()) }

    suspend fun load() {
        ov = withContext(Dispatchers.Default) { runCatching { SpacesData.overview(s) }.onFailure { error = translateMessage(it.message ?: "") }.getOrNull() }
        val terms = s.domains + s.addresses
        val marker = "space: ${s.name}".lowercase()
        tasks = runCatching { TodayData.tasks() }.getOrDefault(emptyList()).filter { t ->
            val d = (t.task.description + " " + t.task.title).lowercase()
            !t.task.done && (d.contains(marker) || terms.any { d.contains(it) })
        }
        files = s.folder?.let { f ->
            TernApp.instance.db.objects().list(f.account, "file").mapNotNull { r -> r.data?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() } }
                .takeIf { nodes -> nodes.any { it.id == f.id } }
                ?.filter { it.parentId == f.id }?.sortedWith(compareByDescending<FileNode> { it.isFolder }.thenByDescending { it.modified })
        }
        promises = withContext(Dispatchers.Default) { runCatching { SpaceTabsData.promises(s) }.getOrDefault(emptyList()) }
        agreements = withContext(Dispatchers.Default) { runCatching { SpaceExtrasData.agreements(s) }.getOrDefault(emptyList()) }
        moneyData = withContext(Dispatchers.Default) { runCatching { MoneyData.load() }.getOrNull() }
    }
    LaunchedEffect(s) { load() }
    OnSynced { load() }
    LaunchedEffect(s.id, notesChanged) {
        notes = Db.ownAccounts().flatMap { a -> Notes.file(a).entries.filter { it.value.text.isNotEmpty() }.map { (k, n) -> "$a|$k" to n.text } }.toMap()
    }
    LaunchedEffect(s.id) {
        val seen = Db.strings(SEEN)
        val at = nowSecs()
        val prev = seen.firstOrNull { it.substringBefore('|') == s.id }?.substringAfter('|')?.toLongOrNull()
        lastVisit = prev?.takeIf { at - it >= 2 * 3600 }
        Db.putStrings(SEEN, (seen.filterNot { it.substringBefore('|') == s.id } + "${s.id}|$at").takeLast(200))
    }
    LaunchedEffect(s, tab) {
        if (tab == SpaceTab.PULSE && pulse == null) {
            pulse = withContext(Dispatchers.Default) { runCatching { SpaceTabsData.pulseOf(s) }.onFailure { pulseFailed = true }.getOrNull() }
        }
        if (tab == SpaceTab.DOCUMENTS && docs == null) docs = withContext(Dispatchers.Default) { runCatching { SpaceTabsData.documents(s) }.getOrDefault(emptyList()) }
    }

    val now = nowSecs()
    val o = ov
    // People: contacts first, then addresses seen in the conversations (≤ 12).
    // Who's who: job title, company and phone from the contact, and how many conversations
    // they're in; the ones you mail most first.
    val people = remember(o) {
        val out = LinkedHashMap<String, Person>()
        for (c in o?.contacts.orEmpty()) {
            val e = c.contact.emails.firstOrNull { s.matches(it.value) } ?: continue
            val phones = c.contact.phones
            val phone = (phones.firstOrNull { it.label.name == "MOBILE" } ?: phones.firstOrNull { it.label.name == "WORK" } ?: phones.firstOrNull())?.value.orEmpty()
            out.getOrPut(e.value.lowercase()) {
                Person(c.contact.displayName.ifBlank { null }, e.value, c.account, true, c.contact.title, c.contact.organization, phone)
            }
        }
        for (r in o?.conversations.orEmpty()) {
            for (a in (r.summary.from + r.summary.to).distinctBy { it.email.lowercase() }) {
                if (!s.matches(a.email)) continue
                val k = a.email.lowercase()
                out[k] = out[k]?.let { it.copy(count = it.count + 1) } ?: Person(a.name, a.email, r.account, false, count = 1)
            }
        }
        out.values.sortedWith(compareByDescending<Person> { it.count }.thenByDescending { it.contact }).take(12)
    }
    val coming = o?.meetings.orEmpty().filter { it.occ.endUtc > now }
    fun whenText(m: Meeting) = if (m.occ.allDay) dayLabel(m.occ.startUtc) else dayLabel(m.occ.startUtc) + " · " + timeLabel(m.occ.startUtc)

    ViewScaffold(s.name, nav, actions = { IconButton(onEdit) { TernIcon("settings", tr("Edit space")) } }) {
        item {
            Column(Modifier.padding(start = 0.2.rem, bottom = 0.6.rem)) {
                if (o != null) Muted(
                    listOfNotNull(
                        o.last?.let { tr("Last contact {when}", "when" to agoLabel(it, now)) },
                        tn("{n} conversation", "{n} conversations", o.total) + if (o.thisYear != o.total) " (" + tn("{n} this year", "{n} this year", o.thisYear) + ")" else "",
                        coming.firstOrNull()?.let { tr("next meeting {when}", "when" to whenText(it)) },
                    ).joinToString(" · "),
                )
                Row(Modifier.padding(top = 0.5.rem).hintScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        SecondaryButton(tr("Write"), "compose") { if (people.isNotEmpty()) writeMenu = true }
                        DropdownMenu(writeMenu, { writeMenu = false }) {
                            for (p in people) DropdownMenuItem(
                                { Text(if (p.name != null) "${p.name} <${p.email}>" else p.email) },
                                { writeMenu = false; nav.compose(p.account, listOf(Address(p.name, p.email))) },
                            )
                        }
                    }
                    SecondaryButton(tr("Plan a meeting"), "calendar") { planning = true }
                    Ghost(tr("All mail with them"), "search") {
                        nav.openPlace(Place.Search((s.domains.map { "from:@$it" } + s.addresses.map { "from:$it" }).firstOrNull() ?: s.name, null, s.name))
                    }
                }
                // The tabs (SpacesView `.tabs`).
                Row(Modifier.padding(top = 0.7.rem).hintScroll(rememberScrollState())) {
                    for (t in SpaceTab.entries) Chip(tr(t.label), tab == t) { tab = t }
                }
                error?.let { Text(it, color = tk.danger, fontSize = 13.sp) }
            }
        }
        when (tab) {
            SpaceTab.FLOCK -> item {
                FlockView(nav, s, onOpenSpace = {}, onAddToSpace = { email -> onSave(s.copy(addresses = (s.addresses + email.lowercase()).distinct())) })
            }
            SpaceTab.PULSE -> pulseTab(pulse, pulseFailed, o?.meetings.orEmpty())
            SpaceTab.DOCUMENTS -> documentsTab(docs, nav, s)
            SpaceTab.OVERVIEW -> {
                if (o == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
                // Since you were last here.
                val at = lastVisit
                if (at != null && !sinceDismissed) {
                    val rows = o.conversations.filter { it.summary.receivedAt > at }
                    val fromThem = rows.filter { r -> r.summary.from.any { s.matches(it.email) } }
                    val soon = coming.filter { it.occ.startUtc < now + 7 * 86_400 }
                    val answers = o.waiting.filter { it.summary.receivedAt > at }
                    if (rows.isNotEmpty() || soon.isNotEmpty()) item {
                        TodayCard(tr("Since you were last here") + " (" + awayLabel(at, now) + ")", "sparkle", link = tr("Got it"), onLink = { sinceDismissed = true }, quietLink = true) {
                            if (rows.isNotEmpty()) Text(
                                tn("{n} conversation with new mail", "{n} conversations with new mail", rows.size) +
                                    if (fromThem.isNotEmpty()) " · " + tn("{n} from them", "{n} from them", fromThem.size) else "",
                                fontSize = 13.sp,
                            )
                            if (answers.isNotEmpty()) Text(tn("{n} waits for your answer", "{n} wait for your answer", answers.size), color = tk.amber, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            if (soon.isNotEmpty()) Text(
                                tn("{n} meeting this week", "{n} meetings this week", soon.size) + ": " + soon.joinToString(", ") { "${it.occ.title} (${whenText(it)})" },
                                fontSize = 13.sp,
                            )
                            for (r in rows.take(4)) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                        }
                    }
                }
                if (o.waiting.isNotEmpty()) item {
                    TodayCard(tr("Waiting for your answer"), "reply") {
                        for (r in o.waiting) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                    }
                }
                if (coming.isNotEmpty()) item {
                    TodayCard(tr("Coming up"), "calendar") {
                        for (m in coming) Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { onMeeting(MeetingRef(m.account, m.occ)) }.padding(horizontal = 0.4.rem, vertical = 0.45.rem),
                        ) {
                            Text(whenText(m), Modifier.width(130.dp), color = tk.muted, fontSize = 13.sp)
                            Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                item { SpacePromisesCard(s, promises, taskAccount, nav) { scope.launch { load() } } }
                item { SpaceAgreementsCard(agreements, nav) }
                item { SpaceMoneyCard(s, moneyData, nav) }
                // Who's who comes before the (long) timeline on a phone.
                item {
                    TodayCard(tr("People"), "contacts") {
                        if (people.isEmpty()) Muted(tr("Nobody yet."))
                        for (p in people) Row(Modifier.fillMaxWidth().padding(vertical = 0.3.rem), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(p.name, p.email, 26)
                            Spacer(Modifier.width(0.6.rem))
                            Column(Modifier.weight(1f)) {
                                Text(p.name ?: p.email, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val role = listOf(p.title, p.organization).filter { it.isNotBlank() }.joinToString(" · ")
                                if (role.isNotEmpty()) Text(role, color = tk.accent, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (p.name != null) Muted(p.email, maxLines = 1)
                                if (p.phone.isNotBlank()) Text(
                                    p.phone, color = tk.accent, fontSize = 12.5.sp,
                                    modifier = Modifier.clickable {
                                        runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + p.phone.filter { it.isDigit() || it == '+' }))) }
                                    },
                                )
                            }
                            if (p.count > 0) Text(
                                p.count.toString(), color = tk.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(tk.surface2).padding(horizontal = 7.dp, vertical = 1.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            if (p.contact) TernIcon("user", tr("In your contacts"), size = 13.dp, tint = tk.muted)
                        }
                    }
                }
                item {
                    TodayCard(tr("Timeline"), "clock") {
                        val past = o.meetings.filter { it.occ.endUtc <= now }
                        val items = (o.conversations.map { it.summary.receivedAt to (it as Any) } + past.map { it.occ.startUtc to (it as Any) }).sortedByDescending { it.first }
                        if (items.isEmpty()) Muted(tr("No mail with them in the mail saved on this device yet."), Modifier.padding(6.dp))
                        var month = ""
                        for ((t, item) in items) {
                            val m = monthLabel(t)
                            if (m != month) { month = m; Text(m, color = tk.muted, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp)) }
                            when (item) {
                                is Row -> {
                                    MailLine(item) { nav.openMail(item.account, item.summary.id, item.summary.threadId) }
                                    val waiting = o.waiting.any { it.account == item.account && it.summary.threadId == item.summary.threadId }
                                    if (waiting) Text(tr("Waiting for your answer"), color = tk.amber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 46.dp))
                                    notes["${item.account}|${item.summary.threadId}"]?.let { NoteText(it) }
                                }
                                is Meeting -> {
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { onMeeting(MeetingRef(item.account, item.occ)) }.padding(horizontal = 0.5.rem, vertical = 0.45.rem),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(Modifier.size(30.dp).clip(CircleShape).background(tk.surface2), contentAlignment = Alignment.Center) { TernIcon("calendar", null, size = 16.dp, tint = tk.muted) }
                                        Spacer(Modifier.width(0.65.rem))
                                        Column(Modifier.weight(1f)) {
                                            Text(item.occ.title.ifBlank { tr("(no title)") }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Muted(tr("Meeting") + if (item.occ.location.isNotBlank()) " · ${item.occ.location}" else "", maxLines = 1)
                                        }
                                        Muted(shortDate(item.occ.startUtc))
                                    }
                                    notes["${item.account}|${meetingNoteKey(item.occ.eventId, item.occ.recurrenceId)}"]?.let { NoteText(it.lines().first()) }
                                }
                            }
                        }
                        if (o.total > o.conversations.size) Muted(tr("Showing the {n} newest conversations.", "n" to o.conversations.size), Modifier.padding(6.dp))
                    }
                }
                item {
                    TodayCard(tr("Tasks"), "check") {
                        for (t in tasks) Row(verticalAlignment = Alignment.Top) {
                            TickBox(false, tr("Done: {task}", "task" to t.task.title)) {
                                tasks = tasks - t
                                scope.launch { runCatching { CalendarData.saveTask(t.account, t.task.copy(done = true)) }.onFailure { load() } }
                            }
                            Text(t.task.title, Modifier.padding(top = 4.dp))
                        }
                        if (taskAccount != null) Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Field(newTask, { newTask = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text(tr("New task")) })
                            Spacer(Modifier.width(6.dp))
                            SecondaryButton(tr("Add")) {
                                val title = newTask.trim()
                                if (title.isNotEmpty()) scope.launch {
                                    runCatching { CalendarData.saveTask(taskAccount, Task(title = title, description = "Space: ${s.name}")) }
                                        .onSuccess { newTask = ""; load() }.onFailure { error = translateMessage(it.message ?: "") }
                                }
                            }
                        }
                    }
                }
                s.folder?.let { f ->
                    item {
                        TodayCard(f.name.ifBlank { tr("Files") }, "cloud", link = tr("Open in Files"), onLink = { dev.tern.beta.files.FilesNav.reveal.value = f.account to f.id; nav.module(Module.FILES) }) {
                            val list = files
                            when {
                                list == null -> Muted(tr("The folder isn't available (offline, or it was deleted)."))
                                list.isEmpty() -> Muted(tr("The folder is empty."))
                            }
                            for (n in list.orEmpty().take(10)) Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable(enabled = !n.isFolder) {
                                    scope.launch {
                                        runCatching { dev.tern.beta.files.Files.openWith(context, f.account, n) }
                                            .onFailure { nav.toast(translateMessage(it.message ?: "")) }
                                    }
                                }.padding(horizontal = 0.4.rem, vertical = 0.45.rem),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TernIcon(if (n.isFolder) "folder" else "file", null, size = 15.dp, tint = tk.muted)
                                Spacer(Modifier.width(8.dp))
                                Text(n.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                if (!n.isFolder) Muted(sizeText(n.size))
                            }
                        }
                    }
                }
            }
        }
    }

    if (planning) PlanPicker(s, people, onDismiss = { planning = false }) { chosen ->
        planning = false
        onPlan(PlanRequest(tr("Meeting with {name}", "name" to s.name), "Space: ${s.name}", chosen.map { Participant(name = it.name ?: "", email = it.email) }))
    }
}

@Composable
private fun NoteText(text: String) {
    val tk = LocalTokens.current
    Row(Modifier.padding(start = 46.dp, bottom = 4.dp), verticalAlignment = Alignment.Top) {
        TernIcon("note", null, size = 13.dp, tint = tk.accent)
        Spacer(Modifier.width(4.dp))
        Text(text, color = tk.muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** "Who do you want to invite?" (the people you mail most there are ticked). */
@Composable
private fun PlanPicker(s: Space, people: List<Person>, onDismiss: () -> Unit, onPlan: (List<Person>) -> Unit) {
    var invite by remember { mutableStateOf(people.take(3).map { it.email.lowercase() }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Who do you want to invite?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Muted(tr("People of {space}; you can still change it in the calendar.", "space" to s.name))
                Spacer(Modifier.height(6.dp))
                if (people.isEmpty()) Muted(tr("Nobody yet."))
                for (p in people) {
                    val k = p.email.lowercase()
                    Row(Modifier.fillMaxWidth().clickable { invite = if (k in invite) invite - k else invite + k }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TickBox(k in invite, p.name ?: p.email) { invite = if (it) invite + k else invite - k }
                        Avatar(p.name, p.email, 26)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(p.name ?: p.email, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (p.name != null) Muted(p.email, maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton({ onPlan(people.filter { it.email.lowercase() in invite }) }) {
                Text(if (invite.isNotEmpty()) tn("Plan with {n} person", "Plan with {n} people", invite.size) else tr("Plan without invitations"))
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
    )
}

private fun agoLabel(at: Long, now: Long): String {
    val d = maxOf(0, ((now - at) / 86_400).toInt())
    return when (d) { 0 -> tr("today"); 1 -> tr("yesterday"); else -> tn("{n} day ago", "{n} days ago", d) }
}

private fun awayLabel(at: Long, now: Long): String {
    val d = ((now - at) / 86_400).toInt()
    return when { d < 1 -> tr("earlier today"); d == 1 -> tr("yesterday"); else -> tn("{n} day ago", "{n} days ago", d) }
}

/** "November 2026". */
private fun monthLabel(unix: Long): String =
    java.time.Instant.ofEpochSecond(unix).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("LLLL yyyy", I18n.locale)).replaceFirstChar { it.titlecase(I18n.locale) }

@Composable
private fun SpaceEditor(initial: Space, isNew: Boolean, onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (Space) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var domains by remember { mutableStateOf(initial.domains.joinToString("\n")) }
    var addresses by remember { mutableStateOf(initial.addresses.joinToString("\n")) }
    var cadence by remember { mutableStateOf(initial.cadenceDays.takeIf { it > 0 }?.toString() ?: "") }
    var folder by remember { mutableStateOf(initial.folder) }
    var picking by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val tk = LocalTokens.current
    val all by TernApp.instance.db.accounts().all().collectAsState(emptyList())
    val fileAccount = remember(all) { dev.tern.beta.files.Files.fileAccounts(all).firstOrNull()?.key }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) tr("New space") else tr("Edit space")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Field(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(tr("Name")) }, placeholder = { Text(tr("A client or project, e.g. Acme")) }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                Field(domains, { domains = it }, Modifier.fillMaxWidth(), label = { Text(tr("Domains")) }, minLines = 2)
                Muted(tr("Everyone with an address at these domains belongs to the space (one per line)."))
                Spacer(Modifier.height(8.dp))
                Field(addresses, { addresses = it }, Modifier.fillMaxWidth(), label = { Text(tr("Single addresses")) }, minLines = 2)
                Muted(tr("People who belong to it but write from another domain, e.g. a personal address."))
                Spacer(Modifier.height(8.dp))
                Field(cadence, { v -> cadence = v.filter { it.isDigit() }.take(3) }, Modifier.fillMaxWidth(), label = { Text(tr("Keep in touch")) }, suffix = { Text(tn("{n} day", "{n} days", cadence.toIntOrNull() ?: 0).replace(Regex("^\\d+\\s*"), "")) }, singleLine = true)
                Muted(tr("Today reminds you when there's been no mail with them for that long."))
                if (fileAccount != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(tr("Folder in Files"), color = tk.muted, fontSize = 0.85.remSp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(folder?.name ?: tr("None"), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Ghost(tr("Choose…")) { picking = fileAccount }
                        if (folder != null) Ghost(tr("Remove")) { folder = null }
                    }
                }
                error?.let { Text(it, color = tk.danger, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
                if (!isNew) TextButton(onDelete) { Text(tr("Delete space"), color = tk.danger) }
            }
        },
        confirmButton = {
            TextButton({
                val shared = domains.lines().map { it.trim().lowercase().removePrefix("@") }.firstOrNull { it in SHARED_MAIL_DOMAINS }
                val s = initial.copy(
                    name = name, domains = domains.lines().filter { it.isNotBlank() && it.trim().lowercase().removePrefix("@") !in SHARED_MAIL_DOMAINS },
                    addresses = addresses.lines().filter { it.isNotBlank() }, cadenceDays = cadence.toIntOrNull() ?: 0, folder = folder,
                ).normalized()
                when {
                    name.isBlank() -> error = tr("Give the space a name.")
                    shared != null -> error = tr("{domain} is used by many unrelated people: add the person's address below instead.", "domain" to shared)
                    s == null -> error = tr("Add at least one domain or address: that's how Tern knows who belongs to it.")
                    else -> onSave(s)
                }
            }) { Text(if (isNew) tr("Create") else tr("Save")) }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
    )
    picking?.let { account ->
        FolderPicker(account, onPick = { id ->
            picking = null
            if (id != null) {
                TernApp.instance.scope.launch {
                    val n = TernApp.instance.db.objects().get(account, "file", id)?.data
                        ?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() }
                    folder = SpaceFolder(account, id, n?.name ?: "")
                }
            }
        }, onDismiss = { picking = null }, title = tr("Folder in Files"), action = tr("Choose this folder"))
    }
}
