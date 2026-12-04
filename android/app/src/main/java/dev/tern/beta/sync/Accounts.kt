package dev.tern.beta.sync

import android.content.Context
import dev.tern.beta.auth.SecretStore
import dev.tern.beta.store.*
import dev.tern.core.jmap.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.BufferedReader

@Serializable
sealed class AuthMethod {
    @Serializable @kotlinx.serialization.SerialName("basic") data object Basic : AuthMethod()
    @Serializable @kotlinx.serialization.SerialName("oauth")
    data class OAuth(val issuer: String, val clientId: String, val tokenEndpoint: String, val revocationEndpoint: String? = null) : AuthMethod()
}

enum class ConnState { CONNECTING, ONLINE, OFFLINE, AUTH_FAILED }

data class AccountStatus(val state: ConnState, val message: String? = null)

/** Events for the UI. */
sealed class AppEvent {
    data class Synced(val account: String, val report: SyncReport) : AppEvent()
    data class ActionFailed(val account: String, val reason: String) : AppEvent()
    data class AuthFailed(val account: String) : AppEvent()
    data object AccountsChanged : AppEvent()
}

/** Holds a session, engine and status per account (port of `AccountService`). */
class Accounts(private val context: Context, val db: TernDb, val secrets: SecretStore) {
    val store = Store(db)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<String, Running>()
    private val _status = MutableStateFlow<Map<String, AccountStatus>>(emptyMap())
    val status: StateFlow<Map<String, AccountStatus>> = _status
    private val _events = MutableSharedFlow<AppEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<AppEvent> = _events

    private class Running(val engine: SyncEngine, val job: Job, val wake: Channel<Unit>, val lock: kotlinx.coroutines.sync.Mutex)

    fun engine(account: String): SyncEngine? = synchronized(sessions) { sessions[account]?.engine }

    /** One credential holder per own login, shared with its shared accounts (one OAuth token holder). */
    private val auths = mutableMapOf<String, Credentials>()

    fun credentialsFor(row: AccountRow): Credentials? {
        synchronized(auths) { auths[row.key] }?.let { return it }
        val secret = secrets.get(secretName(row.key)) ?: return null
        val c = when (val m = TernJson.decodeFromString<AuthMethod>(row.auth)) {
            AuthMethod.Basic -> BasicCredentials(row.username, secret)
            is AuthMethod.OAuth -> OAuthCredentials(m, secret) { secrets.put(secretName(row.key), it) }
        }
        synchronized(auths) { auths[row.key] = c }
        return c
    }

    /** Starts every account's session (app start). */
    suspend fun startAll() {
        // Own accounts first: shared ones share their client's request limiter.
        for (a in db.accounts().list().sortedBy { it.sharedFrom != null }) start(a)
        startSharedLoop()
    }

    fun start(row: AccountRow) {
        synchronized(sessions) { if (sessions.containsKey(row.key)) return }
        // Shared accounts sign in through their own account (its credentials and request limiter).
        if (row.sharedFrom != null) { scope.launch { db.accounts().get(row.sharedFrom)?.let { start(row, it) } }; return }
        start(row, null)
    }

    private fun start(row: AccountRow, parentRow: AccountRow?) {
        synchronized(sessions) { if (sessions.containsKey(row.key)) return }
        val creds = credentialsFor(parentRow ?: row)
        if (creds == null) { setStatus(row.key, AccountStatus(ConnState.AUTH_FAILED, "sign in again")); return }
        val client = if (parentRow == null) JmapClient(row.server, creds)
        else JmapClient(row.server, creds, limiterOf = engine(parentRow.key)?.client).also { SharedAccounts.configure(it, row) }
        val engine = SyncEngine(db, store, client, row.key) { f -> _events.tryEmit(AppEvent.ActionFailed(row.key, f.reason)) }
        val wake = Channel<Unit>(Channel.CONFLATED)
        val lock = kotlinx.coroutines.sync.Mutex()
        val job = scope.launch(start = CoroutineStart.LAZY) { runSession(row, engine, wake, lock) }
        synchronized(sessions) {
            if (sessions.containsKey(row.key)) { job.cancel(); return }
            sessions[row.key] = Running(engine, job, wake, lock)
        }
        job.start()
    }

    fun stop(key: String) {
        synchronized(sessions) { sessions.remove(key) }?.job?.cancel()
        // A restart reads the (maybe new) secret again.
        synchronized(auths) { auths.remove(key) }
    }

    /** Sync now (after a queued action, pull to refresh, a push message). */
    fun wake(key: String) { synchronized(sessions) { sessions[key] }?.wake?.trySend(Unit) }
    /** Sessions that are waiting to retry (offline) try again now; connected ones also sync. */
    fun wakeOffline() {
        val offline = _status.value.filterValues { it.state == ConnState.OFFLINE }.keys
        for (k in offline) setStatus(k, AccountStatus(ConnState.CONNECTING))
        wakeAll()
    }

    fun wakeAll() { synchronized(sessions) { sessions.values.toList() }.forEach { it.wake.trySend(Unit) } }

