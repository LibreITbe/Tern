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
    /** Mail from people (conversation notifications). */
    const val CHANNEL = "mail"
    /** Newsletters and automated mail: its own channel, so it can be quieter than people's mail. */
    const val CHANNEL_OTHER = "mail_other"
    private val CHANNELS = setOf(CHANNEL, CHANNEL_OTHER)
    const val EXTRA_ACCOUNT = "tern.account"
    const val EXTRA_EMAIL = "tern.email"
    const val EXTRA_THREAD = "tern.thread"
    private val app get() = TernApp.instance

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Mail from people"), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_OTHER, tr("Newsletters and notifications"), NotificationManager.IMPORTANCE_DEFAULT))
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
        // From the watermark's own second on (two messages can arrive within one second and be
        // synced apart), leaving out the ones of that second already announced.
        val edgeKey = "notifiedEdge:$account"
        val edge = app.db.settings().get(edgeKey)?.split(',')?.toSet().orEmpty()
        val rows = app.db.query(androidx.sqlite.db.SimpleSQLiteQuery(
            "SELECT e.summary FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id WHERE e.account = ? AND m.mailboxId = ? AND e.seen = 0 AND e.receivedAt >= ? ORDER BY e.receivedAt DESC LIMIT 50",
            arrayOf<Any>(account, inbox.id, since),
        )).use { c -> buildList { while (c.moveToNext()) add(TernJson.decodeFromString<EmailSummary>(c.getString(0))) } }
            .filterNot { it.receivedAt == since && it.id in edge }
        val newest = rows.maxOfOrNull { it.receivedAt } ?: return@withContext
        val mark = maxOf(newest, since)
        val atMark = rows.filter { it.receivedAt == mark }.map { it.id } + (if (mark == since) edge else emptySet())
        app.db.settings().put(SettingRow(key, mark.toString()))
        app.db.settings().put(SettingRow(edgeKey, atMark.distinct().takeLast(50).joinToString(",")))
        if (!s.notifyNewMail || onScreen()) return@withContext
        val own = (app.db.mail().identities(account).map { TernJson.decodeFromString<Identity>(it.data).email } + account.substringBeforeLast('@')).map { it.lowercase() }.toSet()
        var fresh = rows.filter { now - it.receivedAt <= 600 && it.from.none { f -> f.email.lowercase() in own } }
        val vip = { e: EmailSummary -> e.from.any { f -> s.vips.any { it.equals(f.email, true) } } }
        if (s.vipNotifyOnly) fresh = fresh.filter(vip)
        if (s.quietHours && dev.tern.core.calendar.isQuiet(s.quietFrom, s.quietTo, s.quietWeekends, now)) {
            fresh = if (s.quietVips) fresh.filter(vip) else emptyList()
        }
        if (fresh.isEmpty()) return@withContext
        val vipOf = { e: EmailSummary -> e.from.any { f -> s.vips.any { it.equals(f.email, true) } } }
        val several = app.db.accounts().list().count { it.sharedFrom == null } > 1
        show(app, account, fresh, vipOf, several)
    }

    /**
     * One notification per message (each with Archive / Mark as read / Reply), grouped per
     * account under a summary ("3 new messages"), so the shade folds them like other mail apps.
     * Only the first of a batch makes a sound.
     */
    private suspend fun show(ctx: Context, account: String, mails: List<EmailSummary>, vip: (EmailSummary) -> Boolean, several: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = NotificationManagerCompat.from(ctx)
        val group = "mail:$account"
        val posted = mutableMapOf<Int, android.app.Notification>()
        val login = account.substringBeforeLast('@')
        val me = androidx.core.app.Person.Builder().setName(tr("You")).setKey("me:$login").build()
        // Oldest first, so the newest ends up on top.
        mails.take(8).sortedBy { it.receivedAt }.forEachIndexed { i, m ->
            val id = ("$account/${m.id}").hashCode()
            val sender = m.from.firstOrNull()
            val from = sender?.display ?: tr("(no sender)")
            val code = m.code
            val text = if (code != null) tr("Code: {code}", "code" to code) else m.subject
            // People (the People tab, VIPs) are conversations; the rest is grouped mail.
            val person = sender != null && (m.category == dev.tern.core.model.MailCategory.PEOPLE || vip(m))
            val b = NotificationCompat.Builder(ctx, if (person) CHANNEL else CHANNEL_OTHER)
                .setSmallIcon(R.drawable.ic_stat_tern)
                .setContentTitle(from)
                .setContentText(text)
                .setWhen(m.receivedAt * 1000).setShowWhen(true)
                .setAutoCancel(true)
                .addExtras(mailExtras(account, listOf(m.id)))
                .setContentIntent(open(ctx, account, m, id))
                .addAction(0, tr("Archive"), action(ctx, "archive", account, m, id))
                .addAction(0, tr("Mark as read"), action(ctx, "read", account, m, id))
                .addAction(
                    NotificationCompat.Action.Builder(0, tr("Reply"), action(ctx, "reply", account, m, id, mutable = true))
                        .addRemoteInput(replyInput(m))
                        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                        .setAllowGeneratedReplies(false).build(),
                )
            if (person) {
                val who = People.person(sender!!.name, sender.email)
                val body = if (code != null) text else listOf(m.subject, m.preview).filter { it.isNotBlank() }.joinToString("\n")
                b.setStyle(NotificationCompat.MessagingStyle(me).addMessage(body, m.receivedAt * 1000, who))
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setShortcutId(People.remember(ctx, sender.name, sender.email))
                    .addPerson(who)
                if (several) b.setSubText(login)
            } else {
                b.setStyle(NotificationCompat.BigTextStyle().bigText(listOf(m.subject, m.preview).filter { it.isNotBlank() }.joinToString("\n")))
                    .setCategory(NotificationCompat.CATEGORY_EMAIL)
                    .setGroup(group)
                    .setSortKey("%012d".format(Long.MAX_VALUE / 1000 - m.receivedAt))
            }
            if (i > 0) b.setSilent(true)
            if (Prefs.current.newMailSound && i == 0) b.setDefaults(NotificationCompat.DEFAULT_SOUND)
            val n = b.build()
            nm.notify(id, n)
            if (!person) posted[id] = n
        }
        summarize(ctx, account, posted)
    }

    /**
     * The Reply field, with short suggested answers as chips ([dev.tern.core.mail.quickReplies]);
     * a chip opens the field with that text, so it can be changed before it's sent.
     */
    private fun replyInput(m: EmailSummary): RemoteInput {
        val choices = dev.tern.core.mail.quickReplies(
            m.subject, m.preview, m.category, m.from.firstOrNull()?.email.orEmpty(), m.code, I18n.locale.language == "nl",
        )
        return RemoteInput.Builder(NotificationActions.REPLY_TEXT).setLabel(tr("Reply"))
            .setChoices(choices.toTypedArray<CharSequence>())
            .setEditChoicesBeforeSending(RemoteInput.EDIT_CHOICES_BEFORE_SENDING_ENABLED)
            .build()
    }

    /** The group's summary: shown by Android once two or more of the account's messages wait. */
    private fun summarize(ctx: Context, account: String, posted: Map<Int, android.app.Notification> = emptyMap()) {
        val group = "mail:$account"
        val sys = ctx.getSystemService(NotificationManager::class.java) ?: return
        // What's showing plus what was just posted (the list may not hold those yet).
        val children = (sys.activeNotifications.filter {
            it.packageName == ctx.packageName && it.notification.group == group &&
                (it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0
        }.associate { it.id to it.notification } + posted).values.sortedByDescending { it.`when` }
        val summaryId = account.hashCode()
        val nm = NotificationManagerCompat.from(ctx)
        if (children.size < 2) { nm.cancel(summaryId); return }
        val ids = children.flatMap { it.extras.getStringArray(EXTRA_IDS)?.toList().orEmpty() }
        val lines = children.take(6).map { n ->
            val e = n.extras
            "${e.getCharSequence(android.app.Notification.EXTRA_TITLE) ?: ""}: ${e.getCharSequence(android.app.Notification.EXTRA_TEXT) ?: ""}"
        }
        val title = tn("{n} new message", "{n} new messages", children.size)
        val b = NotificationCompat.Builder(ctx, CHANNEL_OTHER)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(title)
            .setContentText(children.mapNotNull { it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE) }.distinct().joinToString(", "))
            .setStyle(NotificationCompat.InboxStyle().setSummaryText(account.substringBeforeLast('@')).also { st -> lines.forEach { st.addLine(it) } }.setBigContentTitle(title))
            .setGroup(group).setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setSilent(true)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .addExtras(mailExtras(account, ids))
            .setContentIntent(PendingIntent.getActivity(ctx, summaryId, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        nm.notify(summaryId, b.build())
    }

    /**
     * After an inline reply: Android keeps the answered notification ("lifetime extended by
     * direct reply") until the app posts it again, and ignores a plain cancel. So it is posted
     * once more, quietly, saying the reply went, and then taken away.
     */
    fun replied(ctx: Context, account: String, id: Int) {
        val nm = NotificationManagerCompat.from(ctx)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        nm.notify(id, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(tr("Reply sent"))
            .setSilent(true)
            .setTimeoutAfter(1500)
            .addExtras(mailExtras(account, emptyList()))
            .build())
        nm.cancel(id)
    }

    /** After a message notification went away: the summary follows its group (or goes). */
    fun resummarize(ctx: Context) {
        val sys = ctx.getSystemService(NotificationManager::class.java) ?: return
        sys.activeNotifications.filter { it.packageName == ctx.packageName && it.notification.channelId in CHANNELS }
            .mapNotNull { it.notification.extras.getString(EXTRA_ACCOUNT) }.distinct()
            .forEach { summarize(ctx, it) }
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
            if (sbn.packageName != app.packageName || sbn.notification.channelId !in CHANNELS) continue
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
        resummarize(app)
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
