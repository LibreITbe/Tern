package dev.tern.beta.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.calendar.*
import dev.tern.core.jmap.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import java.time.Instant
import java.time.ZoneId

/*
 * Free/busy in the event editor (port of `calendar_io::availability` + EventEditor.svelte's
 * strip): my busy time from the cache, each invitee's from `Principal/getAvailability`
 * (ids via shared accounts, or `Principal/query` when the admin allows it), else from
 * calendars they share with me; and the first time everyone known is free.
 */

/** One person's busy time; [known] false: Tern can't see their calendar. */
data class PersonBusy(val email: String, val known: Boolean, val busy: List<Busy>)

data class Availability(val people: List<PersonBusy>, val suggestion: Long?)

object AvailabilityData {
    private val app get() = TernApp.instance

    /** Principal ids by (account, address); null = can't be found. Kept for the session. */
    private val principals = mutableMapOf<Pair<String, String>, String?>()

    private fun parse(s: String?): JsonElement? = s?.let { runCatching { TernJson.parseToJsonElement(it) }.getOrNull() }

    private suspend fun ownAddresses(account: String): List<String> {
        val ids = app.db.mail().identities(account).mapNotNull { parse(it.data)?.obj()?.s("email")?.lowercase() }
        val user = app.db.accounts().get(account)?.username?.lowercase()
        return (ids + listOfNotNull(user)).distinct()
    }

    /** Busy periods from an account's cached events (declined ones by [own] don't count). */
    private suspend fun cachedBusy(account: String, own: List<String>, from: Long, to: Long): List<Busy> {
        val events = app.db.objects().list(account, "event").filter { !it.deleted }.mapNotNull { parse(it.data) }
        val cals = app.db.objects().list(account, "calendar").mapNotNull { parse(it.data) }
        return withContext(Dispatchers.Default) {
            busyFromEvents(events, cals, from, to) { e ->
                eventFromJson(e).participants.any { p -> p.email.lowercase() in own && p.status == ParticipationStatus.DECLINED }
            }
        }
    }

    /** Who's busy when, for an event in [account] with these attendees ([from, to): the strip). */
    suspend fun availability(account: String, attendees: List<String>, from: Long, to: Long, start: Long, duration: Long): Availability {
        val own = ownAddresses(account)
        val until = maxOf(to, start + 14 * 86_400)
        val people = mutableListOf(PersonBusy(own.firstOrNull() ?: "", true, cachedBusy(account, own, minOf(from, start), until)))
        val acc = app.db.accounts().get(account)
        val client = app.accounts.engine(account)?.client?.takeIf { acc?.sharedFrom == null && it.session != null }
        val shared = app.db.accounts().list().filter { it.sharedFrom == account }.associate { it.displayName.lowercase() to it }
        for (email in attendees.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it !in own }.distinct()) {
            val sharedAcc = shared[email]
            var busy: List<Busy>? = null
            if (client != null && client.supportsAvailability()) {
                val key = account to email
                val id = if (principals.containsKey(key)) principals[key] else {
                    val found = try {
                        // A shared account's id is its owner's principal id.
                        sharedAcc?.mailAccountId ?: client.findPrincipal(email)
                    } catch (e: JmapException.Rejected) {
                        null
                    } catch (e: JmapException) {
                        "" // offline for a moment: ask again next time
                    }
                    if (found != "") principals[key] = found
                    found?.takeIf { it.isNotEmpty() }
                }
                if (id != null) busy = runCatching { busyFromAvailability(client.availability(id, utcText(minOf(from, start)), utcText(until))) }.getOrNull()
            }
            // Offline (or no answer): calendars they share with me, from the cache.
            if (busy == null && sharedAcc != null) busy = cachedBusy(sharedAcc.key, listOf(email), minOf(from, start), until)
            people += PersonBusy(email, busy != null, busy.orEmpty())
        }
        val all = mergeBusy(people.flatMap { it.busy })
        val suggestion = withContext(Dispatchers.Default) { suggestSlot(all, start, maxOf(duration, 900)) }
        return Availability(people.map { p -> p.copy(busy = p.busy.filter { it.end > from && it.start < to }) }, suggestion)
    }
}

private const val FIRST_HOUR = 7
private const val LAST_HOUR = 21

