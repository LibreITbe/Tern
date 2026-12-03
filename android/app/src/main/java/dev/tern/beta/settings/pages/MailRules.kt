package dev.tern.beta.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.store.MailboxRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.ui.*
import dev.tern.core.filters.*
import dev.tern.core.jmap.*
import dev.tern.core.model.Address
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/*
 * Out of office and mail filters of one account, stored on the server (port of the
 * desktop's MailRules.svelte; `section` picks which half is shown). Saving goes
 * through `saveFiltersWith` with the account's own addresses and the screener's
 * known people from the cache, keeping the server's masked-address list (those
 * change only through their own buttons).
 */

internal enum class RulesSection { VACATION, RULES }

/** What a loaded account offers. */
internal class Loaded(val state: FilterState, val stalwart: Boolean, val lists: Pair<List<ListedSender>, List<ListedSender>>?)

/** The account's sending addresses (cached identities, else the login). */
internal suspend fun ownAddresses(key: String, e: SyncEngine): List<String> {
    val ids = runCatching { e.identities() }.getOrDefault(emptyList()).map { it.email.trim().lowercase() }.filter { it.contains('@') }
    val login = TernApp.instance.db.accounts().get(key)?.username?.trim()?.lowercase()
    return (ids + listOfNotNull(login?.takeIf { it.contains('@') })).distinct()
}

/** People the screener lets in: people written to (most used first), then contacts. ≤ 5000. */
internal suspend fun knownPeople(key: String): List<String> {
    val db = TernApp.instance.db
    val written = db.mail().recipients().filter { it.account == key }.map { it.email.lowercase() }
    val contacts = db.objects().list(key, "contact").filter { !it.deleted }.flatMap { row ->
        runCatching { TernJson.decodeFromString<List<Address>>(row.search.substringAfter("\u0001", "[]")) }.getOrDefault(emptyList())
    }.map { it.email.lowercase() }
    return (written + contacts).filter { it.contains('@') }.distinct().take(5000)
}

internal suspend fun loadRules(key: String): Loaded = online(key) { e ->
    val c = e.client
    var state = c.loadFilters()
    val stalwart = c.session?.has(Cap.STALWART) == true
    // Old screener "block" entries move to Stalwart's own list once (refused ones stay).
    if (stalwart && state.filtersSupported && state.filters.screener.blocked.isNotEmpty()) {
        runCatching {
            val blocked = state.filters.screener.blocked
            val refused = c.addSenders(SenderList.BLOCKED, blocked).map { it.substringBefore(": ") }.toSet()
            val keep = blocked.filter { it in refused }
            val saved = c.saveFiltersWith(
                state.filters.copy(screener = state.filters.screener.copy(blocked = keep)), ownAddresses(key, e), knownPeople(key),
            )
            state = state.copy(filters = saved)
        }
    }
    val lists = if (stalwart) runCatching { c.senderList(SenderList.BLOCKED) to c.senderList(SenderList.SAFE) }.getOrNull() else null
    Loaded(state, stalwart, lists)
}

/** Saves the editor's filters (the server's masked list is kept as it is). */
internal suspend fun saveRules(key: String, filters: Filters): Filters = online(key) { e ->
    val c = e.client
    val masked = runCatching { c.loadFilters().filters.masked }.getOrDefault(filters.masked)
    c.saveFiltersWith(filters.copy(masked = masked), ownAddresses(key, e), knownPeople(key))
}.also { TernApp.instance.accounts.wake(key) }

/** An address, or a domain (`example.com` / `@example.com`). */
internal fun validSender(s: String): Boolean = senderEntry(s.trim().removePrefix("@")) != null

private val FIELDS = listOf(Field.FROM to "From", Field.TO to "To or Cc", Field.SUBJECT to "Subject", Field.BODY to "Message text")
private val OPS = listOf(Op.CONTAINS to "contains", Op.NOT_CONTAINS to "doesn't contain", Op.IS to "is", Op.IS_NOT to "isn't")
private val ACTIONS = listOf("move" to "Move to folder", "markRead" to "Mark as read", "flag" to "Flag", "forward" to "Forward to",
    "delete" to "Move to Trash", "stop" to "Don't apply later rules")

private fun actionType(a: Action): String = when (a) {
    is Action.Move -> "move"
    Action.MarkRead -> "markRead"
    Action.Flag -> "flag"
    is Action.Forward -> "forward"
    Action.Delete -> "delete"
    Action.Stop -> "stop"
}

