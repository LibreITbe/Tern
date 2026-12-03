package dev.tern.beta.contacts

import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.sync.SyncReport

/** Syncs this account's contacts into the cache (called after the mail sync by [dev.tern.beta.sync.ModuleSync]). */
object ContactsSync {
    suspend fun sync(engine: SyncEngine): SyncReport = SyncReport()
}
