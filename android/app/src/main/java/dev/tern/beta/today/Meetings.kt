package dev.tern.beta.today

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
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
import dev.tern.beta.calendar.CalScreen
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.calendar.EventEditor
import dev.tern.beta.calendar.defaultCalendar
import dev.tern.beta.contacts.ContactItem
import dev.tern.beta.contacts.ContactStore
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.Event
import dev.tern.core.calendar.Occurrence
import dev.tern.core.calendar.Participant
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.Role
import dev.tern.core.calendar.Task
import dev.tern.core.jmap.AttachmentItem
import dev.tern.core.jmap.attachmentsFrom
import dev.tern.core.model.Address
import dev.tern.core.settings.Space
import dev.tern.core.text.NoteAttendee
import dev.tern.core.text.SummaryWords
import dev.tern.core.text.meetingNoteKey
import dev.tern.core.text.parseNotes
import dev.tern.core.text.summaryText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** A meeting (one occurrence) with its account. */
data class MeetingRef(val account: String, val occ: Occurrence)

/**
 * Opens the meeting companion from another module (the calendar's event details):
 * Today shows it, and Back returns to [Pending.from].
 */
object MeetingHost {
    data class Pending(val ref: MeetingRef, val from: Module?)

    val pending = MutableStateFlow<Pending?>(null)

    fun open(nav: Nav, account: String, occ: Occurrence, from: Module) {
        pending.value = Pending(MeetingRef(account, occ), from)
        nav.module(Module.TODAY)
    }
}

/** The calendar's event details: "Open the meeting page" (a one-line hook in EventDetails). */
@Composable
fun MeetingPageButton(account: String, occ: Occurrence, nav: Nav, onClose: () -> Unit) {
    SecondaryButton(tr("Open the meeting page"), "note") {
        onClose()
        MeetingHost.open(nav, account, occ, Module.CALENDAR)
    }
}

data class Attendee(
    val name: String,
    val email: String,
    /** Their answer (the organizer: none). */
    val status: ParticipationStatus?,
    val organizer: Boolean,
    val me: Boolean,
    val contact: ContactItem?,
    val spaces: List<Space>,
    val last: Long?,
    val conversations: Int,
    val waiting: List<Row>,
)

data class MeetingContext(val event: Event?, val attendees: List<Attendee>, val conversations: List<Row>)

/** Conversations with these addresses (exact): newest message per conversation, newest first. */
internal suspend fun conversationsWith(addresses: Collection<String>, limit: Int = 5000): List<CacheMail> {
    val set = addresses.map { it.lowercase() }.toSet()
    if (set.isEmpty()) return emptyList()
    val seen = HashSet<String>()
    return MailScan.mail(0, Long.MAX_VALUE / 2, set.toList(), limit)
        .filter { m -> (m.summary.from + m.summary.to).any { it.email.lowercase() in set } }
        .filter { seen.add(it.thread) }
}

/** Port of `meetings.rs` `context` (cache only, own accounts). */
internal object MeetingData {
    suspend fun context(account: String, eventId: String): MeetingContext {
        val event = TernAppObjects.event(account, eventId)
        val own = Db.ownAddresses()
        val spaces = Prefs.current.spaces
        val people = ArrayList<Triple<String, String, Pair<ParticipationStatus?, Boolean>>>()
        for (p in event?.participants.orEmpty()) {
            val organizer = event?.organizer?.equals(p.email, ignoreCase = true) == true || p.role == Role.OWNER
            people += Triple(p.name, p.email.lowercase(), (if (organizer) null else p.status) to organizer)
        }
        event?.organizer?.let { o -> if (people.none { it.second.equals(o, true) }) people.add(0, Triple("", o.lowercase(), null to true)) }
        val seen = HashSet<String>()
        val list = people.filter { it.second.contains('@') && seen.add(it.second) }
        val others = list.map { it.second }.filter { it !in own }
        val nudges = runCatching { TodayData.nudges(minDays = 1) }.getOrNull()
        val waitingAll = nudges?.let { it.waiting + it.frequent.map { f -> f.latest } }.orEmpty()
        val attendees = list.map { (name, email, st) ->
            val me = email in own
            val mail = if (me) emptyList() else conversationsWith(listOf(email))
            val contact = runCatching {
                TernApp.instance.db.objects().search("contact", email, 10).map { ContactStore.item(it) }
                    .firstOrNull { c -> !c.contact.isGroup && c.contact.emails.any { it.value.equals(email, true) } }
            }.getOrNull()
            Attendee(
                name = name.ifBlank { contact?.contact?.displayName ?: "" }, email = email, status = st.first, organizer = st.second, me = me,
                contact = contact, spaces = spaces.filter { it.matches(email) },
                last = mail.firstOrNull()?.at, conversations = mail.size,
                waiting = if (me) emptyList() else waitingAll.filter { r -> r.summary.from.any { it.email.equals(email, true) } },
            )
        }
        val together = conversationsWith(others, 2000).take(10).map { Row(it.account, it.summary) }
        return MeetingContext(event, attendees, together)
    }
}

