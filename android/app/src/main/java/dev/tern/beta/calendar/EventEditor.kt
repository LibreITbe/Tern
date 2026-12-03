package dev.tern.beta.calendar

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.*
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.time.*
import java.time.temporal.ChronoUnit

private val ALERTS = listOf(0L, 5, 10, 15, 30, 60, 120, 1440, 10080)
private val WEEKDAYS = listOf("mo", "tu", "we", "th", "fr", "sa", "su")

private fun alertLabel(m: Long): String = when {
    m == 0L -> tr("At the start")
    m % 10080 == 0L -> tn("{n} week before", "{n} weeks before", (m / 10080).toInt())
    m % 1440 == 0L -> tn("{n} day before", "{n} days before", (m / 1440).toInt())
    m % 60 == 0L -> tn("{n} hour before", "{n} hours before", (m / 60).toInt())
    else -> tn("{n} minute before", "{n} minutes before", m.toInt())
}

/** A new video room on the user's Jitsi server (`ui/src/meeting.ts newMeetingUrl`). */
internal fun newMeetingUrl(server: String): String {
    val base = server.ifBlank { "https://meet.jit.si" }.trimEnd('/')
    val letters = "abcdefghijkmnpqrstuvwxyz"
    val rnd = SecureRandom()
    val room = StringBuilder()
    while (room.length < 16) {
        val b = rnd.nextInt(256)
        if (b < 240) room.append(letters[b % 24])
    }
    return "$base/Tern${room[0].uppercaseChar()}${room.substring(1)}"
}

private val EMAIL = Regex("[^\\s<>,;\"]+@[^\\s<>,;\"]+\\.[^\\s<>,;\"]+")

