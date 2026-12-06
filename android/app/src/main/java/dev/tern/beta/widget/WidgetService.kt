package dev.tern.beta.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.graphics.ColorUtils
import dev.tern.beta.R
import dev.tern.beta.ui.avatarHue
import dev.tern.beta.ui.initials
import kotlinx.coroutines.runBlocking
import java.text.DateFormat
import java.util.Calendar

/** The widget's list rows (layout `tern_widget_row`), read from the cache by [TernWidget.content]. */
class WidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = Factory(applicationContext)

    private class Factory(private val context: Context) : RemoteViewsFactory {
        private var items: List<TernWidget.Item> = emptyList()
        private val avatars = HashMap<String, Bitmap>()

        override fun onCreate() {}
        override fun onDestroy() { avatars.clear() }

        // Called on a binder thread: blocking here is how collection widgets load their data.
        override fun onDataSetChanged() {
            val c = runCatching { runBlocking { TernWidget.content(TernWidget.peopleOnly(context)) } }.getOrNull()
            items = if (c == null || c.locked) emptyList() else c.items
        }

        override fun getCount() = items.size
        override fun getViewTypeCount() = 1
        override fun getItemId(position: Int) = items.getOrNull(position)?.let { "${it.account}|${it.threadId}".hashCode().toLong() } ?: position.toLong()
        override fun hasStableIds() = true
        override fun getLoadingView(): RemoteViews? = null

        override fun getViewAt(position: Int): RemoteViews {
            val v = RemoteViews(context.packageName, R.layout.tern_widget_row)
            val item = items.getOrNull(position) ?: return v
            v.setTextViewText(R.id.row_sender, if (item.count > 1) "${item.sender} (${item.count})" else item.sender)
            v.setTextViewText(R.id.row_time, time(item.receivedAt))
            v.setTextViewText(R.id.row_subject, item.subject)
            v.setViewVisibility(R.id.row_subject, if (item.subject.isEmpty()) View.GONE else View.VISIBLE)
            v.setImageViewBitmap(R.id.row_avatar, avatar(item))
            v.setContentDescription(R.id.row_read, TernWidget.res(context).getString(R.string.widget_mark_read))
            v.setOnClickFillInIntent(R.id.row, Intent()
                .putExtra(WidgetTap.EXTRA_WHAT, WidgetTap.OPEN)
                .putExtra(dev.tern.beta.push.Notifier.EXTRA_ACCOUNT, item.account)
                .putExtra(dev.tern.beta.push.Notifier.EXTRA_EMAIL, item.emailId)
                .putExtra(dev.tern.beta.push.Notifier.EXTRA_THREAD, item.threadId))
            v.setOnClickFillInIntent(R.id.row_read, Intent()
                .putExtra(WidgetTap.EXTRA_WHAT, WidgetTap.READ)
                .putExtra(WidgetTap.EXTRA_MEMBERS, item.members.toTypedArray()))
            return v
        }

        /** Today: the time; this year: day and month; older: the short date. */
        private fun time(unixSeconds: Long): String {
            val locale = dev.tern.beta.ui.I18n.locale
            val at = Calendar.getInstance().apply { timeInMillis = unixSeconds * 1000 }
            val now = Calendar.getInstance()
            val sameYear = at.get(Calendar.YEAR) == now.get(Calendar.YEAR)
            return when {
                sameYear && at.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR) ->
                    DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(at.time)
                sameYear -> java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, "dMMM"), locale).format(at.time)
                else -> DateFormat.getDateInstance(DateFormat.SHORT, locale).format(at.time)
            }
        }

        /** The app's avatar (gradient from the address's hue, white initials) + the account's colour dot. */
        private fun avatar(item: TernWidget.Item): Bitmap {
            val key = "${item.senderEmail}|${item.sender}|${item.accountColor}"
            avatars[key]?.let { return it }
            val px = (40 * context.resources.displayMetrics.density).toInt()
            val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val h = avatarHue(item.senderEmail.ifEmpty { item.sender })
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(0f, 0f, px.toFloat(), px.toFloat(),
                ColorUtils.HSLToColor(floatArrayOf(h, 0.75f, 0.62f)),
                ColorUtils.HSLToColor(floatArrayOf((h + 45) % 360, 0.70f, 0.52f)), Shader.TileMode.CLAMP)
            canvas.drawCircle(px / 2f, px / 2f, px / 2f, paint)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = px * 0.38f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val letters = initials(item.sender, item.senderEmail.ifEmpty { item.sender })
            canvas.drawText(letters, px / 2f, px / 2f - (text.descent() + text.ascent()) / 2, text)
            item.accountColor?.let { hex ->
                val color = runCatching { android.graphics.Color.parseColor(hex) }.getOrNull() ?: return@let
                // A cut-out ring in the widget's own background (light/dark/Material You), inside the bitmap.
                val r = px * 0.15f
                val ring = px * 0.06f
                val cx = px - r - ring
                canvas.drawCircle(cx, cx, r + ring, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = context.getColor(R.color.widget_bg) or 0xFF000000.toInt() })
                canvas.drawCircle(cx, cx, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
            }
            avatars[key] = bmp
            return bmp
        }
    }
}
