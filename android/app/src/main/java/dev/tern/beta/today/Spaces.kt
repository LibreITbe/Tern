package dev.tern.beta.today

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.misc.SHARED_MAIL_DOMAINS
import dev.tern.core.settings.Space

data class SpaceOverview(val conversations: List<Row>, val total: Int, val waiting: List<Row>, val meetings: List<Meeting>)

/** Port of `spaces.rs` (overview, suggestions) over the cache. */
internal object SpacesData {
    private fun terms(s: Space) = s.addresses + s.domains.map { "@$it" }

    private fun involves(s: Space, r: Row) = (r.summary.from + r.summary.to).any { s.matches(it.email) }

    suspend fun overview(s: Space): SpaceOverview {
        val t = terms(s)
        if (t.isEmpty()) return SpaceOverview(emptyList(), 0, emptyList(), emptyList())
        val cond = t.joinToString(" OR ") { "instr(e.sender, ?) > 0 OR instr(e.recipients, ?) > 0" }
        val args = t.flatMap { listOf(it.lowercase(), it.lowercase()) }.toTypedArray()
        val rows = Db.rows(
            """SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt FROM email e
               JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
               WHERE ($cond) AND NOT EXISTS (
                 SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
                 WHERE m.account = e.account AND m.emailId = e.id AND b.role IN ('drafts', 'trash', 'junk'))
               GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT 400""",
            *args,
        ).filter { involves(s, it) }
        val waiting = TodayData.nudges().let { n -> n.waiting + n.frequent.map { it.latest } }
            .filter { involves(s, it) && nowSecs() - it.summary.receivedAt >= 86_400 }
        val now = nowSecs()
        val meetings = TodayData.meetings(now - 3600, now + 90 * 86_400).filter { m ->
            val e = runCatching {
                TernAppObjects.event(m.account, m.occ.eventId)
            }.getOrNull() ?: return@filter false
            e.participants.any { s.matches(it.email) } || (e.organizer?.let(s::matches) == true)
        }.take(5)
        return SpaceOverview(rows.take(60), rows.size, waiting, meetings)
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

/** Spaces: a page per client or project (phone version: list → overview, editor dialog). */
@Composable
fun SpacesScreen(nav: Nav) {
    val tk = LocalTokens.current
    val settings by Prefs.value.collectAsState()
    var open by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<Space?>(null) }
    var suggested by remember { mutableStateOf(emptyList<Pair<String, Int>>()) }
    LaunchedEffect(settings.spaces.size) { suggested = SpacesData.suggestions() }
    BackHandler(open != null) { open = null }

    val space = settings.spaces.firstOrNull { it.id == open }
    if (space != null) {
        val inner = remember(space.id) { object : Nav by nav { override fun back() { open = null } } }
        SpacePage(space, inner) { editing = space }
    } else ViewScaffold(tr("Spaces"), nav, actions = {
        IconButton({ editing = Space(id = "s" + System.currentTimeMillis().toString(36), created = nowSecs()) }) { TernIcon("plus", tr("New space")) }
    }) {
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
                            val name = d.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { it.uppercase() }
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

@Composable
private fun SpacePage(s: Space, nav: Nav, onEdit: () -> Unit) {
    val tk = LocalTokens.current
    var ov by remember(s) { mutableStateOf<SpaceOverview?>(null) }
    LaunchedEffect(s) { ov = SpacesData.overview(s) }
    ViewScaffold(s.name, nav, actions = { IconButton(onEdit) { TernIcon("settings", tr("Edit space")) } }) {
        val o = ov
        if (o == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
        item {
            Row(Modifier.padding(bottom = 8.dp)) {
                Ghost(tr("All mail with them"), "search") {
                    nav.openPlace(Place.Search((s.domains.map { "from:@$it" } + s.addresses.map { "from:$it" }).firstOrNull() ?: s.name, null))
                }
            }
        }
        if (o.meetings.isNotEmpty()) item {
            TodayCard(tr("Coming up"), "calendar") {
                for (m in o.meetings) Row(Modifier.padding(vertical = 4.dp)) {
                    Text(if (m.occ.allDay) dayLabel(m.occ.startUtc) else dayLabel(m.occ.startUtc) + " " + timeLabel(m.occ.startUtc), Modifier.width(120.dp), color = tk.muted, fontSize = 13.sp)
                    Text(m.occ.title.ifBlank { tr("(no title)") }, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (o.waiting.isNotEmpty()) item {
            TodayCard(tr("Waiting for your answer"), "reply") {
                for (r in o.waiting) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
            }
        }
        item {
            TodayCard(tr("Recent conversations"), "mail") {
                if (o.conversations.isEmpty()) Muted(tr("No mail with them in the mail saved on this device yet."), Modifier.padding(6.dp))
                for (r in o.conversations) MailLine(r) { nav.openMail(r.account, r.summary.id, r.summary.threadId) }
                if (o.total > o.conversations.size) Muted(tr("Showing the {n} newest conversations.", "n" to o.conversations.size), Modifier.padding(6.dp))
            }
        }
    }
}

@Composable
private fun SpaceEditor(initial: Space, isNew: Boolean, onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (Space) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var domains by remember { mutableStateOf(initial.domains.joinToString("\n")) }
    var addresses by remember { mutableStateOf(initial.addresses.joinToString("\n")) }
    var cadence by remember { mutableStateOf(initial.cadenceDays.takeIf { it > 0 }?.toString() ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    val tk = LocalTokens.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) tr("New space") else tr("Edit space")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(tr("Name")) }, placeholder = { Text(tr("A client or project, e.g. Acme")) }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(domains, { domains = it }, Modifier.fillMaxWidth(), label = { Text(tr("Domains")) }, minLines = 2)
                Muted(tr("Everyone with an address at these domains belongs to the space (one per line)."))
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(addresses, { addresses = it }, Modifier.fillMaxWidth(), label = { Text(tr("Single addresses")) }, minLines = 2)
                Muted(tr("People who belong to it but write from another domain, e.g. a personal address."))
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(cadence, { v -> cadence = v.filter { it.isDigit() }.take(3) }, Modifier.fillMaxWidth(), label = { Text(tr("Keep in touch")) }, suffix = { Text(tn("{n} day", "{n} days", cadence.toIntOrNull() ?: 0).replace(Regex("^\\d+\\s*"), "")) }, singleLine = true)
                Muted(tr("Today reminds you when there's been no mail with them for that long."))
                error?.let { Text(it, color = tk.danger, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
                if (!isNew) TextButton(onDelete) { Text(tr("Delete space"), color = tk.danger) }
            }
        },
        confirmButton = {
            TextButton({
                val shared = domains.lines().map { it.trim().lowercase().removePrefix("@") }.firstOrNull { it in SHARED_MAIL_DOMAINS }
                val s = initial.copy(
                    name = name, domains = domains.lines().filter { it.isNotBlank() && it.trim().lowercase().removePrefix("@") !in SHARED_MAIL_DOMAINS },
                    addresses = addresses.lines().filter { it.isNotBlank() }, cadenceDays = cadence.toIntOrNull() ?: 0,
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
}
