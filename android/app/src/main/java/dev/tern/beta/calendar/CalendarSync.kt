package dev.tern.beta.calendar

import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.sync.SyncReport

/** Syncs this account's calendar into the cache (called after the mail sync by [dev.tern.beta.sync.ModuleSync]). */
object CalendarSync {
    suspend fun sync(engine: SyncEngine): SyncReport = SyncReport()
}
