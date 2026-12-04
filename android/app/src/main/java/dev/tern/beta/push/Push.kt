package dev.tern.beta.push

import dev.tern.beta.BuildConfig
import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.beta.sync.SyncEngine
import dev.tern.core.jmap.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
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

    /** This phone's mark on its subscriptions (start of each deviceClientId), so leftovers of its
     *  own can be removed without touching other phones' subscriptions to the same relay. */
    private suspend fun deviceTag(): String {
        app.db.settings().get("push_device")?.let { return it }
        val t = random(6)
        app.db.settings().put(SettingRow("push_device", t))
        return t
    }

    /** One check per account at a time (connect, the 12-hourly check and a new token can meet). */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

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
    suspend fun ensure(engine: SyncEngine, force: Boolean = false) {
        if (engine.client.isShared) return // the own account's subscription covers it
        locks.getOrPut(engine.account) { kotlinx.coroutines.sync.Mutex() }.withLock { ensureLocked(engine, force) }
    }

    private suspend fun ensureLocked(engine: SyncEngine, force: Boolean) = withContext(Dispatchers.IO) {
        val relay = relay()
        if (relay.isBlank()) return@withContext
        val token = token() ?: return@withContext
        val account = engine.account
        val old = stored(account)
        val client = engine.client
        if (!force && old != null && old.relay == relay && old.token == token && old.verified &&
            Relay.active(relay, old.subscriptionId)) {
            // The server's side too: Stalwart gives a subscription 7 days and then deletes it, and
            // nothing would tell the phone. Renew when it ends within 3 days; start over when the
            // server no longer has it. Can't ask (offline): leave it for the next time.
            val subs = runCatching { client.pushSubscriptions() }.getOrNull() ?: return@withContext
            val sub = subs.firstOrNull { it.s("id") == old.serverId }
            if (sub != null) {
                val ends = sub.s("expires")?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
                val soon = java.time.Instant.now().plus(java.time.Duration.ofDays(3))
                if (ends == null || ends.isAfter(soon)) return@withContext
                val next = java.time.Instant.now().plus(java.time.Duration.ofDays(7)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
                if (runCatching { client.renewPushSubscription(sub.s("id")!!, next) }.isSuccess) {
                    SyncEngine.log("push renewed for $account")
                    return@withContext
                }
            }
            SyncEngine.log("push subscription gone or not renewable for $account: starting over")
        }
        // Start over: new ids and secret (the old subscription is removed from the server).
        old?.serverId?.let { id -> runCatching { client.destroyPushSubscriptions(listOf(id)) } }
        old?.let { Relay.unregister(it.relay, it.subscriptionId, it.secret) }
        val tag = deviceTag()
        val reg = PushReg(relay, tag + random(18), random(24), token)
        Relay.register(relay, reg.subscriptionId, token, client.session?.username ?: account, reg.secret)
        val serverId = client.createPushSubscription(reg.subscriptionId, Relay.jmapUrl(relay, reg.subscriptionId, reg.secret), TYPES)
        store(account, reg.copy(serverId = serverId))
        // Earlier subscriptions of this phone that were left behind (a lost race, a crash).
        runCatching {
            val stale = client.pushSubscriptions().filter { (it.s("deviceClientId") ?: "").startsWith(tag) && it.s("id") != serverId }.mapNotNull { it.s("id") }
            if (stale.isNotEmpty()) client.destroyPushSubscriptions(stale)
        }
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
