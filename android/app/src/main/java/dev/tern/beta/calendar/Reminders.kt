package dev.tern.beta.calendar

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import dev.tern.beta.MainActivity
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.tr
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.calendar.dueAlerts
import dev.tern.core.jmap.TernJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.TimeUnit

/**
 * Calendar reminders as Android notifications (port of the desktop's `due_alerts` loop):
 * a WorkManager check every 15 minutes plus one after each sync, and a one-off check
 * timed for the next reminder. Each reminder shows once (`alert_fired`), up to 30
 * minutes late; never for cancelled or declined events, nor for shared calendars.
 */
object Reminders {
    const val CHANNEL = "reminders"
    private const val FIRED_KEY = "alert_fired"
    private const val PERIODIC = "tern-reminders"
    private const val NEXT = "tern-reminder-next"
    private const val LATE = 30 * 60L
    private val lock = Mutex()
    private val strings = ListSerializer(String.serializer())
    @Volatile private var periodicSet = false

    suspend fun afterSync(context: Context) {
        ensurePeriodic(context)
        check(context)
        runCatching { dev.tern.beta.today.MeetingCard.check(context) }
    }

    fun ensurePeriodic(context: Context) {
        if (periodicSet) return
        periodicSet = true
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ReminderWorker>(15, TimeUnit.MINUTES).build(),
        )
    }

    private fun channel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Reminders"), NotificationManager.IMPORTANCE_HIGH))
        }
    }

    suspend fun check(context: Context) = lock.withLock {
        val db = TernApp.instance.db
        val now = System.currentTimeMillis() / 1000
        val fired = db.settings().get(FIRED_KEY)?.let { runCatching { TernJson.decodeFromString(strings, it) }.getOrNull() }?.toMutableList()
            ?: mutableListOf()
        val accounts = db.accounts().list().filter { it.sharedFrom == null }
        var next: Long? = null
        val show = mutableListOf<Triple<String, Long, dev.tern.core.calendar.Occurrence>>()
        for (a in accounts) {
            val cals = db.objects().list(a.key, "calendar").associate { it.id to it.data?.let { d -> runCatching { TernJson.parseToJsonElement(d) as? JsonObject }.getOrNull() } }
            val own = (db.mail().identities(a.key).mapNotNull {
                runCatching { (TernJson.parseToJsonElement(it.data) as? JsonObject)?.get("email")?.let { e -> (e as? kotlinx.serialization.json.JsonPrimitive)?.content?.lowercase() } }.getOrNull()
            } + a.username.lowercase()).toSet()
            for (r in db.objects().list(a.key, "event")) {
                if (r.deleted) continue
                val ev = r.data?.let { runCatching { TernJson.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: continue
                if (CalendarData.myStatus(ev, own) == ParticipationStatus.DECLINED) continue
                val calId = ev["calendarIds"].let { it as? JsonObject }?.keys?.firstOrNull()
                val alerts = runCatching { dueAlerts(ev, calId?.let { cals[it] }, now - LATE, now + 20 * 60) }.getOrDefault(emptyList())
                for (al in alerts) {
                    if (al.key in fired) continue
                    if (al.at <= now) show += Triple(al.key, al.at, al.occurrence) else if (next == null || al.at < next!!) next = al.at
                }
            }
        }
        if (show.isNotEmpty()) {
            channel(context)
            val allowed = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            for ((key, _, occ) in show) {
                fired += key
                if (allowed) notify(context, key, occ)
            }
            while (fired.size > 500) fired.removeAt(0)
            db.settings().put(SettingRow(FIRED_KEY, TernJson.encodeToString(strings, fired)))
        }
        next?.let { at ->
            WorkManager.getInstance(context).enqueueUniqueWork(
                NEXT, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ReminderWorker>().setInitialDelay((at - now).coerceAtLeast(1), TimeUnit.SECONDS).build(),
            )
        }
    }

    private fun notify(context: Context, key: String, occ: dev.tern.core.calendar.Occurrence) {
        val zone = ZoneId.systemDefault()
        val start = Instant.ofEpochSecond(occ.startUtc).atZone(zone)
        val today = java.time.LocalDate.now(zone)
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(dev.tern.beta.ui.I18n.locale).format(start)
        val text = when {
            occ.allDay -> tr("All day")
            start.toLocalDate() == today -> tr("Today at {time}", "time" to time)
            else -> DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(dev.tern.beta.ui.I18n.locale).format(start)
        } + if (occ.location.isNotBlank()) " · ${occ.location}" else ""
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(occ.title.ifBlank { tr("(no title)") })
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(key.hashCode(), n) }
    }
}

class ReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Each check re-schedules its own timed run with REPLACE, which cancels this very worker
        // when it is that run: finish both checks regardless.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { Reminders.check(applicationContext) }
            runCatching { dev.tern.beta.today.MeetingCard.check(applicationContext) }
        }
        return Result.success()
    }
}
