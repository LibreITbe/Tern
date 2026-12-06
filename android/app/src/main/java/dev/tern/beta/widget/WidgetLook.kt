package dev.tern.beta.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import dev.tern.beta.R
import dev.tern.beta.ui.avatarHue
import dev.tern.beta.ui.initials
import java.text.DateFormat
import java.util.Calendar

/**
 * One widget's own settings (WidgetConfigure; SharedPreferences `tern_widget`, keys `w<id>.*`).
 * [show] "all" / "people" is also set by the widget's All | People switch.
 */
data class WidgetSettings(
    /** Background opacity in %: 100, 80, 60, 40 or 0. At 40 or less the text is white with a shadow ([clear]). */
    val opacity: Int = 100,
    /** "auto" (follow the phone), "light" or "dark". Not used when [clear]. */
    val theme: String = "auto",
    /** "all" / "people" (unread inbox mail), "flagged" or "later" (Reply later), across folders. */
    val show: String = ALL,
    /** One own account's key, or null for all own accounts. */
    val account: String? = null,
    val compact: Boolean = false,
    val tick: Boolean = true,
    /** A line with the next meeting (from an hour before until it ends), Join for video calls. */
    val meeting: Boolean = true,
) {
    val people get() = show == PEOPLE
    /** Unread inbox mail (the All | People switch applies), as opposed to a flagged / Reply later list. */
    val unread get() = show == ALL || show == PEOPLE
    val clear get() = opacity <= CLEAR_AT

    /** Fixed colour set: true = dark, false = light, null = follow the phone (XML colours). */
    val dark: Boolean? get() = when {
        clear -> true
        theme == "light" -> false
        theme == "dark" -> true
        else -> null
    }

    companion object {
        const val CLEAR_AT = 40
        const val ALL = "all"
        const val PEOPLE = "people"
        const val FLAGGED = "flagged"
        const val LATER = "later"
        val OPACITIES = listOf(100, 80, 60, 40, 0)
        private const val PREFS = "tern_widget"

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun load(context: Context, id: Int): WidgetSettings {
            val p = prefs(context)
            val k = "w$id."
            return WidgetSettings(
                opacity = p.getInt(k + "opacity", 100),
                theme = p.getString(k + "theme", "auto") ?: "auto",
                // Widgets placed before per-widget settings used one shared "people" switch.
                show = p.getString(k + "show", null) ?: if (p.getBoolean("people", false)) PEOPLE else ALL,
                account = p.getString(k + "account", null),
                compact = p.getBoolean(k + "compact", false),
                tick = p.getBoolean(k + "tick", true),
                meeting = p.getBoolean(k + "meeting", true),
            )
        }

        fun save(context: Context, id: Int, s: WidgetSettings) {
            val k = "w$id."
            prefs(context).edit()
                .putInt(k + "opacity", s.opacity)
                .putString(k + "theme", s.theme)
                .putString(k + "show", s.show)
                .putString(k + "account", s.account)
                .putBoolean(k + "compact", s.compact)
                .putBoolean(k + "tick", s.tick)
                .putBoolean(k + "meeting", s.meeting)
                .apply()
        }

        fun delete(context: Context, ids: IntArray) {
            val p = prefs(context)
            val e = p.edit()
            for (id in ids) p.all.keys.filter { it.startsWith("w$id.") }.forEach { e.remove(it) }
            e.apply()
        }
    }
}

/** Colours, layouts and rows of the widget, shared by the widget itself and the settings preview. */
object WidgetLook {
    data class Palette(val bg: Int, val fg: Int, val muted: Int, val accent: Int, val chip: Int, val onChip: Int, val track: Int)

