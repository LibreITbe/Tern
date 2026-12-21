package dev.tern.beta.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Gravatar
import dev.tern.beta.settings.Prefs
import dev.tern.beta.sync.Offline
import dev.tern.beta.ui.*
import dev.tern.core.mail.keywordFor
import dev.tern.core.settings.LabelDef
import dev.tern.core.settings.MarkRead
import dev.tern.core.settings.ReceiptPolicy
import dev.tern.core.settings.SWIPE_ACTIONS
import dev.tern.core.settings.defaultLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** labels.svelte.ts LABEL_COLORS. */
private val LABEL_COLORS = listOf("#e5484d", "#f59e0b", "#16a34a", "#0d9488", "#2563eb", "#4f46e5", "#9333ea", "#db2777", "#64748b")

/** A default label's name is translated while the user hasn't renamed it (labels.svelte.ts `labelName`). */
internal fun labelName(l: LabelDef): String =
    if (defaultLabels().any { it.keyword == l.keyword && it.name == l.name }) tr(l.name) else l.name

/** Settings › Reading (Settings.svelte `tab === "reading"`, as on a phone). */
@Composable
fun ReadingPage() {
    val s by Prefs.value.collectAsState()
    val tk = LocalTokens.current
    SettingRow(tr("Show mail as")) {
        Segmented(listOf(true to tr("Conversations"), false to tr("Separate messages")), s.threaded, { v -> Prefs.update { it.copy(threaded = v) } })
    }
    SettingRow(tr("Mark as read")) {
        Segmented(
            listOf(MarkRead.IMMEDIATELY to tr("When opened"), MarkRead.AFTER_DELAY to tr("After a delay"), MarkRead.MANUALLY to tr("Manually")),
            s.markRead, { v -> Prefs.update { it.copy(markRead = v) } },
        )
    }
    if (s.markRead == MarkRead.AFTER_DELAY) {
        SettingRow(tr("Delay")) {
            var text by remember(s.markReadDelay) { mutableStateOf(s.markReadDelay.toString()) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem)) {
                Field(text, { v ->
                    text = v.filter(Char::isDigit).take(2)
                    text.toIntOrNull()?.let { n -> Prefs.update { it.copy(markReadDelay = n) } }
                }, Modifier.width(5.rem), keyboard = KeyboardType.Number)
                Text(tr("seconds"), color = tk.muted)
            }
        }
    }
    SettingRow(tr("Read receipts")) {
        Segmented(
            listOf(ReceiptPolicy.ASK to tr("Ask me"), ReceiptPolicy.ALWAYS to tr("Always send"), ReceiptPolicy.NEVER to tr("Never send")),
            s.readReceipts, { v -> Prefs.update { it.copy(readReceipts = v) } },
        )
    }
    SwitchLine(
        tr("Sort the inbox into People, Newsletters and Notifications"), s.splitInbox,
        hint = tr("Tabs above the inbox list. Mail from your contacts and people you've written to always counts as People."),
    ) { v -> Prefs.update { it.copy(splitInbox = v) } }
    SwitchLine(tr("Swipe messages with your finger"), s.swipeActions) { v -> Prefs.update { it.copy(swipeActions = v) } }
    if (s.swipeActions) {
        val names = mapOf("archive" to "Archive", "delete" to "Delete", "read" to "Mark read or unread", "flag" to "Flag or unflag",
            "snooze" to "Snooze", "later" to "Reply later", "none" to "Nothing")
        val options = SWIPE_ACTIONS.map { it to tr(names[it] ?: it) }
        SettingRow(tr("Swipe left")) { Select(options, s.swipeLeft, { v -> Prefs.update { it.copy(swipeLeft = v) } }, Modifier.widthIn(max = 18.rem)) }
        SettingRow(tr("Swipe right"), divider = false) { Select(options, s.swipeRight, { v -> Prefs.update { it.copy(swipeRight = v) } }, Modifier.widthIn(max = 18.rem)) }
    }

    Label(tr("Profile pictures"))
    val scope = rememberCoroutineScope()
    SwitchLine(
        tr("Load profile pictures from Gravatar"), s.gravatar,
        hint = tr("Gravatar then learns which addresses you write with. Only people you've written to or have as contacts are looked up."),
    ) { v ->
        Prefs.update { it.copy(gravatar = v) }
        scope.launch { if (!v) Gravatar.clear(); Photos.invalidate() }
    }
    SwitchLine(
        tr("Show verified company logos"), s.brandLogos,
        hint = tr("Only for mail that passed the sender check, from companies whose logo is certified (BIMI). Looking a logo up tells a DNS service (Quad9) and the company that you get mail from them."),
    ) { v ->
        Prefs.update { it.copy(brandLogos = v) }
        scope.launch { if (!v) dev.tern.beta.settings.BrandLogos.clear(); Photos.invalidate() }
    }

    Label(tr("Remote images"))
    RemoteSenders()

    LabelsEditor()
    SavedSearches()

    Label(tr("Offline"))
    SettingRow(tr("Keep mail offline"), divider = false) {
        Select(
            listOf(0 to tr("Only what I've opened"), 7 to tr("The last week"), 30 to tr("The last month"), 90 to tr("The last 3 months"), 365 to tr("The last year")),
            s.offlineDays, { v -> Prefs.update { it.copy(offlineDays = v) }; Offline.startAll() }, Modifier.widthIn(max = 18.rem),
        )
    }
    Hint(tr("Recent conversations are downloaded in full in the background, so they open and can be searched without a connection. Images from the internet are never downloaded for this."))
    if (s.offlineDays > 0) {
        SwitchLine(tr("Only on Wi-Fi"), s.offlineWifiOnly) { v -> Prefs.update { it.copy(offlineWifiOnly = v) }; if (!v) Offline.startAll() }
    }
    var stats by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    LaunchedEffect(s.offlineDays) { stats = withContext(Dispatchers.IO) { runCatching { Offline.stats() }.getOrNull() } }
    stats?.let { (n, size) ->
        Text(
            tn("{n} message available offline · {size} on this device", "{n} messages available offline · {size} on this device", n,
                "n" to java.text.NumberFormat.getIntegerInstance(I18n.locale).format(n), "size" to dev.tern.beta.files.fileSize(size)),
            color = tk.muted, fontSize = 0.86.remSp, modifier = Modifier.padding(top = 0.3.rem),
        )
    }
}

