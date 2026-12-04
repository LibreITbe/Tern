package dev.tern.beta.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.tern.beta.TernApp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch

/** Firebase messages from the relay: data only ("something changed in account X"), never mail content. */
class TernPushService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val accountId = message.data["accountId"]
        dev.tern.beta.sync.SyncEngine.log("push received (account ${accountId ?: "?"}, priority ${message.priority})")
        // Runs on a background thread; Android gives a high-priority message about 20 s.
        runBlocking { withTimeoutOrNull(18_000) { Push.onMessage(accountId) } }
    }

    override fun onNewToken(token: String) {
        val app = TernApp.instance
        app.scope.launch {
            for (a in app.db.accounts().list()) app.accounts.engine(a.key)?.let { runCatching { Push.ensure(it, force = true) } }
            runCatching { Push.settleStayConnected() }
        }
    }
}
