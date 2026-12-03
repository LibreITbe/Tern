package dev.tern.beta.today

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
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.tn
import dev.tern.beta.ui.tr
import dev.tern.core.text.lastSlot

/**
 * Morning briefing (port of `briefing.rs`): one notification at the time set in Settings ›
 * Notifications (`Settings.briefing`, "HH:MM") with today's meetings, tasks due and unread
 * mail from people, from the cache. Call [check] regularly (every ~30 s to 15 min: a
 * periodic worker or the app's loop); it shows each day's briefing once, and not when
 * more than 3 hours late. Not held back by do not disturb (the user picked the time).
 */
object MorningBriefing {
    private const val SETTING = "briefing_last"
    private const val CHANNEL = "briefing"
    private const val ID = 7301

    suspend fun check(context: Context) {
        val at = Prefs.current.briefing.takeIf { it.isNotBlank() } ?: return
        val now = nowSecs()
        val slot = lastSlot(listOf(at), now) ?: return
        val store = TernApp.instance.accounts.store
        val last = store.setting(SETTING)?.toLongOrNull() ?: 0
        if (slot <= last) return
        // Stored first: a crash or a second caller never shows it twice.
        store.setSetting(SETTING, slot.toString())
        if (now - slot > 3 * 3600) return
        show(context, tr("Good morning"), text())
    }

    /** The briefing's line, e.g. "3 meetings today, first at 09:30 Standup · 2 tasks due (1 overdue) · …". */
    suspend fun text(): String {
        val now = nowSecs()
        val day = startOfToday()
        val parts = ArrayList<String>()
        val meetings = TodayData.meetings(day, day + 86_400).filter { it.occ.allDay || it.occ.endUtc > now }
        if (meetings.isNotEmpty()) {
            val first = meetings.firstOrNull { !it.occ.allDay && it.occ.startUtc >= now }?.let { "${timeLabel(it.occ.startUtc)} ${it.occ.title}" }
            parts += if (first != null) tn("{n} meeting today: {first}", "{n} meetings today, first at {first}", meetings.size, "first" to first)
            else tn("{n} event today", "{n} events today", meetings.size)
        }
        val tasks = TodayData.dueTasks()
        if (tasks.isNotEmpty()) {
            val overdue = tasks.count { (it.dueAt ?: now) < day }
            parts += if (overdue == 0) tn("{n} task due", "{n} tasks due", tasks.size)
            else tr("{n} tasks due ({o} overdue)", "n" to tasks.size, "o" to overdue)
        }
        val unread = TodayData.unreadPeople(0).second
        if (unread > 0) parts += tn("{n} unread message from people", "{n} unread messages from people", unread)
        return parts.joinToString(" · ").ifEmpty { tr("Nothing planned and nothing waiting. Enjoy the day.") }
    }

    private fun show(context: Context, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Morning briefing"), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = launch?.let { PendingIntent.getActivity(context, ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .apply { if (pending != null) setContentIntent(pending) }
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(ID, n) }
    }
}