    /** Runs [block] with the account's engine while no sync of it runs. */
    suspend fun <T> withEngine(key: String, block: suspend (SyncEngine) -> T): T {
        val r = synchronized(sessions) { sessions[key] } ?: throw JmapException.Network("the account isn't connected")
        return r.lock.locked { block(r.engine) }
    }

    private suspend fun kotlinx.coroutines.sync.Mutex.withLock(block: suspend () -> Any?): Any? {
        lock(); try { return block() } finally { unlock() }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> kotlinx.coroutines.sync.Mutex.locked(block: suspend () -> T): T = withLock { block() } as T

    /** Syncs one account now and waits for it (push messages, background work). */
    suspend fun syncNow(key: String) {
        val r = synchronized(sessions) { sessions[key] } ?: return
        try {
            if (r.engine.client.session == null) r.engine.client.connect()
            syncOnce(key, r.engine, r.lock)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            SyncEngine.log("push sync $key: ${e.message}")
        }
    }

    private fun setStatus(key: String, s: AccountStatus) { _status.update { it + (key to s) } }

    private suspend fun runSession(row: AccountRow, engine: SyncEngine, wake: Channel<Unit>, lock: kotlinx.coroutines.sync.Mutex) {
        var backoff = 2_000L
        while (currentCoroutineContext().isActive) {
            try {
                setStatus(row.key, AccountStatus(ConnState.CONNECTING))
                val session = engine.client.connect()
                if (row.sharedFrom == null) db.accounts().get(row.key)?.let { cur ->
                    db.accounts().upsert(cur.copy(
                        mailAccountId = session.mailAccountId ?: "",
                        capabilities = TernJson.encodeToString(session.accounts[session.mailAccountId]?.capabilities?.keys?.toList().orEmpty() + session.capabilities.keys),
                        sessionJson = session.raw.toString(),
                    ))
                }
                syncOnce(row.key, engine, lock)
                setStatus(row.key, AccountStatus(ConnState.ONLINE))
                if (row.sharedFrom != null) {
                    // Shared accounts: no push of their own (the parent's push wakes them), periodic syncs.
                    backoff = 2_000L
                    while (currentCoroutineContext().isActive) {
                        withTimeoutOrNull(5 * 60_000L) { wake.receive() }
                        syncOnce(row.key, engine, lock)
                    }
                    return
                }
                // What others share with this account (added / started, gone ones forgotten).
                scope.launch { runCatching { SharedAccounts.update(this@Accounts, row.key, sharedAccountsOf(session)) }.onFailure { SyncEngine.log("shared ${row.key}: ${it.message}") } }
                // Push through the relay (no-op without one or without Firebase).
                scope.launch {
                    runCatching { dev.tern.beta.push.Push.ensure(engine) }.onFailure { SyncEngine.log("push ${row.key}: ${it.message}") }
                    runCatching { dev.tern.beta.push.Push.settleStayConnected() }
                }
                backoff = 2_000L
                coroutineScope {
                    val push = launch { pushLoop(row.key, engine, lock) }
                    // Periodic sync every 5 minutes, or when woken.
                    while (isActive) {
                        withTimeoutOrNull(5 * 60_000L) { wake.receive() }
                        syncOnce(row.key, engine, lock)
                        if (!push.isActive) throw JmapException.Network("the push connection closed")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: JmapException.Unauthorized) {
                setStatus(row.key, AccountStatus(ConnState.AUTH_FAILED, e.message))
                if (row.sharedFrom == null) _events.tryEmit(AppEvent.AuthFailed(row.key))
                return
            } catch (e: JmapException.TwoFactorRequired) {
                setStatus(row.key, AccountStatus(ConnState.AUTH_FAILED, e.message))
                if (row.sharedFrom == null) _events.tryEmit(AppEvent.AuthFailed(row.key))
                return
            } catch (e: Exception) {
                SyncEngine.log("session ${row.key}: ${e.javaClass.simpleName}: ${e.message}")
                setStatus(row.key, AccountStatus(ConnState.OFFLINE, e.message))
                // Offline: wait for the backoff, or less when woken.
                withTimeoutOrNull(backoff) { wake.receive() }
                backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
            }
        }
    }

    private suspend fun syncOnce(key: String, engine: SyncEngine, lock: kotlinx.coroutines.sync.Mutex) {
        val report = lock.locked { engine.syncAll() }
        if (report.any) _events.tryEmit(AppEvent.Synced(key, report))
        AfterSync.synced(key, report)
    }

    /** EventSource: any state change → sync. Dead connections end by the read timeout. */
    private suspend fun pushLoop(key: String, engine: SyncEngine, lock: kotlinx.coroutines.sync.Mutex) {
        val resp = engine.client.openEventSource()
        resp.use { r ->
            val reader: BufferedReader = r.body.source().inputStream().bufferedReader()
            var event = ""
            while (currentCoroutineContext().isActive) {
                val line = runInterruptible(Dispatchers.IO) { reader.readLine() } ?: break
                when {
                    line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                    line.isEmpty() -> event = ""
                    line.startsWith("data:") && event == "state" -> { syncOnce(key, engine, lock); SharedAccounts.wakeChildren(this@Accounts, key) }
                }
            }
        }
    }

    // --- signing in / out ---

    suspend fun addAccount(server: String, username: String, secret: String, auth: AuthMethod): AccountRow {
        val creds = when (auth) {
            AuthMethod.Basic -> BasicCredentials(username, secret)
            is AuthMethod.OAuth -> OAuthCredentials(auth, secret) {}
        }
        val client = JmapClient(server, creds)
        val session = client.connect()
        val host = java.net.URI(server).let { u -> if (u.port > 0) "${u.host}:${u.port}" else u.host }
        val name = session.username.ifBlank { username }
        val key = "$name@$host".let { if (name.contains('@')) "$name@$host" else it }
        val existing = db.accounts().get(key)
        val row = AccountRow(
            key = key, username = name, server = server, auth = TernJson.encodeToString(auth),
            mailAccountId = session.mailAccountId ?: "", displayName = existing?.displayName ?: "",
            color = existing?.color ?: DEFAULT_COLORS[db.accounts().list().size % DEFAULT_COLORS.size],
            position = existing?.position ?: db.accounts().list().size,
            sessionJson = session.raw.toString(),
        )
        secrets.put(secretName(key), (creds as? OAuthCredentials)?.currentRefresh() ?: secret)
        db.accounts().upsert(row)
        stop(key)
        start(row)
        // Its shared accounts sign in with the new secret too.
        for (child in db.accounts().list().filter { it.sharedFrom == key }) { stop(child.key); start(child) }
        _events.tryEmit(AppEvent.AccountsChanged)
        return row
    }

    suspend fun removeAccount(key: String) {
        // Mail shared with it goes too; a shared account itself has no secret.
        for (child in db.accounts().list().filter { it.sharedFrom == key }) forget(child.key)
        if (db.accounts().get(key)?.sharedFrom != null) { forget(key); _events.tryEmit(AppEvent.AccountsChanged); return }
        runCatching { dev.tern.beta.push.Push.forget(key, engine(key)?.client) }
        // OAuth: revoke the refresh token (RFC 7009, best effort, 5 s) so the server no longer
        // lists Tern as signed in (the desktop's sign-out does the same).
        runCatching {
            val row = db.accounts().get(key)
            val m = row?.let { TernJson.decodeFromString<AuthMethod>(it.auth) }
            if (m is AuthMethod.OAuth) {
                val token = (synchronized(auths) { auths[key] } as? OAuthCredentials)?.currentRefresh() ?: secrets.get(secretName(key))
                if (token != null) kotlinx.coroutines.withTimeoutOrNull(5_000) { dev.tern.core.oauth.revoke(m.revocationEndpoint, m.clientId, token) }
            }
        }
        synchronized(auths) { auths.remove(key) }
        stop(key)
        secrets.delete(secretName(key))
        db.accounts().delete(key)
        db.clearAllTablesFor(key)
        runCatching { dev.tern.beta.ui.RemoteAllow.forget(key) }
        _status.update { it - key }
        _events.tryEmit(AppEvent.AccountsChanged)
    }

    /** Stops an account's session and deletes its cached data (not a secret: shared accounts have none). */
    suspend fun forget(key: String) {
        stop(key)
        db.accounts().delete(key)
        db.clearAllTablesFor(key)
        runCatching { dev.tern.beta.ui.RemoteAllow.forget(key) }
        _status.update { it - key }
    }

    internal fun emit(e: AppEvent) { _events.tryEmit(e) }

    /** Rediscovery and share / calendar notices: 20 s after start, then every 2 minutes. */
    private fun startSharedLoop() {
        scope.launch {
            delay(20_000)
            while (isActive) {
                runCatching { dev.tern.beta.push.Notices.check() }.onFailure { SyncEngine.log("notices: ${it.message}") }
                runCatching { SharedAccounts.rediscover(this@Accounts) }.onFailure { SyncEngine.log("shared: ${it.message}") }
                delay(120_000)
            }
        }
    }

    companion object {
        fun secretName(key: String) = "account:$key"
        val DEFAULT_COLORS = listOf("#2563eb", "#16a34a", "#db2777", "#ea580c", "#7c3aed", "#0891b2")
    }
}

/** Deletes an account's cached data from every table. */
suspend fun TernDb.clearAllTablesFor(key: String) {
    val tables = listOf("mailbox", "email", "email_mailbox", "thread", "body", "blob", "sync_state", "mailbox_page",
        "op_queue", "identity", "draft", "object", "recipient", "email_fts", "attachment_text", "attachment_fts")
    val w = openHelper.writableDatabase
    for (t in tables) w.execSQL("DELETE FROM $t WHERE account = ?", arrayOf(key))
    // The server logo (setting row, also "no logo").
    settings().delete("logo:$key")
}
