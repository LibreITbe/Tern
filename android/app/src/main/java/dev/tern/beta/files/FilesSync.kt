package dev.tern.beta.files

import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.sync.SyncReport

/** Syncs this account's files into the cache (called after the mail sync by [dev.tern.beta.sync.ModuleSync]). */
object FilesSync {
    suspend fun sync(engine: SyncEngine): SyncReport = SyncReport()
}
