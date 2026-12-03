package dev.tern.beta.today

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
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
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The newest message of a row's conversation, rendered (from the cache, else the server). */
@Composable
internal fun MessageView(r: Row, modifier: Modifier = Modifier, onLoaded: (FullEmail) -> Unit = {}) {
    val tk = LocalTokens.current
    var email by remember(r.key) { mutableStateOf<FullEmail?>(null) }
    var error by remember(r.key) { mutableStateOf<String?>(null) }
    LaunchedEffect(r.key) {
        try {
            val list = TernApp.instance.accounts.withEngine(r.account) { it.loadThread(r.summary.threadId) }
            val e = list.firstOrNull { it.id == r.summary.id } ?: list.maxByOrNull { it.receivedAt }
            email = e
            e?.let(onLoaded)
        } catch (ex: Exception) {
            error = ex.message ?: ex.javaClass.simpleName
        }
    }
    Column(modifier.fillMaxWidth()) {
        val who = r.summary.from.firstOrNull()
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(who?.name, who?.email ?: "", 36)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(who?.display ?: tr("(no sender)"), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Muted(shortDate(r.summary.receivedAt))
            }
        }
        Text(r.summary.subject.ifBlank { tr("(no subject)") }, fontWeight = FontWeight.Bold, fontSize = 1.25.remSp, modifier = Modifier.padding(horizontal = 14.dp))
        Spacer(Modifier.height(8.dp))
        when {
            error != null -> Text(translateMessage(error!!), color = tk.danger, modifier = Modifier.padding(14.dp))
            email == null -> Loading(tr("Loading…"))
            else -> MailBody(r.account, email!!)
        }
    }
}

/** Mail › Newsletters: the Newsletters tab of every inbox, read one issue after another. */
@Composable
fun NewslettersScreen(nav: Nav) {
    val scope = rememberCoroutineScope()
    var unreadOnly by remember { mutableStateOf(true) }
    var rows by remember { mutableStateOf<List<Row>?>(null) }
    var open by remember { mutableStateOf<Row?>(null) }
    suspend fun load() { rows = Db.inboxRows("e.category = 'newsletters'" + if (unreadOnly) " AND e.seen = 0" else "", 100) }
    LaunchedEffect(unreadOnly) { load() }
    OnSynced { load() }
    BackHandler(open != null) { open = null }

    val list = rows.orEmpty()
    fun next(after: Row): Row? {
        val i = list.indexOfFirst { it.key == after.key }
        return list.drop(i + 1).firstOrNull { it.key != after.key } ?: list.firstOrNull { it.key != after.key && !it.summary.seen }
    }

    val cur = open
    if (cur != null) {
        val inner = remember(cur.key) { object : Nav by nav { override fun back() { open = null } } }
        LaunchedEffect(cur.key) {
            delay(1200)
            if (!cur.summary.seen) MailData.act(cur, "read", null)
        }
        ViewScaffold(tr("Newsletters"), inner) {
            item { MessageView(cur) }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(tr("Archive and next"), "archive", Modifier.weight(1f)) {
                        val n = next(cur)
                        dev.tern.beta.TernApp.instance.scope.launch { MailData.act(cur, "archive", inboxOf(cur)) }
                        open = n
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Ghost(tr("Next issue"), "right") { open = next(cur) }
                    }
                }
                Ghost(tr("Back to the newsletters"), "left") { open = null }
            }
        }
        return
    }

    ViewScaffold(tr("Newsletters"), nav, actions = {
        if (list.any { !it.summary.seen }) TextButton({
            scope.launch { for (r in list.filter { !it.summary.seen }) MailData.act(r, "read", null) }
        }) { Text(tr("Mark all as read")) }
    }) {
        item {
            Row(Modifier.padding(bottom = 6.dp)) {
                Chip(tr("Unread only"), unreadOnly) { unreadOnly = true }
                Chip(tr("All"), !unreadOnly) { unreadOnly = false }
            }
        }
        when {
            rows == null -> item { Loading() }
            list.isEmpty() -> item { Calm("book", if (unreadOnly) tr("All caught up.") else tr("No newsletters in your inbox.")) }
            else -> {
                item { PrimaryButton(tr("Start reading"), "book", Modifier.fillMaxWidth().padding(bottom = 10.dp)) { open = list.first() } }
                item {
                    Pane { for (r in list) MailLine(r) { open = r } }
                }
            }
        }
    }
}

