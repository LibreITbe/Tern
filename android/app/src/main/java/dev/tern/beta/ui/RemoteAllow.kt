package dev.tern.beta.ui

import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Remote images allowed per message or per sender, **per account** (tern_store `remote_allow`
 * is keyed by account). Setting rows `remote:sender:<account>|<address>` and
 * `remote:message:<account>|<email id>`. Rows written before this (no account: `remote:sender:
 * <address>`, `remote:message:<id>`) still count for every account until removed; new ones are
 * always per account. Addresses and email ids contain no `|`, so the two forms can't mix.
 */
object RemoteAllow {
    private const val SENDER = "remote:sender:"
    private const val MESSAGE = "remote:message:"

    private fun senderKey(account: String, sender: String) = "$SENDER$account|${sender.lowercase()}"
    private fun messageKey(account: String, id: String) = "$MESSAGE$account|$id"

    suspend fun allowed(account: String, sender: String?, emailId: String): Boolean {
        val s = TernApp.instance.db.settings()
        val from = sender?.lowercase()?.takeIf { it.isNotBlank() }
        return (from != null && (s.get(senderKey(account, from)) == "1" || s.get(SENDER + from) == "1")) ||
            s.get(messageKey(account, emailId)) == "1" || s.get(MESSAGE + emailId) == "1"
    }

    suspend fun allowMessage(account: String, emailId: String) =
        TernApp.instance.db.settings().put(SettingRow(messageKey(account, emailId), "1"))

    suspend fun allowSender(account: String, sender: String) =
        TernApp.instance.db.settings().put(SettingRow(senderKey(account, sender), "1"))

    /** An always-allowed sender; [account] null = an older row that counts for every account. */
    data class Sender(val account: String?, val address: String, val key: String)

    suspend fun senders(): List<Sender> = withContext(Dispatchers.IO) {
        val db = TernApp.instance.db
        db.query(androidx.sqlite.db.SimpleSQLiteQuery("SELECT key FROM setting WHERE key LIKE 'remote:sender:%' AND value = '1' ORDER BY key")).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = c.getString(0)
                    val rest = key.removePrefix(SENDER)
                    val bar = rest.lastIndexOf('|')
                    val s = if (bar < 0) Sender(null, rest, key) else Sender(rest.substring(0, bar), rest.substring(bar + 1), key)
                    if (s.address.isNotBlank()) add(s)
                }
            }
        }.sortedWith(compareBy({ it.address }, { it.account ?: "" }))
    }

    suspend fun remove(s: Sender) = TernApp.instance.db.settings().delete(s.key)

    /** Removes an account's rows (with the account; older rows without one stay). */
    suspend fun forget(account: String) = withContext(Dispatchers.IO) {
        val db = TernApp.instance.db
        val keys = db.query(androidx.sqlite.db.SimpleSQLiteQuery("SELECT key FROM setting WHERE key LIKE 'remote:%'")).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        keys.filter { it.startsWith("$SENDER$account|") || it.startsWith("$MESSAGE$account|") }.forEach { db.settings().delete(it) }
    }
}
