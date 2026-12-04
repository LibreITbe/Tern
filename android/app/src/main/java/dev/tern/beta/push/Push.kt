package dev.tern.beta.push

import dev.tern.beta.BuildConfig
import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.core.jmap.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.SecureRandom

/** What this device registered for an account (setting `push:<account>`). */
@Serializable
data class PushReg(
    val relay: String,
    val subscriptionId: String,
    val secret: String,
    val token: String,
    /** The server's PushSubscription id; null until created. */
    val serverId: String? = null,
    val verified: Boolean = false,
)

/**
 * Push for every account (Firebase via a relay speaking the Bulwark relay protocol). The relay
 * URL is a setting (Settings › Notifications), defaulting to the build's `ternPushRelay`.
 */
object Push {
    private val app get() = TernApp.instance
    private const val RELAY_KEY = "push_relay"
    /** Data types the server should announce (StateChange). */
    private val TYPES = listOf("Email", "EmailDelivery", "Mailbox", "Thread", "Identity", "CalendarEvent", "Calendar", "ContactCard", "AddressBook", "FileNode")

    suspend fun relay(): String = app.db.settings().get(RELAY_KEY) ?: BuildConfig.PUSH_RELAY

    suspend fun setRelay(url: String) {
        app.db.settings().put(SettingRow(RELAY_KEY, url.trim().trimEnd('/')))
        for (a in app.db.accounts().list()) app.accounts.engine(a.key)?.let { runCatching { ensure(it, force = true) } }
    }

    /** The Firebase token, or null when the build has no Firebase project (no google-services.json). */
    suspend fun token(): String? = runCatching {
        com.google.firebase.FirebaseApp.getApps(app).firstOrNull() ?: return null
        withContext(Dispatchers.IO) { com.google.android.gms.tasks.Tasks.await(com.google.firebase.messaging.FirebaseMessaging.getInstance().token) }
    }.getOrNull()

    private fun random(n: Int): String {
        val b = ByteArray(n); SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private suspend fun stored(account: String): PushReg? =
        app.db.settings().get("push:$account")?.let { runCatching { TernJson.decodeFromString<PushReg>(it) }.getOrNull() }

    private suspend fun store(account: String, r: PushReg) = app.db.settings().put(SettingRow("push:$account", TernJson.encodeToString(r)))

    /** State for Settings › Notifications. */
    suspend fun status(account: String): String {
        val relay = relay()
        if (relay.isBlank()) return "no relay"
        if (token() == null) return "no firebase"
        val r = stored(account) ?: return "not registered"
        return if (r.verified) "on" else "waiting"
    }

    /**
     * Makes sure the account's server pushes to this phone through the relay: register with the
     * relay, create the PushSubscription, hand back the verification code. Called after each
     * connect (cheap when nothing changed) and when the Firebase token changes.
     */
    suspend fun ensure(engine: SyncEngine, force: Boolean = false) = withContext(Dispatchers.IO) {
        if (engine.client.isShared) return@withContext // the own account's subscription covers it
        val relay = relay()
        if (relay.isBlank()) return@withContext
        val token = token() ?: return@withContext
        val account = engine.account
        val old = stored(account)
        val client = engine.client
        if (!force && old != null && old.relay == relay && old.token == token && old.verified &&
            Relay.active(relay, old.subscriptionId)) return@withContext
        // Start over: new ids and secret (the old subscription is removed from the server).
        old?.serverId?.let { id -> runCatching { client.destroyPushSubscriptions(listOf(id)) } }
        old?.let { Relay.unregister(it.relay, it.subscriptionId, it.secret) }
        val reg = PushReg(relay, random(24), random(24), token)
        Relay.register(relay, reg.subscriptionId, token, client.session?.username ?: account, reg.secret)
        val serverId = client.createPushSubscription(reg.subscriptionId, Relay.jmapUrl(relay, reg.subscriptionId, reg.secret), TYPES)
        store(account, reg.copy(serverId = serverId))
        // The server posts the code to the relay; collect it and confirm.
        repeat(15) {
            delay(1000)
            val code = Relay.verificationCode(relay, reg.subscriptionId, reg.secret)
            if (code != null) {
                client.verifyPushSubscription(serverId, code)
                store(account, reg.copy(serverId = serverId, verified = true))
                SyncEngine.log("push on for $account")
                return@withContext
            }
        }
        SyncEngine.log("push: no verification code for $account yet")
    }

    /**
     * "Stay connected" switched off by Tern because push works (value "1"), or the user turned it
     * back on afterwards ("kept": never switched off again by Tern).
     */
    const val STAY_AUTO_KEY = "stay_connected_auto"

    /** Push confirmed by the server for every own account. */
    suspend fun onForAll(): Boolean {
        if (relay().isBlank() || token() == null) return false
        val own = app.db.accounts().list().filter { it.sharedFrom == null }
        return own.isNotEmpty() && own.all { stored(it.key)?.verified == true }
    }

    /**
     * With push working for every account the permanent connection (and its notification) isn't
     * needed: switch it off once. If push stops working later, switch it back on, but only when
     * Tern was the one that switched it off.
     */
    suspend fun settleStayConnected() {
        val settings = app.db.settings()
        val auto = settings.get(STAY_AUTO_KEY)
        val on = onForAll()
        val stay = dev.tern.beta.settings.Prefs.current.stayConnected
        val want = when {
            on && stay && auto == null -> false
            !on && !stay && auto == "1" -> true
            else -> return
        }
        withContext(Dispatchers.Main) {
            dev.tern.beta.settings.Prefs.update { it.copy(stayConnected = want) }
            dev.tern.beta.push.ConnectionService.setEnabled(app, want)
        }
        if (want) settings.delete(STAY_AUTO_KEY) else settings.put(SettingRow(STAY_AUTO_KEY, "1"))
        SyncEngine.log(if (want) "push not working: staying connected again" else "push on for all accounts: permanent connection off")
    }

    /** The user moved the switch: Tern leaves it alone from now on (turning it on = keep it). */
    suspend fun stayConnectedChosen(on: Boolean) {
        if (on) app.db.settings().put(SettingRow(STAY_AUTO_KEY, "kept")) else app.db.settings().delete(STAY_AUTO_KEY)
    }

    /** Sign-out: remove the subscription from the server and the relay. */
    suspend fun forget(account: String, client: JmapClient?) {
        val r = stored(account) ?: return
        r.serverId?.let { id -> runCatching { client?.destroyPushSubscriptions(listOf(id)) } }
        withContext(Dispatchers.IO) { Relay.unregister(r.relay, r.subscriptionId, r.secret) }
        app.db.settings().delete("push:$account")
    }

    /** A push arrived: which account (by JMAP account id), then sync it. */
    suspend fun onMessage(accountId: String?) {
        val accounts = app.db.accounts().list()
        val targets = accounts.filter { accountId == null || it.mailAccountId == accountId || accountId.isEmpty() }.ifEmpty { accounts }
        for (a in targets) app.accounts.syncNow(a.key)
    }
}