    fun palette(context: Context, dark: Boolean): Palette = if (dark) Palette(
        context.getColor(R.color.widget_d_bg), context.getColor(R.color.widget_d_fg), context.getColor(R.color.widget_d_muted),
        context.getColor(R.color.widget_d_accent), context.getColor(R.color.widget_d_chip), context.getColor(R.color.widget_d_on_chip),
        context.getColor(R.color.widget_d_track),
    ) else Palette(
        context.getColor(R.color.widget_l_bg), context.getColor(R.color.widget_l_fg), context.getColor(R.color.widget_l_muted),
        context.getColor(R.color.widget_l_accent), context.getColor(R.color.widget_l_chip), context.getColor(R.color.widget_l_on_chip),
        context.getColor(R.color.widget_l_track),
    )

    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val WHITE_MUTED = 0xE6FFFFFF.toInt()

    fun layout(s: WidgetSettings) = if (s.clear) R.layout.tern_widget_clear else R.layout.tern_widget

    fun rowLayout(s: WidgetSettings) = when {
        s.compact && s.clear -> R.layout.tern_widget_row_compact_clear
        s.compact -> R.layout.tern_widget_row_compact
        s.clear -> R.layout.tern_widget_row_clear
        else -> R.layout.tern_widget_row
    }

    /**
     * A text colour: [fixed] when the widget has a fixed colour set, else the XML colour [res]
     * (re-resolved by the launcher when the phone switches dark mode; Android 12+ can say so
     * from code, older versions get today's value).
     */
    private fun text(context: Context, v: RemoteViews, id: Int, res: Int, fixed: Int?) {
        when {
            fixed != null -> v.setTextColor(id, fixed)
            Build.VERSION.SDK_INT >= 31 -> v.setColorStateList(id, "setTextColor", res)
            else -> v.setTextColor(id, context.getColor(res))
        }
    }

    /** Background, header colours and the All | People switch's look. */
    fun header(context: Context, v: RemoteViews, s: WidgetSettings) {
        val pal = s.dark?.let { palette(context, it) }
        if (s.opacity <= 0) v.setViewVisibility(R.id.widget_bg_img, View.GONE)
        else {
            v.setInt(R.id.widget_bg_img, "setImageAlpha", s.opacity * 255 / 100)
            pal?.let { v.setInt(R.id.widget_bg_img, "setColorFilter", it.bg) }
        }
        if (!s.clear) {
            text(context, v, R.id.widget_count, R.color.widget_fg, pal?.fg)
            text(context, v, R.id.widget_empty, R.color.widget_muted, pal?.muted)
        }
        v.setImageViewResource(R.id.widget_compose, when (s.dark) {
            true -> R.drawable.widget_compose_d
            false -> R.drawable.widget_compose_l
            null -> R.drawable.widget_compose
        })
        v.setInt(R.id.widget_filter, "setBackgroundResource", when (s.dark) {
            true -> R.drawable.widget_track_d
            false -> R.drawable.widget_track_l
            null -> R.drawable.widget_track
        })
        for ((id, mode) in listOf(R.id.widget_filter_all to false, R.id.widget_filter_people to true)) {
            val on = mode == s.people
            v.setInt(id, "setBackgroundResource", when {
                !on -> 0
                s.dark == true -> R.drawable.widget_chip_d
                s.dark == false -> R.drawable.widget_chip_l
                else -> R.drawable.widget_chip
            })
            when {
                on -> text(context, v, id, R.color.widget_on_chip, pal?.onChip)
                s.clear -> v.setTextColor(id, WHITE_MUTED)
                else -> text(context, v, id, R.color.widget_muted, pal?.muted)
            }
        }
    }

