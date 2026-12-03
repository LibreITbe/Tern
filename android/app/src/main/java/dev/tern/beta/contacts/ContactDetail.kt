package dev.tern.beta.contacts

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.border
import androidx.compose.foundation.text.selection.SelectionContainer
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
import dev.tern.core.contact.Contact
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

/** The card header (`.card-head`): avatar 84, then name (h1 1.5rem), title · organization, account, sync note. */
@Composable
private fun CardHead(state: ContactsState, acc: String, c: Contact, sub: String?, nameSlot: (@Composable () -> Unit)? = null) {
    val tk = LocalTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        ContactAvatar(acc, c, 84)
        Spacer(Modifier.width(1.2.rem))
        Column(Modifier.weight(1f)) {
            if (nameSlot != null) nameSlot()
            else Text(c.displayName.ifBlank { tr("(no name)") }, fontSize = 1.5.remSp, lineHeight = 1.9.remSp, fontWeight = FontWeight.Bold, letterSpacing = (-0.21).sp)
            if (!sub.isNullOrEmpty()) Text(sub, color = tk.muted)
            if (state.several) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 0.3.rem)) {
                    Dot(state.color(acc)); Spacer(Modifier.width(0.4.rem))
                    Text(state.label(acc), color = tk.muted, fontSize = 0.85.remSp)
                }
            }
            if (c.id.startsWith("local-")) {
                Text(tr("Saved on this device; it reaches the server when you're online."), color = Color(0xFFD97706), fontSize = 0.82.remSp,
                    lineHeight = 1.15.remSp, modifier = Modifier.padding(top = 0.3.rem))
            }
        }
    }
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

    DetailPane {
        BackToList(onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                CardBox {
                    CardHead(state, acc, c, listOf(c.title, c.organization).filter { it.isNotBlank() }.joinToString(" · "))
                    // `.card-actions`: 1.2rem above, 0.4rem below, 0.5rem apart.
                    FlowRow(Modifier.padding(top = 1.2.rem, bottom = 0.4.rem), horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        c.emails.firstOrNull()?.let { e -> TButton(tr("Write"), { write(e.value) }, icon = "compose") }
                        c.phones.firstOrNull()?.let { p ->
                            TButton(tr("Call"), { open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(p.value)))) }, Btn.SECONDARY)
                        }
                        TButton(tr("Edit"), onEdit, Btn.SECONDARY)
                        if (c.emails.isNotEmpty()) {
                            TButton(tr("All mail"), { nav.openPlace(Place.Search("from:${c.emails.first().value}", null)) }, Btn.SECONDARY, icon = "search")
                        }
                        if (confirmDelete) {
                            TButton(tr("Delete {name}?", "name" to c.displayName), {
                                co.launch { ContactsData.delete(acc, c.id); onBack() }
                            }, Btn.DANGER)
                            TButton(tr("Cancel"), { confirmDelete = false }, Btn.SECONDARY)
                        } else {
                            TButton("", { confirmDelete = true }, Btn.GHOST, icon = "trash", iconSize = 18.dp, contentDescription = tr("Delete contact"))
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
                                // Tapping a number dials it (the desktop only shows it).
                                Text(p.value, color = tk.accent, fontWeight = FontWeight.Medium, modifier = Modifier.clickable {
                                    open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(p.value))))
                                })
                            }
                        }
                    }
                    val places = postalAddresses(item.card)
                    if (places.isNotEmpty()) {
                        Section(tr("Address")) {
                            for (a in places) {
                                Text(a, color = tk.accent, fontWeight = FontWeight.Medium, modifier = Modifier.fillMaxWidth()
                                    .clickable { open(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(a)))) }.padding(vertical = 0.3.rem))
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

/** `.facts`: 1.2rem above, the h3, 0.4rem, the content. */
@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(1.2.rem))
    FactsHead(title)
    Spacer(Modifier.height(0.4.rem))
    Column(content = content)
}

/** `.fact`: a 5rem label column (muted, 0.88em), 0.8rem gap, the value; 0.3rem above and below. */
@Composable
private fun Fact(label: String, value: @Composable () -> Unit) {
    val tk = LocalTokens.current
    Row(Modifier.fillMaxWidth().padding(vertical = 0.3.rem), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = tk.muted, fontSize = 0.88.remSp, modifier = Modifier.width(5.rem))
        Spacer(Modifier.width(0.8.rem))
        Box(Modifier.weight(1f)) { value() }
    }
}

