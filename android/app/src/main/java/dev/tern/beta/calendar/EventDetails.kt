package dev.tern.beta.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.Role
import dev.tern.core.calendar.eventFromJson
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** An event's details (the desktop's detail dialog): times, place, call, people, answer, edit and delete. */
@Composable
internal fun EventDetails(o: Occ, snap: CalSnapshot, nav: Nav, onClose: () -> Unit, onEdit: (JsonObject, String?) -> Unit) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ref = if (o.kind == OccKind.EVENT) snap.event(o.account, o.o.eventId) else null
    val detail = remember(ref) { ref?.let { eventFromJson(it.json) } }
    val cal = snap.calendar(o.account, o.calendarId)
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var ask by remember { mutableStateOf<String?>(null) } // "edit" | "delete"
    var myStatus by remember(o) { mutableStateOf(o.myStatus) }

    fun run(block: suspend () -> Unit) {
        busy = true; error = null
        scope.launch {
            try { block() } catch (e: Exception) { error = translateMessage(e.message ?: e.javaClass.simpleName) }
            busy = false
        }
    }

    fun remove(one: Boolean) {
        val base = ref?.json ?: return
        run {
            CalendarData.deleteEvent(o.account, base, if (one) o.o.recurrenceId else null, notify = true)
            onClose()
        }
    }

    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        // `.detail`: min(26rem, 92vw), 16px corners, surface with a border.
        Surface(
            shape = RoundedCornerShape(16.dp), color = tk.surface, border = androidx.compose.foundation.BorderStroke(1.dp, tk.border),
            shadowElevation = 12.dp,
            modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 26.rem).heightIn(max = 640.dp),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 1.3.rem, vertical = 1.1.rem), verticalArrangement = Arrangement.spacedBy(0.5.rem)) {
                Row(verticalAlignment = Alignment.Top) {
                    Box(Modifier.padding(top = 0.35.rem).size(0.9.rem).clip(RoundedCornerShape(4.dp)).background(parseColor(o.color)))
                    Spacer(Modifier.width(0.6.rem))
                    Text(o.o.title.ifBlank { tr("(no title)") }, fontSize = 1.15.remSp, lineHeight = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    GhostIcon("close", tr("Close"), onClick = onClose)
                }
                InfoLine("clock", whenText(o))
                if (o.kind == OccKind.BIRTHDAY) {
                    InfoLine("calendar", tr("Birthdays"))
                    o.age?.let { InfoLine("user", tn("{n} year", "{n} years", it)) }
                }
                if (o.kind == OccKind.DUE) InfoLine("check", tr("Due"))
                if (o.o.recurring && o.kind == OccKind.EVENT) InfoLine("repeat", tr("Repeats"))
                if (o.o.location.isNotBlank()) InfoLine("pin", o.o.location)
                o.o.meeting?.let { m ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TernIcon("video", null, size = 16.dp, tint = tk.muted)
                        Spacer(Modifier.width(0.55.rem))
                        Primary(tr("Join"), onClick = { openLink(context, m.url) })
                    }
                }
                if (o.kind == OccKind.EVENT) {
                    InfoLine("calendar", calName(cal) + if (snap.several) " · ${snap.accountNames[o.account] ?: o.account}" else "")
                }
                // The time elsewhere (world clocks).
                val clocks = Prefs.current.worldClocks
                if (!o.o.allDay && clocks.isNotEmpty()) {
                    val at = java.time.Instant.ofEpochSecond(o.o.startUtc)
                    Hint(clocks.mapNotNull { z -> runCatching { "${zoneCity(z)} ${timeLabel(at.atZone(java.time.ZoneId.of(z)))}" }.getOrNull() }.joinToString(" · "))
                }
                detail?.participants?.takeIf { it.isNotEmpty() }?.let { people ->
                    Column(Modifier.padding(vertical = 0.4.rem), verticalArrangement = Arrangement.spacedBy(0.25.rem)) {
                        people.forEach { p ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(0.55.rem).clip(CircleShape).background(statusColor(p.status.wire)))
                                Spacer(Modifier.width(0.5.rem))
                                Text(p.name.ifBlank { p.email } + if (p.role == Role.OWNER) " · " + tr("organizer") else "", fontSize = 12.6.sp, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(0.5.rem))
                                Text(tr(STATUS_LABEL[p.status.wire] ?: p.status.wire), fontSize = 11.sp, color = tk.muted)
                            }
                        }
                    }
                }
                detail?.description?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 12.6.sp) }
                if (o.kind == OccKind.EVENT && detail != null && detail.participants.isNotEmpty()) dev.tern.beta.today.MeetingPageButton(o.account, o.o, nav, onClose)
                if (myStatus != null && ref != null) {
                    HorizontalDivider(color = tk.border)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem)) {
                        Text(tr("Going?"), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        listOf(ParticipationStatus.ACCEPTED to "Yes", ParticipationStatus.TENTATIVE to "Maybe", ParticipationStatus.DECLINED to "No").forEach { (s, l) ->
                            Secondary(tr(l), selected = myStatus == s, enabled = !busy) {
                                run { CalendarData.rsvp(o.account, ref.id, s); myStatus = s }
                            }
                        }
                    }
                }
                when {
                    ask != null -> Column(verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
                        HorizontalDivider(color = tk.border)
                        Text(if (ask == "edit") tr("Change only this occurrence, or the whole series?") else tr("Delete only this occurrence, or the whole series?"))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Primary(tr("Only this one"), enabled = !busy) {
                                if (ask == "edit") onEdit(ref!!.json, o.o.recurrenceId) else remove(true)
                            }
                            Secondary(tr("All of them"), enabled = !busy) {
                                if (ask == "edit") onEdit(ref!!.json, null) else remove(false)
                            }
                        }
                        Ghost(tr("Cancel")) { ask = null }
                    }
                    ref != null && cal?.cal?.mayWrite == true -> Column(verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
                      HorizontalDivider(color = tk.border)
                      Row(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalAlignment = Alignment.CenterVertically) {
                        if (myStatus == null) {
                            Secondary(tr("Edit"), enabled = !busy) {
                                if (o.o.recurrenceId != null) ask = "edit" else onEdit(ref.json, null)
                            }
                        }
                        Ghost(tr("Delete"), icon = "trash", danger = true, enabled = !busy) {
                            if (o.o.recurrenceId != null) ask = "delete" else remove(false)
                        }
                      }
                    }
                }
                error?.let { Text(it, color = tk.danger, fontSize = 13.sp) }
            }
        }
    }
}

@Composable
private fun InfoLine(icon: String, text: String) {
    // `.info-line`: muted, 0.9em, icon 16.
    Row(verticalAlignment = Alignment.CenterVertically) {
        TernIcon(icon, null, size = 16.dp, tint = LocalTokens.current.muted)
        Spacer(Modifier.width(0.55.rem))
        Text(text, color = LocalTokens.current.muted, fontSize = 12.6.sp)
    }
}
