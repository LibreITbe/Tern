package dev.tern.beta.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.tern.beta.MainActivity
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.tn
import dev.tern.beta.ui.tr
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.EmailSummary
import dev.tern.core.model.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * New-mail notifications (port of notify.rs): unread Inbox mail that arrived since the last
 * announcement and at most 10 minutes ago, not from own addresses, each message once; never
 * the backlog, not while Tern is on screen, quiet hours / VIPs as set.
 */
object Notifier {
    const val CHANNEL = "mail"
    const val EXTRA_ACCOUNT = "tern.account"
    const val EXTRA_EMAIL = "tern.email"
    const val EXTRA_THREAD = "tern.thread"
    private val app get() = TernApp.instance

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("New mail"), NotificationManager.IMPORTANCE_HIGH))
    }

    private fun onScreen() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    suspend fun announce(account: String) = withContext(Dispatchers.IO) {
        // Shared accounts are skipped (team folders would notify everyone for everything).
        if (app.db.accounts().get(account)?.sharedFrom != null) return@withContext
        val s = Prefs.current
        val key = "notified:$account"
        val now = System.currentTimeMillis() / 1000
        val since = app.db.settings().get(key)?.toLongOrNull()
        if (since == null) { app.db.settings().put(SettingRow(key, now.toString())); return@withContext } // never the backlog
        val inbox = app.db.mail().mailboxByRole(account, "inbox") ?: return@withContext
        val rows = app.db.query(androidx.sqlite.db.SimpleSQLiteQuery(
            "SELECT e.summary FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id WHERE e.account = ? AND m.mailboxId = ? AND e.seen = 0 AND e.receivedAt > ? ORDER BY e.receivedAt DESC LIMIT 50",
            arrayOf<Any>(account, inbox.id, since),
        )).use { c -> buildList { while (c.moveToNext()) add(TernJson.decodeFromString<EmailSummary>(c.getString(0))) } }
        val newest = rows.maxOfOrNull { it.receivedAt } ?: return@withContext
        app.db.settings().put(SettingRow(key, maxOf(newest, since).toString()))
        if (!s.notifyNewMail || onScreen()) return@withContext
        val own = (app.db.mail().identities(account).map { TernJson.decodeFromString<Identity>(it.data).email } + account.substringBeforeLast('@')).map { it.lowercase() }.toSet()
        var fresh = rows.filter { now - it.receivedAt <= 600 && it.from.none { f -> f.email.lowercase() in own } }
        val vip = { e: EmailSummary -> e.from.any { f -> s.vips.any { it.equals(f.email, true) } } }
        if (s.vipNotifyOnly) fresh = fresh.filter(vip)
        if (s.quietHours && dev.tern.core.calendar.isQuiet(s.quietFrom, s.quietTo, s.quietWeekends, now)) {
            fresh = if (s.quietVips) fresh.filter(vip) else emptyList()
        }
        if (fresh.isEmpty()) return@withContext
        show(app, account, fresh)
    }

    private fun show(ctx: Context, account: String, mails: List<EmailSummary>) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = NotificationManagerCompat.from(ctx)
        if (mails.size == 1) {
            val m = mails.first()
            val id = ("$account/${m.id}").hashCode()
            val from = m.from.firstOrNull()?.display ?: tr("(no sender)")
            val code = m.code
            val text = if (code != null) tr("Code: {code}", "code" to code) else m.subject
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_tern)
                .setContentTitle(from)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(m.subject, m.preview).filter { it.isNotBlank() }.joinToString("\n")))
                .setWhen(m.receivedAt * 1000).setShowWhen(true)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_EMAIL)
                .addExtras(mailExtras(account, listOf(m.id)))
                .setContentIntent(open(ctx, account, m, id))
                .addAction(0, tr("Archive"), action(ctx, "archive", account, m, id))
                .addAction(0, tr("Mark as read"), action(ctx, "read", account, m, id))
                .addAction(
                    NotificationCompat.Action.Builder(0, tr("Reply"), action(ctx, "reply", account, m, id, mutable = true))
                        .addRemoteInput(RemoteInput.Builder(NotificationActions.REPLY_TEXT).setLabel(tr("Reply")).build()).build(),
                )
            if (Prefs.current.newMailSound) b.setDefaults(NotificationCompat.DEFAULT_SOUND)
            nm.notify(id, b.build())
        } else {
            val b = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_tern)
                .setContentTitle(tn("{n} new message", "{n} new messages", mails.size))
                .setContentText(mails.joinToString(", ") { it.from.firstOrNull()?.display ?: "" })
                .setStyle(NotificationCompat.InboxStyle().also { st -> mails.take(6).forEach { st.addLine("${it.from.firstOrNull()?.display ?: ""}: ${it.subject}") } })
                .setAutoCancel(true)
                .addExtras(mailExtras(account, mails.map { it.id }))
                .setContentIntent(PendingIntent.getActivity(ctx, account.hashCode(), Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            nm.notify(account.hashCode(), b.build())
        }
    }

    private const val EXTRA_IDS = "tern.mailIds"

    private fun mailExtras(account: String, ids: List<String>) = android.os.Bundle().apply {
        putString(EXTRA_ACCOUNT, account)
        putStringArray(EXTRA_IDS, ids.toTypedArray())
    }

    /**
     * Takes back new-mail notifications whose messages are no longer waiting: read (here, or on
     * another device and synced), or out of the Inbox (archived, deleted). The number on Tern's
     * icon comes from these notifications on most phones, so it drops with them.
     */
    suspend fun retract() = withContext(Dispatchers.IO) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return@withContext
        for (sbn in nm.activeNotifications) {
            if (sbn.packageName != app.packageName || sbn.notification.channelId != CHANNEL) continue
            val extras = sbn.notification.extras
            val account = extras.getString(EXTRA_ACCOUNT) ?: continue
            val ids = extras.getStringArray(EXTRA_IDS) ?: continue
            val inbox = app.db.mail().mailboxByRole(account, "inbox")
            val waiting = inbox != null && ids.any { id ->
                app.db.query(androidx.sqlite.db.SimpleSQLiteQuery(
                    "SELECT 1 FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id WHERE e.account = ? AND e.id = ? AND m.mailboxId = ? AND e.seen = 0",
                    arrayOf<Any>(account, id, inbox.id),
                )).use { it.moveToFirst() }
            }
            if (!waiting) nm.cancel(sbn.tag, sbn.id)
        }
    }

    private fun open(ctx: Context, account: String, m: EmailSummary, id: Int): PendingIntent =
        PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ACCOUNT, account).putExtra(EXTRA_EMAIL, m.id).putExtra(EXTRA_THREAD, m.threadId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun action(ctx: Context, what: String, account: String, m: EmailSummary, id: Int, mutable: Boolean = false): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, "$what/$id".hashCode(),
            Intent(ctx, NotificationActions::class.java).setAction(what)
                .putExtra(EXTRA_ACCOUNT, account).putExtra(EXTRA_EMAIL, m.id).putExtra(EXTRA_THREAD, m.threadId).putExtra("id", id),
            (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE) or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
