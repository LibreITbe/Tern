package dev.tern.beta.settings

import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.core.jmap.Cap
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.ensureFileFolder
import dev.tern.core.jmap.putFile
import dev.tern.core.misc.FileNode
import dev.tern.core.settings.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import java.security.SecureRandom

/**
 * Settings sync with the desktop app (port of src-tauri settings_sync.rs): the synced fields go
 * to `.tern/settings.json` in the Files of one own account; whole-file last writer wins.
 */
object SettingsSync {
    private const val META = "settings_sync"
    private const val FILE = "settings.json"
    private val app get() = TernApp.instance
    private var uploadJob: Job? = null
    private val mutex = kotlinx.coroutines.sync.Mutex()

    private suspend fun meta(): SyncMeta {
        val m = app.db.settings().get(META)?.let { runCatching { TernJson.decodeFromString<SyncMeta>(it) }.getOrNull() } ?: SyncMeta()
        return if (m.device.isEmpty()) m.copy(device = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }).also { save(it) } else m
    }

    private suspend fun save(m: SyncMeta) = app.db.settings().put(SettingRow(META, TernJson.encodeToString(m)))

    /** The account whose Files hold the file. */
    private suspend fun account(s: Settings): String? {
        val own = app.db.accounts().list().filter { it.sharedFrom == null }
        s.syncAccount?.let { k -> own.firstOrNull { it.key == k }?.let { return it.key } }
        // No account chosen here: the one that already holds the file (another device put it
        // there; the account order differs between devices), the most recently changed first.
        // When several hold one (this phone may have written its own before), prefer the one
        // another device wrote last.
        val holders = own.mapNotNull { a -> settingsFile(a.key)?.let { a.key to it } }
        if (holders.size == 1) return holders[0].first
        if (holders.size > 1) {
            val device = meta().device
            val read = holders.mapNotNull { (k, f) ->
                val engine = app.accounts.engine(k) ?: return@mapNotNull null
                val b = f.blobId ?: return@mapNotNull null
                runCatching { SettingsFile.parse(engine.client.download(b, FILE, "application/json")) }.getOrNull()?.let { k to it }
            }
            (read.filter { it.second.device != device }.maxByOrNull { it.second.updated } ?: read.maxByOrNull { it.second.updated })
                ?.let { return it.first }
            return holders.maxBy { it.second.modified }.first
        }
        return own.firstOrNull { a ->
            val session = app.accounts.engine(a.key)?.client?.session
            session?.primary(Cap.FILENODE) != null || session?.accounts?.values?.any { Cap.FILENODE in it.capabilities } == true
        }?.key
    }

    private suspend fun fileNodes(account: String): List<FileNode> =
        app.db.objects().list(account, "file").mapNotNull { r -> r.data?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() } }

    /** `.tern/settings.json` in an account's cached Files tree. */
    private suspend fun settingsFile(account: String): FileNode? {
        val nodes = fileNodes(account)
        val folder = nodes.firstOrNull { it.parentId == null && it.isFolder && it.name == SETTINGS_FOLDER } ?: return null
        return nodes.firstOrNull { it.parentId == folder.id && it.name == FILE && !it.isFolder }
    }

    /** A local change of synced fields: stamp it and upload after 3 s quiet. */
    fun changed(before: Settings, after: Settings) {
        if (!after.syncSettings || !before.syncedDiffers(after)) return
        app.scope.launch {
            mutex.lock()
            try { save(meta().copy(updated = System.currentTimeMillis(), dirty = true)) } finally { mutex.unlock() }
            uploadJob?.cancel()
            uploadJob = app.scope.launch { delay(3000); runCatching { check() } }
        }
    }

    /** After a sync / when online: download a newer file, or upload ours. */
    suspend fun check() {
        val s = Prefs.current
        if (!s.syncSettings) return
        val key = account(s) ?: return
        val engine = app.accounts.engine(key) ?: return
        mutex.lock()
        try {
            var m = meta()
            val nodes = app.db.objects().list(key, "file").mapNotNull { r -> r.data?.let { runCatching { FileNode.fromJson(TernJson.parseToJsonElement(it)) }.getOrNull() } }
            val folder = nodes.firstOrNull { it.parentId == null && it.isFolder && it.name == SETTINGS_FOLDER }
            val file = folder?.let { f -> nodes.firstOrNull { it.parentId == f.id && it.name == FILE && !it.isFolder } }
            if (file != null && file.blobId == m.seenBlob && !m.dirty && m.account == key) return
            val remote = file?.blobId?.let { b -> runCatching { SettingsFile.parse(engine.client.download(b, FILE, "application/json")) }.getOrNull() }
            when (val step = syncStep(s, m, remote)) {
                is SyncStep.Apply -> {
                    Prefs.applyFromSync(step.settings)
                    save(m.copy(updated = remote!!.updated, dirty = false, account = key, seenBlob = file.blobId,
                        sharedLook = lookPart(remote.settings)))
                }
                SyncStep.Upload -> {
                    if (m.updated == 0L) m = m.copy(updated = System.currentTimeMillis())
                    val bytes = SettingsFile.of(s, m).toBytes()
                    val parent = folder?.id ?: engine.client.ensureFileFolder(null, SETTINGS_FOLDER)
                    engine.client.putFile(parent, FILE, file?.id, bytes, "application/json")
                    save(m.copy(dirty = false, account = key, seenBlob = null))
                    app.accounts.wake(key) // the tree refresh brings the new blob id
                }
                SyncStep.Nothing -> save(m.copy(account = key, seenBlob = file?.blobId))
            }
        } finally { mutex.unlock() }
    }
}