private fun makeAction(type: String): Action = when (type) {
    "move" -> Action.Move("", "")
    "markRead" -> Action.MarkRead
    "flag" -> Action.Flag
    "forward" -> Action.Forward("", true)
    "delete" -> Action.Delete
    else -> Action.Stop
}

private fun newRule() = Rule(conditions = listOf(Condition(Field.FROM, Op.CONTAINS, "")), actions = listOf(Action.Move("", "")))

/** Folders in tree order with their depth. */
internal fun flattenFolders(boxes: List<MailboxRow>): List<Pair<MailboxRow, Int>> {
    val byParent = boxes.groupBy { it.parentId }
    val out = mutableListOf<Pair<MailboxRow, Int>>()
    fun walk(parent: String?, depth: Int) {
        byParent[parent].orEmpty().sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() })).forEach {
            out += it to depth
            walk(it.id, depth + 1)
        }
    }
    walk(null, 0)
    // Orphans (parent not cached) at the end.
    boxes.filter { b -> out.none { it.first.id == b.id } }.forEach { out += it to 0 }
    return out
}

@Composable
internal fun MailRules(section: RulesSection) {
    val accounts = ownAccounts()
    var key by rememberAccount(accounts)
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<Loaded?>(null) }
    var draft by remember { mutableStateOf<Filters?>(null) }
    var loading by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(key, reload) {
        val k = key ?: return@LaunchedEffect
        loading = true; error = null; saved = false
        try {
            val l = loadRules(k)
            loaded = l
            draft = l.state.filters
        } catch (e: Exception) {
            loaded = null; draft = null
            error = errorText(e)
        } finally {
            loading = false
        }
    }

    PageColumn {
        AccountPicker(accounts, key) { key = it; loaded = null; draft = null }
        val l = loaded
        val d = draft
        when {
            key == null -> Hint(tr("Loading…"))
            loading && d == null -> Hint(tr("Loading…"))
            l == null || d == null -> {
                ErrorLine(error)
                Btn(tr("Try again"), { reload++ }, kind = Kind.SECONDARY)
            }
            section == RulesSection.VACATION -> VacationEditor(l, d) { draft = it }
            else -> RulesEditor(key!!, l, d, { draft = it }, onListsChanged = { loaded = Loaded(l.state, l.stalwart, it) })
        }
        if (l != null && d != null) {
            ErrorLine(error)
            val dirty = d != l.state.filters
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Btn(if (saving) tr("Saving…") else tr("Save"), {
                    val problem = validate(d)
                    if (problem != null) { error = translateMessage(problem); return@Btn }
                    val k = key ?: return@Btn
                    saving = true; error = null; saved = false
                    scope.launch {
                        try {
                            val f = saveRules(k, d)
                            loaded = Loaded(l.state.copy(filters = f), l.stalwart, l.lists)
                            draft = f
                            saved = true
                        } catch (e: Exception) {
                            error = errorText(e)
                        } finally {
                            saving = false
                        }
                    }
                }, enabled = !saving && dirty)
                if (dirty) Btn(tr("Undo changes"), { draft = l.state.filters }, kind = Kind.SECONDARY)
            }
            if (saved && !dirty) OkLine(tr("Saved on the server."))
        }
        if (section == RulesSection.RULES && key != null && l != null) {
            Separator()
            MaskedSection(key!!, l.stalwart)
        }
    }
}

// --- out of office -------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VacationEditor(l: Loaded, d: Filters, set: (Filters) -> Unit) {
    if (!l.state.vacationSupported && !l.state.filtersSupported) {
        Hint(tr("This mail server doesn't offer an out-of-office reply."))
        return
    }
    val v = d.vacation
    fun upd(f: (Vacation) -> Vacation) = set(d.copy(vacation = f(v)))
    Hint(tr("Automatically answer mail while you're away. Each sender gets the reply at most once every few days; mailing lists and automated mail are never answered."))
    SwitchLine(tr("Send an out-of-office reply"), v.enabled) { on -> upd { it.copy(enabled = on) } }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DateField(tr("From (optional)"), v.fromDate, v.enabled, Modifier.weight(1f)) { s -> upd { it.copy(fromDate = s) } }
        DateField(tr("Until (optional)"), v.toDate, v.enabled, Modifier.weight(1f)) { s -> upd { it.copy(toDate = s) } }
    }
    Spacer(Modifier.height(10.dp))
    Field(v.subject, { s -> upd { it.copy(subject = s) } }, label = tr("Subject"), placeholder = tr("Out of office"), enabled = v.enabled)
    Spacer(Modifier.height(10.dp))
    Field(v.text, { s -> upd { it.copy(text = s) } }, label = tr("Message"), placeholder = tr("I'm away until … and will answer when I'm back."),
        singleLine = false, minLines = 6, enabled = v.enabled)
}

