package dev.tern.beta.files

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.tern.beta.TernApp
import dev.tern.beta.store.AccountRow
import dev.tern.beta.store.ObjectRow
import dev.tern.core.jmap.*
import dev.tern.core.misc.FileNode
import dev.tern.core.misc.checkFileName
import dev.tern.core.render.riskyAttachment
import dev.tern.core.settings.SETTINGS_FOLDER
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom

/** Cache kind of file nodes in the generic `object` table (`data` = server JSON). */
internal const val FILE_KIND = "file"

/** Text previews up to this size (as on the desktop). */
private const val MAX_TEXT_PREVIEW = 512L * 1024
/** Image previews up to this size (`tern_render::MAX_INLINE_IMAGE`). */
private const val MAX_IMAGE_PREVIEW = 5L * 1024 * 1024
/** "Open with…" copies up to this size; kept 6 hours. */
private const val MAX_OPEN = 100L * 1024 * 1024
private const val OPEN_KEEP_MS = 6 * 3600_000L

/** A user-facing failure (English, translated with `translateMessage`). */
class FilesError(message: String) : Exception(message)

/** What the app can show of a file. */
sealed class FilePreview {
    class Image(val bytes: ByteArray) : FilePreview()
    class Text(val text: String) : FilePreview()
    data object None : FilePreview()
}

/** A folder for pickers, with its full path ("A / B"). */
data class FolderChoice(val id: String, val path: String, val depth: Int, val name: String)

internal fun ObjectRow.toNode(): FileNode? = data?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() }

internal fun nodeRow(account: String, o: JsonObject): ObjectRow? {
    val n = FileNode.fromJson(o) ?: return null
    return ObjectRow(account, FILE_KIND, n.id, o.toString(), sortKey = n.name.lowercase(), search = n.name.lowercase())
}

/** Tern's own folder (synced preferences, notes) at the top level: never shown. */
internal fun isHidden(n: FileNode) = n.parentId == null && n.isFolder && n.name == SETTINGS_FOLDER

/** "1.2 MB" (format.ts `fileSize`). */
fun fileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB")
    var v = bytes / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return (if (v < 10) String.format(java.util.Locale.ROOT, "%.1f", v) else Math.round(v).toString()) + " " + units[i]
}

/** Mime type from the file name (for uploads without one). */
fun mimeFor(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
        "md" -> "text/markdown"; "log" -> "text/plain"; "yaml", "yml" -> "application/yaml"; "toml" -> "application/toml"
        else -> "application/octet-stream"
    }
}

/** A name that is safe as a file name on the device. */
fun safeFileName(name: String?): String {
    val n = (name ?: "").filterNot { it.isISOControl() || it in "/\\:*?\"<>|" }.trim().trim('.').take(200)
    return n.ifBlank { "file" }
}

