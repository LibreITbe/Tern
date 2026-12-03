package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.filters.MaskedAddress
import dev.tern.core.filters.maskedAddress
import dev.tern.core.filters.tagFor
import dev.tern.core.jmap.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.SecureRandom

/*
 * Settings › Filters › Masked addresses (port of MaskedAddresses.svelte). On Stalwart the
 * server makes them (x:MaskedEmail; switched off = not delivered); the older you+tag@…
 * ones (a filter-script block: switched off = Trash) are listed while there are any.
 * Online only.
 */

/** The address masked +tag addresses are made from: the identity matching the login, else the first. */
private suspend fun baseAddress(key: String): String? {
    val login = TernApp.instance.db.accounts().get(key)?.username?.trim()?.lowercase() ?: ""
    val ids = TernApp.instance.db.mail().identities(key).mapNotNull {
        runCatching { TernJson.decodeFromString<dev.tern.core.model.Identity>(it.data) }.getOrNull()
    }
    val base = (ids.firstOrNull { it.email.equals(login, true) } ?: ids.firstOrNull())?.email?.lowercase() ?: login
    return base.takeIf { it.contains('@') }
}

private fun randomSuffix(): String {
    val chars = "abcdefghjkmnpqrstuvwxyz23456789"
    val r = SecureRandom()
    return (1..5).map { chars[r.nextInt(chars.length)] }.joinToString("")
}

/** Changes the masked (+tag) list stored in the filters and saves them. */
private suspend fun updateTags(key: String, change: (List<MaskedAddress>) -> List<MaskedAddress>): List<MaskedAddress> =
    online(key) { e ->
        val f = e.client.loadFilters().filters
        e.client.saveFiltersWith(f.copy(masked = change(f.masked)), ownAddresses(key, e), knownPeople(key)).masked
    }.also { TernApp.instance.accounts.wake(key) }

