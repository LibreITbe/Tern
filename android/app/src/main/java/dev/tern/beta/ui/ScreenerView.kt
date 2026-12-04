package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.pages.Btn
import dev.tern.beta.settings.pages.Kind
import dev.tern.beta.settings.pages.knownPeople
import dev.tern.beta.settings.pages.online
import dev.tern.beta.settings.pages.ownAddresses
import dev.tern.beta.sync.ConnState
import dev.tern.beta.sync.EmailOp
import dev.tern.beta.sync.Target
import dev.tern.core.jmap.Cap
import dev.tern.core.jmap.SenderList
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.addSenders
import dev.tern.core.jmap.loadFilters
import dev.tern.core.jmap.saveFiltersWith
import dev.tern.core.model.EmailSummary
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** One sender waiting in the Screener (`tern_store` `ScreenedSender`). */
data class ScreenedSender(val address: String, val name: String?, val count: Int, val latest: EmailSummary, val emailIds: List<String>)

/**
 * Port of `screen_sender` (src-tauri/src/filters.rs): "Let in" puts the sender on the
 * screener's allow-list; "Block" uses Stalwart's own block list when the server has one
 * (else the screener's). Then the sender's waiting mail is queued to the Inbox, or marked
 * read and moved to Junk (Stalwart list) / Trash.
 */
object Screening {
    private val app get() = TernApp.instance

    /** Cached senders of the Screener folder, newest first, one row per address. */
    fun group(list: List<EmailSummary>): List<ScreenedSender> {
        val order = linkedMapOf<String, MutableList<EmailSummary>>()
        for (e in list.sortedByDescending { it.receivedAt }) {
            val addr = e.from.firstOrNull()?.email?.trim()?.lowercase().orEmpty()
            order.getOrPut(addr) { mutableListOf() } += e
        }
        return order.map { (addr, mails) ->
            val latest = mails.first()
            ScreenedSender(addr, latest.from.firstOrNull()?.name?.takeIf { it.isNotBlank() }, mails.size, latest, mails.map { it.id })
        }
    }

    suspend fun decide(account: String, mailboxId: String, s: ScreenedSender, allow: Boolean) {
        val address = s.address.trim().lowercase()
        val norm = address.removePrefix("@")
        val stalwartBlock = online(account) { e ->
            val c = e.client
            val stalwart = (c.session ?: c.connect()).has(Cap.STALWART)
            val filters = c.loadFilters().filters
            val block = !allow && stalwart
            if (block) {
                val refused = c.addSenders(SenderList.BLOCKED, listOf(address))
                if (refused.isNotEmpty()) throw IllegalStateException(refused.first())
                // Off the allow-list too (only then is the script saved again).
                val kept = filters.screener.allowed.filterNot { it.trim().lowercase().removePrefix("@") == norm }
                if (kept.size != filters.screener.allowed.size) {
                    c.saveFiltersWith(filters.copy(screener = filters.screener.copy(allowed = kept)), ownAddresses(account, e), knownPeople(account))
                }
            } else {
                c.saveFiltersWith(filters.copy(screener = filters.screener.decide(address, allow)), ownAddresses(account, e), knownPeople(account))
            }
            block
        }
        val q = app.accounts.engine(account)?.queue
        if (q != null && s.emailIds.isNotEmpty()) {
            if (!allow) q.enqueue(account, EmailOp.SetKeyword(s.emailIds, "\$seen", true))
            val role = if (allow) "inbox" else if (stalwartBlock) "junk" else "trash"
            q.enqueue(account, EmailOp.Move(s.emailIds, mailboxId, Target(role = role)))
        }
        app.accounts.wake(account)
    }
}

/**
 * The Screener folder's list (ScreenerView.svelte): first-time senders, one row per
 * sender (newest first), each with "Let in" and "Block". Decisions are saved on the server
 * (online only).
 */
@Composable
fun ScreenerView(account: String, mailboxId: String, onOpen: (Row) -> Unit) {
    val app = TernApp.instance
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    val status by app.accounts.status.collectAsState()
    val up = status[account]?.state == ConnState.ONLINE
    val senders by remember(account, mailboxId) {
        app.db.mail().emailPage(account, mailboxId, 1000, 0)
            .map { rows -> Screening.group(rows.map { TernJson.decodeFromString<EmailSummary>(it.summary) }) }
    }.collectAsState(null)
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf<String?>(null) }

    fun decide(s: ScreenedSender, allow: Boolean) {
        busy = s.address; error = null; done = null
        scope.launch {
            try {
                Screening.decide(account, mailboxId, s, allow)
                done = if (allow) tr("{sender} can now reach your Inbox.", "sender" to s.address) else tr("{sender} is blocked.", "sender" to s.address)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = translateMessage(e.message ?: "error")
            } finally {
                busy = null
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 0.4.rem)) {
        item(key = "intro") {
            Column(Modifier.padding(horizontal = 1.rem, vertical = 0.4.rem), verticalArrangement = Arrangement.spacedBy(0.6.rem)) {
                Text(tr("First-time senders wait here. Let them in to get their mail in your Inbox, or block them."), color = tk.muted)
                if (!up) Text(tr("Connect to let senders in or block them."), color = tk.muted, fontSize = 0.92.remSp)
                error?.let { Text(it, color = tk.danger, fontSize = 0.92.remSp) }
                done?.let { Text(it, color = tk.ok, fontSize = 0.92.remSp) }
            }
        }
        val list = senders
        when {
            list == null -> item(key = "loading") { Text(tr("Loading…"), color = tk.muted, modifier = Modifier.padding(horizontal = 1.rem, vertical = 0.4.rem)) }
            list.isEmpty() -> item(key = "none") { Text(tr("Nobody is waiting."), color = tk.muted, modifier = Modifier.padding(horizontal = 1.rem, vertical = 0.4.rem)) }
            else -> items(list, key = { it.address }) { s ->
                Column {
                    Column(Modifier.fillMaxWidth().padding(start = 1.rem, end = 1.rem, top = 0.55.rem, bottom = 0.65.rem)) {
                        Row(Modifier.fillMaxWidth().clickable { onOpen(Row(account, s.latest)) }, horizontalArrangement = Arrangement.spacedBy(0.7.rem)) {
                            val who = s.latest.from.firstOrNull()
                            Avatar(who?.name ?: s.name, who?.email ?: s.address, 36)
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                                    Text(s.name ?: s.address, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    if (s.count > 1) Text(tn("{n} message", "{n} messages", s.count), color = tk.muted, fontSize = 0.85.remSp)
                                    Text(shortDate(s.latest.receivedAt), color = tk.muted, fontSize = 0.85.remSp)
                                }
                                if (s.name != null) Text(s.address, color = tk.muted, fontSize = 0.85.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(s.latest.subject.ifBlank { tr("(no subject)") }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Row(Modifier.padding(start = 36.dp + 0.7.rem, top = 0.45.rem), horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
                            val enabled = up && busy == null && s.address.isNotEmpty()
                            Btn(tr("Let in"), { decide(s, true) }, enabled = enabled, small = true)
                            Btn(tr("Block"), { decide(s, false) }, kind = Kind.SECONDARY, enabled = enabled, small = true)
                        }
                    }
                    HorizontalDivider(color = tk.border)
                }
            }
        }
        item { Spacer(Modifier.height(96.dp)) }
    }
}