/**
 * The availability strip under the invitees (EventEditor.svelte `.avail`): one row per
 * person over this phone's 07:00–21:00 of the event's day, the proposed time outlined,
 * and the suggestion with "Use this time".
 */
@Composable
internal fun AvailabilityStrip(account: String, attendees: List<String>, start: Long, end: Long, allDay: Boolean, onUse: (Long) -> Unit) {
    val tk = LocalTokens.current
    var avail by remember { mutableStateOf<Availability?>(null) }
    var loading by remember { mutableStateOf(false) }
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochSecond(start).atZone(zone).toLocalDate()
    val from = day.atTime(FIRST_HOUR, 0).atZone(zone).toEpochSecond()
    val to = day.atTime(LAST_HOUR, 0).atZone(zone).toEpochSecond()
    LaunchedEffect(account, attendees, start, end, allDay) {
        if (attendees.isEmpty() || allDay) { avail = null; return@LaunchedEffect }
        delay(400)
        loading = true
        avail = runCatching { AvailabilityData.availability(account, attendees, from, to, start, maxOf(end - start, 900)) }.getOrNull()
        loading = false
    }
    val a = avail
    if (a == null) {
        if (loading && attendees.isNotEmpty() && !allDay) Text(tr("Checking availability…"), color = tk.muted, fontSize = 0.85.remSp)
        return
    }
    val span = (to - from).toFloat()
    fun pct(t: Long) = ((t - from) / span).coerceIn(0f, 1f)
    Column(Modifier.fillMaxWidth().padding(vertical = 0.4.rem), verticalArrangement = Arrangement.spacedBy(0.3.rem)) {
        // Hour ticks.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(5.rem))
            BoxWithConstraints(Modifier.weight(1f).height(0.9.rem)) {
                val w = maxWidth
                for (h in FIRST_HOUR..LAST_HOUR step 2) {
                    Text("$h", fontSize = 9.sp, color = tk.muted, modifier = Modifier.offset(x = w * pct(from + (h - FIRST_HOUR) * 3600L) - 4.dp))
                }
            }
        }
        a.people.forEachIndexed { i, p ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                Text(if (i == 0) tr("You") else p.email, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 0.85.remSp, modifier = Modifier.width(4.5.rem))
                BoxWithConstraints(
                    Modifier.weight(1f).height(1.1.rem).clip(RoundedCornerShape(4.dp)).background(tk.fg.copy(alpha = 0.06f))
                        .drawBehind {
                            if (!p.known) {
                                // Hatched: unknown.
                                var x = -size.height
                                while (x < size.width) {
                                    drawLine(tk.border, Offset(x, size.height), Offset(x + size.height, 0f), 1.dp.toPx())
                                    x += 7.dp.toPx()
                                }
                            }
                        },
                ) {
                    val w = maxWidth
                    if (p.known) for (b in p.busy) {
                        Box(Modifier.offset(x = w * pct(b.start)).width(w * (pct(b.end) - pct(b.start))).fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp)).background(tk.accent.copy(alpha = 0.55f)))
                    } else Text(tr("availability unknown"), fontSize = 9.8.sp, color = tk.muted, modifier = Modifier.align(Alignment.CenterStart).padding(start = 0.4.rem))
                    Box(Modifier.offset(x = w * pct(start)).width((w * (pct(end) - pct(start))).coerceAtLeast(2.dp)).fillMaxHeight()
                        .border(2.dp, tk.fg, RoundedCornerShape(4.dp)))
                }
            }
        }
        val s = a.suggestion
        when {
            s == null -> Text(tr("No time in the next two weeks (working hours) when everyone is free."), color = tk.muted, fontSize = 0.85.remSp)
            s == start -> Text(tr("Everyone whose calendar Tern can see is free then."), color = tk.muted, fontSize = 0.85.remSp)
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                val label = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", I18n.locale).format(Instant.ofEpochSecond(s).atZone(zone))
                Text(tr("Everyone is free from {time}.", "time" to label), color = tk.muted, fontSize = 0.85.remSp, modifier = Modifier.weight(1f, fill = false))
                Ghost(tr("Use this time")) { onUse(s) }
            }
        }
        if (a.people.any { !it.known }) {
            Text(tr("Tern can't see some people's calendars (on other servers, or when your server doesn't let Tern look people up)."), color = tk.muted, fontSize = 0.85.remSp)
        }
    }
}
