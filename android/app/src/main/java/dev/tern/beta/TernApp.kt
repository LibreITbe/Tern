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
        scope.launch { accounts.startAll() }
    }

    companion object {
        lateinit var instance: TernApp
            private set
    }
}
