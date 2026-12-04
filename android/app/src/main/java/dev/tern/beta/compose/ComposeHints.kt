package dev.tern.beta.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.today.SpaceOverview
import dev.tern.beta.today.SpacesData
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.Team
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.hex
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.remSp
import dev.tern.beta.ui.tn
import dev.tern.beta.ui.tr
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Overviews asked recently (the composer asks on every recipient change): SpaceHint.svelte's cache. */
private val overviewCache = HashMap<String, Pair<Long, SpaceOverview>>()

private val ADDRESS = Regex("""[^\s<>,;"()]+@[^\s<>,;"()]+\.[a-z]{2,}""", RegexOption.IGNORE_CASE)

/**
 * A quiet line when a recipient belongs to a space (SpaceHint.svelte): what's open with them
 * (waiting for your answer, the next meeting, last contact). Cache only.
 */
@Composable
internal fun SpaceHint(text: String, onOpen: ((String) -> Unit)? = null) {
    val tk = LocalTokens.current
    val emails = remember(text) { ADDRESS.findAll(text).map { it.value.lowercase() }.toList() }
    val spaces = remember(emails) {
        Prefs.current.spaces.filter { s -> emails.any { s.matches(it) } }.take(2)
    }
    var overviews by remember { mutableStateOf<Map<String, SpaceOverview>>(emptyMap()) }
    LaunchedEffect(spaces.map { it.id }) {
        delay(400)
        for (s in spaces) {
            val hit = overviewCache[s.id]
            val o = if (hit != null && System.currentTimeMillis() - hit.first < 120_000) hit.second
            else runCatching { SpacesData.overview(s) }.getOrNull()?.also { overviewCache[s.id] = System.currentTimeMillis() to it } ?: continue
            overviews = overviews + (s.id to o)
        }
    }
    for (s in spaces) {
        val o = overviews[s.id] ?: continue
        val color = if (s.color.isNotEmpty()) hex(s.color) else tk.accent
        Row(
            Modifier.padding(horizontal = 1.25.rem, vertical = 0.25.rem).fillMaxWidth()
                .clip(RoundedCornerShape(tk.radius / 2)).background(color.copy(alpha = 0.09f))
                .padding(horizontal = 0.6.rem, vertical = 0.3.rem),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.45.rem),
        ) {
            Box(Modifier.size(0.55.rem * 1f).clip(CircleShape).background(color))
            // The name opens the space (SpaceHint.svelte `onOpenSpace`).
            Text(s.name, color = tk.fg, fontWeight = FontWeight.Bold, fontSize = 0.85.remSp, maxLines = 1,
                modifier = if (onOpen == null) Modifier else Modifier.clip(RoundedCornerShape(4.dp))
                    .clickable(onClickLabel = tr("Open the space")) { onOpen(s.id) }
                    .semantics { contentDescription = tr("Open the space") + ": " + s.name })
            Text(facts(o).joinToString(" · ").ifEmpty { tr("nothing open") }, color = tk.muted, fontSize = 0.85.remSp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun facts(o: SpaceOverview): List<String> {
    val now = System.currentTimeMillis() / 1000
    val out = mutableListOf<String>()
    if (o.waiting.isNotEmpty()) out += tn("{n} waiting for your answer", "{n} waiting for your answer", o.waiting.size)
    o.meetings.map { it.occ }.filter { it.endUtc > now }.minByOrNull { it.startUtc }?.let { m ->
        val z = Instant.ofEpochSecond(m.startUtc).atZone(ZoneId.systemDefault())
        val day = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, "EEEdMMM"), I18n.locale).format(z)
        val time = if (m.allDay) "" else " " + DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(I18n.locale).format(z)
        out += tr("meeting {when}", "when" to day + time)
    }
    o.last?.let { last ->
        val d = ((now - last) / 86_400).toInt()
        out += if (d == 0) tr("last contact today") else tn("last contact {n} day ago", "last contact {n} days ago", d)
    }
    return out
}

/**
 * Someone else started replying to this conversation (a fresh `$tern-replying:` mark from a
 * colleague in a shared folder): Composer.svelte's `collision` banner.
 */
@Composable
internal fun CollisionBanner(account: String, threadId: String?) {
    if (threadId == null) return
    val tk = LocalTokens.current
    val app = TernApp.instance
    val other by produceState<Pair<String, Long>?>(null, account, threadId) {
        val labels = app.db.mail().threadEmails(account, threadId).flatMap { it.labels.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
        value = Team.replyingBy(labels, Team.ownLogins())
    }
    val (who, at) = other ?: return
    val minutes = maxOf(1, Math.round((System.currentTimeMillis() / 1000 - at) / 60.0).toInt())
    val amber = hex("#d97706")
    Row(
        Modifier.padding(horizontal = 1.25.rem, vertical = 0.3.rem).fillMaxWidth()
            .clip(RoundedCornerShape(tk.radius / 2)).background(amber.copy(alpha = 0.12f))
            .border(1.dp, amber.copy(alpha = 0.5f), RoundedCornerShape(tk.radius / 2))
            .padding(horizontal = 0.75.rem, vertical = 0.5.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem),
    ) {
        TernIcon("contacts", null, size = 17.dp, tint = amber)
        Text(
            tr("{name} started replying to this {n} minutes ago. Check with them before you send.", "name" to who, "n" to minutes),
            color = tk.fg, fontSize = 0.9.remSp,
        )
    }
}
