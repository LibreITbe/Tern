package dev.tern.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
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
import org.json.JSONObject

/** Home-screen widget: unread count and the newest unread messages (sender and
 *  subject). The content comes from Rust (src-tauri/src/widget.rs) through
 *  [TernWidgetData]; tapping opens Tern, the pencil starts a new message. With the
 *  app lock on, Rust sends only the count. */
class TernWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
    val views = views(context)
    for (id in ids) manager.updateAppWidget(id, views)
  }

  companion object {
    const val PREFS = "tern_widget"
    private val ROWS = intArrayOf(R.id.widget_row1, R.id.widget_row2, R.id.widget_row3, R.id.widget_row4)

    fun refresh(context: Context) {
      val manager = AppWidgetManager.getInstance(context)
      val ids = manager.getAppWidgetIds(ComponentName(context, TernWidget::class.java))
      if (ids.isEmpty()) return
      val views = views(context)
      for (id in ids) manager.updateAppWidget(id, views)
    }

    private fun views(context: Context): RemoteViews {
      val v = RemoteViews(context.packageName, R.layout.tern_widget)
      val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("data", null)
      val data = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
      val unread = data?.optInt("unread", 0) ?: 0
      v.setTextViewText(
        R.id.widget_count,
        when {
          data == null -> context.getString(R.string.widget_open)
          unread > 0 -> context.resources.getQuantityString(R.plurals.widget_unread, unread, unread)
          else -> context.getString(R.string.widget_none)
        },
      )
      val items = data?.optJSONArray("items")
      for ((i, row) in ROWS.withIndex()) {
        val item = items?.optJSONObject(i)
        if (item == null) {
          v.setViewVisibility(row, View.GONE)
          continue
        }
        val from = item.optString("from")
        val text = SpannableStringBuilder(from)
        text.setSpan(StyleSpan(Typeface.BOLD), 0, from.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.append("  ").append(item.optString("subject"))
        v.setTextViewText(row, text)
        v.setViewVisibility(row, View.VISIBLE)
      }
      val open = Intent(context, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
      v.setOnClickPendingIntent(
        R.id.widget_root,
        PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
      )
      val compose = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).setClass(context, MainActivity::class.java)
      v.setOnClickPendingIntent(
        R.id.widget_compose,
        PendingIntent.getActivity(context, 1, compose, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
      )
      return v
    }
  }
}

/** The widget's content from Rust (a broadcast inside the app; not exported, so
 *  other apps can't write to the widget). */
class TernWidgetData : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != "dev.tern.app.WIDGET_DATA") return
    val json = intent.getStringExtra("json") ?: return
    context.getSharedPreferences(TernWidget.PREFS, Context.MODE_PRIVATE)
      .edit().putString("data", json).apply()
    TernWidget.refresh(context)
  }
}