/** "These senders are always allowed": the reader's "Always" for remote images, per account ([RemoteAllow]). */
@Composable
private fun RemoteSenders() {
    val scope = rememberCoroutineScope()
    var senders by remember { mutableStateOf<List<RemoteAllow.Sender>?>(null) }
    val accounts by TernApp.instance.db.accounts().all().collectAsState(emptyList())
    suspend fun load() { senders = RemoteAllow.senders() }
    LaunchedEffect(Unit) { load() }
    Hint(tr("Images from the internet are blocked until you allow them, so senders can't see when you read their mail. These senders are always allowed:"))
    val list = senders ?: return
    if (list.isEmpty()) {
        Empty(tr("No senders allowed yet. Use \"Always from …\" on a message to add one."))
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        list.forEach { s ->
            // With several accounts, say which one the sender is allowed in.
            val acc = s.account?.let { a -> accounts.firstOrNull { it.key == a } }
            val shown = if (acc != null && accounts.size > 1) "${s.address} (${accountLabel(acc)})" else s.address
            EntryLine(shown, tr("Remove")) { scope.launch { RemoteAllow.remove(s); load() } }
        }
    }
}

/** LabelSettings.svelte: name, colour, remove, add (synced preferences; the keywords stay on the mail). */
@Composable
private fun LabelsEditor() {
    val s by Prefs.value.collectAsState()
    val tk = LocalTokens.current
    var colorFor by remember { mutableStateOf<String?>(null) }
    var newName by remember { mutableStateOf("") }
    fun setLabels(l: List<LabelDef>) = Prefs.update { it.copy(labels = l) }
    Label(tr("Labels"))
    Hint(tr("Labels are stored on your mail server, so other devices and Thunderbird see them too. Removing a label here keeps it on the mail."))
    s.labels.forEach { l ->
        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                Box(
                    Modifier.size(1.4.rem).clip(CircleShape).background(hex(l.color)).border(2.dp, tk.surface, CircleShape)
                        .clickable { colorFor = if (colorFor == l.keyword) null else l.keyword }
                        .semantics { contentDescription = tr("Colour of {label}", "label" to labelName(l)) },
                )
                var name by remember(l.keyword, l.name) { mutableStateOf(labelName(l)) }
                Field(name, { v ->
                    name = v.take(40)
                    val n = name.trim()
                    if (n.isNotEmpty() && n != labelName(l)) setLabels(s.labels.map { if (it.keyword == l.keyword) it.copy(name = n) else it })
                }, Modifier.weight(1f).semantics { contentDescription = tr("Name of {label}", "label" to labelName(l)) })
                IconBtn("trash", tr("Remove {label}", "label" to labelName(l)), { setLabels(s.labels.filter { it.keyword != l.keyword }) }, size = 15)
            }
            if (colorFor == l.keyword) {
                Row(Modifier.hintScroll(rememberScrollState()).padding(top = 0.4.rem, start = 0.2.rem), horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
                    LABEL_COLORS.forEach { c ->
                        Box(
                            Modifier.size(1.6.rem).clip(CircleShape).background(hex(c))
                                .border(2.dp, if (l.color.equals(c, true)) tk.fg else Color.Transparent, CircleShape)
                                .clickable { colorFor = null; setLabels(s.labels.map { if (it.keyword == l.keyword) it.copy(color = c) else it }) },
                        )
                    }
                }
            }
        }
    }
    Row(Modifier.padding(top = 0.5.rem), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
        Field(newName, { newName = it.take(40) }, Modifier.weight(1f), placeholder = tr("New label"))
        Btn(tr("Add"), {
            val n = newName.trim()
            if (n.isNotEmpty()) {
                var keyword = keywordFor(n)
                val used = s.labels.map { it.keyword }.toSet()
                var i = 2
                while (keyword in used) { keyword = "${keywordFor(n)}_$i"; i++ }
                setLabels(s.labels + LabelDef(keyword, n, LABEL_COLORS[s.labels.size % LABEL_COLORS.size]))
                newName = ""
            }
        }, kind = Kind.SECONDARY, icon = "plus", enabled = newName.isNotBlank())
    }
}