private fun dayText(o: Occurrence): String {
    val z = ZoneId.systemDefault()
    val d = Instant.ofEpochSecond(o.startUtc).atZone(z).format(DateTimeFormatter.ofPattern("EEEE d MMMM", I18n.locale))
    return if (o.allDay) d else "$d · ${timeLabel(o.startUtc)}–${timeLabel(o.endUtc)}"
}

private fun agoText(at: Long): String {
    val d = maxOf(0, ((nowSecs() - at) / 86_400).toInt())
    return when (d) { 0 -> tr("today"); 1 -> tr("yesterday"); else -> tn("{n} day ago", "{n} days ago", d) }
}

private val STATUS = mapOf(
    ParticipationStatus.ACCEPTED to "Accepted", ParticipationStatus.TENTATIVE to "Maybe",
    ParticipationStatus.DECLINED to "Declined", ParticipationStatus.NEEDS_ACTION to "No answer yet",
)

/** Tasks already made from a meeting's notes ("noteKey|text"), so a second click adds only new ones. */
private const val MADE = "today:meetingTasks"

/**
 * The meeting companion (MeetingView.svelte, phone layout): who's coming and your mail
 * with them, the agenda, a notes pad (private, synced like conversation notes), then the
 * summary mail, your action items as tasks, and the next meeting.
 */
