package dev.tern.beta.today

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dev.tern.beta.MainActivity
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.calendar.ReminderWorker
import dev.tern.beta.compose.Drafts
import dev.tern.beta.compose.SentMessage
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.tn
import dev.tern.beta.ui.tr
import dev.tern.core.calendar.Occurrence
import dev.tern.core.model.Address
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.TimeUnit

/**
 * The meeting card: from [LEAD] before a meeting until [AFTER] after its start, a notification
 * with a live countdown, Join (the video call) or Directions (the location in a maps app),
 * "Running late" (chips 5 / 10 / 15 minutes: a short note to every other participant, held for
 * undo send like any message) and the meeting page. Only for meetings with other people or a
 * video call; not all-day, cancelled or declined ones; own accounts only. Shown once per
 * meeting (a dismissed card stays away). Checked with the reminders (every 15 minutes, after
 * syncs) and timed for the next meeting.
 */
object MeetingCard {
    const val CHANNEL = "meetings"
    private const val SHOWN = "meeting_cards_shown"
    private const val NEXT = "tern-meeting-card-next"
    private const val LEAD = 10 * 60L
    private const val AFTER = 15 * 60L
    const val ACTION_OPEN = "be.libreit.tern.MEETING"
    const val EXTRA_ACCOUNT = "tern.meeting.account"
    const val EXTRA_EVENT = "tern.meeting.event"
    const val EXTRA_START = "tern.meeting.start"
    private const val LATE_INPUT = "late_minutes"
    private val MINUTES = listOf(5, 10, 15)
    private val lock = Mutex()

    /** Notes sent with "Running late", kept for Undo while they are held. */
    private val sent = java.util.concurrent.ConcurrentHashMap<String, SentMessage>()

    /** A meeting as the card needs it. */
    data class Card(val account: String, val occ: Occurrence, val others: List<Address>, val ownAddress: String?) {
        val key get() = "$account|${occ.eventId}|${occ.startUtc}"
        val id get() = ("meeting:$key").hashCode()
    }

    private fun channel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            // The reminder already rang: the card itself is quiet.
            nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Upcoming meetings"), NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    /** Meetings starting between [from] and [to] (unix seconds) that get a card. */
    private suspend fun cards(from: Long, to: Long): List<Card> {
        val own = Db.ownAddresses()
        return TodayData.meetings(from, to).filter { !it.occ.allDay && it.occ.startUtc in from..to }.mapNotNull { m ->
            val ev = TernAppObjects.event(m.account, m.occ.eventId)
            val people = (ev?.participants.orEmpty().map { Address(it.name.ifBlank { null }, it.email) } +
                listOfNotNull(ev?.organizer?.let { Address(null, it) }))
                .filter { it.email.contains('@') }.distinctBy { it.email.lowercase() }
            val mine = people.firstOrNull { it.email.lowercase() in own }?.email
            val others = people.filter { it.email.lowercase() !in own }.take(30)
            if (others.isEmpty() && m.occ.meeting == null) null else Card(m.account, m.occ, others, mine)
        }
    }

    suspend fun check(context: Context) = lock.withLock {
        val app = TernApp.instance
        val now = System.currentTimeMillis() / 1000
        val shown = app.db.settings().get(SHOWN)?.split('\n')?.filter { it.isNotBlank() }?.toMutableList() ?: mutableListOf()
        val due = cards(now - AFTER, now + LEAD)
        val allowed = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        var changed = false
        for (c in due) {
            if (c.key in shown) continue
            shown += c.key; changed = true
            if (allowed) post(context, c)
        }
        if (changed) app.db.settings().put(SettingRow(SHOWN, shown.takeLast(200).joinToString("\n")))
        // Wake up for the next one.
        val next = cards(now + LEAD + 1, now + 24 * 3600).filter { it.key !in shown }.minOfOrNull { it.occ.startUtc - LEAD }
        if (next != null) WorkManager.getInstance(context).enqueueUniqueWork(
            NEXT, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ReminderWorker>().setInitialDelay((next - now).coerceAtLeast(1), TimeUnit.SECONDS).build(),
        )
    }

