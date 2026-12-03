package dev.tern.beta.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.tern.beta.TernApp
import dev.tern.beta.contacts.ContactsData
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.Looks
import dev.tern.beta.ui.Style
import dev.tern.beta.ui.hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Aurora's own background on this device (port of AuroraBackdrop.svelte + backdrop.svelte.ts):
 * a picture (blurred, under a tint strong enough that text keeps WCAG AA even over a black or
 * white photo) or a built-in gradient, always under the aurora glows. Static. The picture is
 * copied to `<files>/aurora-backdrop` (≤ 10 MB, raster sniffed); `Settings.auroraBackdrop` is
 * per device ("", "image", "northern", "sunset", "deepSea").
 */
object AuroraBackdrop {
    const val MAX_BYTES = 10 * 1024 * 1024
    private const val FILE = "aurora-backdrop"

    /** The blurred picture (small; drawn scaled up), once loaded. */
    val picture = mutableStateOf<ImageBitmap?>(null)
    /** A picture is stored on this device. */
    val hasPicture = mutableStateOf(false)
    private var loaded = false

    private fun file(context: Context) = File(context.filesDir, FILE)

    /** Reads the stored picture once (call from a coroutine). */
    suspend fun load(context: Context = TernApp.instance) {
        if (loaded) return
        loaded = true
        withContext(Dispatchers.IO) {
            val f = file(context)
            hasPicture.value = f.exists()
            if (f.exists()) picture.value = runCatching { blurred(f.readBytes()) }.getOrNull()
        }
    }

    /** Copies a picked picture; returns an error message (English, translated by the UI) or null. */
    suspend fun choose(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val bytes = runCatching { context.contentResolver.openInputStream(uri)?.use { ContactsData.readMax(it, MAX_BYTES) } }.getOrNull()
            ?: return@withContext "the picture is too large (at most 10 MB)"
        if (ContactsData.sniffRaster(bytes) == null) return@withContext "that file isn't a picture Tern can show (PNG, JPEG, GIF, WebP or BMP)"
        val small = runCatching { blurred(bytes) }.getOrNull() ?: return@withContext "that file isn't a picture Tern can show (PNG, JPEG, GIF, WebP or BMP)"
        file(context).writeBytes(bytes)
        picture.value = small
        hasPicture.value = true
        loaded = true
        null
    }

    suspend fun remove(context: Context) = withContext(Dispatchers.IO) {
        file(context).delete()
        picture.value = null
        hasPicture.value = false
    }

    /**
     * CSS `blur(40px) saturate(1.2)` without RenderEffect (any Android version): decode small,
     * scale down to ~48 px and box-blur; drawing it scaled up with bilinear filtering does the rest.
     */
    private fun blurred(bytes: ByteArray): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 256 && bounds.outHeight / (sample * 2) >= 256) sample *= 2
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val w = 48
        val h = max(1, (48f * src.height / src.width).toInt()).coerceAtMost(144)
        val small = Bitmap.createScaledBitmap(src, w, h, true).copy(Bitmap.Config.ARGB_8888, true)
        if (small !== src) src.recycle()
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        repeat(2) { boxBlur(px, w, h, 2) }
        small.setPixels(px, 0, w, 0, 0, w, h)
        return small.asImageBitmap()
    }

    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        fun pass(src: IntArray, dst: IntArray, horizontal: Boolean) {
            val outer = if (horizontal) h else w
            val inner = if (horizontal) w else h
            for (o in 0 until outer) for (i in 0 until inner) {
                var a = 0; var rr = 0; var g = 0; var b = 0; var n = 0
                for (k in -r..r) {
                    val j = (i + k).coerceIn(0, inner - 1)
                    val p = if (horizontal) src[o * w + j] else src[j * w + o]
                    a += p ushr 24; rr += (p shr 16) and 0xff; g += (p shr 8) and 0xff; b += p and 0xff; n++
                }
                val idx = if (horizontal) o * w + i else i * w + o
                dst[idx] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        pass(px, tmp, true)
        pass(tmp, px, false)
    }
}

