package dev.tern.beta.push

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.tern.beta.MainActivity
import dev.tern.beta.ui.Photos
import dev.tern.beta.ui.avatarHue
import dev.tern.beta.ui.initials

/**
 * People as Android knows them (conversations): a [Person] with their picture (contact photo or
 * Gravatar, else initials in the avatar colours) and a long-lived sharing shortcut per address.
 * The shortcut makes mail from them a conversation notification (its own place in the shade,
 * priority / silence per person in Android's settings) and puts them in the share sheet
 * (`res/xml/shortcuts.xml` share-target, category [SHARE_CATEGORY]). Opening the shortcut writes to them.
 */
object People {
    const val SHARE_CATEGORY = "be.libreit.tern.category.SHARE_TARGET"
    private const val PREFIX = "person:"

    fun shortcutId(email: String) = PREFIX + email.trim().lowercase()

    /** The address a share-sheet target stands for (the intent's shortcut id), or null. */
    fun addressOf(shortcutId: String?): String? = shortcutId?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf { it.contains('@') }

    suspend fun person(name: String?, email: String): Person {
        val key = email.trim().lowercase()
        return Person.Builder()
            .setName(name?.takeIf { it.isNotBlank() && !it.contains('@') } ?: key)
            .setKey(key)
            .setUri("mailto:$key")
            .setIcon(icon(name, key))
            .build()
    }

    /**
     * Pushes (or refreshes) the person's shortcut: Android ranks them by use and drops the least
     * used when there are too many. Called for people whose mail is announced and people written to.
     */
    suspend fun remember(ctx: Context, name: String?, email: String): String? {
        val key = email.trim().lowercase()
        if (!key.contains('@') || dev.tern.core.mail.isAutomatedSender(key)) return null
        val p = person(name, key)
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$key")).setClass(ctx, MainActivity::class.java)
        val label = p.name?.toString() ?: key
        val info = ShortcutInfoCompat.Builder(ctx, shortcutId(key))
            .setShortLabel(label.take(24))
            .setLongLabel(label)
            .setIcon(p.icon)
            .setPerson(p)
            .setLongLived(true)
            .setIntent(intent)
            .setCategories(setOf(SHARE_CATEGORY))
            .build()
        return runCatching { ShortcutManagerCompat.pushDynamicShortcut(ctx, info); info.id }.getOrNull()
    }

    private suspend fun icon(name: String?, email: String): IconCompat {
        val size = 192
        val photo = runCatching { Photos.bitmapFor(email) }.getOrNull()?.asAndroidBitmap()
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (photo != null) {
            // Centre-cropped into a circle.
            val side = minOf(photo.width, photo.height)
            val src = Bitmap.createBitmap(photo, (photo.width - side) / 2, (photo.height - side) / 2, side, side)
            val scaled = Bitmap.createScaledBitmap(src, size, size, true)
            paint.shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            c.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        } else {
            // Avatar.svelte's gradient + white initials.
            val h = avatarHue(email)
            paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(),
                Color.hsl(h, 0.75f, 0.62f).toArgb(), Color.hsl((h + 45) % 360, 0.70f, 0.52f).toArgb(), Shader.TileMode.CLAMP)
            c.drawCircle(size / 2f, size / 2f, size / 2f, paint)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = size * 0.38f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val label = initials(name, email)
            c.drawText(label, size / 2f, size / 2f - (text.descent() + text.ascent()) / 2, text)
        }
        return IconCompat.createWithBitmap(out)
    }
}