/** The contact's groups as chips (`.chip`), with "Add to group…" (a select). */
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
        FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem), itemVerticalAlignment = Alignment.CenterVertically) {
            for (g in inGroups) {
                Row(
                    Modifier.clip(RoundedCornerShape(50)).border(1.dp, tk.border, RoundedCornerShape(50))
                        .padding(start = 0.7.rem, end = 0.3.rem, top = 0.15.rem, bottom = 0.15.rem),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(g.contact.displayName, color = tk.accent, fontWeight = FontWeight.Medium, modifier = Modifier.clickable { onGroup(g) })
                    Spacer(Modifier.width(0.2.rem))
                    Box(Modifier.clip(RoundedCornerShape(tk.radiusSm)).clickable { co.launch { ContactsData.setMember(g.account, g.contact, uid, false) } }.padding(0.15.rem + 1.dp)) {
                        TernIcon("close", tr("Remove from {group}", "group" to g.contact.displayName), size = 13.dp, tint = tk.muted)
                    }
                }
            }
            if (others.isNotEmpty()) {
                Select<String?>(null, listOf<Pair<String?, String>>(null to tr("Add to group…")) + others.map { it.contact.id to it.contact.displayName }, { id ->
                    val g = others.firstOrNull { it.contact.id == id } ?: return@Select
                    co.launch { ContactsData.setMember(g.account, g.contact, uid, true) }
                })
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

    DetailPane {
        BackToList(onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                CardBox {
                    CardHead(state, acc, g, tn("{n} member", "{n} members", g.members.size), nameSlot = renaming?.let { r ->
                        {
                            // `.rename`: the input and small Save / Cancel, wrapping.
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem), itemVerticalAlignment = Alignment.CenterVertically) {
                                Input(r, { renaming = it })
                                TButton(tr("Save"), {
                                    co.launch { ContactsData.save(acc, g.copy(displayName = r.trim())); renaming = null }
                                }, small = true, enabled = r.isNotBlank())
                                TButton(tr("Cancel"), { renaming = null }, Btn.SECONDARY, small = true)
                            }
                        }
                    })
                    FlowRow(Modifier.padding(top = 1.2.rem, bottom = 0.4.rem), horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                        val to = members.mapNotNull { m -> m.contact.emails.firstOrNull()?.let { Address(m.contact.displayName.ifBlank { null }, it.value) } }
                        if (to.isNotEmpty()) TButton(tr("Write"), { nav.compose(acc, to) }, icon = "compose")
                        TButton(tr("Rename"), { renaming = g.displayName }, Btn.SECONDARY)
                        TButton(tr("Export group…"), onExport, Btn.SECONDARY, icon = "download")
                        if (confirmDelete) {
                            TButton(tr("Delete the group {name}?", "name" to g.displayName), {
                                co.launch { ContactsData.delete(acc, g.id); onBack() }
                            }, Btn.DANGER)
                            TButton(tr("Cancel"), { confirmDelete = false }, Btn.SECONDARY)
                        } else {
                            TButton("", { confirmDelete = true }, Btn.GHOST, icon = "trash", iconSize = 18.dp, contentDescription = tr("Delete group"))
                        }
                    }

                    Section(tr("Add members")) {
                        Input(memberQuery, { memberQuery = it }, placeholder = tr("Search contacts"))
                        if (hits.isNotEmpty()) Spacer(Modifier.height(0.3.rem))
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            for (h in hits) {
                                ContactRow(state, h, avatar = 26, trailing = { TernIcon("plus", tr("Add"), size = 15.dp, tint = tk.muted) }) {
                                    co.launch { ContactsData.setMember(acc, g, h.contact.uid, true) }
                                }
                            }
                        }
                        if (memberQuery.isNotBlank() && hits.isEmpty()) {
                            Text(tr("No contacts match."), color = tk.muted, fontSize = 0.82.remSp, modifier = Modifier.padding(top = 0.3.rem))
                        }
                    }
                    Section(tr("Members")) {
                        // `.member`: name (a link), address (muted), a ghost ×.
                        for (m in members) {
                            Row(Modifier.fillMaxWidth().padding(vertical = 0.15.rem), verticalAlignment = Alignment.CenterVertically) {
                                Text(m.contact.displayName, color = tk.accent, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false).clickable { onOpen(m) })
                                Spacer(Modifier.width(0.7.rem))
                                Text(primaryAddress(m.contact), color = tk.muted, fontSize = 0.86.remSp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(0.7.rem))
                                TButton("", { co.launch { ContactsData.setMember(acc, g, m.contact.uid, false) } }, Btn.GHOST, icon = "close", iconSize = 15.dp,
                                    contentDescription = tr("Remove {name} from the group", "name" to m.contact.displayName))
                            }
                        }
                        if (members.isEmpty()) {
                            Text(tr("No members yet: search for contacts above, or use “Add to group” on a contact."), color = tk.muted, fontSize = 0.82.remSp)
                        }
                        if (unknown > 0) {
                            Text(
                                tn("{n} more member isn't in this account's contacts.", "{n} more members aren't in this account's contacts.", unknown),
                                color = tk.muted, fontSize = 0.82.remSp, modifier = Modifier.padding(top = 0.3.rem),
                            )
                        }
                    }
                }
            }
        }
    }
}
