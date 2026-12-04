package dev.tern.beta.push

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.tern.beta.TernApp
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

/**
 * Every 12 hours (with a network): check each account's push subscription and renew it before
 * the server lets it expire (Stalwart: 7 days). Push only wakes Tern when mail arrives, so a
 * quiet week would otherwise let it lapse without anyone noticing.
 */
class PushRenewWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = TernApp.instance
        for (a in app.db.accounts().list().filter { it.sharedFrom == null }) {
            // Sessions start with the app; give a cold start a moment to connect.
            var engine = app.accounts.engine(a.key)
            var waited = 0
            while (engine?.client?.session == null && waited < 30) { delay(1000); waited++; engine = app.accounts.engine(a.key) }
            engine?.let { runCatching { Push.ensure(it) } }
        }
        runCatching { Push.settleStayConnected() }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "push-renew", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<PushRenewWorker>(12, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }
    }
}
