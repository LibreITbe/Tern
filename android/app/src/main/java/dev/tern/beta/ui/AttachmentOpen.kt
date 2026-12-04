package dev.tern.beta.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import dev.tern.beta.TernApp
import dev.tern.core.model.Attachment
import dev.tern.core.render.riskyAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom

/** Attachments from the reader: "Open with…" (port of open_with.rs) and saving through the system picker. */
object Attachments {
    private const val MAX_SIZE = 100L * 1024 * 1024
    private const val KEEP_MS = 6 * 60 * 60 * 1000L

    fun safeName(name: String?): String = (name ?: "attachment").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "attachment" }.take(120)

    suspend fun bytes(account: String, a: Attachment): ByteArray {
        // Decrypted parts live in memory only; their ids never go to the server.
        if (dev.tern.beta.crypto.CryptoOpen.isPseudo(a.blobId)) return dev.tern.beta.crypto.CryptoMemory.blob(account, a.blobId)?.second ?: error("open the message again first")
        return TernApp.instance.accounts.engine(account)?.blob(a.blobId, safeName(a.name), a.mimeType) ?: error("the account isn't connected")
    }

    /** Returns false when no app can open it; throws for risky or too-large attachments. */
    suspend fun openWith(ctx: Context, account: String, a: Attachment): Boolean {
        if (riskyAttachment(a.name, a.mimeType) != null) error("this attachment can run code: save it instead")
        if (a.size > MAX_SIZE) error("the attachment is too large to open")
        val data = bytes(account, a)
        val file = withContext(Dispatchers.IO) {
            val root = File(ctx.cacheDir, "open")
            val now = System.currentTimeMillis()
            root.listFiles()?.filter { now - it.lastModified() > KEEP_MS }?.forEach { it.deleteRecursively() }
            val dir = File(root, ByteArray(9).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }).apply { mkdirs() }
            File(dir, safeName(a.name)).apply { writeBytes(data) }
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, a.mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { ctx.startActivity(intent); true } catch (_: ActivityNotFoundException) { false }
    }

    /** "View in Tern" for PDFs (view_pdf's limit). */
    const val MAX_PDF = 50L * 1024 * 1024

    fun isPdf(a: Attachment): Boolean =
        a.mimeType.equals("application/pdf", true) || (a.name ?: "").endsWith(".pdf", true)

    /** view_pdf's check: "%PDF-" within the first 1024 bytes. */
    fun looksLikePdf(b: ByteArray): Boolean {
        if (b.size <= 8) return false
        val magic = "%PDF-".toByteArray(Charsets.ISO_8859_1)
        return (0..minOf(b.size, 1024) - magic.size).any { i -> magic.indices.all { b[i + it] == magic[it] } }
    }

    /**
     * The PDF as a private file in the app's cache (PdfRenderer needs a file descriptor);
     * the viewer deletes it when it closes, leftovers go after [KEEP_MS].
     */
    suspend fun pdfFile(ctx: Context, account: String, a: Attachment): File {
        if (a.size > MAX_PDF) error("this PDF is too large to view here: save it instead")
        val data = try { bytes(account, a) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {
            error("the PDF couldn't be loaded: connect to your mail server and try again")
        }
        if (data.size > MAX_PDF || !looksLikePdf(data)) error("this attachment isn't a PDF that Tern can show: save it instead")
        return withContext(Dispatchers.IO) {
            val root = File(ctx.cacheDir, "pdf").apply { mkdirs() }
            val now = System.currentTimeMillis()
            root.listFiles()?.filter { now - it.lastModified() > KEEP_MS }?.forEach { it.delete() }
            File(root, ByteArray(9).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) } + ".pdf").apply { writeBytes(data) }
        }
    }

    /** Writes into a document the user picked (ACTION_CREATE_DOCUMENT); a failure removes it. */
    suspend fun saveTo(ctx: Context, account: String, a: Attachment, target: Uri) {
        try {
            val data = bytes(account, a)
            withContext(Dispatchers.IO) { ctx.contentResolver.openOutputStream(target, "wt")?.use { it.write(data) } }
        } catch (e: Exception) {
            runCatching { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, target) }
            throw e
        }
    }
}

/** Remote images the user allowed (port of remote.rs): fetched here, raster only, then inlined as data. */
object RemoteImages {
    private val http = okhttp3.OkHttpClient.Builder()
        .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .build()
    private const val MAX_ONE = 5 * 1024 * 1024
    private const val MAX_ALL = 20 * 1024 * 1024

    fun sniff(b: ByteArray): String? {
        fun at(vararg v: Int) = b.size >= v.size && v.indices.all { b[it].toInt() and 0xFF == v[it] }
        return when {
            at(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            at(0xFF, 0xD8, 0xFF) -> "image/jpeg"
            at(0x47, 0x49, 0x46, 0x38) -> "image/gif"
            b.size > 12 && at(0x52, 0x49, 0x46, 0x46) && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
            at(0x42, 0x4D) -> "image/bmp"
            else -> null
        }
    }

    suspend fun fetch(urls: List<String>): Map<String, dev.tern.core.render.InlineImage> = withContext(Dispatchers.IO) {
        var total = 0
        val out = mutableMapOf<String, dev.tern.core.render.InlineImage>()
        for (u in urls.distinct().take(dev.tern.core.render.MAX_REMOTE_IMAGES)) {
            if (!u.startsWith("https://") && !u.startsWith("http://")) continue
            val bytes = runCatching {
                http.newCall(okhttp3.Request.Builder().url(u).header("Accept", "image/*").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val src = r.body.source()
                    src.request((MAX_ONE + 1).toLong())
                    val n = src.buffer.size
                    if (n > MAX_ONE) null else src.buffer.readByteArray()
                }
            }.getOrNull() ?: continue
            val type = sniff(bytes) ?: continue
            total += bytes.size
            if (total > MAX_ALL) break
            out[u] = dev.tern.core.render.InlineImage(type, bytes)
        }
        out
    }
}
