package dev.tern.beta.today

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.compose.ComposeExtras
import dev.tern.beta.ui.*
import dev.tern.core.calendar.birthdayDays
import dev.tern.core.contact.Contact
import dev.tern.core.contact.contactFromCard
import dev.tern.core.jmap.ComingBack
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.comingBack
import dev.tern.core.misc.CardKind
import dev.tern.core.misc.SmartCard
import dev.tern.core.model.Address
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// Today's additions (TodayArriving / TodayBack / TodayBirthdays / FocusTime .svelte):
// each card loads its own data and hides itself when there is nothing for today.

private const val DAY = 86_400L

/** A compact Today row: title + a time on the right, a line under it. */
@Composable
private fun TodayLine(title: String, side: String, sub: String, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(tk.radiusSm)).clickable(onClick = onClick).padding(horizontal = 0.4.rem, vertical = 0.4.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (side.isNotEmpty()) Text(side, color = tk.accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            }
            if (sub.isNotEmpty()) Text(sub, color = tk.muted, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.let { Spacer(Modifier.width(8.dp)); it() }
    }
}

// --- Arriving today ---------------------------------------------------------------------

private class Arriving(val entry: OrderEntry, val card: SmartCard, val what: String, val checkout: Boolean)

private fun dayOf(iso: String?): LocalDate? {
    iso ?: return null
    if (!iso.contains('T')) return runCatching { LocalDate.parse(iso.take(10)) }.getOrNull()
    return runCatching { java.time.OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate() }.getOrNull()
        ?: runCatching { java.time.LocalDateTime.parse(iso).toLocalDate() }.getOrNull()
}

private fun timeOf(iso: String?): String {
    if (iso == null || !iso.contains('T')) return ""
    val t = runCatching { java.time.OffsetDateTime.parse(iso).toEpochSecond() }.getOrNull()
        ?: runCatching { java.time.LocalDateTime.parse(iso).atZone(ZoneId.systemDefault()).toEpochSecond() }.getOrNull()
        ?: return ""
    return timeLabel(t)
}

private fun arrivingLabel(kind: CardKind?, end: Boolean): String = when (kind) {
    CardKind.PARCEL -> tr("Parcel arrives")
    CardKind.ORDER -> tr("Delivery")
    CardKind.FLIGHT -> tr("Flight")
    CardKind.TRAIN -> tr("Train")
    CardKind.BUS -> tr("Bus")
    CardKind.HOTEL -> if (end) tr("Hotel check-out") else tr("Hotel check-in")
    CardKind.RENTAL_CAR -> if (end) tr("Return the car") else tr("Pick up the car")
    CardKind.RESTAURANT -> tr("Restaurant")
    CardKind.EVENT -> tr("Event")
    null -> tr("Today")
}