@Composable
internal fun MeetingScreen(ref: MeetingRef, nav: Nav, onOpenSpace: (String) -> Unit, onPlanNext: (String, String, List<Participant>) -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val occ = ref.occ
    val key = meetingNoteKey(occ.eventId, occ.recurrenceId)
    var ctx by remember(ref) { mutableStateOf<MeetingContext?>(null) }
    var attachments by remember(ref) { mutableStateOf(emptyList<Pair<String, AttachmentItem>>()) }
    var text by remember(ref) { mutableStateOf("") }
    var typed by remember(ref) { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val changed by Notes.changed.collectAsState()

    LaunchedEffect(ref) {
        ctx = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { MeetingData.context(ref.account, occ.eventId) } }
            .onFailure { error = translateMessage(it.message ?: "") }.getOrNull()
        val others = ctx?.attendees.orEmpty().filter { !it.me }
        val app = TernApp.instance
        val seen = HashSet<String>()
        attachments = others.flatMap { a ->
            runCatching {
                app.accounts.withEngine(ref.account) { e ->
                    val roles = Db.roles()[ref.account].orEmpty()
                    e.client.attachmentsFrom(a.email, listOfNotNull(roles["trash"], roles["junk"]), 6)
                }
            }.getOrDefault(emptyList()).map { ref.account to it }
        }.filter { (_, a) -> a.name != null && !a.mediaType.startsWith("text/calendar") && !a.name!!.lowercase().endsWith(".ics") }
            .filter { seen.add(it.second.blobId) }.sortedByDescending { it.second.receivedAt }.take(8)
    }
    // The note arrives with the notes (other devices too) until the user types.
    LaunchedEffect(ref, changed) {
        val n = Notes.get(ref.account, key)?.text ?: ""
        if (!typed && n != text) text = n
    }
    // Saved a moment after typing stops, and when leaving.
    LaunchedEffect(text, typed) {
        if (!typed) return@LaunchedEffect
        delay(800)
        Notes.set(ref.account, key, text, occ.title, "")
    }
    DisposableEffect(ref) {
        onDispose { if (typed) TernApp.instance.scope.launch { Notes.set(ref.account, key, text, occ.title, "") } }
    }

    val attendees = ctx?.attendees.orEmpty()
    val others = attendees.filter { !it.me }
    val parsed = remember(text, attendees) { parseNotes(text, attendees.map { NoteAttendee(it.name, it.email, it.me) }) }
    val mine = parsed.actions.filter { it.owner == null && it.ownerName == null && !it.done }
    val now = nowSecs()
    val phase = if (now < occ.startUtc) tr("Coming up") else if (now < occ.endUtc) tr("Now") else tr("Finished")

    fun sendSummary() {
        scope.launch { Notes.set(ref.account, key, text, occ.title, "") }
        val body = summaryText(parsed, SummaryWords(
            intro = tr("Thanks for the meeting. A short summary:"), notes = tr("Notes"), actions = tr("Action items"),
            you = tr("Me"), done = tr("done"), thanks = tr("Let me know if I missed anything."),
        ))
        nav.compose(ref.account, others.map { Address(it.name.ifBlank { null }, it.email) }, tr("Summary: {title}", "title" to occ.title), body)
    }

    fun makeTasks() {
        scope.launch {
            val done = Db.strings(MADE)
            val already = done.filter { it.startsWith("$key|") }.map { it.substringAfter('|') }.toSet()
            val todo = mine.filter { it.text !in already }
            if (todo.isEmpty()) { notice = tr("Your action items are already in your tasks."); return@launch }
            try {
                val added = ArrayList<String>()
                for (a in todo) {
                    CalendarData.saveTask(ref.account, Task(title = a.text, description = "Meeting: ${occ.title} (${dayText(occ)})"))
                    added += "$key|${a.text}"
                }
                Db.putStrings(MADE, (done + added).takeLast(1000))
                notice = tn("{n} task added.", "{n} tasks added.", todo.size)
            } catch (e: Exception) {
                error = translateMessage(e.message ?: "")
            }
        }
    }

    ViewScaffold(occ.title.ifBlank { tr("(no title)") }, nav) {
        item {
            Column(Modifier.padding(start = 0.2.rem, bottom = 0.9.rem)) {
                Text(phase.uppercase(I18n.locale), color = tk.accent, fontSize = 0.78.remSp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                Text(dayText(occ) + if (occ.location.isNotBlank()) " · ${occ.location}" else "", color = tk.muted)
                occ.meeting?.let { m ->
                    Row(Modifier.padding(top = 0.5.rem)) {
                        PrimaryButton(tr("Join"), "video") {
                            runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(m.url))) }
                        }
                    }
                }
                error?.let { Text(it, color = tk.danger, modifier = Modifier.padding(top = 6.dp)) }
            }
        }
        item {
            TodayCard(tr("Notes"), "note") {
                Field(
                    text, { text = it; typed = true }, Modifier.fillMaxWidth().heightIn(min = 180.dp), minLines = 8,
                    placeholder = { Text(tr("What was said and decided…\n[ ] An action item for you\n[ ] Send the quote @Eva")) },
                )
                Muted(tr("Private, like your notes on conversations. Lines starting with [ ] are action items; @name gives one to someone."), Modifier.padding(top = 6.dp))
                if (parsed.actions.isNotEmpty()) Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(tr("Action items"), fontWeight = FontWeight.SemiBold)
                    for (a in parsed.actions) Row(verticalAlignment = Alignment.Top) {
                        TernIcon(if (a.done) "check" else "pin", null, size = 13.dp, tint = if (a.done) tk.ok else tk.muted)
                        Spacer(Modifier.width(6.dp))
                        Text(a.owner?.let { it.name.ifBlank { it.email } } ?: a.ownerName ?: tr("Me"), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Spacer(Modifier.width(6.dp))
                        Text(a.text, fontSize = 13.sp, color = if (a.done) tk.muted else tk.fg)
                    }
                }
                Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val canSend = others.isNotEmpty() && (parsed.notes.isNotEmpty() || parsed.actions.isNotEmpty())
                    if (canSend) PrimaryButton(tr("Send the summary"), "sent") { sendSummary() }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SecondaryButton(if (mine.isNotEmpty()) tn("Add my {n} task", "Add my {n} tasks", mine.size) else tr("No tasks for you"), "check") {
                            if (mine.isNotEmpty()) makeTasks()
                        }
                        SecondaryButton(tr("Plan the next one"), "calendar") {
                            onPlanNext(occ.title, ctx?.event?.description ?: "", others.map { Participant(name = it.name, email = it.email) })
                        }
                    }
                }
                notice?.let { Text(it, color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
            }
        }
        item {
            TodayCard(tr("Who's coming"), "contacts") {
                val c = ctx
                if (c == null) Muted(tr("Loading…"))
                else if (c.attendees.isEmpty()) Muted(tr("Nobody else is invited."))
                for (a in attendees) AttendeeLine(a, nav, onOpenSpace)
            }
        }
        ctx?.event?.description?.takeIf { it.isNotBlank() }?.let { d ->
            item { TodayCard(tr("Agenda"), "book") { Text(d, fontSize = 13.5.sp) } }
        }
        if (ctx?.conversations?.isNotEmpty() == true) item {
            TodayCard(tr("Recent mail with them"), "mail") {
                for (r in ctx!!.conversations) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
            }
        }
        if (attachments.isNotEmpty()) item {
            TodayCard(tr("Their attachments"), "paperclip") {
                for ((acc, f) in attachments) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable { nav.openMail(acc, f.emailId, f.threadId) }.padding(horizontal = 0.4.rem, vertical = 0.45.rem),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TernIcon("file", null, size = 15.dp, tint = tk.muted)
                    Spacer(Modifier.width(8.dp))
                    Text(f.name ?: tr("(no name)"), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Muted(shortDate(f.receivedAt))
                }
            }
        }
    }
}

