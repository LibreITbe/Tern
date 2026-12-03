package dev.tern.beta.files

import androidx.room.withTransaction
import dev.tern.beta.store.StateRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.sync.SyncReport
import dev.tern.core.jmap.CannotCalculateChanges
import dev.tern.core.jmap.allFileNodes
import dev.tern.core.jmap.fileNodeChanges
import dev.tern.core.jmap.supportsFiles

/**
 * Syncs this account's file tree into the cache (called after the mail sync by
 * [dev.tern.beta.sync.ModuleSync]); port of `tern_sync::files`. Contents are never cached.
 */
object FilesSync {
    private const val STATE = "FileNode"

    suspend fun sync(engine: SyncEngine): SyncReport {
        val client = engine.client
        if (!client.supportsFiles()) return SyncReport()
        val db = engine.db
        val account = engine.account
        // Shared accounts hold only shared mail/calendars (no files).
        if (db.accounts().get(account)?.sharedFrom != null) return SyncReport()
        val objects = db.objects()
        val mail = db.mail()
        val since = mail.state(account, STATE)
        if (since != null) {
            try {
                val ch = client.fileNodeChanges(since)
                if (ch.changed.isEmpty() && ch.destroyed.isEmpty() && ch.newState == since) return SyncReport()
                db.withTransaction {
                    objects.put(ch.changed.mapNotNull { nodeRow(account, it) })
                    if (ch.destroyed.isNotEmpty()) objects.delete(account, FILE_KIND, ch.destroyed)
                    mail.putState(StateRow(account, STATE, ch.newState))
                }
                val changed = ch.changed.isNotEmpty() || ch.destroyed.isNotEmpty()
                return if (changed) SyncReport(other = setOf("files")) else SyncReport()
            } catch (_: CannotCalculateChanges) {
                // Full refetch below.
            }
        }
        val (list, state) = client.allFileNodes()
        db.withTransaction {
            objects.clear(account, FILE_KIND)
            objects.put(list.mapNotNull { nodeRow(account, it) })
            mail.putState(StateRow(account, STATE, state))
        }
        return SyncReport(other = setOf("files"))
    }
}
