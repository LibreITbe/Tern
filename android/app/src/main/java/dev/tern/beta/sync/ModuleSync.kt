package dev.tern.beta.sync

/**
 * Syncs that modules add after the mail sync (contacts, calendars, files, …), in this order.
 * Each gets the account's engine (client + db) and reports what changed. A module that the
 * server doesn't offer (capability missing) returns an empty report.
 */
object ModuleSync {
    suspend fun syncAll(engine: SyncEngine): SyncReport {
        var r = SyncReport()
        for (part in parts) {
            r += try { part(engine) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                SyncEngine.log("module sync ${engine.account}: ${e.javaClass.simpleName}: ${e.message}")
                SyncReport()
            }
        }
        return r
    }

    private val parts: List<suspend (SyncEngine) -> SyncReport> = listOf(
        { dev.tern.beta.contacts.ContactsSync.sync(it) },
        { dev.tern.beta.calendar.CalendarSync.sync(it) },
        { dev.tern.beta.files.FilesSync.sync(it) },
    )
}
