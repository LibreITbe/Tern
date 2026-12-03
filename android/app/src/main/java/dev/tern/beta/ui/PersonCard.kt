package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.core.calendar.eventFromJson
import dev.tern.core.calendar.isTask
import dev.tern.core.calendar.occurrences
import dev.tern.core.contact.Contact
import dev.tern.core.jmap.AttachmentItem
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.attachmentPage
import dev.tern.core.model.Address
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A cached meeting with them in the next 30 days. */
private data class Together(val title: String, val start: Long, val allDay: Boolean)

/**
 * PersonCard: a sender at a glance (tap their name or picture in the reader): contact details,
 * VIP, write, all mail from them, recent mail, their attachments and meetings in the next 30 days.
 * Cache first; the mail search and attachments ask the server when online.
 */
@Composable
fun PersonCard(person: Address, nav: Nav?, onOpen: (Row) -> Unit, onDismiss: () -> Unit) {
    val tk = LocalTokens.current
    val app = TernApp.instance
    val email = person.email.trim().lowercase()
    val prefs by Prefs.value.collectAsState()
    val vip = email in prefs.vips.map { it.lowercase() }
    var contact by remember(email) { mutableStateOf<Contact?>(null) }
    var mails by remember(email) { mutableStateOf<List<Row>?>(null) }
    var files by remember(email) { mutableStateOf<List<Pair<String, AttachmentItem>>>(emptyList()) }
    var meetings by remember(email) { mutableStateOf<List<Together>>(emptyList()) }

    LaunchedEffect(email) {
        contact = runCatching {
            app.db.objects().search("contact", email, 50).map { dev.tern.beta.contacts.ContactStore.view(it) }
                .firstOrNull { c -> !c.isGroup && c.emails.any { it.value.trim().lowercase() == email } }
        }.getOrNull()
    }
    LaunchedEffect(email) { mails = runCatching { MailSearch.run("from:$email").first.take(6) }.getOrDefault(emptyList()) }
    LaunchedEffect(email) {
        files = runCatching {
            app.db.accounts().list().filter { it.sharedFrom == null }.flatMap { a ->
                val exclude = listOfNotNull(app.db.mail().mailboxByRole(a.key, "trash")?.id, app.db.mail().mailboxByRole(a.key, "junk")?.id)
                runCatching { app.accounts.engine(a.key)?.client?.attachmentPage(exclude, 0, 10, from = email) }.getOrNull()
                    ?.items.orEmpty().map { a.key to it }
            }.sortedByDescending { it.second.receivedAt }.take(6)
        }.getOrDefault(emptyList())
    }
    LaunchedEffect(email) {
        meetings = runCatching {
            val now = System.currentTimeMillis() / 1000
            val until = now + 30 * 86_400L
            val seen = HashSet<String>()
            app.db.objects().listAll("event").flatMap { r ->
                val json = r.data?.let { runCatching { TernJson.parseToJsonElement(it) }.getOrNull() } ?: return@flatMap emptyList()
                if (isTask(json)) return@flatMap emptyList()
                val ev = runCatching { eventFromJson(json) }.getOrNull() ?: return@flatMap emptyList()
                if (ev.participants.none { it.email.trim().lowercase() == email }) return@flatMap emptyList()
                runCatching { occurrences(json, now, until) }.getOrDefault(emptyList())
                    .filter { it.status != "cancelled" }.map { Together(it.title, it.startUtc, it.allDay) }
            }.sortedBy { it.start }.filter { seen.add("${it.start}|${it.title}") }.take(4)
        }.getOrDefault(emptyList())
    }

    val name = contact?.displayName?.takeIf { it.isNotBlank() } ?: person.display
    val dayFmt = remember { DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, "EEEdMMM"), I18n.locale) }
    val timeFmt = remember { DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, "jjmm"), I18n.locale) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(tk.radius + 4.dp)
        Column(
            Modifier.fillMaxWidth(0.94f).widthIn(max = 30.rem).heightIn(max = 640.dp).clip(shape).background(tk.surface)
                .border(1.dp, tk.border, shape).verticalScroll(rememberScrollState()).padding(1.4.rem),
            verticalArrangement = Arrangement.spacedBy(1.rem),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(person.name, person.email, 64)
                Spacer(Modifier.width(1.rem))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, fontSize = 1.3.remSp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (vip) {
                            Spacer(Modifier.width(0.4.rem))
                            Text("VIP", fontSize = 0.7.remSp, fontWeight = FontWeight.Bold, color = Color(0xFFB45309),
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xFFF59E0B).copy(alpha = 0.18f)).padding(horizontal = 0.4.rem, vertical = 0.05.rem))
                        }
                    }
                    Text(person.email, color = tk.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    contact?.let { c ->
                        val org = listOf(c.title, c.organization).filter { it.isNotBlank() }.joinToString(" · ")
                        if (org.isNotEmpty()) Text(org, color = tk.muted)
                        for (p in c.phones) Text(p.value, color = tk.muted)
                    }
                }
                Box(Modifier.align(Alignment.Top).size(32.dp).clip(RoundedCornerShape(50)).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                    TernIcon("close", tr("Close"), tint = tk.muted)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                CardButton(tr("Write"), "compose", primary = true) { onDismiss(); nav?.compose(to = listOf(Address(person.name, person.email))) }
                CardButton(if (vip) tr("Remove from VIPs") else tr("Mark as VIP"), "star", filled = vip) {
                    Prefs.update { s -> s.copy(vips = if (vip) s.vips.filter { it.lowercase() != email } else s.vips + email) }
                }
            }
            CardButton(tr("All mail"), "search") { onDismiss(); nav?.openPlace(Place.Search("from:$email", null, name)) }

            if (meetings.isNotEmpty()) Section(tr("Upcoming together")) {
                for (m in meetings) Row(Modifier.padding(vertical = 0.2.rem)) {
                    val at = Instant.ofEpochSecond(m.start).atZone(ZoneId.systemDefault())
                    Text(at.format(dayFmt) + if (m.allDay) "" else " · " + at.format(timeFmt), color = tk.muted, fontSize = 0.85.remSp, modifier = Modifier.width(8.rem))
                    Text(m.title.ifBlank { tr("(no title)") }, fontSize = 0.9.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Section(tr("Recent mail")) {
                val list = mails
                when {
                    list == null -> Text(tr("Loading…"), color = tk.muted)
                    list.isEmpty() -> Text(tr("No mail from them yet."), color = tk.muted)
                    else -> for (r in list) Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f)).clickable { onDismiss(); onOpen(r) }.padding(vertical = 0.35.rem),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(r.summary.subject.ifBlank { tr("(no subject)") }, fontWeight = if (r.summary.seen) FontWeight.Normal else FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(0.5.rem))
                        Text(shortDate(r.summary.receivedAt), color = tk.muted, fontSize = 0.82.remSp)
                    }
                }
            }
            if (files.isNotEmpty()) Section(tr("Attachments")) {
                for ((account, f) in files) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f)).clickable { onDismiss(); nav?.openMail(account, f.emailId, f.threadId) }.padding(vertical = 0.35.rem),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TernIcon("paperclip", null, size = 14.dp, tint = tk.muted)
                    Spacer(Modifier.width(0.4.rem))
                    Text(f.name ?: tr("(no name)"), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(dev.tern.beta.compose.humanSize(f.size), color = tk.muted, fontSize = 0.82.remSp)
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 0.85.remSp, color = LocalTokens.current.muted, modifier = Modifier.padding(bottom = 0.3.rem))
        content()
    }
}

@Composable
private fun RowScope.CardButton(label: String, icon: String, primary: Boolean = false, filled: Boolean = false, onClick: () -> Unit) =
    CardButtonBody(Modifier.weight(1f), label, icon, primary, filled, onClick)

@Composable
private fun CardButton(label: String, icon: String, onClick: () -> Unit) = CardButtonBody(Modifier.fillMaxWidth(), label, icon, false, false, onClick)

@Composable
private fun CardButtonBody(modifier: Modifier, label: String, icon: String, primary: Boolean, filled: Boolean, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Row(
        modifier.clip(shape).then(if (primary) Modifier.background(primaryBrush()) else Modifier.background(tk.surface2).border(1.dp, tk.border, shape))
            .clickable(onClick = onClick).padding(horizontal = 0.8.rem, vertical = 0.55.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        val fg = if (primary) Color.White else tk.fg
        TernIcon(icon, null, size = 16.dp, filled = filled, tint = if (filled) Color(0xFFF59E0B) else fg)
        Spacer(Modifier.width(0.4.rem))
        Text(label, color = fg, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
