package dev.tern.beta.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import kotlinx.coroutines.runBlocking

/** The widget's list rows ([WidgetLook.row]), read from the cache by [TernWidget.content]; one factory per widget. */
class WidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        Factory(applicationContext, intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID))

    private class Factory(private val context: Context, private val widgetId: Int) : RemoteViewsFactory {
        private var items: List<TernWidget.Item> = emptyList()
        private var settings = WidgetSettings()
        private val avatars = HashMap<String, Bitmap>()

        override fun onCreate() {}
        override fun onDestroy() { avatars.clear() }

        // Called on a binder thread: blocking here is how collection widgets load their data.
        override fun onDataSetChanged() {
            settings = WidgetSettings.load(context, widgetId)
            val c = runCatching { runBlocking { TernWidget.content(settings.people, settings.account) } }.getOrNull()
            items = if (c == null || c.locked) emptyList() else c.items
        }

        override fun getCount() = items.size
        // Every row layout a widget can switch between (normal / compact × plain / clear).
        override fun getViewTypeCount() = 4
        override fun getItemId(position: Int) = items.getOrNull(position)?.let { "${it.account}|${it.threadId}".hashCode().toLong() } ?: position.toLong()
        override fun hasStableIds() = true
        override fun getLoadingView(): RemoteViews? = null

        override fun getViewAt(position: Int): RemoteViews {
            val item = items.getOrNull(position) ?: return RemoteViews(context.packageName, WidgetLook.rowLayout(settings))
            val size = if (settings.compact) 32 else 40
            val bmp = avatars.getOrPut("${item.senderEmail}|${item.sender}|${item.accountColor}|$size") { WidgetLook.avatar(context, item, size) }
            return WidgetLook.row(context, item, settings, bmp)
        }
    }
}
