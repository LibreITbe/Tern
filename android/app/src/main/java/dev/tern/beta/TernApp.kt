package dev.tern.beta

import android.app.Application
import androidx.room.Room
import dev.tern.beta.auth.SecretStore
import dev.tern.beta.store.TernDb
import dev.tern.beta.sync.Accounts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TernApp : Application() {
    lateinit var db: TernDb
        private set
    lateinit var accounts: Accounts
        private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        instance = this
        dev.tern.beta.ui.I18n.load(this)
        dev.tern.beta.ui.I18n.setLanguage("system")
        db = Room.databaseBuilder(this, TernDb::class.java, "tern.db")
            .addMigrations(*dev.tern.beta.store.Migrations.ALL).build()
        accounts = Accounts(this, db, SecretStore(this))
        // Preferences first (look, language), before the UI draws.
        kotlinx.coroutines.runBlocking { dev.tern.beta.settings.Prefs.load() }
        dev.tern.beta.push.Notifier.channels(this)
        // Updates (Settings › Updates "Check for updates automatically"): 30 s after start, then
        // every 6 h; a newer beta is announced once per version as a notification.
        scope.launch {
            kotlinx.coroutines.delay(30_000)
            while (true) {
                if (dev.tern.beta.settings.Prefs.current.checkUpdates) runCatching {
                    val r = dev.tern.beta.settings.pages.BetaUpdates.check()
                    if (r is dev.tern.beta.settings.pages.BetaUpdates.Result.Available) announceUpdate(r.release)
                }
                kotlinx.coroutines.delay(6 * 3600_000L)
            }
        }
        scope.launch { accounts.startAll() }
        runCatching { dev.tern.beta.push.PushRenewWorker.schedule(this) }
        // Reconnect at once instead of waiting out the retry timer (up to 5 minutes after a long
        // time offline): when Tern comes back on screen (Tauri: app_on_screen wakes every session)
        // and when Android has a working network again (after the phone slept, Wi-Fi ↔ mobile).
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) { accounts.wakeOffline() }
        })
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java).registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { accounts.wakeOffline() }
            })
        }
        // Read or moved mail takes its notification (and the icon's number) with it: watch the
        // mail tables, settle at most twice a second.
        val mailChanged = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        db.invalidationTracker.addObserver(object : androidx.room.InvalidationTracker.Observer(arrayOf("email", "email_mailbox")) {
            override fun onInvalidated(tables: Set<String>) { mailChanged.trySend(Unit) }
        })
        scope.launch {
            dev.tern.beta.push.Notifier.retract()
            for (u in mailChanged) {
                runCatching { dev.tern.beta.push.Notifier.retract() }
                kotlinx.coroutines.delay(500)
            }
        }
        scope.launch { runCatching { dev.tern.beta.compose.Drafts.dropBlank() } }
        // New mail → notifications (the notifier decides what is new and whether to show it).
        scope.launch {
            accounts.events.collect { e ->
                if (e is dev.tern.beta.sync.AppEvent.Synced && e.report.emails) runCatching { dev.tern.beta.push.Notifier.announce(e.account) }
                // Files changed (or first sync): the shared settings file may be new.
                if (e is dev.tern.beta.sync.AppEvent.Synced && ("files" in e.report.other || e.report.mailboxes)) {
                    runCatching { dev.tern.beta.settings.SettingsSync.check() }
                    // Conversation notes live in the same `.tern` folder.
                    runCatching { dev.tern.beta.today.Notes.check(e.account) }
                }
            }
        }
        // Settings shared with the desktop: shortly after start, then every 5 minutes.
        scope.launch {
            kotlinx.coroutines.delay(8_000)
            while (true) {
                runCatching { dev.tern.beta.settings.SettingsSync.check() }.onFailure { dev.tern.beta.sync.SyncEngine.log("settings sync: ${it.message}") }
                dev.tern.beta.today.Notes.checkAll()
                kotlinx.coroutines.delay(5 * 60_000)
            }
        }
        // Morning briefing (a notification at the chosen time), checked every 30 s like the desktop.
        scope.launch {
            while (true) {
                runCatching { dev.tern.beta.today.MorningBriefing.check(this@TernApp) }
                kotlinx.coroutines.delay(30_000)
            }
        }
    }

    companion object {
        lateinit var instance: TernApp
            private set
    }

    private suspend fun announceUpdate(r: dev.tern.core.misc.BetaRelease) {
        val key = "update_announced"
        if (db.settings().get(key) == r.version) return
        db.settings().put(dev.tern.beta.store.SettingRow(key, r.version))
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("updates", dev.tern.beta.ui.tr("Updates"), android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.app.PendingIntent.getActivity(
            this, 7, android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(r.apk)),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val n = androidx.core.app.NotificationCompat.Builder(this, "updates")
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(dev.tern.beta.ui.tr("Version {version} is available", "version" to r.version))
            .setContentText(dev.tern.beta.ui.tr("Download the update"))
            .setContentIntent(open).setAutoCancel(true).build()
        runCatching { androidx.core.app.NotificationManagerCompat.from(this).notify(7007, n) }
    }
}
