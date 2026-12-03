package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.core.jmap.PageStart
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.queryPage
import dev.tern.core.jmap.searchFilter
import dev.tern.core.mail.SearchQuery
import dev.tern.core.mail.parseSearch
import dev.tern.core.model.EmailSummary
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Search all mail (port of `search::search_all`): the servers, or the local index offline. */
object MailSearch {
    private val app get() = TernApp.instance

    fun query(input: String): SearchQuery {
        val s = Prefs.current
        return parseSearch(input).resolveLabels(s.labels.map { dev.tern.core.mail.LabelDef(it.keyword, it.name, it.color) }).resolveVips(s.vips)
    }

    suspend fun run(input: String): Pair<List<Row>, Boolean> = coroutineScope {
        val q = query(input)
        val accounts = app.db.accounts().list()
        var offline = false
        val results = accounts.map { a ->
            async {
                try {
                    app.accounts.withEngine(a.key) { e ->
                        val page = e.client.queryPage(searchFilter(q, null), PageStart.Position(0), 50, accountId = e.client.accountId)
                        // Found mail goes into the cache: findable offline later.
                        app.accounts.store.putEmails(a.key, page.threadEmails + page.rows)
                        page.rows.map { Row(a.key, dev.tern.beta.store.Derive.summary(it)) }
                    }
                } catch (_: Exception) {
                    offline = true
                    local(a.key, q)
                }
            }
        }.awaitAll().flatten()
        results.sortedByDescending { it.summary.receivedAt }.distinctBy { "${it.account}/${it.summary.threadId}" } to offline
    }

    /** Offline: FTS4 over subject/sender/recipients/preview/body; quoted terms, last word a prefix. */
    private suspend fun local(account: String, q: SearchQuery): List<Row> {
        val terms = (q.text + q.subject + q.from + q.to).map { t ->
            val words = t.replace("\"", " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) "" else "\"" + words.joinToString(" ") + "*\""
        }.filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()
        val sql = """SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email_fts f
            JOIN email e ON e.account = f.account AND e.id = f.emailId
            WHERE email_fts MATCH ? AND f.account = ? ORDER BY e.receivedAt DESC LIMIT 100"""
        val rows = app.db.mail().rawList(androidx.sqlite.db.SimpleSQLiteQuery(sql, arrayOf(terms.joinToString(" "), account)))
        return rows.map { Row(it.account, TernJson.decodeFromString<EmailSummary>(it.summary)) }
            .filter { r -> (q.seen == null || r.summary.seen == q.seen) && (!q.flagged || r.summary.flagged) && (!q.hasAttachment || r.summary.hasAttachment) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(onBack: () -> Unit, onOpen: (Row) -> Unit) {
    val tk = LocalTokens.current
    var text by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<Row>?>(null) }
    var offline by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun go(literal: Boolean = false) {
        val input = text.trim()
        if (input.isEmpty()) return
        busy = true
        scope.launch {
            // Plain language ("mail from Carol last week") becomes the query syntax.
            val rewritten = if (literal || input.contains(':') || input.contains('"')) null else dev.tern.core.text.naturalSearchNow(input)
            shown = rewritten
            val (r, off) = MailSearch.run(rewritten ?: input)
            results = r; offline = off; busy = false
        }
    }

    Canvas(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = LocalTokens.current.fg,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) } },
                    title = {
                        TextField(
                            text, { text = it }, singleLine = true, placeholder = { Text(tr("Search mail")) },
                            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                            trailingIcon = { if (text.isNotEmpty()) IconButton({ text = ""; results = null }) { Icon(Icons.Default.Close, tr("Clear")) } },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { go() }),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        )
                    },
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().background(tk.paneBg)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                shown?.let {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(tr("Searching for {query}", "query" to it), color = tk.muted, modifier = Modifier.weight(1f))
                        TextButton({ go(literal = true) }) { Text(tr("Search the words instead")) }
                    }
                }
                if (offline) Text(tr("Offline: searching mail saved on this device."), color = tk.muted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                val list = results
                if (list != null && list.isEmpty() && !busy) Text(tr("Nothing found."), color = tk.muted, modifier = Modifier.padding(16.dp))
                if (list == null) {
                    Text(tr("Words, or from: to: subject: has:attachment is:unread before: after:"), color = tk.muted, modifier = Modifier.padding(16.dp))
                }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(list.orEmpty(), key = { it.key }) { r -> MessageRow(r, true, null) { onOpen(r) } }
                }
            }
        }
    }
}
