package dev.tern.beta.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import dev.tern.beta.R
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.EmailSummary
import dev.tern.core.model.MailCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home-screen widget: the unread count of the own accounts' inboxes, a People / All mail filter,
 * New message, and a scrolling list of unread conversations ([WidgetService] draws the rows:
 * avatar, sender + time, subject, Mark as read). Repeats (same sender and subject, e.g. alerts)
 * are one row with a count. With the app lock on only the count is shown. Each widget has its own
 * settings ([WidgetSettings], [WidgetConfigure]). Row taps go through
 * [WidgetTap]. Refreshed after syncs that changed mail ([dev.tern.beta.sync.AfterSync]).
 */
class TernWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        TernApp.instance.scope.launch {
            try { push(context, manager, ids) } finally { pending.finish() }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_FILTER) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                WidgetSettings.save(context, id, WidgetSettings.load(context, id).copy(people = intent.getBooleanExtra(EXTRA_PEOPLE, false)))
                refresh(context, intArrayOf(id))
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) = WidgetSettings.delete(context, appWidgetIds)

    /** One row: a conversation, or several with the same sender and subject ([count]). */
    data class Item(
        val sender: String, val senderEmail: String, val subject: String, val receivedAt: Long,
        val account: String, val accountColor: String?, val emailId: String, val threadId: String,
        /** Every conversation in the row, as `account|emailId|threadId` (Mark as read takes them all). */
        val members: List<String>, val count: Int,
    )

    /** What the widget shows; [allUnread] = every unread inbox message (People shows fewer). */
    data class Content(val unread: Int, val items: List<Item>, val locked: Boolean, val allUnread: Int = unread)

    companion object {
        const val ACTION_FILTER = "be.libreit.tern.WIDGET_FILTER"
        private const val EXTRA_PEOPLE = "people"
        private const val MAX_ROWS = 30

        /** Redraws [only] these widgets, or all of them. */
        fun refresh(context: Context, only: IntArray? = null) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = only ?: runCatching { manager.getAppWidgetIds(ComponentName(context, TernWidget::class.java)) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            TernApp.instance.scope.launch { runCatching { push(context, manager, ids) } }
        }

        private suspend fun push(context: Context, manager: AppWidgetManager, ids: IntArray) {
            for (id in ids) {
                val s = WidgetSettings.load(context, id)
                val content = runCatching { content(s.people, s.account) }.getOrNull()
                manager.updateAppWidget(id, views(context, id, content, s))
            }
            manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_list)
        }

        /** The settings screen's preview: the real widget with its first rows laid out directly (no list adapter). */
        fun previewViews(context: Context, s: WidgetSettings, data: Content?): RemoteViews {
            val v = views(context, AppWidgetManager.INVALID_APPWIDGET_ID, data, s)
            v.setViewVisibility(R.id.widget_list, View.GONE)
            val rows = data?.items.orEmpty().take(5)
            v.setViewVisibility(R.id.widget_empty, if (rows.isEmpty()) View.VISIBLE else View.GONE)
            v.setViewVisibility(R.id.widget_preview_rows, View.VISIBLE)
            val size = if (s.compact) 32 else 40
            for (item in rows) v.addView(R.id.widget_preview_rows, WidgetLook.row(context, item, s, WidgetLook.avatar(context, item, size)))
            return v
        }

        /** Words in Tern's own language (Settings › Language), not the phone's: the app may differ. */
        fun res(context: Context): android.content.res.Resources = context.createConfigurationContext(
            android.content.res.Configuration(context.resources.configuration).apply { setLocale(dev.tern.beta.ui.I18n.locale) },
        ).resources

        /** From the cache: own accounts' inboxes (shared accounts left out, like the desktop). */
        suspend fun content(peopleOnly: Boolean, account: String? = null): Content = withContext(Dispatchers.IO) {
            val db = TernApp.instance.db
            val all = db.accounts().list().filter { it.sharedFrom == null }
            // One account when the widget is set to it (and it still exists), else every own account.
            val own = all.filter { it.key == account }.ifEmpty { all }
            val colors = if (own.size > 1) own.associate { it.key to it.color.ifBlank { null } } else emptyMap()
            var unread = 0
            var allUnread = 0
            val inboxes = mutableListOf<Pair<String, String>>()
            for (a in own) {
                val inbox = db.mail().mailboxByRole(a.key, "inbox") ?: continue
                unread += inbox.unreadEmails
                inboxes += a.key to inbox.id
            }
            val locked = Prefs.current.appLock
            if (inboxes.isEmpty()) return@withContext Content(unread, emptyList(), locked)
            val where = inboxes.joinToString(" OR ") { "(m.account = ? AND m.mailboxId = ?)" }
            val args = inboxes.flatMap { listOf(it.first, it.second) }
            allUnread = unread
            val people = if (peopleOnly) " AND e.category = '${MailCategory.PEOPLE.key}'" else ""
            if (peopleOnly) {
                unread = db.query(androidx.sqlite.db.SimpleSQLiteQuery(
                    "SELECT COUNT(DISTINCT e.account || '|' || e.id) FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id " +
                        "WHERE e.seen = 0 AND ($where)$people", args.toTypedArray<Any>(),
                )).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }
            if (locked) return@withContext Content(unread, emptyList(), true, allUnread)
            val summaries = db.query(androidx.sqlite.db.SimpleSQLiteQuery(
                "SELECT e.summary, e.account FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id " +
                    "WHERE e.seen = 0 AND ($where)$people ORDER BY e.receivedAt DESC LIMIT 200", args.toTypedArray<Any>(),
            )).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val s = runCatching { TernJson.decodeFromString<EmailSummary>(c.getString(0)) }.getOrNull() ?: continue
                        add(c.getString(1) to s)
                    }
                }
            }
            Content(unread, group(summaries, colors), false, allUnread)
        }

        /** Newest first: one row per conversation, then rows with the same sender and subject merged. */
        internal fun group(summaries: List<Pair<String, EmailSummary>>, colors: Map<String, String?>): List<Item> {
            val seenThreads = HashSet<String>()
            val rows = LinkedHashMap<String, Item>()
            for ((account, s) in summaries) {
                if (!seenThreads.add("$account|${s.threadId}")) continue
                val f = s.from.firstOrNull()
                val email = f?.email.orEmpty()
                val subject = s.subject.trim().ifEmpty { s.preview.trim() }
                val key = "$account|${email.lowercase()}|${baseSubject(subject).lowercase()}"
                val member = "$account|${s.id}|${s.threadId}"
                val old = rows[key]
                if (old != null) { rows[key] = old.copy(members = old.members + member, count = old.count + 1); continue }
                if (rows.size >= MAX_ROWS) continue
                rows[key] = Item(
                    clip(f?.name?.takeIf { it.isNotBlank() && !it.contains("@") } ?: email, 60), email, clip(subject, 140),
                    s.receivedAt, account, colors[account], s.id, s.threadId, listOf(member), 1,
                )
            }
            return rows.values.toList()
        }

        private fun baseSubject(s: String) = s.replace(Regex("^((re|fw|fwd|aw|tr|antw|doorst)\\s*:\\s*)+", RegexOption.IGNORE_CASE), "").trim()

        private fun clip(s: String, max: Int) = if (s.length <= max) s else s.take(max - 1) + "…"

        @Suppress("DEPRECATION")
        private fun views(context: Context, widgetId: Int, data: Content?, s: WidgetSettings): RemoteViews {
            val v = RemoteViews(context.packageName, WidgetLook.layout(s))
            val res = res(context)
            val people = s.people
            val unread = data?.unread ?: 0
            v.setTextViewText(
                R.id.widget_count,
                when {
                    data == null -> res.getString(R.string.widget_open)
                    unread > 0 -> res.getQuantityString(R.plurals.widget_unread, unread, unread)
                    else -> res.getString(R.string.widget_none)
                },
            )
            v.setTextViewText(R.id.widget_empty, when {
                data == null || data.locked -> ""
                people && data.allUnread > 0 -> res.getQuantityString(R.plurals.widget_none_people_more, data.allUnread, data.allUnread)
                people -> res.getString(R.string.widget_none_people)
                else -> res.getString(R.string.widget_none)
            })
            WidgetLook.header(context, v, s)
            // All | People: the highlighted side is what the list shows; each side sets its mode.
            v.setViewVisibility(R.id.widget_filter, if (data?.locked == true) View.GONE else View.VISIBLE)
            for ((id, mode) in listOf(R.id.widget_filter_all to false, R.id.widget_filter_people to true)) {
                val on = mode == people
                v.setTextViewText(id, res.getString(if (mode) R.string.widget_people else R.string.widget_all))
                val what = res.getString(if (mode) R.string.widget_show_people else R.string.widget_show_all)
                v.setContentDescription(id, if (on) res.getString(R.string.widget_selected, what) else what)
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) continue
                v.setOnClickPendingIntent(id, PendingIntent.getBroadcast(
                    context, widgetId * 8 + if (mode) 5 else 4,
                    Intent(context, TernWidget::class.java).setAction(ACTION_FILTER)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId).putExtra(EXTRA_PEOPLE, mode),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ))
            }
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return v

            // The list: rows from WidgetService (a data URI per widget, so each gets its own adapter).
            val adapter = Intent(context, WidgetService::class.java)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                .setData(Uri.parse("tern-widget://list/$widgetId"))
            v.setRemoteAdapter(R.id.widget_list, adapter)
            v.setEmptyView(R.id.widget_list, R.id.widget_empty)
            // Row taps (open / mark as read) fill in this template; WidgetTap does the rest.
            v.setPendingIntentTemplate(R.id.widget_list, PendingIntent.getActivity(
                context, 3, Intent(context, WidgetTap::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))

            val open = Intent(context, dev.tern.beta.MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val openApp = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.widget_root, openApp)
            v.setOnClickPendingIntent(R.id.widget_count, openApp)
            v.setOnClickPendingIntent(R.id.widget_empty, openApp)
            val compose = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).setClass(context, dev.tern.beta.MainActivity::class.java)
            v.setOnClickPendingIntent(R.id.widget_compose,
                PendingIntent.getActivity(context, 1, compose, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            return v
        }
    }
}
