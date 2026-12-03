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
        db = Room.databaseBuilder(this, TernDb::class.java, "tern.db").build()
        accounts = Accounts(this, db, SecretStore(this))
        // Preferences first (look, language), before the UI draws.
        kotlinx.coroutines.runBlocking { dev.tern.beta.settings.Prefs.load() }
        dev.tern.beta.push.Notifier.channels(this)
        scope.launch { accounts.startAll() }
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
}