/** Saved searches: rename and remove (they're made with + next to Results). */
@Composable
private fun SavedSearches() {
    val s by Prefs.value.collectAsState()
    val tk = LocalTokens.current
    Label(tr("Saved searches"))
    if (s.savedSearches.isEmpty()) {
        Hint(tr("Search for something, then use + next to Results to keep it in the sidebar."))
        return
    }
    s.savedSearches.forEachIndexed { i, search ->
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
            TernIcon("search", null, size = 15.dp, tint = tk.muted)
            Column(Modifier.weight(1f)) {
                var name by remember(i, search.name) { mutableStateOf(search.name) }
                Field(name, { v ->
                    name = v.take(60)
                    val n = name.trim()
                    if (n.isNotEmpty() && n != search.name) Prefs.update { p -> p.copy(savedSearches = p.savedSearches.mapIndexed { j, x -> if (j == i) x.copy(name = n) else x }) }
                }, Modifier.fillMaxWidth().semantics { contentDescription = tr("Name of {label}", "label" to search.name) })
                Text(search.query, color = tk.muted, fontFamily = FontFamily.Monospace, fontSize = 0.82.remSp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 0.2.rem, top = 0.15.rem))
            }
            IconBtn("trash", tr("Remove {label}", "label" to search.name), {
                Prefs.update { p -> p.copy(savedSearches = p.savedSearches.filterIndexed { j, _ -> j != i }) }
            }, size = 15)
        }
    }
    HorizontalDivider(color = Color.Transparent)
}