/** Parcels and orders due today (their delivery window), trips starting today, check-outs. */
@Composable
internal fun ArrivingTodayCard(nav: Nav) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(emptyList<OrderEntry>()) }
    suspend fun load() {
        entries = withContext(Dispatchers.Default) { runCatching { OrdersData.all() }.getOrDefault(emptyList()) }
        // Newer order mail (≤ every 10 minutes per account), then show what changed.
        val changed = withContext(Dispatchers.IO) { Db.ownAccounts().map { runCatching { OrdersData.refresh(it) }.getOrDefault(false) }.any { it } }
        if (changed) entries = withContext(Dispatchers.Default) { runCatching { OrdersData.all() }.getOrDefault(emptyList()) }
    }
    LaunchedEffect(Unit) { load() }
    OnSynced { load() }
    val today = LocalDate.now()
    val items = remember(entries) {
        val out = ArrayList<Arriving>()
        for (e in entries) for (c in e.cards) {
            val delivery = c.kind == CardKind.PARCEL || c.kind == CardKind.ORDER
            val from = dayOf(c.start) ?: if (delivery) dayOf(c.end) else null
            val until = if (delivery) dayOf(c.end) ?: from else from
            if (from != null && until != null && !today.isBefore(from) && !today.isAfter(until)) out += Arriving(e, c, arrivingLabel(c.kind, false), false)
            else if ((c.kind == CardKind.HOTEL || c.kind == CardKind.RENTAL_CAR) && dayOf(c.end) == today) out += Arriving(e, c, arrivingLabel(c.kind, true), true)
        }
        out.sortedBy { (if (it.checkout) it.card.end else it.card.start ?: it.card.end).orEmpty() }.take(8)
    }
    if (items.isEmpty()) return
    val tk = LocalTokens.current
    TodayCard(tr("Arriving today"), "truck") {
        for (i in items) {
            val c = i.card
            val route = if (c.from != null && c.to != null) "${c.from} → ${c.to}" else c.location ?: c.provider ?: ""
            TodayLine(
                i.what + (c.title?.let { " · $it" } ?: ""),
                timeOf(if (i.checkout || c.start == null) c.end else c.start),
                listOf(route, c.reference ?: c.trackingNumber ?: "").filter { it.isNotBlank() }.joinToString(" · ").ifBlank { i.entry.subject },
                trailing = c.trackingUrl?.let { url ->
                    {
                        Text(
                            tr("Track"), color = tk.accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(tk.accentSoft)
                                .clickable { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                },
            ) { nav.openMail(i.entry.account, i.entry.emailId, i.entry.threadId) }
        }
    }
}

// --- Back today -------------------------------------------------------------------------

/** Snoozed mail that comes back later today and mail scheduled to go out today (online). */
@Composable
internal fun BackTodayCard(nav: Nav) {
    var rows by remember { mutableStateOf(emptyList<Pair<String, ComingBack>>()) }
    suspend fun load() {
        val now = nowSecs()
        val end = startOfToday() + DAY
        val app = TernApp.instance
        rows = withContext(Dispatchers.IO) {
            Db.ownAccounts().flatMap { account ->
                val engine = app.accounts.engine(account) ?: return@flatMap emptyList()
                runCatching { engine.client.comingBack(now, end) }.getOrDefault(emptyList()).map { account to it }
            }.sortedBy { it.second.at }
        }
    }
    LaunchedEffect(Unit) { load() }
    OnSynced { load() }
    if (rows.isEmpty()) return
    TodayCard(tr("Back today"), "snooze") {
        for ((account, r) in rows) {
            TodayLine(
                r.subject.ifBlank { tr("(no subject)") }, timeLabel(r.at),
                if (r.kind == "snoozed") tr("Snoozed · from {name}", "name" to r.from.joinToString(", ") { it.display })
                else tr("Goes out · to {name}", "name" to r.to.joinToString(", ") { it.display }),
            ) { nav.openMail(account, r.emailId, r.threadId) }
        }
    }
}

// --- Birthdays --------------------------------------------------------------------------

private class BirthdayRow(val account: String, val contactId: String, val name: String, val date: LocalDate, val age: Int?)

/** Contacts with a birthday today or in the coming six days; tap = write with a greeting. */
@Composable
internal fun BirthdaysCard(nav: Nav) {
    val snap by CalendarData.snapshot.collectAsState()
    val from = startOfToday()
    val rows = remember(snap.birthdays) {
        snap.birthdays.distinctBy { "${it.name}|${it.month}|${it.day}" }.flatMap { p ->
            birthdayDays(p.year, p.month, p.day, from, from + 7 * DAY).map { BirthdayRow(p.account, p.contactId, p.name, it.date, it.age) }
        }.sortedBy { it.date }.take(6)
    }
    if (rows.isEmpty()) return
    val today = LocalDate.now()
    val scope = rememberCoroutineScope()
    TodayCard(tr("Birthdays"), "cake") {
        for (r in rows) {
            val whenText = when (r.date) {
                today -> tr("Today")
                today.plusDays(1) -> tr("Tomorrow")
                else -> r.date.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, I18n.locale)
            }
            TodayLine(r.name, whenText, (r.age?.takeIf { it > 0 }?.let { tn("Turns {n}", "Turns {n}", it) + " · " } ?: "") + tr("Write to them")) {
                scope.launch {
                    val c = contactOf(r.account, r.contactId)
                    val email = c?.emails?.firstOrNull()?.value
                    if (c == null || email == null) nav.toast(tr("{name} has no email address in your contacts.", "name" to r.name))
                    else {
                        val first = c.given.ifBlank { r.name }.split(" ").first()
                        nav.compose(r.account, listOf(Address(r.name, email)), "", tr("Happy birthday, {name}!", "name" to first) + "\n\n")
                    }
                }
            }
        }
    }
}

/** The contact behind a birthday (pending edit first, else the server card), from the cache. */
private suspend fun contactOf(account: String, id: String): Contact? = withContext(Dispatchers.IO) {
    val r = TernApp.instance.db.objects().get(account, "contact", id) ?: return@withContext null
    r.pending?.let { runCatching { TernJson.decodeFromString(Contact.serializer(), it) }.getOrNull() }
        ?: r.data?.let { runCatching { contactFromCard(TernJson.parseToJsonElement(it) as JsonObject) }.getOrNull() }
}

// --- Focus time -------------------------------------------------------------------------

/**
 * When several things need you and the calendar has a free hour (or half hour) today,
 * offer to block it: the event editor opens prefilled, nothing is saved without you.
 */
@Composable
internal fun FocusTimeCard(waiting: Int, nav: Nav) {
    val tk = LocalTokens.current
    val today = LocalDate.now().toString()
    var dismissed by remember { mutableStateOf(true) }
    var slot by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    LaunchedEffect(Unit) {
        dismissed = Db.strings(FOCUS_DISMISSED).firstOrNull() == today
        for (minutes in listOf(60L, 30L)) {
            val at = runCatching { ComposeExtras.freeTimes(minutes * 60, 1) }.getOrDefault(emptyList()).firstOrNull() ?: continue
            if (Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()).toLocalDate().toString() != today) continue
            slot = at to at + minutes * 60
            break
        }
    }
    val s = slot
    if (s == null || waiting < 3 || dismissed) return
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(tk.radius)
    Row(
        Modifier.fillMaxWidth().padding(bottom = 1.rem).clip(shape)
            .background(lerp(tk.surface, tk.accent, 0.08f)).border(1.dp, lerp(tk.border, tk.accent, 0.35f), shape)
            .padding(horizontal = 0.9.rem, vertical = 0.75.rem),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(tk.accentSoft), contentAlignment = Alignment.Center) {
            TernIcon("target", null, size = 18.dp, tint = tk.accent)
        }
        Spacer(Modifier.width(0.7.rem))
        Column(Modifier.weight(1f)) {
            Text(tr("You're free {from}–{to}", "from" to timeLabel(s.first), "to" to timeLabel(s.second)), fontWeight = FontWeight.Bold)
            Text(tr("{n} things are waiting for you. Block the time to handle them?", "n" to waiting), color = tk.muted, fontSize = 13.sp)
            Row(Modifier.padding(top = 0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                PrimaryButton(tr("Block this time")) {
                    ShellRequests.event.value = EventHint(
                        tr("Focus time: answer mail"), tr("Blocked from Today in Tern: {n} things were waiting for you.", "n" to waiting),
                        s.first, s.second, false,
                    )
                    nav.module(Module.CALENDAR)
                }
                Spacer(Modifier.width(6.dp))
                Ghost(tr("Not today")) {
                    dismissed = true
                    scope.launch { Db.putStrings(FOCUS_DISMISSED, listOf(today)) }
                }
            }
        }
    }
}

private const val FOCUS_DISMISSED = "today:focusDismissed"
