package dev.tern.beta.contacts

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import dev.tern.core.contact.parseBirthday
import dev.tern.core.jmap.str
import dev.tern.core.model.Address
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Postal addresses of a card (read only; Tern doesn't edit them): one line each. */
internal fun postalAddresses(card: JsonObject?): List<String> {
    val map = card?.get("addresses") as? JsonObject ?: return emptyList()
    return map.values.mapNotNull { a ->
        val o = a as? JsonObject ?: return@mapNotNull null
        o["full"].str()?.trim()?.takeIf { it.isNotEmpty() }?.let { return@mapNotNull it.replace('\n', ',').replace(Regex(",\\s*"), ", ") }
        val parts = (o["components"] as? JsonArray).orEmpty().mapNotNull { c ->
            val co = c as? JsonObject ?: return@mapNotNull null
            val kind = co["kind"].str() ?: ""
            val v = co["value"].str()?.trim() ?: return@mapNotNull null
            if (kind == "separator" || v.isEmpty()) null else kind to v
        }
        if (parts.isEmpty()) return@mapNotNull null
        val sb = StringBuilder()
        for ((kind, v) in parts) {
            if (sb.isNotEmpty()) sb.append(if (kind in setOf("locality", "region", "country", "postcode")) ", " else " ")
            sb.append(v)
        }
        sb.toString().replace(Regex(", (\\d{4,5}), "), ", $1 ")
    }
}

internal fun birthdayText(b: String): String? {
    val p = parseBirthday(b) ?: return null
    val d = LocalDate.of(p.year ?: 2000, p.month, p.day)
    val pattern = if (p.year == null) "d MMMM" else "d MMMM yyyy"
    return d.format(DateTimeFormatter.ofPattern(pattern, I18n.locale))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ContactDetail(state: ContactsState, item: ContactItem, nav: Nav, onBack: () -> Unit, onEdit: () -> Unit, onGroup: (ContactItem) -> Unit) {
    val tk = LocalTokens.current
    val c = item.contact
    val acc = item.account
    val context = LocalContext.current
    val co = rememberCoroutineScope()
    var confirmDelete by remember(c.id) { mutableStateOf(false) }
    fun write(email: String) = nav.compose(acc, listOf(Address(c.displayName.ifBlank { null }, email)))
    fun open(intent: Intent) = runCatching { context.startActivity(intent) }.onFailure { nav.toast(tr("No app on this phone can open that.")) }

    Column(Modifier.fillMaxSize()) {
        BackToList(onBack)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 32.dp)) {
            item {
                CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ContactAvatar(acc, c, 72)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(c.displayName.ifBlank { tr("(no name)") }, fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp)
                            val org = listOf(c.title, c.organization).filter { it.isNotBlank() }.joinToString(" · ")
                            if (org.isNotEmpty()) Text(org, color = tk.muted)
                            if (state.several) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                                    Dot(state.color(acc)); Spacer(Modifier.width(6.dp))
                                    Text(state.label(acc), color = tk.muted, fontSize = 13.sp)
                                }
                            }
                            if (c.id.startsWith("local-")) {
                                Text(tr("Saved on this device; it reaches the server when you're online."), color = Color(0xFFD97706), fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        c.emails.firstOrNull()?.let { e -> TButton(tr("Write"), { write(e.value) }, icon = "compose") }
                        c.phones.firstOrNull()?.let { p ->
                            TButton(tr("Call"), { open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(p.value)))) }, Btn.SECONDARY)
                        }
                        TButton(tr("Edit"), onEdit, Btn.SECONDARY)
                        if (c.emails.isNotEmpty()) {
                            TButton(tr("All mail"), { nav.openPlace(Place.Search("from:${c.emails.first().value}", null)) }, Btn.SECONDARY, icon = "search")
                        }
                        if (!confirmDelete) {
                            TButton("", { confirmDelete = true }, Btn.GHOST, icon = "trash")
                        }
                    }
                    if (confirmDelete) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TButton(tr("Delete {name}?", "name" to c.displayName), {
                                co.launch { ContactsData.delete(acc, c.id); onBack() }
                            }, Btn.DANGER)
                            TButton(tr("Cancel"), { confirmDelete = false }, Btn.SECONDARY)
                        }
                    }

                    if (c.emails.isNotEmpty()) {
                        Section(tr("Email")) {
                            for (e in c.emails) Fact(labelText(EMAIL_LABELS, e.label)) {
                                Text(e.value, color = tk.accent, fontWeight = FontWeight.Medium, modifier = Modifier.clickable { write(e.value) })
                            }
                        }
                    }
                    if (c.phones.isNotEmpty()) {
                        Section(tr("Phone")) {
                            for (p in c.phones) Fact(labelText(PHONE_LABELS, p.label)) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable {
                                    open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(p.value))))
                                }) {
                                    Text(p.value, color = tk.accent, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f, fill = false))
                                    Spacer(Modifier.width(8.dp))
                                    Icon(Icons.Outlined.Call, tr("Call"), Modifier.size(16.dp), tint = tk.muted)
                                }
                            }
                        }
                    }
                    val places = postalAddresses(item.card)
                    if (places.isNotEmpty()) {
                        Section(tr("Address")) {
                            for (a in places) {
                                Row(Modifier.fillMaxWidth().clickable { open(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(a)))) }.padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(a, color = tk.accent, modifier = Modifier.weight(1f))
                                    Icon(Icons.Outlined.Place, tr("Show on the map"), Modifier.size(16.dp), tint = tk.muted)
                                }
                            }
                        }
                    }
                    birthdayText(c.birthday)?.let { b -> Section(tr("Birthday")) { Text(b) } }
                    if (c.note.isNotBlank()) {
                        Section(tr("Note")) { SelectionContainer { Text(c.note) } }
                    }
                    GroupsOf(state, item, onGroup)
                }
            }
        }
    }
}

