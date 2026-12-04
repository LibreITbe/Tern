package dev.tern.beta.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.view.MotionEvent
import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.tern.beta.TernApp
import dev.tern.beta.store.AccountRow
import dev.tern.beta.sync.ConnState
import dev.tern.core.jmap.TernJson
import dev.tern.core.misc.Logo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The mail server's logo as the account icon (port of src-tauri logo.rs `account_logo`):
 * `/logo.svg` on the account's own host (shared accounts: the parent's), fetched without
 * cookies or referer, 10 s, same-host redirects only (never https → http, ≤ 3), ≤ 512 KB,
 * sniffed (raster or SVG; the content type is ignored). Cached in the `setting` row
 * `logo:<account>` (also "no logo"), asked again at most daily and only while connected;
 * network errors and 5xx keep the cache.
 *
 * Shown: raster logos as bitmaps; SVG (Android has no decoder) only as a `data:` URL in an
 * `<img>` inside a tiny WebView with JavaScript, network, file and content access off (the
 * security rule: the server logo is the only SVG ever shown, never inline).
 */
object AccountLogos {
    @Serializable
    private data class Cached(val checkedAt: Long, val mime: String? = null, val data: String? = null)

    sealed class Shown {
        class Raster(val bitmap: ImageBitmap) : Shown()
        class Svg(val dataUrl: String) : Shown()
    }

    private sealed class Fetched {
        class Image(val mime: String, val bytes: ByteArray) : Fetched()
        data object None : Fetched()
        data object Unreachable : Fetched()
    }

    private val memory = ConcurrentHashMap<String, Pair<String?, Shown?>>()
    private val lastTry = ConcurrentHashMap<String, Long>()
    private fun key(account: String) = "logo:$account"

    private val http by lazy {
        // No cookie jar and no Referer (OkHttp sends neither by default); redirects by hand.
        OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** The account's logo, or null (the colour dot). Refreshes when due and [online]. */
    suspend fun logo(account: AccountRow, online: Boolean): Shown? = withContext(Dispatchers.IO) {
        val app = TernApp.instance
        val raw = app.db.settings().get(key(account.key))
        val cached = raw?.let { runCatching { TernJson.decodeFromString<Cached>(it) }.getOrNull() }
        val now = System.currentTimeMillis() / 1000
        val due = cached == null || now - cached.checkedAt >= Logo.REFRESH_EVERY || cached.checkedAt > now
        val nowMs = System.currentTimeMillis()
        if (!(online && due && (lastTry[account.key]?.let { nowMs - it >= Logo.RETRY_EVERY_MS } ?: true)))
            return@withContext shown(account.key, cached)
        lastTry[account.key] = nowMs
        // A shared account lives on its owner's server: ask that one.
        val server = account.sharedFrom?.let { app.db.accounts().get(it)?.server } ?: account.server
        val next = when (val f = fetch(server)) {
            Fetched.Unreachable -> return@withContext shown(account.key, cached)
            Fetched.None -> Cached(now)
            is Fetched.Image -> Cached(now, f.mime, android.util.Base64.encodeToString(f.bytes, android.util.Base64.NO_WRAP))
        }
        app.db.settings().put(dev.tern.beta.store.SettingRow(key(account.key), TernJson.encodeToString(Cached.serializer(), next)))
        shown(account.key, next)
    }

    /** Decoded once per cached value. */
    private fun shown(account: String, c: Cached?): Shown? {
        val data = c?.data ?: return null
        val mime = c.mime ?: return null
        memory[account]?.let { (d, s) -> if (d == data) return s }
        val s: Shown? = if (mime == "image/svg+xml") Shown.Svg("data:image/svg+xml;base64,$data")
        else runCatching {
            val bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= 96 && opts.outHeight / (sample * 2) >= 96) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        }.getOrNull()?.let { Shown.Raster(it) }
        memory[account] = data to s
        return s
    }

    /** `<base>/logo.svg`, if it is an image. */
    private fun fetch(base: String): Fetched {
        val origin = "${base.trimEnd('/')}/logo.svg".toHttpUrlOrNull() ?: return Fetched.None
        var url = origin
        var hops = 0
        while (true) {
            val req = Request.Builder().url(url).header("User-Agent", "Tern").build()
            val resp = try { http.newCall(req).execute() } catch (e: Exception) { return Fetched.Unreachable }
            resp.use { r ->
                if (r.isRedirect) {
                    hops++
                    val to = r.header("Location")?.let { url.resolve(it) } ?: return Fetched.None
                    if (!Logo.redirectAllowed(origin.toUri(), to.toUri(), hops)) return Fetched.None
                    url = to
                    return@use
                }
                if (r.code >= 500 || r.code == 429) return Fetched.Unreachable
                if (!r.isSuccessful || r.body.contentLength() > Logo.MAX_BYTES) return Fetched.None
                val bytes = try {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    r.body.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (out.size() + n > Logo.MAX_BYTES) return Fetched.None
                            out.write(buf, 0, n)
                        }
                    }
                    out.toByteArray()
                } catch (e: Exception) { return Fetched.Unreachable }
                val mime = Logo.logoType(bytes) ?: return Fetched.None
                return Fetched.Image(mime, bytes)
            }
        }
    }
}

/**
 * The account's server logo at [size], or [fallback] (the colour dot) when there is none.
 */
@Composable
fun AccountIcon(account: AccountRow, size: Dp, modifier: Modifier = Modifier, fallback: @Composable () -> Unit) {
    val status by TernApp.instance.accounts.status.collectAsState()
    val online = status[account.key]?.state == ConnState.ONLINE
    val logo by produceState<AccountLogos.Shown?>(null, account.key, account.server, account.sharedFrom, online) {
        value = runCatching { AccountLogos.logo(account, online) }.getOrNull()
    }
    when (val l = logo) {
        is AccountLogos.Shown.Raster -> Image(l.bitmap, null, modifier.size(size), contentScale = ContentScale.Fit)
        is AccountLogos.Shown.Svg -> Box(modifier.size(size)) { SvgLogo(l.dataUrl, Modifier.size(size)) }
        null -> fallback()
    }
}

/** An SVG logo as `data:` URL in an `<img>`: no scripts, no network, no files; touches pass through. */
@Composable
private fun SvgLogo(dataUrl: String, modifier: Modifier) {
    AndroidView(
        factory = { ctx -> LogoWebView(ctx) },
        update = { w ->
            if (w.tag != dataUrl) {
                w.tag = dataUrl
                val html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
                    "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'\">" +
                    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                    "<style>html,body{margin:0;padding:0;background:transparent;overflow:hidden}" +
                    "img{display:block;width:100vw;height:100vh;object-fit:contain}</style></head>" +
                    "<body><img alt=\"\" src=\"$dataUrl\"></body></html>"
                w.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        },
        modifier = modifier,
    )
}

/** A locked-down WebView that never takes touches (the row under it stays clickable). */
private class LogoWebView(ctx: Context) : WebView(ctx) {
    init {
        settings.javaScriptEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.blockNetworkLoads = true
        settings.setSupportZoom(false)
        settings.saveFormData = false
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        isLongClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        overScrollMode = OVER_SCROLL_NEVER
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(event: MotionEvent?): Boolean = false
}