/** A YYYY-MM-DD day (UTC, as stored) picked with the system date picker; clearable. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateField(label: String, value: String?, enabled: Boolean, modifier: Modifier, onPick: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val tk = LocalTokens.current
    val shown = value?.let {
        runCatching {
            java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(I18n.locale).format(LocalDate.parse(it))
        }.getOrDefault(it)
    }
    Column(modifier) {
        Text(label, color = tk.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 4.dp))
        Row(
            Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                .background(tk.surface).border(1.dp, tk.border, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                .alpha(if (enabled) 1f else 0.55f).clickable(enabled = enabled) { open = true }
                .padding(start = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(shown ?: "—", color = if (shown != null) tk.fg else tk.faint, maxLines = 1, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            if (value != null && enabled) IconBtn("close", tr("Remove"), { onPick(null) }, size = 14)
            else Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { TernIcon("calendar", null, size = 16.dp, tint = tk.faint) }
        }
    }
    if (open) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = value?.let { runCatching { LocalDate.parse(it).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull() },
        )
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton({
                    state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString()) }
                    open = false
                }) { Text(tr("OK")) }
            },
            dismissButton = { TextButton({ open = false }) { Text(tr("Cancel")) } },
        ) { DatePicker(state) }
    }
}

// --- rules -----------------------------------------------------------------------------

@Composable
private fun RulesEditor(
    key: String,
    l: Loaded,
    d: Filters,
    set: (Filters) -> Unit,
    onListsChanged: (Pair<List<ListedSender>, List<ListedSender>>) -> Unit,
) {
    if (!l.state.filtersSupported) {
        Hint(tr("This mail server doesn't offer filters."))
        return
    }
    val boxes by TernApp.instance.db.mail().mailboxes(key).collectAsState(emptyList())
    val folders = remember(boxes) { flattenFolders(boxes) }
    Hint(tr("Rules run on the server as mail arrives, in this order, even when Tern is closed."))
    l.state.otherActive?.let {
        WarningBox(tr("Filters set up elsewhere (“{name}”) are active. Saving here switches them off (they're kept on the server).", "name" to it))
    }
    if (l.stalwart) SenderLists(key, l.lists, onListsChanged)
    ScreenerBlock(d, l.stalwart, set)

    H3(tr("Rules"))
    if (d.rules.isEmpty()) Empty(tr("No rules yet."))
    d.rules.forEachIndexed { i, rule ->
        fun upd(f: (Rule) -> Rule) = set(d.copy(rules = d.rules.toMutableList().also { it[i] = f(rule) }))
        RuleCard(i, d.rules.size, rule, folders, ::upd,
            onMove = { step ->
                val j = i + step
                if (j in d.rules.indices) set(d.copy(rules = d.rules.toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t }))
            },
            onDelete = { set(d.copy(rules = d.rules.filterIndexed { k, _ -> k != i })) })
    }
    var showExtra by remember { mutableStateOf(d.extra.isNotBlank()) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Btn(tr("Add rule"), { set(d.copy(rules = d.rules + newRule())) }, kind = Kind.SECONDARY, icon = "plus")
        Btn(if (showExtra) tr("Hide Sieve") else tr("Advanced: Sieve"), { showExtra = !showExtra }, kind = Kind.GHOST, small = true)
    }
    if (showExtra) {
        Spacer(Modifier.height(10.dp))
        Field(d.extra, { set(d.copy(extra = it)) }, label = tr("Extra Sieve, run after the rules (checked by the server when you save)"),
            placeholder = "require \"fileinto\";\nif size :over 20M { fileinto \"Large\"; }", singleLine = false, minLines = 6, mono = true)
    }
}

@Composable
private fun RuleCard(
    i: Int,
    count: Int,
    rule: Rule,
    folders: List<Pair<MailboxRow, Int>>,
    upd: ((Rule) -> Rule) -> Unit,
    onMove: (Int) -> Unit,
    onDelete: () -> Unit,
) {
    val tk = LocalTokens.current
    Card(dim = !rule.enabled) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TernSwitch(rule.enabled, { on -> upd { it.copy(enabled = on) } }, Modifier.padding(end = 0.5.rem))
            Field(rule.name, { s -> upd { it.copy(name = s) } }, Modifier.weight(1f), placeholder = tr("Rule {n}", "n" to (i + 1)))
            IconBtn("chevron", tr("Move up"), { onMove(-1) }, enabled = i > 0, size = 14, rotate = 180f)
            IconBtn("chevron", tr("Move down"), { onMove(1) }, enabled = i < count - 1, size = 14)
            IconBtn("trash", tr("Delete rule"), onDelete)
        }
        Row(Modifier.padding(top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("If"), color = tk.fg)
            Select(listOf(false to tr("all"), true to tr("any")), rule.any, { v -> upd { it.copy(any = v) } }, Modifier.width(96.dp), description = tr("Match"))
            Text(tr("of these match:"), color = tk.fg)
        }
        rule.conditions.forEachIndexed { j, c ->
            fun updC(f: (Condition) -> Condition) = upd { r -> r.copy(conditions = r.conditions.toMutableList().also { it[j] = f(c) }) }
            Column(Modifier.padding(bottom = 8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Select(FIELDS.map { it.first to tr(it.second) }, c.field, { v -> updC { it.copy(field = v) } }, Modifier.weight(1f), description = tr("Field"))
                    Select(OPS.map { it.first to tr(it.second) }, c.op, { v -> updC { it.copy(op = v) } }, Modifier.weight(1f), description = tr("Comparison"))
                    IconBtn("close", tr("Remove condition"), { upd { r -> r.copy(conditions = r.conditions.filterIndexed { k, _ -> k != j }) } },
                        enabled = rule.conditions.size > 1, size = 14)
                }
                Spacer(Modifier.height(6.dp))
                Field(c.value, { s -> updC { it.copy(value = s) } }, placeholder = if (c.field == Field.FROM) tr("name or address") else tr("text"))
            }
        }
        Btn(tr("Condition"), { upd { r -> r.copy(conditions = r.conditions + Condition(Field.SUBJECT, Op.CONTAINS, "")) } },
            kind = Kind.GHOST, small = true, icon = "plus")
        Text(tr("Then:"), color = tk.fg, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
        rule.actions.forEachIndexed { j, a ->
            fun setA(n: Action) = upd { r -> r.copy(actions = r.actions.toMutableList().also { it[j] = n }) }
            Column(Modifier.padding(bottom = 8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Select(ACTIONS.map { it.first to tr(it.second) }, actionType(a), { setA(makeAction(it)) }, Modifier.weight(1f), description = tr("Action"))
                    IconBtn("close", tr("Remove action"), { upd { r -> r.copy(actions = r.actions.filterIndexed { k, _ -> k != j }) } },
                        enabled = rule.actions.size > 1, size = 14)
                }
                when (a) {
                    is Action.Move -> {
                        Spacer(Modifier.height(6.dp))
                        val missing = a.mailboxId.isNotEmpty() && folders.none { it.first.id == a.mailboxId }
                        val opts = buildList {
                            if (missing) add(a.mailboxId to tr("{folder} (missing)", "folder" to a.mailboxName))
                            folders.forEach { (m, depth) -> add(m.id to " ".repeat(depth) + folderName(m)) }
                        }
                        Select(opts, a.mailboxId, { id -> setA(Action.Move(id, folders.firstOrNull { it.first.id == id }?.first?.name ?: a.mailboxName)) },
                            Modifier.fillMaxWidth(), placeholder = tr("Choose a folder…"), description = tr("Folder"))
                    }
                    is Action.Forward -> {
                        Spacer(Modifier.height(6.dp))
                        Field(a.address, { s -> setA(a.copy(address = s)) }, placeholder = "name@example.com", keyboard = androidx.compose.ui.text.input.KeyboardType.Email)
                        CheckLine(tr("Keep a copy"), a.keep) { setA(a.copy(keep = it)) }
                    }
                    else -> {}
                }
            }
        }
        Btn(tr("Action"), { upd { r -> r.copy(actions = r.actions + Action.MarkRead) } }, kind = Kind.GHOST, small = true, icon = "plus")
    }
}

// --- screener ---------------------------------------------------------------------------

@Composable
private fun ScreenerBlock(d: Filters, stalwart: Boolean, set: (Filters) -> Unit) {
    val s = d.screener
    fun upd(f: (Screener) -> Screener) = set(d.copy(screener = f(s)))
    var entry by remember { mutableStateOf("") }
    fun add(allow: Boolean) {
        if (!validSender(entry)) return
        val v = entry.trim().lowercase().removePrefix("@")
        upd { sc ->
            val allowed = sc.allowed.filter { !it.equals(v, true) }
            val blocked = sc.blocked.filter { !it.equals(v, true) }
            if (allow) sc.copy(allowed = allowed + v, blocked = blocked) else sc.copy(allowed = allowed, blocked = blocked + v)
        }
        entry = ""
    }
    H3(tr("Screener"))
    SwitchLine(tr("Screen first-time senders"), s.enabled) { on -> upd { it.copy(enabled = on) } }
    Hint(tr("Mail from people you haven't written to and who aren't in your contacts waits in a Screener folder until you let them in or block them. Your rules below run first; spam still goes to Junk."))
    H4(tr("Let in"))
    if (s.allowed.isEmpty()) Empty(tr("Nobody yet."))
    s.allowed.forEach { a -> EntryLine(a, tr("Remove {sender}", "sender" to a)) { upd { it.copy(allowed = it.allowed - a) } } }
    if (!stalwart || s.blocked.isNotEmpty()) {
        H4(tr("Blocked (mail goes to Trash)"))
        if (s.blocked.isEmpty()) Empty(tr("Nobody yet."))
        s.blocked.forEach { a -> EntryLine(a, tr("Remove {sender}", "sender" to a)) { upd { it.copy(blocked = it.blocked - a) } } }
    }
    Spacer(Modifier.height(8.dp))
    Field(entry, { entry = it }, placeholder = tr("Address or domain, e.g. example.com"), keyboard = androidx.compose.ui.text.input.KeyboardType.Email)
    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn(tr("Let in"), { add(true) }, kind = Kind.SECONDARY, small = true, enabled = validSender(entry))
        if (!stalwart) Btn(tr("Block"), { add(false) }, kind = Kind.SECONDARY, small = true, enabled = validSender(entry))
    }
}

/** Stalwart's own blocked / trusted senders: changed at once, not with Save. */
@Composable
private fun SenderLists(
    key: String,
    lists: Pair<List<ListedSender>, List<ListedSender>>?,
    onChanged: (Pair<List<ListedSender>, List<ListedSender>>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var entry by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun change(op: suspend (JmapClient) -> Unit, after: () -> Unit = {}) {
        busy = true; error = null
        scope.launch {
            try {
                val got = online(key) { e ->
                    op(e.client)
                    e.client.senderList(SenderList.BLOCKED) to e.client.senderList(SenderList.SAFE)
                }
                onChanged(got)
                after()
            } catch (e: Exception) {
                error = errorText(e)
            } finally {
                busy = false
            }
        }
    }
    fun add(list: SenderList) {
        if (!validSender(entry)) return
        val v = entry
        change({ c ->
            val refused = c.addSenders(list, listOf(v))
            if (refused.isNotEmpty()) throw JmapException.Rejected("refused", refused.first())
        }) { entry = "" }
    }
    H3(tr("Blocked and trusted senders"))
    Hint(tr("Kept by your mail server, so they also apply in other apps. Changes are saved at once."))
    ErrorLine(error)
    H4(tr("Blocked (mail goes to Junk)"))
    if (lists == null) Empty(tr("Loading…")) else if (lists.first.isEmpty()) Empty(tr("Nobody yet."))
    lists?.first?.forEach { s -> EntryLine(s.address, tr("Remove {sender}", "sender" to s.address), !busy) { change({ it.removeSender(SenderList.BLOCKED, s.id) }) } }
    H4(tr("Trusted (never Junk)"))
    if (lists == null) Empty(tr("Loading…")) else if (lists.second.isEmpty()) Empty(tr("Nobody yet."))
    lists?.second?.forEach { s -> EntryLine(s.address, tr("Remove {sender}", "sender" to s.address), !busy) { change({ it.removeSender(SenderList.SAFE, s.id) }) } }
    Spacer(Modifier.height(8.dp))
    Field(entry, { entry = it }, placeholder = tr("Address or domain, e.g. example.com"), keyboard = androidx.compose.ui.text.input.KeyboardType.Email)
    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn(tr("Block"), { add(SenderList.BLOCKED) }, kind = Kind.SECONDARY, small = true, enabled = !busy && validSender(entry))
        Btn(tr("Trust"), { add(SenderList.SAFE) }, kind = Kind.SECONDARY, small = true, enabled = !busy && validSender(entry))
    }
}
