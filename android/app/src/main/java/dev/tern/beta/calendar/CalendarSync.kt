package dev.tern.beta.calendar

import dev.tern.beta.TernApp
import dev.tern.beta.store.StateRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.beta.sync.SyncReport
import dev.tern.core.jmap.*

/**
 * Syncs this account's calendars into the cache (called after the mail sync by
 * [dev.tern.beta.sync.ModuleSync]). Port of `tern_sync::calendars`: calendars, then
 * `CalendarEvent/changes` since the stored state, a full refetch when the server lost
 * track. Changes themselves go straight to the server ([CalendarData]). Also refreshes
 * subscribed calendars that are due and checks reminders.
 */
object CalendarSync {
    private const val CAL_STATE = "Calendar"
    private const val EVENT_STATE = "CalendarEvent"

    suspend fun sync(engine: SyncEngine): SyncReport {
        val client = engine.client
        if (!client.supportsCalendars()) return SyncReport()
        val account = engine.account
        // Shared accounts sync the calendars shared through them (client.supportsCalendars), nothing else.
        val shared = client.isShared
        val mail = engine.db.mail()
        val objects = engine.db.objects()
        var changed = false

        val (cals, calState) = client.calendarList()
        if (calState.isEmpty() || calState != mail.state(account, CAL_STATE)) {
            CalendarData.putCalendars(account, cals)
            mail.putState(StateRow(account, CAL_STATE, calState))
            changed = true
        }

        val since = mail.state(account, EVENT_STATE)
        var full = since == null
        if (since != null) {
            try {
                val ch = client.eventChanges(since)
                if (ch.changed.isNotEmpty() || ch.destroyed.isNotEmpty()) {
                    CalendarData.putEvents(account, ch.changed)
                    if (ch.destroyed.isNotEmpty()) objects.delete(account, "event", ch.destroyed)
                    changed = true
                }
                mail.putState(StateRow(account, EVENT_STATE, ch.newState))
            } catch (_: CannotCalculateChanges) {
                full = true
            }
        }
        if (full) {
            val (all, state) = client.allEvents()
            val ids = all.mapNotNull { it.s("id") }.toSet()
            val gone = objects.list(account, "event").map { it.id }.filter { it !in ids }
            if (gone.isNotEmpty()) objects.delete(account, "event", gone)
            CalendarData.putEvents(account, all)
            mail.putState(StateRow(account, EVENT_STATE, state))
            changed = true
        }

        if (shared) return if (changed) SyncReport(other = setOf("calendars")) else SyncReport()
        // Subscribed calendars: every 12 hours (failures again after an hour).
        for ((id, url) in CalendarData.dueFeeds(account)) {
            try {
                CalendarData.refreshFeed(account, id, url)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                SyncEngine.log("feed $account: ${e.message}")
            }
        }

        Reminders.afterSync(TernApp.instance)
        return if (changed) SyncReport(other = setOf("calendars")) else SyncReport()
    }
}
