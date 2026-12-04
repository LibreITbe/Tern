package dev.tern.beta.settings

import dev.tern.beta.TernApp
import dev.tern.beta.files.Files
import dev.tern.beta.sync.ConnState
import dev.tern.core.jmap.mailSize
import java.util.concurrent.ConcurrentHashMap

/**
 * An account's storage use for Settings (the desktop's `get_quota`): the server's limit
 * when one is set (`Quota/get`, via [Files.storage]); otherwise Tern's estimate, like the
 * desktop: all mail's size (`mailSize`, asked at most every 30 minutes) plus the cached
 * files' sizes. Null = not known yet (not connected).
 */
object StorageUse {
    data class Usage(val used: Long, val limit: Long?)

    private const val MAIL_SIZE_EVERY = 30 * 60_000L
    private val mail = ConcurrentHashMap<String, Pair<Long, Long>>()

    /** Without asking the server. */
    suspend fun cached(account: String): Usage? {
        Files.cachedStorage(account)?.let { return Usage(it.used, it.limit) }
        val m = mail[account]?.second ?: return null
        return Usage(m + filesSize(account), null)
    }

    suspend fun of(account: String): Usage? {
        val app = TernApp.instance
        Files.storage(account)?.let { return Usage(it.used, it.limit) }
        val now = System.currentTimeMillis()
        val known = mail[account]
        val bytes = if (known != null && now - known.first < MAIL_SIZE_EVERY) known.second else {
            val online = app.accounts.status.value[account]?.state == ConnState.ONLINE
            val client = app.accounts.engine(account)?.client
            if (!online || client == null) known?.second
            else runCatching { client.mailSize() }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }?.also { mail[account] = now to it } ?: known?.second
        } ?: return null
        return Usage(bytes + filesSize(account), null)
    }

    // Last finished sync per account, this run (the desktop's `SyncEngine::last_synced`).
    private val lastSync = ConcurrentHashMap<String, Long>()

    fun synced(account: String) { lastSync[account] = System.currentTimeMillis() / 1000 }

    /** Unix seconds of the last finished sync since the app started, or null. */
    fun lastSync(account: String): Long? = lastSync[account]

    private suspend fun filesSize(account: String): Long =
        runCatching { Files.nodes(account).filter { !it.isFolder }.sumOf { it.size } }.getOrDefault(0L)
}
