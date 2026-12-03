package dev.tern.beta.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.tern.beta.MainActivity
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.tr
import dev.tern.core.jmap.*
import dev.tern.core.misc.eventWording
import dev.tern.core.misc.shareWording
import kotlinx.serialization.encodeToString

/**
 * Share and calendar notifications (port of notices.rs): "X shared a folder with you",
 * "X changed an event in your calendar". Checked with the shared-account rediscovery
 * (20 s after start, then every 2 minutes), own connected accounts only. Seen ids per
 * device in setting `notices_seen:<account>` (≤ 500); the first check only marks; own
 * changes are skipped; do not disturb holds them back (still marked as seen).
 */
object Notices {
    const val CHANNEL = "notices"
    private const val MAX_SEEN = 500
    private val app get() = TernApp.instance

    private fun key(account: String) = "notices_seen:$account"

    suspend fun check() {
        val s = Prefs.current
        val lang = I18n.lang.value
        val now = System.currentTimeMillis() / 1000
        val quiet = s.quietHours && dev.tern.core.calendar.isQuiet(s.quietFrom, s.quietTo, s.quietWeekends, now)
        for (a in app.db.accounts().list().filter { it.sharedFrom == null }) {
            val client = app.accounts.engine(a.key)?.client ?: continue
            if (client.session == null) continue
            val (shares, events) = try {
                client.shareNotices() to client.eventNotices()
            } catch (e: JmapException) {
                continue // offline or refused: next time
            }
            val own = runCatching { client.calendarsAccount() }.getOrDefault(client.accountId)
            // Owners' names (shared accounts are named after their owner).
            val owners = if (shares.any { it.ownerAccount.isNotEmpty() })
                runCatching { sharedAccountsOf(client.session!!).associate { it.id to it.name } }.getOrDefault(emptyMap())
            else emptyMap()
            val stored = app.db.settings().get(key(a.key))
            val first = stored == null
            val seen = stored?.let { runCatching { TernJson.decodeFromString<List<String>>(it) }.getOrNull() }.orEmpty().toMutableList()
            val known = seen.toSet()
            val notes = mutableListOf<Pair<String, String>>()
            for (n in shares.filter { it.id !in known }) {
                seen += n.id
                if (n.by.principalId != own) shareWording(n, owners[n.ownerAccount], lang)?.let { notes += it }
            }
            for (n in events.filter { it.id !in known }) {
                seen += n.id
                if (n.by.principalId != own) notes += eventWording(n, lang)
            }
            if (seen.size == known.size && !first) continue
            val kept = seen.takeLast(MAX_SEEN)
            app.db.settings().put(SettingRow(key(a.key), TernJson.encodeToString(kept)))
            if (first || quiet) continue
            show(notes)
        }
    }

    private fun show(notes: List<Pair<String, String>>) {
        if (notes.isEmpty()) return
        val ctx = app
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        ctx.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, tr("Sharing and calendar changes"), NotificationManager.IMPORTANCE_DEFAULT))
        val nm = NotificationManagerCompat.from(ctx)
        val open = PendingIntent.getActivity(
            ctx, CHANNEL.hashCode(), Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        for ((title, body) in notes.take(5)) {
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_tern)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(open)
            nm.notify("notice/$title/$body".hashCode(), b.build())
        }
    }
}