    /** Posts (or updates) the card. [lateSent]: people told about being late (offers Undo). */
    fun post(context: Context, c: Card, lateSent: Int? = null) {
        channel(context)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis() / 1000
        val start = Instant.ofEpochSecond(c.occ.startUtc).atZone(zone)
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(I18n.locale).format(start)
        val where = c.occ.location.trim()
        val line = listOfNotNull(tr("Starts at {time}", "time" to time), where.takeIf { it.isNotEmpty() }).joinToString(" · ")
        val who = when {
            c.others.isEmpty() -> null
            c.others.size <= 2 -> tr("With {names}", "names" to c.others.joinToString(", ") { it.name ?: it.email.substringBefore('@') })
            else -> tr("With {names} and {n} more", "names" to c.others.take(2).joinToString(", ") { it.name ?: it.email.substringBefore('@') }, "n" to c.others.size - 2)
        }
        val text = if (lateSent != null) tn("Late note sent to {n} person.", "Late note sent to {n} people.", lateSent) else line
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(c.occ.title.ifBlank { tr("(no title)") })
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(text, if (lateSent != null) line else null).joinToString("\n")))
            .setSubText(who)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setWhen(c.occ.startUtc * 1000).setShowWhen(true)
            .setUsesChronometer(true).setChronometerCountDown(true)
            .setOnlyAlertOnce(true).setSilent(true)
            .setTimeoutAfter(((c.occ.startUtc + AFTER - now).coerceAtLeast(60)) * 1000)
            .setContentIntent(openPage(context, c))
        // Join the call, else find the way.
        val link = c.occ.meeting?.url
        if (link != null) {
            b.addAction(0, tr("Join"), view(context, c, Uri.parse(link), 1))
        } else if (where.isNotEmpty()) {
            b.addAction(0, tr("Directions"), view(context, c, Uri.parse("geo:0,0?q=" + Uri.encode(where)), 2))
        }
        if (lateSent != null && sent.containsKey(c.key)) {
            b.addAction(0, tr("Undo"), broadcast(context, c, "undo"))
        } else if (c.others.isNotEmpty() && lateSent == null) {
            val input = RemoteInput.Builder(LATE_INPUT).setLabel(tr("Running late"))
                .setChoices(MINUTES.map { tr("{n} min late", "n" to it) as CharSequence }.toTypedArray())
                .setAllowFreeFormInput(false)
                .build()
            b.addAction(NotificationCompat.Action.Builder(0, tr("Running late"), broadcast(context, c, "late", mutable = true))
                .addRemoteInput(input).setAllowGeneratedReplies(false).build())
        }
        b.addAction(0, tr("Notes"), openPage(context, c))
        runCatching { NotificationManagerCompat.from(context).notify(c.id, b.build()) }
    }

    private fun openPage(context: Context, c: Card): PendingIntent = PendingIntent.getActivity(
        context, c.id,
        Intent(context, MainActivity::class.java).setAction(ACTION_OPEN).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ACCOUNT, c.account).putExtra(EXTRA_EVENT, c.occ.eventId).putExtra(EXTRA_START, c.occ.startUtc),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun view(context: Context, c: Card, uri: Uri, n: Int): PendingIntent = PendingIntent.getActivity(
        context, c.id + n, Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun broadcast(context: Context, c: Card, what: String, mutable: Boolean = false): PendingIntent = PendingIntent.getBroadcast(
        context, "$what/${c.id}".hashCode(),
        Intent(context, MeetingActions::class.java).setAction(what)
            .putExtra(EXTRA_ACCOUNT, c.account).putExtra(EXTRA_EVENT, c.occ.eventId).putExtra(EXTRA_START, c.occ.startUtc),
        (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE) or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The card for a meeting again (from the event in the cache). */
    suspend fun find(account: String, eventId: String, start: Long): Card? =
        cards(start - 1, start + 1).firstOrNull { it.account == account && it.occ.eventId == eventId }

    /** The meeting itself (for the meeting page), card or not. */
    suspend fun occurrence(account: String, eventId: String, start: Long): Occurrence? =
        TodayData.meetings(start - 1, start + 1).firstOrNull { it.account == account && it.occ.eventId == eventId }?.occ

    /** "Running late" by [minutes]: a note to everyone else, from my address in the meeting. */
    suspend fun late(context: Context, c: Card, minutes: Int) {
        val title = c.occ.title.ifBlank { tr("(no title)") }
        var e = Drafts.create(
            c.account, null, null, c.others,
            tr("Running late: {title}", "title" to title),
            tr("I'm running about {n} minutes late for {title}. See you soon.", "n" to minutes, "title" to title),
        )
        c.ownAddress?.let { mine ->
            Drafts.identities(c.account).firstOrNull { it.email.equals(mine, true) }?.let { id -> e = e.copy(draft = e.draft.copy(identityId = id.id)) }
        }
        val hold = Prefs.current.undoSendSecs.toLong()
        val s = Drafts.send(e, hold)
        if (hold > 0) {
            sent[c.key] = s
            TernApp.instance.scope.launch {
                kotlinx.coroutines.delay(hold * 1000)
                // Gone out: no Undo any more.
                if (sent.remove(c.key) != null) post(context, c, c.others.size)
            }
        }
        post(context, c, c.others.size)
    }

    /** Undo first (the hold is short), then the card is rebuilt. */
    suspend fun undo(context: Context, account: String, eventId: String, start: Long) {
        val s = sent.remove("$account|$eventId|$start") ?: return
        runCatching { Drafts.discard(Drafts.undo(s)) }
            .onFailure { dev.tern.beta.sync.SyncEngine.log("meeting card undo: ${it.message}") }
        find(account, eventId, start)?.let { post(context, it) }
    }
}

/** The card's "Running late" and "Undo". */
class MeetingActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val account = intent.getStringExtra(MeetingCard.EXTRA_ACCOUNT) ?: return
        val event = intent.getStringExtra(MeetingCard.EXTRA_EVENT) ?: return
        val start = intent.getLongExtra(MeetingCard.EXTRA_START, 0)
        val pending = goAsync()
        TernApp.instance.scope.launch {
            try {
                if (intent.action == "undo") { MeetingCard.undo(context, account, event, start); return@launch }
                val c = MeetingCard.find(account, event, start) ?: return@launch
                when (intent.action) {
                    "late" -> {
                        val choice = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("late_minutes")?.toString().orEmpty()
                        val minutes = Regex("""\d+""").find(choice)?.value?.toIntOrNull() ?: return@launch
                        MeetingCard.late(context, c, minutes)
                    }
                }
            } catch (e: Exception) {
                dev.tern.beta.sync.SyncEngine.log("meeting card: ${e.message}")
                MeetingCard.find(account, event, start)?.let { MeetingCard.post(context, it) }
            } finally {
                pending.finish()
            }
        }
    }
}
