package dev.tern.beta.sync

import dev.tern.beta.store.AccountRow
import dev.tern.core.jmap.*
import kotlinx.serialization.encodeToString

/**
 * Mail folders and calendars others share with an own account (port of
 * `AccountService::update_shared` / `rediscover_shared`). Each shared account is its own
 * [AccountRow] (`sharedFrom` = the own account, key `parent#accountId`, capabilities core +
 * mail and/or calendars as probed) with a session that signs in through the parent.
 */
object SharedAccounts {
    /** Points a shared account's client at its account and what's shared through it. */
    fun configure(client: JmapClient, row: AccountRow) {
        val caps = runCatching { TernJson.decodeFromString<List<String>>(row.capabilities) }.getOrDefault(emptyList())
        client.sharedAccount = row.mailAccountId
        client.sharedMail = Cap.MAIL in caps
        client.sharedCalendars = Cap.CALENDARS in caps
    }

    /** Is mail shared through this account (or is it an own account)? */
    fun hasMail(row: AccountRow): Boolean = row.sharedFrom == null || row.capabilities.contains(Cap.MAIL)

    /** The record of a shared account (`JmapClient::shared_account`). */
    fun record(parent: AccountRow, s: SharedAccount, position: Int): AccountRow = parent.copy(
        key = sharedAccountKey(parent.key, s.id),
        displayName = s.name,
        mailAccountId = s.id,
        capabilities = TernJson.encodeToString(listOfNotNull(Cap.CORE, Cap.MAIL.takeIf { s.mail }, Cap.CALENDARS.takeIf { s.calendars })),
        sharedFrom = parent.key,
        position = position,
        sessionJson = "",
    )

    /**
     * Brings the shared accounts of [parent] in line with [found]: probes what's really
     * shared, adds (and starts) new ones, restarts changed ones, forgets gone ones.
     */
    suspend fun update(accounts: Accounts, parent: String, found: List<SharedAccount>) {
        val db = accounts.db
        val p = db.accounts().get(parent) ?: return
        if (p.sharedFrom != null) return
        val engine = accounts.engine(parent) ?: return
        val existing = db.accounts().list().filter { it.sharedFrom == parent }
        val probed = found.map { s ->
            try {
                val (mail, cals) = engine.client.probeShared(s.id)
                s.copy(mail = mail, calendars = cals)
            } catch (e: JmapException) {
                // Offline for a moment: keep what we knew.
                val before = existing.firstOrNull { it.mailAccountId == s.id }
                s.copy(mail = before?.capabilities?.contains(Cap.MAIL) == true, calendars = before?.capabilities?.contains(Cap.CALENDARS) == true)
            }
        }.filter { it.mail || it.calendars }
        var changed = false
        val base = db.accounts().list().maxOfOrNull { it.position } ?: 0
        probed.forEachIndexed { i, s ->
            val before = existing.firstOrNull { it.key == sharedAccountKey(parent, s.id) }
            val rec = record(p, s, before?.position ?: (base + 1 + i)).copy(color = before?.color ?: p.color)
            val same = before != null && before.copy(sessionJson = "") == rec
            if (!same) {
                db.accounts().upsert(rec)
                if (before != null) accounts.stop(rec.key)
                changed = true
            }
            accounts.start(rec)
        }
        for (gone in existing.filter { e -> probed.none { it.id == e.mailAccountId } }) {
            accounts.forget(gone.key)
            changed = true
        }
        if (changed) accounts.emit(AppEvent.AccountsChanged)
    }

    /** Looks again at what's shared with each connected own account (every 2 minutes). */
    suspend fun rediscover(accounts: Accounts) {
        for (a in accounts.db.accounts().list().filter { it.sharedFrom == null }) {
            val engine = accounts.engine(a.key) ?: continue
            if (engine.client.session == null) continue
            val found = try { engine.client.currentSharedAccounts() } catch (e: JmapException) { continue }
            update(accounts, a.key, found)
        }
    }

    /** The parent's push saw a change: its shared accounts may have one too. */
    suspend fun wakeChildren(accounts: Accounts, parent: String) {
        for (c in accounts.db.accounts().list().filter { it.sharedFrom == parent }) accounts.wake(c.key)
    }
}