/** Mail › Triage: decide on each inbox conversation, one at a time. */
@Composable
fun TriageScreen(nav: Nav) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    // Session state survives replying (the module keeps it while the process lives).
    val st = TriageState
    var rows by remember { mutableStateOf<List<Row>?>(null) }
    var index by remember { mutableIntStateOf(0) }
    LaunchedEffect(st.filter.value) {
        rows = when (st.filter.value) {
            "people" -> Db.inboxRows("e.category = 'people'", 300)
            "unread" -> Db.inboxRows("e.seen = 0", 300)
            else -> Db.inboxRows("1", 300)
        }
        index = 0
    }
    val queue = rows.orEmpty().filter { it.key !in st.handled && it.key !in st.skipped }
    val cur = queue.getOrNull(index.coerceAtMost((queue.size - 1).coerceAtLeast(0)))

    fun decide(r: Row, action: String, target: String? = null) {
        st.handled += r.key
        st.count.intValue++
        dev.tern.beta.TernApp.instance.scope.launch { MailData.act(r, action, inboxOf(r), target = target) }
    }

    ViewScaffold(tr("Triage"), nav, subtitle = if (rows != null && queue.isNotEmpty()) tn("{n} conversation left", "{n} conversations left", queue.size) else null) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 6.dp)) {
                Chip(tr("Whole inbox"), st.filter.value == "all") { st.filter.value = "all" }
                Chip(tr("People"), st.filter.value == "people") { st.filter.value = "people" }
                Chip(tr("Unread"), st.filter.value == "unread") { st.filter.value = "unread" }
            }
        }
        if (rows == null) { item { Loading(tr("Loading…")) }; return@ViewScaffold }
        if (cur == null) {
            item {
                Calm("sparkle", if (st.count.intValue > 0) tr("Inbox triaged") else tr("Nothing to triage"))
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Muted(
                        if (st.count.intValue > 0) tn("You decided on {n} conversation.", "You decided on {n} conversations.", st.count.intValue)
                        else tr("No conversations here need a decision."),
                    )
                    if (st.skipped.isNotEmpty()) {
                        Muted(tn("{n} skipped.", "{n} skipped.", st.skipped.size))
                        Ghost(tr("Go through the skipped ones")) { st.skipped.clear(); index = 0 }
                    }
                    Ghost(tr("Back to the inbox"), "inbox") { nav.openPlace(Place.Inboxes) }
                }
            }
            return@ViewScaffold
        }
        item(key = cur.key) { MessageView(cur) }
        item {
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryButton(tr("Archive"), "archive", Modifier.weight(1f)) { decide(cur, "archive") }
                PrimaryButton(tr("Reply"), "reply", Modifier.weight(1f)) {
                    st.handled += cur.key
                    nav.openMail(cur.account, cur.summary.id, cur.summary.threadId)
                }
            }
            FlowRow(Modifier.padding(top = 6.dp)) {
                Ghost(tr("Reply later"), "clock") { decide(cur, "label", dev.tern.core.mail.REPLY_LATER) }
                Ghost(tr("Delete"), "trash", color = tk.danger) { decide(cur, "trash") }
                Ghost(tr("Skip"), "right", color = tk.muted) { st.skipped += cur.key }
                if (index > 0) Ghost(tr("Previous"), "left", color = tk.muted) { index-- }
            }
        }
    }
}

/** Triage's session (kept while Tern runs, so replying and coming back resumes). */
internal object TriageState {
    val filter = mutableStateOf("all")
    val handled = mutableStateListOf<String>()
    val skipped = mutableStateListOf<String>()
    val count = mutableIntStateOf(0)
}