/** A built-in gradient: CSS angle, colours, and one radial glow (ellipse, centre in fractions). */
private class Preset(val angle: Float, val stops: List<Color>, val glow: Color, val gx: Float, val gy: Float, val rx: Float, val ry: Float)

private fun preset(kind: String, dark: Boolean): Preset? = when (kind) {
    "northern" -> if (dark) Preset(165f, listOf(hex("#04211b"), hex("#061a24"), hex("#120c2a")), hex("#052a25"), 0.5f, 0.18f, 70f, 22f)
        else Preset(160f, listOf(hex("#dcf7ec"), hex("#d6eef8"), hex("#e8e2fb")), hex("#c9f3e1"), 0.5f, 0.18f, 70f, 22f)
    "sunset" -> if (dark) Preset(165f, listOf(hex("#2a0f12"), hex("#220b22"), hex("#130a26")), hex("#33121a"), 0.8f, 1f, 60f, 26f)
        else Preset(160f, listOf(hex("#fde7d9"), hex("#fbe0ea"), hex("#efe3fb")), hex("#fcdccb"), 0.8f, 1f, 60f, 26f)
    "deepSea" -> if (dark) Preset(165f, listOf(hex("#021627"), hex("#04192e"), hex("#031c1f")), hex("#032a33"), 0.2f, 1f, 60f, 30f)
        else Preset(160f, listOf(hex("#d9eef7"), hex("#d8e6f8"), hex("#dcf3f1")), hex("#cfe9ef"), 0.2f, 1f, 60f, 30f)
    else -> null
}

private fun DrawScope.drawPreset(p: Preset) {
    // CSS linear-gradient angle: 0deg = to top, 90deg = to right.
    val rad = Math.toRadians(p.angle.toDouble())
    val dx = sin(rad).toFloat(); val dy = -cos(rad).toFloat()
    val half = (kotlin.math.abs(size.width * dx) + kotlin.math.abs(size.height * dy)) / 2
    val c = Offset(size.width / 2, size.height / 2)
    drawRect(Brush.linearGradient(p.stops, c - Offset(dx * half, dy * half), c + Offset(dx * half, dy * half)))
    // The ellipse "Xrem Yrem at x% y%" (1rem = 14dp): a circle of radius ry, stretched sideways.
    val ry = p.ry * 14 * density
    val stretch = p.rx / p.ry
    val centre = Offset(size.width * p.gx, size.height * p.gy)
    scale(stretch, 1f, centre) {
        drawCircle(Brush.radialGradient(listOf(p.glow, p.glow.copy(alpha = 0f)), centre, ry), ry, centre)
    }
}

/**
 * Hook for [dev.tern.beta.ui.canvasBackground]: drawn over the look's base gradient and under
 * its glows, only in Aurora with a background chosen.
 */
@Composable
fun Modifier.auroraBackdrop(): Modifier {
    val prefs = Prefs.value.collectAsState()
    if (Looks.style.value != Style.AURORA) return this
    val kind = prefs.value.auroraBackdrop
    if (kind.isEmpty()) return this
    val dark = LocalTokens.current.dark
    if (kind == "image") {
        androidx.compose.runtime.LaunchedEffect(Unit) { AuroraBackdrop.load() }
        val img = AuroraBackdrop.picture.value ?: return this
        val base = if (dark) hex("#0b0a1c") else hex("#f4f2fb")
        val tint = if (dark) Color(8, 8, 20).copy(alpha = 0.88f) else Color(250, 249, 253).copy(alpha = 0.9f)
        val filter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.2f) })
        return drawBehind {
            drawRect(base)
            // Cover the screen, keeping the picture's shape.
            val s = max(size.width / img.width, size.height / img.height)
            val w = (img.width * s).toInt(); val h = (img.height * s).toInt()
            drawImage(
                img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
                dstOffset = IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()), dstSize = IntSize(w, h),
                filterQuality = FilterQuality.High, colorFilter = filter,
            )
            drawRect(tint)
        }
    }
    val p = preset(kind, dark) ?: return this
    return drawBehind { drawPreset(p) }
}
