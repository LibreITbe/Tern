package dev.tern.beta.ui

import dev.tern.core.misc.resolveSettingSpaces
import dev.tern.core.misc.matchesParties
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.settings.pages.Btn
import dev.tern.beta.settings.pages.Field
import dev.tern.beta.settings.pages.Kind
import dev.tern.beta.settings.pages.Segmented
import dev.tern.core.jmap.PageStart
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.queryPage
import dev.tern.core.jmap.searchFilter
import dev.tern.core.mail.SearchQuery
import dev.tern.core.mail.parseSearch
import dev.tern.core.model.EmailSummary
import dev.tern.core.settings.SavedSearch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Search mail (port of `search::search` / `search_all`): the servers, or the local index offline. */
object MailSearch {
    private val app get() = TernApp.instance

    fun query(input: String): SearchQuery {
        val s = Prefs.current
        return parseSearch(input).resolveLabels(s.labels.map { dev.tern.core.mail.LabelDef(it.keyword, it.name, it.color) }).resolveVips(s.vips).resolveSettingSpaces(s.spaces)
    }

    /**
     * Searches [account] (null: every account), in [mailbox] when given (that account's folder).
     * Returns the rows (newest per conversation) and whether some came from this device only.
     */
    suspend fun run(input: String, account: String? = null, mailbox: String? = null): Pair<List<Row>, Boolean> = coroutineScope {
        val q = query(input)
        val accounts = app.db.accounts().list().filter { account == null || it.key == account }
        var offline = false
        val results = accounts.map { a ->
            async {
                try {
                    app.accounts.withEngine(a.key) { e ->
                        val page = e.client.queryPage(searchFilter(q, mailbox), PageStart.Position(0), 50, accountId = e.client.accountId)
                        // Found mail goes into the cache: findable offline later.
                        app.accounts.store.putEmails(a.key, page.threadEmails + page.rows)
                        page.rows.map { Row(a.key, dev.tern.beta.store.Derive.summary(it)) }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    offline = true
                    local(a.key, q, mailbox)
                }
            }
        }.awaitAll().flatten()
        results.sortedByDescending { it.summary.receivedAt }.distinctBy { "${it.account}/${it.summary.threadId}" } to offline
    }

    /** Offline: FTS4 over subject/sender/recipients/preview/body; quoted terms, last word a prefix. */
    private suspend fun local(account: String, q: SearchQuery, mailbox: String?): List<Row> {
        val terms = (q.text + q.subject + q.from + q.to).map { t ->
            val words = t.replace("\"", " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) "" else "\"" + words.joinToString(" ") + "*\""
        }.filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()
        val inBox = if (mailbox != null) " AND EXISTS (SELECT 1 FROM email_mailbox m WHERE m.account = e.account AND m.emailId = e.id AND m.mailboxId = ?)" else ""
        // An email matches by its own text, or by the plain words inside one of its
        // attachments (from:/to:/subject: parts must still match the email itself).
        val words = dev.tern.beta.sync.AttachIndex.wordsMatch(q)
        val columns = dev.tern.beta.sync.AttachIndex.ftsTerms(q.subject + q.from + q.to)
        val own = "e.id IN (SELECT emailId FROM email_fts WHERE email_fts MATCH ? AND account = ?)"
        val inside = if (words == null) "" else " OR (e.id IN (SELECT emailId FROM attachment_fts WHERE attachment_fts MATCH ? AND account = ?)" +
            (if (columns != null) " AND e.id IN (SELECT emailId FROM email_fts WHERE email_fts MATCH ? AND account = ?)" else "") + ")"
        val sql = """SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email e
            WHERE e.account = ? AND ($own$inside)$inBox ORDER BY e.receivedAt DESC LIMIT 100"""
        val args = buildList<Any> {
            add(account); add(terms.joinToString(" ")); add(account)
            if (words != null) { add(words); add(account); if (columns != null) { add(columns); add(account) } }
            if (mailbox != null) add(mailbox)
        }.toTypedArray()
        val rows = app.db.mail().rawList(androidx.sqlite.db.SimpleSQLiteQuery(sql, args))
        return rows.map { Row(it.account, TernJson.decodeFromString<EmailSummary>(it.summary)) }
            .filter { r -> (q.seen == null || r.summary.seen == q.seen) && (!q.flagged || r.summary.flagged) && (!q.hasAttachment || r.summary.hasAttachment) && q.matchesParties(r.summary.from + r.summary.to) }
    }

    /**
     * The found rows as the cache has them now, re-read whenever it changes (read / flagged /
     * moved). In a folder search, rows that left the folder drop out.
     */
    fun live(found: List<Row>, mailbox: String?): Flow<List<Row>> {
        if (found.isEmpty()) return flowOf(emptyList())
        val byAccount = found.take(300).groupBy({ it.account }, { it.summary.id })
        val args = mutableListOf<Any>()
        val where = byAccount.entries.joinToString(" OR ") { (account, ids) ->
            args += account; args.addAll(ids)
            "(e.account = ? AND e.id IN (${ids.joinToString(",") { "?" }}))"
        }
        val inBox = if (mailbox != null) {
            args += mailbox
            " AND EXISTS (SELECT 1 FROM email_mailbox m WHERE m.account = e.account AND m.emailId = e.id AND m.mailboxId = ?)"
        } else ""
        val sql = "SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email e WHERE ($where)$inBox ORDER BY e.receivedAt DESC"
        return app.db.mail().watchList(androidx.sqlite.db.SimpleSQLiteQuery(sql, args.toTypedArray()))
            .map { list -> list.map { Row(it.account, TernJson.decodeFromString<EmailSummary>(it.summary)) } }
    }
}

/** Where a search looks (MailView `searchScopes`). */
private data class Scope(val key: String, val label: String, val account: String?, val mailbox: String?)

/**
 * What the search screen showed, kept while a result is open: Back from the reader returns to the
 * same results and place in the list. Cleared when search is opened anew ([SearchMemory.clear]).
 */
object SearchMemory {
    var text = ""
    var understood: String? = null
    var searched: String? = null
    var results: List<Row>? = null
    var offline = false
    var scopeKey = "folder"
    var firstItem = 0
    var firstOffset = 0
    fun clear() { text = ""; understood = null; searched = null; results = null; offline = false; scopeKey = "folder"; firstItem = 0; firstOffset = 0 }
}

/** The search screen, in the phone list's look: the search field, "Results" + scope, message rows. */
@Composable
fun SearchScreen(onBack: () -> Unit, onOpen: (Row) -> Unit) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val mem = SearchMemory
    var text by remember { mutableStateOf(mem.text) }
    var understood by remember { mutableStateOf(mem.understood) }
    var searched by remember { mutableStateOf(mem.searched) }
    var results by remember { mutableStateOf(mem.results) }
    var offline by remember { mutableStateOf(mem.offline) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState(mem.firstItem, mem.firstOffset)
    // Remember everything as it changes, so a result opened from here comes back to it.
    LaunchedEffect(text, understood, searched, results, offline) {
        mem.text = text; mem.understood = understood; mem.searched = searched; mem.results = results; mem.offline = offline
    }
    DisposableEffect(Unit) { onDispose { mem.firstItem = listState.firstVisibleItemIndex; mem.firstOffset = listState.firstVisibleItemScrollOffset } }
    var busy by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val boxes by app.db.mail().allMailboxes().collectAsState(emptyList())
    val several = accounts.size > 1
    val from = remember { MailData.currentPlace }

    // Searching from a folder offers that folder, (its account,) everything.
    val scopes = remember(accounts, boxes) {
        val f = from as? Place.Folder
        val box = f?.let { p -> boxes.firstOrNull { it.account == p.account && it.id == p.mailboxId } }
        if (f == null || box == null) emptyList() else buildList {
            add(Scope("folder", folderName(box), f.account, f.mailboxId))
            if (several) {
                val a = accounts.firstOrNull { it.key == f.account }
                add(Scope("account", a?.let { it.displayName.ifBlank { it.username } } ?: f.account, f.account, null))
                add(Scope("all", tr("All accounts"), null, null))
            } else add(Scope("all", tr("All mail"), null, null))
        }
    }
    var scopeKey by remember { mutableStateOf(mem.scopeKey) }
    LaunchedEffect(scopeKey) { mem.scopeKey = scopeKey }
    val current = scopes.firstOrNull { it.key == scopeKey } ?: scopes.firstOrNull()
    // The keyboard comes up for a new search, not when coming back to results.
    LaunchedEffect(Unit) { if (mem.results == null) focus.requestFocus() }

    // Searching inside attachments: which attachment of a result holds the words
    // (`account|emailId` → hits), asked once per query for results with attachments.
    var found by remember { mutableStateOf<Map<String, List<dev.tern.beta.store.AttachmentHit>>>(emptyMap()) }
    LaunchedEffect(results, searched) {
        found = emptyMap()
        val q = searched ?: return@LaunchedEffect
        val parsed = MailSearch.query(q)
        val perAccount = results.orEmpty().take(60).filter { it.summary.hasAttachment }.groupBy({ it.account }, { it.summary.id })
        for ((account, ids) in perAccount) {
            val hits = runCatching { dev.tern.beta.sync.AttachIndex.hits(account, ids, parsed) }.getOrDefault(emptyList())
            if (hits.isNotEmpty()) found = found + hits.groupBy { "$account|${it.emailId}" }
        }
    }

    fun go(literal: Boolean = false) {
        val input = text.trim()
        if (input.isEmpty()) return
        busy = true
        saving = null
        scope.launch {
            // Plain language ("mail from Carol last week") becomes the query syntax.
            val rewritten = if (literal || input.contains(':') || input.contains('"')) null else dev.tern.core.text.naturalSearchNow(input)
            understood = rewritten
            val q = rewritten ?: input
            val (r, off) = MailSearch.run(q, current?.account, current?.mailbox)
            searched = q
            results = r; offline = off; busy = false
        }
    }

    Canvas(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding().background(tk.paneBg)) {
            // The search field (MailView `.search`): back, a pill with the field and ×.
            Row(Modifier.fillMaxWidth().padding(start = 0.4.rem, end = 0.75.rem, top = 0.75.rem, bottom = 0.2.rem), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(tk.radius / 2)).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                    TernIcon("left", tr("Back"), size = 20.dp, tint = tk.fg)
                }
                Spacer(Modifier.width(0.3.rem))
                Row(
                    Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(50)).background(tk.surface2)
                        .border(1.dp, tk.border, RoundedCornerShape(50)).padding(start = 0.75.rem, end = 0.3.rem),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TernIcon("search", null, size = 16.dp, tint = tk.faint)
                    Spacer(Modifier.width(0.6.rem))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (text.isEmpty()) Text(if (several && current?.account == null) tr("Search all accounts") else tr("Search mail"), color = tk.faint, maxLines = 1)
                        BasicTextField(
                            text, { text = it }, singleLine = true,
                            textStyle = TextStyle(color = tk.fg, fontSize = 1.remSp),
                            cursorBrush = SolidColor(tk.accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { go() }),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        )
                    }
                    if (text.isNotEmpty()) Box(Modifier.size(28.dp).clip(RoundedCornerShape(50)).clickable { text = ""; results = null; searched = null; understood = null },
                        contentAlignment = Alignment.Center) { TernIcon("close", tr("Clear search"), size = 15.dp, tint = tk.muted) }
                }
            }
            // The title row: "Results" + save, then where to search.
            if (searched != null || scopes.size > 1) {
                val s = saving
                if (s != null) {
                    Row(Modifier.fillMaxWidth().padding(start = 1.1.rem, end = 0.75.rem, top = 0.55.rem, bottom = 0.4.rem), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        Field(s, { saving = it.take(60) }, Modifier.weight(1f), placeholder = tr("Name of the saved search"))
                        Btn(tr("Save"), {
                            val name = s.trim()
                            val q = searched ?: return@Btn
                            if (name.isEmpty()) return@Btn
                            Prefs.update { p -> p.copy(savedSearches = p.savedSearches.filterNot { it.name == name } + SavedSearch(name, q, current?.account)) }
                            saving = null
                            MailData.notice(tr("Saved search “{name}”", "name" to name))
                        }, enabled = s.isNotBlank(), small = true)
                        Btn(tr("Cancel"), { saving = null }, kind = Kind.GHOST, small = true)
                    }
                } else Row(Modifier.fillMaxWidth().padding(start = 1.1.rem, end = 0.75.rem, top = 0.55.rem, bottom = 0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Results"), fontSize = tk.titleSize, fontWeight = FontWeight(750), letterSpacing = (tk.titleSize.value * -0.02f).sp, maxLines = 1)
                    if (searched != null) {
                        Spacer(Modifier.width(0.3.rem))
                        Box(Modifier.size(30.dp).clip(RoundedCornerShape(tk.radius / 2)).clickable { saving = searched }, contentAlignment = Alignment.Center) {
                            TernIcon("plus", tr("Save search"), size = 16.dp, tint = tk.muted)
                        }
                    }
                }
                if (scopes.size > 1) {
                    Segmented(scopes.map { it.key to it.label }, current?.key ?: "folder", { k -> scopeKey = k; if (searched != null) go() },
                        Modifier.padding(start = 0.75.rem, end = 0.75.rem, bottom = 0.4.rem))
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = tk.accent, trackColor = Color.Transparent)
            understood?.let {
                Row(Modifier.padding(start = 0.75.rem, end = 0.75.rem, bottom = 0.3.rem), verticalAlignment = Alignment.CenterVertically) {
                    TernIcon("sparkle", null, size = 14.dp, tint = tk.muted)
                    Spacer(Modifier.width(0.4.rem))
                    Text(tr("Searching for") + " " + it, color = tk.muted, fontSize = 0.88.remSp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Btn(tr("Search the words instead"), { go(literal = true) }, kind = Kind.GHOST, small = true)
                }
            }
            if (offline) Text(tr("Some results come from mail saved on this device only."), color = tk.muted, fontSize = 0.88.remSp,
                modifier = Modifier.padding(horizontal = 0.75.rem, vertical = 0.3.rem))
            val list = results
            when {
                list != null && list.isEmpty() && !busy -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(tr("Nothing found"), color = tk.muted) }
                list == null -> Text(
                    tr("Words or \"phrases\", plus {operators}; or plain words like \"from bob last week with pdf\"",
                        "operators" to "from: to: subject: has:attachment is:unread is:read is:flagged before:YYYY-MM-DD after:YYYY-MM-DD"),
                    color = tk.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(horizontal = 1.1.rem, vertical = 0.75.rem),
                )
                else -> LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = 0.15.rem, end = 0.15.rem, top = 0.2.rem, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    items(list, key = { it.key }) { r ->
                        val color = accounts.firstOrNull { it.key == r.account }?.color
                        val hit = found["${r.account}|${r.summary.id}"]?.firstOrNull()
                        MessageRow(r, several && current?.account == null, color, below = hit?.let { h -> { FoundInside(h) } }) { onOpen(r) }
                    }
                }
            }
        }
    }
}