    /** The next-meeting line: its background like the switch's track, Join like the chosen side. */
    fun meeting(context: Context, v: RemoteViews, s: WidgetSettings) {
        val pal = s.dark?.let { palette(context, it) }
        v.setInt(R.id.widget_meeting, "setBackgroundResource", when (s.dark) {
            true -> R.drawable.widget_track_d
            false -> R.drawable.widget_track_l
            null -> R.drawable.widget_track
        })
        v.setInt(R.id.widget_meeting_join, "setBackgroundResource", when (s.dark) {
            true -> R.drawable.widget_chip_d
            false -> R.drawable.widget_chip_l
            null -> R.drawable.widget_chip
        })
        text(context, v, R.id.widget_meeting_join, R.color.widget_on_chip, pal?.onChip)
        if (!s.clear) {
            text(context, v, R.id.widget_meeting_time, R.color.widget_accent, pal?.accent)
            text(context, v, R.id.widget_meeting_title, R.color.widget_fg, pal?.fg)
        }
    }

    /** One list row; the click fill-ins go to the list's template ([TernWidget]). */
    fun row(context: Context, item: TernWidget.Item, s: WidgetSettings, avatar: Bitmap): RemoteViews {
        val v = RemoteViews(context.packageName, rowLayout(s))
        v.setTextViewText(R.id.row_sender, if (item.count > 1) "${item.sender} (${item.count})" else item.sender)
        v.setTextViewText(R.id.row_time, time(item.receivedAt))
        v.setTextViewText(R.id.row_subject, item.subject)
        v.setViewVisibility(R.id.row_subject, if (item.subject.isEmpty()) View.GONE else View.VISIBLE)
        v.setImageViewBitmap(R.id.row_avatar, avatar)
        if (!s.clear) {
            val pal = s.dark?.let { palette(context, it) }
            text(context, v, R.id.row_sender, R.color.widget_fg, pal?.fg)
            text(context, v, R.id.row_time, R.color.widget_accent, pal?.accent)
            text(context, v, R.id.row_subject, R.color.widget_muted, pal?.muted)
            pal?.let { v.setInt(R.id.row_read, "setColorFilter", it.muted) }
        } else v.setInt(R.id.row_read, "setColorFilter", WHITE)
        v.setViewVisibility(R.id.row_read, if (s.tick) View.VISIBLE else View.GONE)
        v.setContentDescription(R.id.row_read, TernWidget.res(context).getString(when (s.show) {
            WidgetSettings.FLAGGED -> R.string.widget_unflag
            WidgetSettings.LATER -> R.string.widget_later_done
            else -> R.string.widget_mark_read
        }))
        v.setOnClickFillInIntent(R.id.row, Intent()
            .putExtra(WidgetTap.EXTRA_WHAT, WidgetTap.OPEN)
            .putExtra(dev.tern.beta.push.Notifier.EXTRA_ACCOUNT, item.account)
            .putExtra(dev.tern.beta.push.Notifier.EXTRA_EMAIL, item.emailId)
            .putExtra(dev.tern.beta.push.Notifier.EXTRA_THREAD, item.threadId))
        // The tick takes the row off this list: read (unread lists), unflag, or done with Reply later.
        v.setOnClickFillInIntent(R.id.row_read, Intent()
            .putExtra(WidgetTap.EXTRA_WHAT, WidgetTap.READ)
            .putExtra(WidgetTap.EXTRA_ACTION, tickAction(s))
            .putExtra(WidgetTap.EXTRA_MEMBERS, item.members.toTypedArray()))
        return v
    }

    fun tickAction(s: WidgetSettings) = when (s.show) {
        WidgetSettings.FLAGGED -> "unflag"
        WidgetSettings.LATER -> "notlater"
        else -> "read"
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

    /**
     * The app's avatar (gradient from the address's hue, white initials) + the account's colour
     * dot, cut out of the circle (transparent ring), so it looks right on any background.
     */
    fun avatar(context: Context, item: TernWidget.Item, sizeDp: Int): Bitmap {
        val px = (sizeDp * context.resources.displayMetrics.density).toInt()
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
            val r = px * 0.15f
            val ring = px * 0.06f
            val c = px - r - ring
            canvas.drawCircle(c, c, r + ring, Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) })
            canvas.drawCircle(c, c, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        }
        return bmp
    }
}
