package dev.tern.beta.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.tern.beta.TernApp
import java.util.concurrent.TimeUnit

/**
 * Redraws the widgets when the meeting line changes: an hour before a meeting (it appears), at
 * its start ("Now") and at its end (it goes). Mail changes redraw them anyway (after syncs).
 */
class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        runCatching { TernWidget.update(applicationContext) }
        return Result.success()
    }

    companion object {
        private const val NAME = "tern-widget-meeting"

        /** Plans the next redraw, if a widget shows meetings and one is coming within a day. */
        suspend fun schedule(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, TernWidget::class.java))
            val wm = WorkManager.getInstance(context)
            if (ids.none { WidgetSettings.load(context, it).meeting }) { wm.cancelUniqueWork(NAME); return }
            val now = System.currentTimeMillis() / 1000
            val accounts = TernApp.instance.db.accounts().list().filter { it.sharedFrom == null }.map { it.key }.toSet()
            val next = dev.tern.beta.today.TodayData.meetings(now - 12 * 3600, now + 24 * 3600)
                .filter { it.account in accounts && !it.occ.allDay && it.occ.endUtc > now }
                .flatMap { listOf(it.occ.startUtc - TernWidget.MEETING_LEAD, it.occ.startUtc, it.occ.endUtc) }
                .filter { it > now }
                .minOrNull()
            if (next == null) { wm.cancelUniqueWork(NAME); return }
            wm.enqueueUniqueWork(
                NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WidgetWorker>().setInitialDelay(next - now + 1, TimeUnit.SECONDS).build(),
            )
        }
    }
}
