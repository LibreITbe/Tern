package dev.tern.beta.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.widget.RemoteViews
import dev.tern.beta.MainActivity
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.EmailSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home-screen widget (port of the Tauri app's TernWidget + widget.rs): the unread count of the
 * own accounts' inboxes and the four newest unread messages (sender and subject). With the app
 * lock on only the count is shown. Tapping opens Tern, the pencil starts a new message.
 * Refreshed after syncs that changed mail ([dev.tern.beta.sync.AfterSync]).
 */
class TernWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        TernApp.instance.scope.launch {
            try { push(context, manager, ids) } finally { pending.finish() }
        }
    }

    /** One unread message line: who, what, and which message tapping it opens. */
    data class Item(val sender: String, val subject: String, val account: String, val emailId: String, val threadId: String)

    /** What the widget shows: the count and up to four message lines. */
    data class Content(val unread: Int, val items: List<Item>)

    companion object {
        private val ROWS = intArrayOf(R.id.widget_row1, R.id.widget_row2, R.id.widget_row3, R.id.widget_row4)

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = runCatching { manager.getAppWidgetIds(ComponentName(context, TernWidget::class.java)) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            TernApp.instance.scope.launch { runCatching { push(context, manager, ids) } }
        }

        private suspend fun push(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val content = runCatching { content() }.getOrNull()
            val views = views(context, content)
            for (id in ids) manager.updateAppWidget(id, views)
        }

        /** From the cache: own accounts' inboxes (shared accounts left out, like the desktop). */
        suspend fun content(): Content = withContext(Dispatchers.IO) {
            val db = TernApp.instance.db
            val own = db.accounts().list().filter { it.sharedFrom == null }.map { it.key }
            var unread = 0
            val inboxes = mutableListOf<Pair<String, String>>()

            for (a in own) {
                val inbox = db.mail().mailboxByRole(a, "inbox") ?: continue
                unread += inbox.unreadEmails
                inboxes += a to inbox.id
            }
            val locked = Prefs.current.appLock
            val items = if (locked || inboxes.isEmpty()) emptyList() else {
                val where = inboxes.joinToString(" OR ") { "(m.account = ? AND m.mailboxId = ?)" }
                val args = inboxes.flatMap { listOf(it.first, it.second) }.toTypedArray<Any>()
                db.query(androidx.sqlite.db.SimpleSQLiteQuery(
                    "SELECT e.summary, e.account FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id " +
                        "WHERE e.seen = 0 AND ($where) ORDER BY e.receivedAt DESC LIMIT 4", args,
                )).use { c ->
                    buildList {
                        while (c.moveToNext()) {
                            val s = runCatching { TernJson.decodeFromString<EmailSummary>(c.getString(0)) }.getOrNull() ?: continue
                            val f = s.from.firstOrNull()
                            add(Item(clip(f?.name?.ifBlank { null } ?: f?.email ?: "", 60), clip(s.subject, 120), c.getString(1), s.id, s.threadId))
                        }
                    }
                }
            }
            Content(unread, items)
        }

        private fun clip(s: String, max: Int) = if (s.length <= max) s else s.take(max - 1) + "…"

        private fun views(context: Context, data: Content?): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.tern_widget)
            val unread = data?.unread ?: 0
            // Tern's own language (Settings › Language), not the phone's: the app may differ.
            val res = context.createConfigurationContext(
                android.content.res.Configuration(context.resources.configuration).apply { setLocale(dev.tern.beta.ui.I18n.locale) },
            ).resources
            v.setTextViewText(
                R.id.widget_count,
                when {
                    data == null -> res.getString(R.string.widget_open)
                    unread > 0 -> res.getQuantityString(R.plurals.widget_unread, unread, unread)
                    else -> res.getString(R.string.widget_none)
                },
            )
            for ((i, row) in ROWS.withIndex()) {
                val item = data?.items?.getOrNull(i)
                if (item == null) { v.setViewVisibility(row, View.GONE); continue }
                val text = SpannableStringBuilder(item.sender)
                text.setSpan(StyleSpan(Typeface.BOLD), 0, item.sender.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.append("  ").append(item.subject)
                v.setTextViewText(row, text)
                v.setViewVisibility(row, View.VISIBLE)
                // Tapping a line opens that message (as a notification tap does).
                val openOne = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .setData(Uri.parse("tern-widget://open/$i"))
                    .putExtra(dev.tern.beta.push.Notifier.EXTRA_ACCOUNT, item.account)
                    .putExtra(dev.tern.beta.push.Notifier.EXTRA_EMAIL, item.emailId)
                    .putExtra(dev.tern.beta.push.Notifier.EXTRA_THREAD, item.threadId)
                v.setOnClickPendingIntent(row,
                    PendingIntent.getActivity(context, 10 + i, openOne, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            val open = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            v.setOnClickPendingIntent(R.id.widget_root,
                PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            val compose = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).setClass(context, MainActivity::class.java)
            v.setOnClickPendingIntent(R.id.widget_compose,
                PendingIntent.getActivity(context, 1, compose, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            return v
        }
    }
}
