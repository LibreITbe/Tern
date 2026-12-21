package dev.tern.beta.settings

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.caverock.androidsvg.SVG
import dev.tern.beta.TernApp
import dev.tern.beta.settings.pages.dohLookup
import dev.tern.beta.store.BlobRow
import dev.tern.core.mail.VmcResult
import dev.tern.core.mail.bimiRecord
import dev.tern.core.mail.dmarcEnforced
import dev.tern.core.mail.organisationalDomain
import dev.tern.core.mail.verifyVmc
import dev.tern.core.misc.RecordType
import dev.tern.core.misc.Resolver
import dev.tern.core.misc.validName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Opt-in brand logos (BIMI; port of src-tauri brand.rs, `Settings.brandLogos`, off by default).
 * Only asked for mail whose DMARC check passed for its From domain (`EmailSummary.brand`,
 * `SenderCheck.brandDomain`). The domain (or its organisational domain) must enforce DMARC and
 * publish a `v=BIMI1` record whose certificate is a valid mark certificate for it
 * (`dev.tern.core.mail.verifyVmc`); the logo is the SVG inside the certificate. DNS goes to
 * Quad9 (DNS over HTTPS), the certificate comes from the domain's server. Answers ("no logo"
 * too) are cached for a week in the `blob` table under the pseudo account [CACHE]; failures
 * are retried after an hour. Turning it off clears the cache.
 */
object BrandLogos {
    const val CACHE = "bimi"
    private const val WEEK = 7 * 86_400L
    private const val RETRY_AFTER_FAILURE = 3600L
    private const val MAX_CERT = 256 * 1024
    private const val SIZE = 128
    private val failed = ConcurrentHashMap<String, Long>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val bitmaps = ConcurrentHashMap<String, ImageBitmap>()
    private val app get() = TernApp.instance

    private val http by lazy {
        OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .followSslRedirects(false)
            .build()
    }

    private fun now() = System.currentTimeMillis() / 1000

    /** The logo for mail whose DMARC check passed for [domain], or null. Looks it up when due (off the main thread). */
    suspend fun logo(domain: String): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!Prefs.current.brandLogos) return@withContext null
        val d = domain.trim().trimEnd('.').lowercase()
        if ('.' !in d || !validName(d)) return@withContext null
        bitmaps[d]?.let { return@withContext it }
        val svg = locks.getOrPut(d) { Mutex() }.withLock { svgFor(d) } ?: return@withContext null
        render(svg)?.also { bitmaps[d] = it }
    }

    private suspend fun svgFor(d: String): ByteArray? {
        val now = now()
        val cached = app.db.mail().blob(CACHE, d)
        if (cached != null && now - cached.storedAt < WEEK) return cached.data.takeIf { it.isNotEmpty() }
        failed[d]?.let { if (now - it < RETRY_AFTER_FAILURE) return cached?.data?.takeIf { x -> x.isNotEmpty() } }
        return when (val f = find(d)) {
            is Found.Logo -> { store(d, f.svg); f.svg }
            Found.Missing -> { store(d, ByteArray(0)); null }
            Found.Failed -> { failed[d] = now; cached?.data?.takeIf { it.isNotEmpty() } }
        }
    }

    private suspend fun store(d: String, svg: ByteArray) {
        if (!Prefs.current.brandLogos) return
        app.db.mail().putBlob(BlobRow(CACHE, d, if (svg.isEmpty()) "" else "image/svg+xml", svg, now()))
    }

    private sealed class Found {
        class Logo(val svg: ByteArray) : Found()
        data object Missing : Found()
        data object Failed : Found()
    }

    private fun txt(name: String): List<String>? = dohLookup(Resolver.QUAD9, name, RecordType.TXT).getOrNull()

    private fun isDmarc(t: String) = t.trimStart().take(8).equals("v=DMARC1", true)

    private fun find(domain: String): Found {
        val org = organisationalDomain(domain)
        val sub = org != domain
        var dmarc = txt("_dmarc.$domain") ?: return Found.Failed
        var fromOrg = false
        if (dmarc.none(::isDmarc) && sub) {
            dmarc = txt("_dmarc.$org") ?: return Found.Failed
            fromOrg = true
        }
        if (!dmarcEnforced(dmarc, fromOrg)) return Found.Missing
        var record = bimiRecord(txt("default._bimi.$domain") ?: return Found.Failed)
        if (record == null && sub) record = bimiRecord(txt("default._bimi.$org") ?: return Found.Failed)
        val url = record?.authority ?: return Found.Missing
        val pem = fetch(url) ?: return Found.Failed
        if (pem.isEmpty()) return Found.Missing
        return when (val r = verifyVmc(pem, domain, org, now())) {
            is VmcResult.Logo -> Found.Logo(r.svg)
            else -> Found.Missing
        }
    }

    /** The certificate file; empty when it isn't there or is too big; null on network trouble. */
    private fun fetch(url: String): ByteArray? {
        val req = runCatching { Request.Builder().url(url).header("User-Agent", "Tern").build() }.getOrNull() ?: return ByteArray(0)
        if (req.url.scheme != "https") return ByteArray(0)
        val resp = try { http.newCall(req).execute() } catch (e: Exception) { return null }
        return resp.use { r ->
            if (r.code >= 500) return null
            if (!r.isSuccessful || r.request.url.scheme != "https") return ByteArray(0)
            if (r.body.contentLength() > MAX_CERT) return ByteArray(0)
            try { dev.tern.beta.contacts.ContactsData.readMax(r.body.byteStream(), MAX_CERT) } catch (e: Exception) { return null }
                ?: ByteArray(0)
        }
    }

    /** The SVG drawn square on white (BIMI logos are square with their own background). */
    private fun render(svg: ByteArray): ImageBitmap? = runCatching {
        val doc = SVG.getFromString(String(svg, Charsets.UTF_8))
        doc.documentWidth = SIZE.toFloat()
        doc.documentHeight = SIZE.toFloat()
        val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(android.graphics.Color.WHITE)
        doc.renderToCanvas(c)
        bmp.asImageBitmap()
    }.getOrNull()

    /** Settings › Reading switched it off: forget every answer. */
    suspend fun clear() = withContext(Dispatchers.IO) {
        app.db.openHelper.writableDatabase.execSQL("DELETE FROM blob WHERE account = ?", arrayOf(CACHE))
        failed.clear()
        bitmaps.clear()
    }
}