/** The event editor (EventEditor.svelte), full screen on phones. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EventEditor(sc: CalScreen.Edit, snap: CalSnapshot, nav: Nav, onDone: () -> Unit) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val ev = sc.event
    val isNew = sc.base == null
    val zoneId = if (ev.allDay) ZoneId.systemDefault().id else (ev.timeZone ?: ZoneId.systemDefault().id)

    val start0 = runCatching { LocalDateTime.parse(ev.start.take(19)) }.getOrElse { LocalDateTime.now().truncatedTo(ChronoUnit.HOURS).plusHours(1) }
    var title by remember { mutableStateOf(ev.title) }
    var allDay by remember { mutableStateOf(ev.allDay) }
    var start by remember { mutableStateOf(start0) }
    var end by remember {
        mutableStateOf(if (ev.allDay) start0.plusSeconds(ev.durationSecs.coerceAtLeast(86400)).minusDays(1) else start0.plusSeconds(ev.durationSecs))
    }
    val rec = ev.recurrence
    var repeat by remember { mutableStateOf(rec?.frequency ?: "none") }
    var interval by remember { mutableStateOf((rec?.interval ?: 1).toString()) }
    var byDay by remember { mutableStateOf(rec?.byDay ?: emptyList()) }
    var ends by remember { mutableStateOf(when { rec?.count != null -> "after"; rec?.until != null -> "on"; else -> "never" }) }
    var until by remember { mutableStateOf(rec?.until?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: start0.toLocalDate().plusMonths(3)) }
    var count by remember { mutableStateOf((rec?.count ?: 10).toString()) }
    var location by remember { mutableStateOf(ev.location) }
    var videoCall by remember { mutableStateOf(ev.videoCall) }
    var description by remember { mutableStateOf(ev.description) }
    var participants by remember { mutableStateOf(ev.participants) }
    var invite by remember { mutableStateOf("") }
    var alerts by remember { mutableStateOf(ev.alerts.map { it.minutesBefore }) }
    var busy by remember { mutableStateOf(ev.busy || isNew) }
    var notify by remember { mutableStateOf(true) }
    var target by remember { mutableStateOf(sc.calendarId ?: ev.calendarIds.firstOrNull() ?: "") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }

    val writable = snap.calendars.filter { it.cal.mayWrite && it.account == sc.account || (isNew && it.cal.mayWrite) }
    var account by remember { mutableStateOf(sc.account) }

    fun pickDate(d: LocalDate, set: (LocalDate) -> Unit) {
        DatePickerDialog(context, { _, y, m, day -> set(LocalDate.of(y, m + 1, day)) }, d.year, d.monthValue - 1, d.dayOfMonth).show()
    }
    fun pickTime(t: LocalTime, set: (LocalTime) -> Unit) {
        TimePickerDialog(context, { _, h, min -> set(LocalTime.of(h, min)) }, t.hour, t.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
    }

    fun callLine(url: String) = tr("Join the video call: {url}", "url" to url)
    fun addCall() {
        val url = newMeetingUrl(Prefs.current.videoServer)
        videoCall = url
        val line = callLine(url)
        description = if (description.isBlank()) line else description.trimEnd() + "\n\n" + line
    }
    fun removeCall() {
        val old = videoCall
        videoCall = ""
        if (old.isNotEmpty()) description = description.lines().filterNot { it.contains(old) }.joinToString("\n").trim()
    }
    fun addInvitees() {
        val found = EMAIL.findAll(invite).map { it.value.trim('.', ' ') }.toList()
        val known = participants.map { it.email.lowercase() }.toSet()
        participants = participants + found.filter { it.lowercase() !in known }.distinctBy { it.lowercase() }.map { Participant(name = "", email = it) }
        invite = ""
    }

    fun save() {
        if (invite.isNotBlank()) addInvitees()
        val s = if (allDay) start.toLocalDate().atStartOfDay() else start
        val e = if (allDay) end.toLocalDate().plusDays(1).atStartOfDay() else end
        if (e.isBefore(s)) { error = tr("The event ends before it starts."); return }
        val recurrence = if (ev.recurrenceCustom || sc.recurrenceId != null) ev.recurrence else when (repeat) {
            "none" -> null
            else -> Recurrence(
                frequency = repeat,
                interval = interval.toIntOrNull()?.coerceIn(1, 99) ?: 1,
                count = if (ends == "after") count.toIntOrNull()?.coerceIn(1, 999) else null,
                until = if (ends == "on") until.toString() else null,
                byDay = if (repeat == "weekly") WEEKDAYS.filter { it in byDay } else emptyList(),
            )
        }
        // Inviting people to an event that had none: I'm the organizer.
        val people = if (!isNew && ev.participants.isEmpty() && participants.isNotEmpty()) {
            val me = CalendarData.ownEmail(sc.account)
            if (me != null) listOf(Participant(name = "", email = me, role = Role.OWNER, status = ParticipationStatus.ACCEPTED)) + participants else participants
        } else participants
        val edited = ev.copy(
            title = title, allDay = allDay, start = s.format(LOCAL), timeZone = if (allDay) null else zoneId,
            durationSecs = ChronoUnit.SECONDS.between(s, e), recurrence = recurrence, location = location, videoCall = videoCall,
            description = description, participants = people,
            alerts = alerts.mapIndexed { i, m -> Alert(ev.alerts.getOrNull(i)?.key, m) }, busy = busy,
            calendarIds = if (target.isNotEmpty()) listOf(target) else ev.calendarIds,
        )
        saving = true; error = null
        scope.launch {
            try {
                if (isNew) CalendarData.createEvent(account, target, edited, notify)
                else CalendarData.updateEvent(sc.account, sc.base!!, edited, sc.recurrenceId, notify)
                onDone()
            } catch (ex: Exception) {
                error = translateMessage(ex.message ?: ex.javaClass.simpleName)
            }
            saving = false
        }
    }

    Column(Modifier.fillMaxSize().background(tk.paneBg).statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 0.9.rem, end = 1.rem, top = 0.65.rem, bottom = 0.65.rem), verticalAlignment = Alignment.CenterVertically) {
            GhostIcon("close", tr("Close"), modifier = Modifier.offset(x = (-0.4).rem), onClick = onDone)
            Text(
                when { isNew -> tr("New event"); sc.recurrenceId != null -> tr("Edit this occurrence"); else -> tr("Edit event") },
                fontSize = 1.1.remSp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
            )
            Primary(if (saving) tr("Saving…") else tr("Save"), enabled = !saving, onClick = ::save)
        }
        HorizontalDivider(color = tk.border)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 1.4.rem, vertical = 1.rem)) {
            Field(title, { title = it }, placeholder = { Text(tr("Title")) }, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 1.2.remSp, fontWeight = FontWeight.SemiBold), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { allDay = !allDay }) {
                Check(allDay, { allDay = it })
                Text(tr("All day"))
            }
            // Start and end.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Secondary(dateLabel(start.toLocalDate())) {
                    pickDate(start.toLocalDate()) { d ->
                        val dur = Duration.between(start, end)
                        start = d.atTime(start.toLocalTime()); end = start.plus(dur)
                    }
                }
                if (!allDay) Secondary(timeLabel(start.toLocalTime())) {
                    pickTime(start.toLocalTime()) { t ->
                        val dur = Duration.between(start, end)
                        start = start.toLocalDate().atTime(t); end = start.plus(dur)
                    }
                }
            }
            Text("–", modifier = Modifier.padding(start = 8.dp, top = 2.dp, bottom = 2.dp), color = tk.muted)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Secondary(dateLabel(end.toLocalDate())) { pickDate(end.toLocalDate()) { d -> end = d.atTime(end.toLocalTime()) } }
                if (!allDay) Secondary(timeLabel(end.toLocalTime())) { pickTime(end.toLocalTime()) { t -> end = end.toLocalDate().atTime(t) } }
            }
            if (!allDay && zoneId != ZoneId.systemDefault().id) Hint(tr("Times in {zone}.", "zone" to zoneId), Modifier.padding(top = 4.dp))
            val clocks = Prefs.current.worldClocks
            if (!allDay && clocks.isNotEmpty()) {
                val at = runCatching { start.atZone(ZoneId.of(zoneId)).toInstant() }.getOrNull()
                if (at != null) Hint(clocks.mapNotNull { z -> runCatching { "${zoneCity(z)} ${timeLabel(at.atZone(ZoneId.of(z)))}" }.getOrNull() }.joinToString(" · "), Modifier.padding(top = 4.dp))
            }
            Spacer(Modifier.height(8.dp))

            if (sc.recurrenceId == null) {
                IconRow("repeat") {
                    if (ev.recurrenceCustom) {
                        Hint(tr("Repeats by a custom rule (kept as it is)."))
                    } else {
                        Select(
                            listOf("none" to tr("Doesn't repeat"), "daily" to tr("Daily"), "weekly" to tr("Weekly"), "monthly" to tr("Monthly"), "yearly" to tr("Yearly")),
                            repeat,
                        ) { repeat = it }
                        if (repeat != "none") {
                            Spacer(Modifier.width(8.dp))
                            Text(tr("every"))
                            Spacer(Modifier.width(6.dp))
                            Field(interval, { interval = it.filter(Char::isDigit).take(2) }, singleLine = true, modifier = Modifier.width(64.dp),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                            Spacer(Modifier.width(6.dp))
                            val n = interval.toIntOrNull() ?: 1
                            Text(when (repeat) {
                                "daily" -> tn("day", "days", n); "weekly" -> tn("week", "weeks", n)
                                "monthly" -> tn("month", "months", n); else -> tn("year", "years", n)
                            })
                        }
                    }
                }
                if (repeat == "weekly" && !ev.recurrenceCustom) {
                    Row(Modifier.padding(start = 30.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        WEEKDAYS.forEachIndexed { i, d ->
                            val on = d in byDay
                            val label = fmt("EEE").format(LocalDate.of(2024, 1, 1).plusDays(i.toLong())).take(2)
                            Box(
                                Modifier.width(2.2.rem).clip(RoundedCornerShape(tk.radiusSm)).background(if (on) tk.accent else tk.surface2)
                                    .border(1.dp, if (on) tk.accent else tk.border, RoundedCornerShape(tk.radiusSm))
                                    .clickable { byDay = if (on) byDay - d else byDay + d }.padding(vertical = 0.3.rem),
                                contentAlignment = Alignment.Center,
                            ) { Text(label, color = if (on) Color.White else tk.fg, fontWeight = FontWeight.Medium) }
                        }
                    }
                }
                if (repeat != "none" && !ev.recurrenceCustom) {
                    Row(Modifier.padding(start = 30.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Select(listOf("never" to tr("Forever"), "on" to tr("Until"), "after" to tr("Times")), ends) { ends = it }
                        Spacer(Modifier.width(8.dp))
                        if (ends == "on") Secondary(dateLabel(until)) { pickDate(until) { until = it } }
                        if (ends == "after") Field(count, { count = it.filter(Char::isDigit).take(3) }, singleLine = true,
                            modifier = Modifier.width(80.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    }
                }
            }

            IconRow("pin") {
                Field(location, { location = it }, placeholder = { Text(tr("Location")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }

            IconRow("video") {
                if (videoCall.isNotEmpty()) {
                    Text(videoCall.removePrefix("https://"), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Ghost(tr("Join")) { openLink(context, videoCall) }
                    Ghost(if (copied) tr("Copied") else tr("Copy link")) { clipboard.setText(AnnotatedString(videoCall)); copied = true }
                    IconButton(::removeCall, Modifier.size(32.dp)) { TernIcon("close", tr("Remove video call"), size = 13.dp) }
                } else {
                    Secondary(tr("Add video call"), onClick = ::addCall)
                }
            }

            IconRow("contacts", top = true) {
                Column(Modifier.weight(1f)) {
                    participants.filter { it.role != Role.OWNER }.forEach { p ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor(p.status.wire)))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.name.ifBlank { p.email })
                                if (p.name.isNotBlank()) Text(p.email, fontSize = 12.sp, color = tk.muted)
                            }
                            IconButton({ participants = participants - p }, Modifier.size(32.dp)) { TernIcon("close", tr("Remove {email}", "email" to p.email), size = 13.dp) }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Field(invite, { invite = it }, placeholder = { Text(tr("Invite")) }, singleLine = true, modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                        Spacer(Modifier.width(6.dp))
                        Secondary(tr("Invite"), onClick = ::addInvitees)
                    }
                    // Free/busy of the people invited, and the first time everyone is free.
                    val zone = ZoneId.of(zoneId)
                    AvailabilityStrip(account, participants.filter { it.role != Role.OWNER }.map { it.email },
                        start.atZone(zone).toEpochSecond(), end.atZone(zone).toEpochSecond(), allDay) { secs ->
                        val len = Duration.between(start, end)
                        start = LocalDateTime.ofInstant(Instant.ofEpochSecond(secs), zone); end = start.plus(len)
                    }
                    if (participants.any { it.role != Role.OWNER }) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { notify = !notify }) {
                            Check(notify, { notify = it })
                            Text(if (isNew) tr("Send invitations by email") else tr("Send updates by email"), fontSize = 14.sp)
                        }
                    }
                }
            }

            IconRow("bell", top = true) {
                Column(Modifier.weight(1f)) {
                    alerts.forEachIndexed { i, m ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                            Select((ALERTS + m).distinct().sorted().map { it to alertLabel(it) }, m) { v -> alerts = alerts.toMutableList().also { it[i] = v } }
                            IconButton({ alerts = alerts.toMutableList().also { it.removeAt(i) } }, Modifier.size(32.dp)) { TernIcon("close", tr("Remove reminder"), size = 13.dp) }
                        }
                    }
                    Ghost(tr("Reminder"), icon = "plus") { alerts = alerts + 10L }
                }
            }

            IconRow("calendar") {
                val options = writable.filter { isNew || it.account == sc.account }
                Select(
                    options.map { it.key to (calName(it) + if (snap.several) " (${snap.accountNames[it.account] ?: it.account})" else "") },
                    "$account|$target", modifier = Modifier.weight(1f),
                    enabled = isNew || options.size > 1,
                ) { k -> account = k.substringBefore('|'); target = k.substringAfter('|') }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 30.dp).clickable { busy = !busy }) {
                Check(busy, { busy = it })
                Text(tr("Show as busy"), fontSize = 14.sp)
            }

            Field(description, { description = it }, placeholder = { Text(tr("Description")) }, minLines = 3,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            error?.let { Text(it, color = tk.danger, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(24.dp))
        }
    }
}