@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(18.dp))
    FactsHead(title)
    Spacer(Modifier.height(6.dp))
    Column(content = content)
}

@Composable
private fun Fact(label: String, value: @Composable () -> Unit) {
    val tk = LocalTokens.current
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = tk.muted, fontSize = 13.sp, modifier = Modifier.width(80.dp))
        Box(Modifier.weight(1f)) { value() }
    }
}

/** The contact's groups as chips, with "Add to group…". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupsOf(state: ContactsState, item: ContactItem, onGroup: (ContactItem) -> Unit) {
    val tk = LocalTokens.current
    val uid = item.contact.uid
    val groups = state.groupsOf(item.account)
    if (uid.isEmpty() || groups.isEmpty()) return
    val co = rememberCoroutineScope()
    val inGroups = groups.filter { uid in it.contact.members }
    val others = groups.filter { uid !in it.contact.members }
    Section(tr("Groups")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (g in inGroups) {
                Row(
                    Modifier.clip(RoundedCornerShape(50)).background(tk.accentSoft).padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(g.contact.displayName, color = tk.accent, fontWeight = FontWeight.Medium, fontSize = 14.sp, modifier = Modifier.clickable { onGroup(g) })
                    IconButton({ co.launch { ContactsData.setMember(g.account, g.contact, uid, false) } }, Modifier.size(28.dp)) {
                        TernIcon("close", tr("Remove from {group}", "group" to g.contact.displayName), size = 13.dp, tint = tk.muted)
                    }
                }
            }
            if (others.isNotEmpty()) {
                var open by remember { mutableStateOf(false) }
                Box {
                    TButton(tr("Add to group…"), { open = true }, Btn.SECONDARY, small = true)
                    DropdownMenu(open, { open = false }) {
                        for (g in others) DropdownMenuItem(text = { Text(g.contact.displayName) }, onClick = {
                            open = false
                            co.launch { ContactsData.setMember(g.account, g.contact, uid, true) }
                        })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupDetail(state: ContactsState, item: ContactItem, nav: Nav, onBack: () -> Unit, onOpen: (ContactItem) -> Unit, onExport: () -> Unit) {
    val tk = LocalTokens.current
    val g = item.contact
    val acc = item.account
    val co = rememberCoroutineScope()
    var confirmDelete by remember(g.id) { mutableStateOf(false) }
    var renaming by remember(g.id) { mutableStateOf<String?>(null) }
    var memberQuery by remember(g.id) { mutableStateOf("") }
    val members = g.members.mapNotNull { state.byUid(acc, it) }.sortedBy { it.contact.sortName() }
    val unknown = g.members.size - members.size
    val hits = remember(memberQuery, state.people, g.members) {
        val q = memberQuery.trim().lowercase()
        if (q.isEmpty()) emptyList() else state.people.filter {
            it.account == acc && it.contact.uid.isNotEmpty() && it.contact.uid !in g.members &&
                (it.contact.sortName().contains(q) || it.contact.addresses().any { a -> a.contains(q) })
        }.take(8)
    }

    Column(Modifier.fillMaxSize()) {
        BackToList(onBack)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 32.dp)) {
            item {
                CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ContactAvatar(acc, g, 64)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            val r = renaming
                            if (r != null) {
                                Input(r, { renaming = it })
                                Spacer(Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TButton(tr("Save"), {
                                        co.launch { ContactsData.save(acc, g.copy(displayName = r.trim())); renaming = null }
                                    }, small = true, enabled = r.isNotBlank())
                                    TButton(tr("Cancel"), { renaming = null }, Btn.SECONDARY, small = true)
                                }
                            } else {
                                Text(g.displayName, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(tn("{n} member", "{n} members", g.members.size), color = tk.muted)
                            if (state.several) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                                    Dot(state.color(acc)); Spacer(Modifier.width(6.dp))
                                    Text(state.label(acc), color = tk.muted, fontSize = 13.sp)
                                }
                            }
                            if (g.id.startsWith("local-")) {
                                Text(tr("Saved on this device; it reaches the server when you're online."), color = Color(0xFFD97706), fontSize = 13.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val to = members.mapNotNull { m -> m.contact.emails.firstOrNull()?.let { Address(m.contact.displayName.ifBlank { null }, it.value) } }
                        if (to.isNotEmpty()) TButton(tr("Write"), { nav.compose(acc, to) }, icon = "compose")
                        TButton(tr("Rename"), { renaming = g.displayName }, Btn.SECONDARY)
                        TButton(tr("Export group…"), onExport, Btn.SECONDARY, icon = "download")
                        if (!confirmDelete) TButton("", { confirmDelete = true }, Btn.GHOST, icon = "trash")
                    }
                    if (confirmDelete) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TButton(tr("Delete the group {name}?", "name" to g.displayName), {
                                co.launch { ContactsData.delete(acc, g.id); onBack() }
                            }, Btn.DANGER)
                            TButton(tr("Cancel"), { confirmDelete = false }, Btn.SECONDARY)
                        }
                    }

                    Section(tr("Add members")) {
                        Input(memberQuery, { memberQuery = it }, placeholder = tr("Search contacts"), pill = true,
                            leading = { TernIcon("search", null, size = 16.dp, tint = tk.faint) })
                        for (h in hits) {
                            ContactRow(state, h, trailing = { TernIcon("plus", tr("Add"), size = 16.dp, tint = tk.accent) }) {
                                co.launch { ContactsData.setMember(acc, g, h.contact.uid, true) }
                            }
                        }
                        if (memberQuery.isNotBlank() && hits.isEmpty()) {
                            Text(tr("No contacts match."), color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                    Section(tr("Members")) {
                        for (m in members) {
                            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).clickable { onOpen(m) }) {
                                    Text(m.contact.displayName, color = tk.accent, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val sub = primaryAddress(m.contact)
                                    if (sub.isNotEmpty()) Text(sub, color = tk.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton({ co.launch { ContactsData.setMember(acc, g, m.contact.uid, false) } }) {
                                    TernIcon("close", tr("Remove {name} from the group", "name" to m.contact.displayName), size = 15.dp, tint = tk.muted)
                                }
                            }
                        }
                        if (members.isEmpty()) {
                            Text(tr("No members yet: search for contacts above, or use “Add to group” on a contact."), color = tk.muted, fontSize = 13.sp)
                        }
                        if (unknown > 0) {
                            Text(
                                tn("{n} more member isn't in this account's contacts.", "{n} more members aren't in this account's contacts.", unknown),
                                color = tk.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