/** Is this a raster image (by its first bytes)? */
fun sniffImage(b: ByteArray): String? {
    fun at(i: Int, vararg v: Int) = b.size >= i + v.size && v.indices.all { b[i + it].toInt() and 0xFF == v[it] }
    return when {
        at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
        at(0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
        at(0, 0x47, 0x49, 0x46, 0x38) -> "image/gif"
        at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> "image/webp"
        at(0, 0x42, 0x4D) -> "image/bmp"
        else -> null
    }
}

private val TEXT_EXT = setOf("txt", "md", "csv", "log", "json", "xml", "yaml", "yml", "toml", "ini", "conf", "rs", "py", "js", "ts", "sh", "kt")

fun isText(n: FileNode): Boolean =
    n.mediaType?.startsWith("text/") == true || n.name.substringAfterLast('.', "").lowercase() in TEXT_EXT

fun isImage(n: FileNode): Boolean = n.mediaType?.startsWith("image/") == true ||
    n.name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

/**
 * File actions. The tree is read from the cache (offline too); changes, uploads and
 * downloads go to the server (online only), then the cache gets the result at once and
 * the session is woken to sync.
 */
object Files {
    private val app get() = TernApp.instance

    /** Own accounts whose server offers file storage. */
    fun fileAccounts(all: List<AccountRow>): List<AccountRow> =
        all.filter { it.sharedFrom == null && it.capabilities.contains(Cap.FILENODE) }.sortedBy { it.position }

    fun watch(account: String): Flow<List<FileNode>> =
        app.db.objects().watch(account, FILE_KIND).map { rows -> rows.mapNotNull { it.toNode() } }

    suspend fun nodes(account: String): List<FileNode> = app.db.objects().list(account, FILE_KIND).filter { !it.deleted }.mapNotNull { it.toNode() }

    /** The account's storage limit (`Quota/get`, the account-scope `octets` quota). */
    data class Storage(val used: Long, val limit: Long)
    private val storage = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Storage?>>()

    /** Last known storage (memory), without asking the server. */
    fun cachedStorage(account: String): Storage? = storage[account]?.second

    /**
     * Asks the server at most every 5 minutes per account (the desktop's `get_quota`); only
     * a set limit is shown (without one the desktop estimates the use, Tern Beta shows nothing).
     */
    suspend fun storage(account: String): Storage? {
        val now = System.currentTimeMillis()
        storage[account]?.let { (at, s) -> if (now - at < 5 * 60_000) return s }
        val c = app.accounts.engine(account)?.client ?: return cachedStorage(account)
        if (app.accounts.status.value[account]?.state != dev.tern.beta.sync.ConnState.ONLINE) return cachedStorage(account)
        if (c.session?.has(Cap.QUOTA) != true) return null
        val s = runCatching {
            // Stalwart v1.2.3 lists only the quotas of the data types named in `using`
            // (just quota: none), so name everything the account quota covers.
            val kinds = listOf(Cap.MAIL, Cap.FILENODE, Cap.CALENDARS, Cap.CONTACTS).filter { c.session?.has(it) == true }
            val r = c.call("Quota/get", jsonOf("accountId" to c.accountId, "ids" to null), listOf(Cap.QUOTA) + kinds)
            r.a("list").orEmpty().mapNotNull { it.obj() }
                .filter { it.s("resourceType") == "octets" && (it.s("scope") ?: "account") == "account" }
                .firstNotNullOfOrNull { q -> q.l("hardLimit")?.takeIf { it > 0 }?.let { Storage(q.l("used") ?: 0, it) } }
        }.getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException) throw e
            return cachedStorage(account)
        }
        storage[account] = now to s
        return s
    }

    /** Every folder (hidden ones and their contents left out), sorted by path. */
    fun folders(nodes: List<FileNode>): List<FolderChoice> {
        val byId = nodes.associateBy { it.id }
        val out = mutableListOf<FolderChoice>()
        for (f in nodes.filter { it.isFolder }) {
            val path = pathOf(byId, f.id)
            if (path.isEmpty() || isHidden(path.first())) continue
            out += FolderChoice(f.id, path.joinToString(" / ") { it.name }, path.size - 1, f.name)
        }
        // Sort by path segments so children follow their parent.
        return out.sortedWith { a, b ->
            val x = a.path.lowercase().split(" / "); val y = b.path.lowercase().split(" / ")
            for (i in 0 until minOf(x.size, y.size)) { val c = x[i].compareTo(y[i]); if (c != 0) return@sortedWith c }
            x.size - y.size
        }
    }

    /** From the top level down to [id] (empty when unknown). */
    fun pathOf(byId: Map<String, FileNode>, id: String): List<FileNode> {
        val out = ArrayDeque<FileNode>()
        var cur = byId[id]
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur.id)) { out.addFirst(cur); cur = cur.parentId?.let { byId[it] } }
        return out.toList()
    }

    private fun client(account: String): JmapClient =
        app.accounts.engine(account)?.client?.takeIf { app.accounts.status.value[account]?.state == dev.tern.beta.sync.ConnState.ONLINE }
            ?: throw FilesError("your files are stored on your mail server: connect to change or download them")

    private fun name(n: String): String = checkFileName(n).getOrElse { throw FilesError(it.message ?: "give it a name") }

    /** Put fresh server copies of [ids] into the cache and wake the session. */
    private suspend fun refresh(account: String, c: JmapClient, ids: List<String>) {
        val rows = ids.mapNotNull { id -> runCatching { c.fileNode(id) }.getOrNull()?.let { nodeRow(account, it) } }
        if (rows.isNotEmpty()) app.db.objects().put(rows)
        app.accounts.wake(account)
    }

    suspend fun createFolder(account: String, parent: String?, folderName: String): String {
        val c = client(account)
        val id = c.createFileFolder(parent, name(folderName))
        refresh(account, c, listOf(id))
        return id
    }

    suspend fun rename(account: String, id: String, newName: String) {
        val c = client(account)
        c.updateFileNode(id, name = name(newName))
        refresh(account, c, listOf(id))
    }

    suspend fun move(account: String, ids: List<String>, parent: String?) {
        if (parent != null) {
            val path = pathOf(nodes(account).associateBy { it.id }, parent)
            if (path.any { it.id in ids }) throw FilesError("a folder can't be moved into itself")
        }
        val c = client(account)
        for (id in ids) c.updateFileNode(id, parent = parent?.let { FileParent.Folder(it) } ?: FileParent.Top)
        refresh(account, c, ids)
    }

    /** Delete for good (folders with everything in them). */
    suspend fun delete(account: String, ids: List<String>) {
        val c = client(account)
        c.destroyFileNodes(ids, recursive = true)
        val all = nodes(account)
        val gone = HashSet(ids)
        var grew = true
        while (grew) { grew = false; for (n in all) if (n.id !in gone && n.parentId in gone) { gone += n.id; grew = true } }
        app.db.objects().delete(account, FILE_KIND, gone.toList())
        app.accounts.wake(account)
    }

    /** Upload a picked document into [parent]; returns the name used ("name (2).ext" on a clash). */
    suspend fun upload(ctx: Context, account: String, parent: String?, uri: Uri): String {
        val c = client(account)
        val (display, size) = withContext(Dispatchers.IO) {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
                if (!cur.moveToFirst()) null else
                    (cur.getString(0) ?: "file") to (if (cur.isNull(1)) -1L else cur.getLong(1))
            } ?: ("file" to -1L)
        }
        val max = c.maxUploadSize
        val tooBig = FilesError("larger than the server allows: $display (max ${max / 1_000_000} MB)")
        if (size > max) throw tooBig
        val n = name(safeFileName(display))
        val bytes = withContext(Dispatchers.IO) {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = input.read(buf); if (r < 0) break
                    out.write(buf, 0, r)
                    if (out.size() > max) throw tooBig
                }
                out.toByteArray()
            } ?: throw FilesError("could not read the file: $display")
        }
        val type = ctx.contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" } ?: mimeFor(n)
        val blob = c.upload(bytes, type, c.filesAccount())
        val (id, used) = c.createFileUnique(parent, n, blob.blobId, type)
        refresh(account, c, listOf(id))
        return used
    }

    private suspend fun bytesOf(account: String, n: FileNode): ByteArray {
        val c = client(account)
        val blob = n.blobId ?: throw FilesError("that file is gone")
        return c.download(blob, n.name, n.mediaType ?: "application/octet-stream", c.filesAccount())
    }

    /** Download into a document the user created (ACTION_CREATE_DOCUMENT); removed again on failure. */
    suspend fun saveTo(ctx: Context, account: String, n: FileNode, target: Uri) {
        try {
            val bytes = bytesOf(account, n)
            withContext(Dispatchers.IO) {
                ctx.contentResolver.openOutputStream(target, "wt")?.use { it.write(bytes) } ?: throw FilesError("can't write to that location")
            }
        } catch (e: Exception) {
            withContext(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, target) } }
            throw e
        }
    }

    /** Images (sniffed raster) and UTF-8 text are shown in the app; nothing runs. */
    suspend fun preview(account: String, n: FileNode): FilePreview {
        if (n.isFolder) return FilePreview.None
        val text = isText(n)
        if (!(isImage(n) && n.size <= MAX_IMAGE_PREVIEW || text && n.size <= MAX_TEXT_PREVIEW)) return FilePreview.None
        val bytes = bytesOf(account, n)
        if (sniffImage(bytes) != null) return FilePreview.Image(bytes)
        if (text) {
            val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            runCatching { dec.decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()?.let { return FilePreview.Text(it) }
        }
        return FilePreview.None
    }

    /** Can this file be handed to another app? (Programs and scripts never are.) */
    fun mayOpen(n: FileNode): Boolean = riskyAttachment(n.name, n.mediaType ?: mimeFor(n.name)) == null

    /**
     * "Open with…": a copy in `cache/open/<random>/<name>`, shared through the FileProvider
     * with a read grant. Returns false when no app can open it.
     */
    suspend fun openWith(ctx: Context, account: String, n: FileNode): Boolean {
        if (!mayOpen(n)) throw FilesError("this attachment can run code: save it instead")
        if (n.size > MAX_OPEN) throw FilesError("the attachment is too large to open")
        val bytes = bytesOf(account, n)
        val file = withContext(Dispatchers.IO) {
            val root = File(ctx.cacheDir, "open")
            val now = System.currentTimeMillis()
            root.listFiles()?.filter { now - it.lastModified() > OPEN_KEEP_MS }?.forEach { it.deleteRecursively() }
            val dir = File(root, randomName()).apply { mkdirs() }
            File(dir, safeFileName(n.name)).apply { writeBytes(bytes) }
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
        val type = n.mediaType?.takeIf { it != "application/octet-stream" } ?: mimeFor(n.name)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun randomName(): String {
        val b = ByteArray(9); SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
}

/**
 * "Save to Files" for a mail attachment: the attachment's blob becomes the file (nothing
 * is downloaded or uploaded; same account only). Returns the name used.
 */
suspend fun saveBlobToFiles(account: String, blobId: String, name: String, type: String, folderId: String?): String {
    val app = TernApp.instance
    val c = app.accounts.engine(account)?.client
        ?: throw FilesError("your files are stored on your mail server: connect to change or download them")
    val n = checkFileName(safeFileName(name)).getOrElse { throw FilesError(it.message ?: "give it a name") }
    val (id, used) = c.createFileUnique(folderId, n, blobId, type.ifBlank { mimeFor(n) })
    runCatching { c.fileNode(id) }.getOrNull()?.let { o -> nodeRow(account, o)?.let { app.db.objects().put(listOf(it)) } }
    app.accounts.wake(account)
    return used
}
