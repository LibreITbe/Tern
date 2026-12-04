package dev.tern.beta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.settings.Prefs
import dev.tern.core.settings.Space

/** The first space (in the user's order) one of `addresses` belongs to (spacematch.ts `spaceFor`). */
fun spaceFor(addresses: List<String>): Space? {
    val spaces = Prefs.current.spaces
    if (spaces.isEmpty()) return null
    for (a in addresses) spaces.firstOrNull { it.matches(a) }?.let { return it }
    return null
}

/** Opens a space's page (Today › Spaces) from mail. */
object SpaceOpen {
    fun open(nav: Nav, id: String) {
        dev.tern.beta.today.SpaceNav.pending.value = id
        nav.module(Module.TODAY)
    }
}

/** A space in a list row: an outlined chip with a dot (MessageList `.space-chip`; labels are filled). */
@Composable
fun SpaceRowChip(space: Space) {
    val tk = LocalTokens.current
    val c = if (space.color.isNotEmpty()) hex(space.color) else tk.accent
    Row(
        Modifier.widthIn(max = 8.rem).border(1.dp, c.copy(alpha = 0.45f), RoundedCornerShape(50)).padding(horizontal = 0.45.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(c))
        Spacer(Modifier.width(4.dp))
        Text(space.name, fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, color = lerp(tk.fg, c, 0.7f),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The conversation's space in the reader (Reader.svelte `.space-chip`): tap opens the space. */
@Composable
fun SpaceReaderChip(space: Space, onOpen: (() -> Unit)?) {
    val tk = LocalTokens.current
    val c = if (space.color.isNotEmpty()) hex(space.color) else tk.accent
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = 0.08f))
            .border(1.dp, c.copy(alpha = 0.5f), RoundedCornerShape(50))
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(horizontal = 0.6.rem, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TernIcon("compass", if (onOpen != null) tr("Open the space") else null, size = 12.dp, tint = lerp(tk.fg, c, 0.7f))
        Spacer(Modifier.width(5.dp))
        Text(space.name, fontSize = 0.78.remSp, fontWeight = FontWeight(650), color = lerp(tk.fg, c, 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Own addresses (identities + logins), loaded once and shared by every list row. */
object OwnAddressCache {
    val value = kotlinx.coroutines.flow.MutableStateFlow<Set<String>?>(null)
    private val loading = java.util.concurrent.atomic.AtomicBoolean(false)
    suspend fun ensure() {
        if (value.value != null || !loading.compareAndSet(false, true)) return
        value.value = runCatching { dev.tern.beta.compose.Drafts.ownAddresses().map { it.lowercase() }.toSet() }.getOrNull()
        loading.set(false)
    }
}

/** The space of a list row: the sender's, or the recipients' for outgoing mail (MessageList `outgoing`). */
@Composable
fun rowSpace(from: List<String>, to: List<String>, outgoing: Boolean): Space? {
    if (Prefs.current.spaces.isEmpty()) return null
    val mine = ownAddresses()
    val out = outgoing || from.any { it.lowercase() in mine }
    return spaceFor(if (out) to else from)
}

/** Conversations with a note ("account|threadId"), for the list rows' note marker. */
object NotesIndex {
    val value = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    suspend fun reload() {
        value.value = runCatching { dev.tern.beta.today.Notes.all().map { it.account + "|" + it.threadId }.toSet() }.getOrDefault(value.value)
    }
}

/** Keeps [NotesIndex] current while a list is on screen. */
@Composable
fun rememberNotesIndex(): Set<String> {
    val v by NotesIndex.value.collectAsState()
    androidx.compose.runtime.LaunchedEffect(Unit) {
        dev.tern.beta.today.Notes.changed.collect { NotesIndex.reload() }
    }
    return v
}

/** My own addresses for the row chips (empty until loaded). */
@Composable
fun ownAddresses(): Set<String> {
    val own by OwnAddressCache.value.collectAsState()
    androidx.compose.runtime.LaunchedEffect(Unit) { OwnAddressCache.ensure() }
    return own.orEmpty()
}