@Composable
private fun AttendeeLine(a: Attendee, nav: Nav, onOpenSpace: (String) -> Unit) {
    val tk = LocalTokens.current
    Row(Modifier.fillMaxWidth().padding(vertical = 0.35.rem), verticalAlignment = Alignment.Top) {
        Avatar(a.name.ifBlank { null }, a.email, 32)
        Spacer(Modifier.width(0.6.rem))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(a.name.ifBlank { a.email } + if (a.me) " (${tr("you")})" else "", fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                val tag = if (a.organizer) tr("Organizer") else a.status?.let { tr(STATUS[it] ?: it.wire) }
                if (tag != null) {
                    Spacer(Modifier.width(6.dp))
                    val c = when (a.status) { ParticipationStatus.ACCEPTED -> tk.ok; ParticipationStatus.DECLINED -> tk.danger; else -> tk.muted }
                    Text(tag, color = if (a.organizer) tk.muted else c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(tk.surface2).padding(horizontal = 6.dp, vertical = 1.dp))
                }
            }
            if (!a.me) {
                Muted(
                    (if (a.last != null) tr("Last contact {when}", "when" to agoText(a.last)) else tr("No mail with them yet")) +
                        if (a.conversations > 0) " · " + tn("{n} conversation", "{n} conversations", a.conversations) else "",
                )
                if (a.waiting.isNotEmpty() || a.spaces.isNotEmpty()) Row(Modifier.padding(top = 4.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (w in a.waiting.take(2)) Text(
                        tr("Waiting for your answer") + ": " + w.summary.subject.ifBlank { tr("(no subject)") },
                        color = tk.amber, fontSize = 11.5.sp, maxLines = 1,
                        modifier = Modifier.widthIn(max = 220.dp).clip(RoundedCornerShape(999.dp)).background(lerp(tk.surface, tk.amber, 0.12f))
                            .clickable { nav.openMail(w.account, w.summary.id, w.summary.threadId) }.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                    for (s in a.spaces) Row(
                        Modifier.clip(RoundedCornerShape(999.dp)).background(tk.surface2).clickable { onOpenSpace(s.id) }.padding(horizontal = 8.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TernIcon("compass", null, size = 12.dp, tint = tk.muted)
                        Spacer(Modifier.width(3.dp))
                        Text(s.name, fontSize = 11.5.sp, color = tk.fg)
                    }
                }
            }
        }
    }
}

/**
 * A new event prefilled (Plan the next one, Plan a meeting): the calendar's own editor,
 * shown inside Today. The editor's default start is the next full hour.
 */
@Composable
internal fun PlanEventScreen(nav: Nav, title: String, description: String, participants: List<Participant>, onDone: () -> Unit) {
    val snap by CalendarData.snapshot.collectAsState()
    if (!snap.loaded) { Loading(); return }
    val target = defaultCalendar(snap)
    if (target == null) {
        LaunchedEffect(Unit) { nav.toast(tr("No calendar to add events to.")); onDone() }
        return
    }
    val sc = remember(target) {
        val s = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS).plusHours(1)
        CalScreen.Edit(
            target.account,
            Event(
                calendarIds = listOf(target.cal.id), title = title, description = description,
                start = s.format(DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")), timeZone = ZoneId.systemDefault().id,
                durationSecs = 3600, busy = true, participants = participants,
            ),
            null, null, target.cal.id,
        )
    }
    EventEditor(sc, snap, nav, onDone = onDone)
}

/**
 * "Design sync starts in 4 minutes" (MeetingSoon.svelte): from 10 minutes before a meeting
 * with other people until 5 minutes after it began; checked every 30 s, from the cache.
 * Dismissed per meeting for this run.
 */
@Composable
internal fun MeetingSoonCard(onOpen: (MeetingRef) -> Unit) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    var soon by remember { mutableStateOf<MeetingRef?>(null) }
    var now by remember { mutableLongStateOf(nowSecs()) }
    val dismissed = SoonDismissed.ids
    fun id(m: MeetingRef) = "${m.account}|${m.occ.eventId}|${m.occ.recurrenceId ?: ""}|${m.occ.startUtc}"
    LaunchedEffect(dismissed.size) {
        while (true) {
            now = nowSecs()
            soon = runCatching {
                TodayData.meetings(now - 300, now + 600).firstOrNull { m ->
                    !m.occ.allDay && m.occ.startUtc <= now + 600 && m.occ.startUtc >= now - 300 &&
                        id(MeetingRef(m.account, m.occ)) !in dismissed &&
                        (TernAppObjects.event(m.account, m.occ.eventId)?.participants?.size ?: 0) >= 2
                }?.let { MeetingRef(it.account, it.occ) }
            }.getOrNull()
            delay(30_000)
        }
    }
    val m = soon ?: return
    val minutes = Math.round((m.occ.startUtc - now) / 60.0).toInt()
    val shape = RoundedCornerShape(tk.radius)
    Column(
        Modifier.fillMaxWidth().padding(bottom = 1.rem).clip(shape).background(tk.surface)
            .border(1.dp, lerp(tk.border, tk.accent, 0.4f), shape).padding(horizontal = 0.9.rem, vertical = 0.8.rem),
    ) {
        Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.Bold)
        Text(
            when { minutes > 0 -> tn("starts in {n} minute", "starts in {n} minutes", minutes); minutes == 0 -> tr("starts now"); else -> tr("has started") },
            color = tk.muted, fontSize = 12.3.sp,
        )
        Row(Modifier.padding(top = 0.5.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
            SecondaryButton(tr("Open the meeting page"), "note") { dismissed += id(m); onOpen(m) }
            m.occ.meeting?.let { link ->
                PrimaryButton(tr("Join"), "video") {
                    runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link.url))) }
                }
            }
            Spacer(Modifier.weight(1f))
            IconAction("close", tr("Dismiss")) { dismissed += id(m); soon = null }
        }
    }
}

/** Meetings whose "starting soon" card was dismissed (this run only, like sessionStorage). */
private object SoonDismissed {
    val ids = mutableStateListOf<String>()
}