@Composable
internal fun MaskedSection(key: String, stalwart: Boolean) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var server by remember(key) { mutableStateOf<List<MaskedEmail>?>(null) }
    var tags by remember(key) { mutableStateOf<List<MaskedAddress>?>(null) }
    var base by remember(key) { mutableStateOf<String?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(key) {
        try {
            base = baseAddress(key)
            val (s, t) = online(key) { e ->
                val list = if (stalwart) e.client.maskedEmails() else null
                list to e.client.loadFilters().filters.masked
            }
            server = s
            tags = t.sortedByDescending { it.created }
        } catch (e: Exception) {
            error = errorText(e)
        }
    }
    LaunchedEffect(copied) { if (copied != null) { delay(2000); copied = null } }

    fun run(op: suspend () -> Unit) {
        busy = true; error = null
        scope.launch {
            try { op() } catch (e: Exception) { error = errorText(e) } finally { busy = false }
        }
    }

    H3(tr("Masked addresses"))
    Hint(
        if (stalwart) tr("Give every website or newsletter its own address, made by your mail server. Mail to it arrives in your inbox as usual, and you see who passed it on. If one starts getting spam, switch it off: mail to it is then no longer delivered.")
        else tr("Give every website or newsletter its own address. Mail to it arrives in your inbox as usual, and you see who passed it on. If one starts getting spam, switch it off: its mail then goes to Trash."),
    )
    ErrorLine(error)
    val ready = if (stalwart) server != null else tags != null
    if (!ready) {
        if (error == null) Hint(tr("Loading…"))
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Field(note, { if (it.length <= 80) note = it }, Modifier.weight(1f), placeholder = tr("What is it for? (e.g. Webshop)"))
        Btn(tr("Create"), {
            val n = note.trim()
            run {
                if (stalwart) {
                    online(key) { e ->
                        e.client.createMaskedEmail(n, null, null)
                        server = e.client.maskedEmails()
                    }
                } else {
                    tags = updateTags(key) { list ->
                        var tag = tagFor(n, randomSuffix())
                        while (list.any { it.tag == tag }) tag = tagFor(n, randomSuffix())
                        list + MaskedAddress(tag, n, System.currentTimeMillis() / 1000, false)
                    }.sortedByDescending { it.created }
                }
                note = ""
            }
        }, enabled = !busy && note.isNotBlank(), icon = "plus")
    }
    if (!stalwart) base?.let { Hint(tr("Addresses look like {example}.", "example" to it.replace("@", "+webshop-k7x2m@")), Modifier.padding(top = 6.dp)) }
    Spacer(Modifier.height(8.dp))
    if (stalwart) {
        server.orEmpty().forEach { m ->
            MaskedRow(
                title = m.description.ifBlank { m.email }, address = m.email,
                sub = if (m.enabled) tr("Made {date}", "date" to fmtDate(m.createdAt)) else tr("Switched off: mail to it isn't delivered"),
                on = m.enabled, busy = busy, copied = copied == m.id,
                onCopy = { copyText(context, m.email); copied = m.id },
                onSwitch = { v -> run { online(key) { e -> e.client.setMaskedEnabled(m.id, v); server = e.client.maskedEmails() } } },
                confirming = confirmRemove == m.id,
                onRemove = { confirmRemove = m.id },
                onConfirm = { confirmRemove = null; run { online(key) { e -> e.client.deleteMaskedEmail(m.id); server = e.client.maskedEmails() } } },
                onCancel = { confirmRemove = null },
            )
        }
        if (confirmRemove != null) Hint(tr("Deleting an address also stops its mail, for good."))
    }
    val older = tags.orEmpty()
    if (older.isNotEmpty() && base != null) {
        if (stalwart) {
            H4(tr("Older addresses (+tag)"))
            Hint(tr("They keep working. Switched off, their mail goes to Trash."))
        }
        older.forEach { m ->
            val address = maskedAddress(base!!, m.tag) ?: m.tag
            MaskedRow(
                title = m.note.ifBlank { m.tag }, address = address,
                sub = if (m.blocked) tr("Switched off: its mail goes to Trash") else tr("Made {date}", "date" to fmtDate(java.time.Instant.ofEpochSecond(m.created).toString())),
                on = !m.blocked, busy = busy, copied = copied == m.tag,
                onCopy = { copyText(context, address); copied = m.tag },
                onSwitch = { v -> run { tags = updateTags(key) { l -> l.map { if (it.tag == m.tag) it.copy(blocked = !v) else it } }.sortedByDescending { it.created } } },
                confirming = false,
                onRemove = { run { tags = updateTags(key) { l -> l.filter { it.tag != m.tag } }.sortedByDescending { it.created } } },
                onConfirm = {}, onCancel = {},
            )
        }
        Hint(tr("Removing an address from this list doesn't stop its mail; switch it off for that."))
    }
}

@Composable
private fun MaskedRow(
    title: String,
    address: String,
    sub: String,
    on: Boolean,
    busy: Boolean,
    copied: Boolean,
    onCopy: () -> Unit,
    onSwitch: (Boolean) -> Unit,
    confirming: Boolean,
    onRemove: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).alpha(if (on) 1f else 0.7f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, color = tk.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(address, color = tk.fg, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(sub, color = tk.muted, style = MaterialTheme.typography.bodySmall)
            }
            TernSwitch(on, onSwitch, enabled = !busy)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(if (copied) tr("Copied") else tr("Copy"), onCopy, kind = Kind.GHOST, small = true, icon = "copy")
            if (confirming) {
                Btn(tr("Delete"), onConfirm, kind = Kind.DANGER, small = true, enabled = !busy)
                Btn(tr("Cancel"), onCancel, kind = Kind.SECONDARY, small = true)
            } else {
                Btn(tr("Remove"), onRemove, kind = Kind.GHOST, small = true, icon = "close", enabled = !busy)
            }
        }
    }
}
