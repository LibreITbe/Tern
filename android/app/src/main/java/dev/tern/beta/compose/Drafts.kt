package dev.tern.beta.compose

import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

import dev.tern.beta.TernApp
import dev.tern.beta.store.DraftAttachmentRow
import dev.tern.beta.store.DraftRow
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.tr
import dev.tern.core.jmap.*
import dev.tern.core.misc.Draft
import dev.tern.core.misc.DraftAttachment
import dev.tern.core.misc.prefixedSubject
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail
import dev.tern.core.model.Identity
import dev.tern.core.render.*
import kotlinx.serialization.encodeToString
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

/** A draft as the composer edits it, with the account it belongs to. */
data class Editing(val account: String, val draft: Draft)

/** Something just sent, kept in memory so Undo can bring the draft back. [merged]: every copy
 *  of a mail merge (Undo stops them all); [archived]: the conversation archived with the send. */
data class SentMessage(
    val account: String, val submitted: Submitted, val draft: Draft, val attachments: List<DraftAttachmentRow>,
    val merged: List<Submitted> = emptyList(), val archived: ArchivedWithSend? = null,
    /** When the held message goes out (unix seconds; null = sent at once): the toast's countdown. */
    val sendAt: Long? = null,
)

/** "Send and archive": what the archive moved, so undoing the send puts it back. */
data class ArchivedWithSend(val account: String, val ids: List<String>, val mailbox: String)

/** An address suggestion; a contact group carries its members' first addresses; [contact]: in the address book. */
data class Suggestion(val address: Address, val members: List<Address>? = null, val contact: Boolean = false)

/** Port of src-tauri `compose.rs`: new drafts, reply context, saving and sending. */
object Drafts {
    private val app get() = TernApp.instance
    private val dao get() = app.db.drafts()

    fun newId(prefix: String) = "$prefix-" + UUID.randomUUID().toString().replace("-", "").take(16)
    private fun now() = System.currentTimeMillis()

    suspend fun identities(account: String): List<Identity> =
        app.db.mail().identities(account).map { TernJson.decodeFromString<Identity>(it.data) }

    suspend fun allIdentities(): List<Pair<String, Identity>> =
        app.db.accounts().list().filter { it.sharedFrom == null }.flatMap { a -> identities(a.key).map { a.key to it } }

    /** Own addresses (identities + logins): left out of reply recipients. */
    suspend fun ownAddresses(): Set<String> =
        (allIdentities().map { it.second.email } + app.db.accounts().list().map { it.username }).map { it.lowercase() }.toSet()

    fun replyRecipients(e: FullEmail, all: Boolean, own: Set<String>): Pair<List<Address>, List<Address>> {
        val seen = mutableSetOf<String>()
        fun take(list: List<Address>) = list.filter { val k = it.email.lowercase(); k !in own && seen.add(k) }
        val sender = e.replyTo.ifEmpty { e.from }
        var to = take(sender)
        val cc = if (all) { to = to + take(e.to); take(e.cc) } else emptyList()
        // Replying to our own message: write to its recipients instead.
        if (to.isEmpty()) to = e.to
        return to to cc
    }

    fun signatureHtml(i: Identity?): String {
        if (i == null) return ""
        val html = i.htmlSignature.ifBlank { if (i.textSignature.isBlank()) "" else textToHtml(i.textSignature) }
        return if (html.isBlank()) "" else "<div class=\"tern-signature\">${sanitizeSignature(html)}</div>"
    }

    private fun attribution(e: FullEmail): String {
        val who = e.from.firstOrNull()?.let { it.name ?: it.email } ?: ""
        val date = Instant.ofEpochSecond(e.sentAt ?: e.receivedAt).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.LONG, FormatStyle.SHORT).withLocale(I18n.locale))
        return tr("On {date}, {name} wrote:", "date" to date, "name" to who)
    }

    private fun esc(s: String) = org.jsoup.nodes.Entities.escape(s)

    /** `format.ts addressList`: "Name <a@b>, c@d". */
    private fun addressList(list: List<Address>) =
        list.joinToString(", ") { a -> a.name?.takeIf { it.isNotBlank() && it != a.email }?.let { "$it <${a.email}>" } ?: a.email }

    /** A new draft: blank, or a reply / forward of [e]. */
    suspend fun create(
        account: String?, e: FullEmail?, mode: String?, to: List<Address> = emptyList(), subject: String = "", body: String = "",
        attachBlobs: List<dev.tern.beta.ui.AttachBlob> = emptyList(),
    ): Editing {
        val accounts = app.db.accounts().list().filter { it.sharedFrom == null }
        // Settings › Writing › default sender: `account|identity`.
        val pref = dev.tern.beta.settings.Prefs.current.defaultIdentity?.split("|")?.takeIf { it.size == 2 }
        val acc = account?.let { a -> accounts.firstOrNull { it.key == a } ?: app.db.accounts().get(a)?.sharedFrom?.let { p -> accounts.firstOrNull { it.key == p } } }
            ?: pref?.let { p -> accounts.firstOrNull { it.key == p[0] } }
            ?: accounts.firstOrNull() ?: error("no account")
        val ids = identities(acc.key)
        val preferred = pref?.takeIf { it[0] == acc.key }?.let { p -> ids.firstOrNull { it.id == p[1] } }
        val identity = ids.firstOrNull { e != null && (e.to + e.cc).any { a -> a.email.equals(it.email, true) } }
            ?: preferred ?: ids.firstOrNull { it.email.equals(acc.username, true) } ?: ids.firstOrNull()
        val sig = signatureHtml(identity)
        var draft = Draft(
            id = newId("d"), identityId = identity?.id, to = to, cc = emptyList(), bcc = emptyList(),
            subject = subject, html = "<p>${esc(body).replace("\n", "<br>")}${if (body.isEmpty()) "<br>" else ""}</p>$sig",
            inReplyTo = emptyList(), references = emptyList(), attachments = emptyList(), updatedAt = now(),
        )
        // Replies to decrypted mail quote the decrypted text (the draft then stays encrypted too).
        val e = e?.let { dev.tern.beta.crypto.CryptoMemory.decrypted(acc.key, it.id) ?: it }
        val wasProtected = e != null && dev.tern.beta.crypto.CryptoMemory.decrypted(acc.key, e.id) != null
        if (e != null) {
            val own = ownAddresses()
            val quoted = quoteBody(e.body.map { it.toChunk() })
            when (mode) {
                "forward" -> {
                    // Composer.svelte `forwardHeader`: From, Date, Subject, To (with names).
                    fun row(k: String, v: String) = "${esc(k)}: ${esc(v)}<br>"
                    val date = Instant.ofEpochSecond(e.sentAt ?: e.receivedAt).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.FULL, FormatStyle.SHORT).withLocale(I18n.locale))
                    val header = "<p>${esc(tr("---------- Forwarded message ----------"))}<br>" +
                        row(tr("From"), addressList(e.from)) + row(tr("Date"), date) +
                        row(tr("Subject"), e.subject) + row(tr("To"), addressList(e.to)) + "</p>"
                    draft = draft.copy(
                        subject = prefixedSubject("Fwd", e.subject),
                        html = "<p><br></p>$sig<p><br></p>$header$quoted",
                        // From a shared account the blobs belong to the other user: dropped.
                        attachments = e.attachments.filter { (it.cid == null || it.disposition == "attachment") && account == acc.key }.map {
                            DraftAttachment(newId("a"), it.name ?: "attachment", it.mimeType, it.size, it.blobId)
                        },
                    )
                }
                else -> {
                    val (rTo, rCc) = replyRecipients(e, mode == "replyAll", own)
                    // Settings › Writing: write above or below the quote, or leave the quote out.
                    val p = dev.tern.beta.settings.Prefs.current
                    val lead = if (body.isEmpty()) "<p><br></p>" else "<p>${esc(body).replace("\n", "<br>")}</p><p><br></p>"
                    val quote = "<p>${esc(attribution(e))}</p><blockquote type=\"cite\">$quoted</blockquote>"
                    val html = when {
                        !p.includeQuote -> "$lead$sig"
                        p.replyPosition == dev.tern.core.settings.ReplyPosition.BELOW -> "$quote$lead$sig"
                        else -> "$lead$sig$quote"
                    }
                    draft = draft.copy(
                        to = rTo, cc = rCc, subject = prefixedSubject("Re", e.subject),
                        html = html,
                        inReplyTo = e.messageId, references = e.references + e.messageId,
                    )
                }
            }
        }
        if (wasProtected && e != null && mode != "forward") {
            draft = draft.copy(pgpSign = true, pgpEncrypt = true, smime = dev.tern.beta.crypto.CryptoMemory.wasSmime(acc.key, e.id))
        }
        if (attachBlobs.isNotEmpty()) {
            // Server blobs (Files, .ics) are attached by id: only from this account.
            draft = draft.copy(attachments = draft.attachments + attachBlobs.filter { it.account == acc.key }.map {
                DraftAttachment(newId("a"), it.name, it.type, it.size, it.blobId)
            })
        }
        val editing = Editing(acc.key, draft)
        save(editing)
        return editing
    }

    suspend fun load(id: String): Editing? = dao.get(id)?.let { Editing(it.account, TernJson.decodeFromString(it.data)) }

    suspend fun save(e: Editing) {
        val old = dao.get(e.draft.id)
        val d = e.draft.copy(updatedAt = now(), serverEmailId = old?.serverEmailId ?: e.draft.serverEmailId)
        dao.put(DraftRow(d.id, e.account, TernJson.encodeToString(d), d.updatedAt, d.serverEmailId, dirty = true))
    }

    suspend fun addAttachment(draftId: String, name: String, type: String, bytes: ByteArray): DraftAttachment {
        val a = DraftAttachment(newId("a"), name, type, bytes.size.toLong(), null)
        dao.putAttachment(DraftAttachmentRow(a.id, draftId, name, type, bytes.size.toLong(), bytes, null))
        return a
    }

    suspend fun removeAttachment(id: String) = dao.deleteAttachment(id)

    /** Discards a draft, also its server copy. */
    /** A local draft with nothing in it (no recipients, subject, text or attachments). */
    fun isBlank(d: Draft): Boolean =
        d.to.isEmpty() && d.cc.isEmpty() && d.bcc.isEmpty() && d.subject.isBlank() && d.attachments.isEmpty() &&
            dev.tern.core.render.htmlToText(d.html).isBlank()

    /**
     * Empty local drafts left behind by a composer that was left without Back (another module,
     * the app closed): never synced, so they'd sit under "Not yet synced" forever.
     */
    suspend fun dropBlank(olderThanMs: Long = 3_600_000) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        for (row in dao.all().first()) {
            if (row.serverEmailId != null || row.updatedAt > cutoff) continue
            val d = runCatching { TernJson.decodeFromString<Draft>(row.data) }.getOrNull() ?: continue
            if (isBlank(d) && dao.attachments(row.id).isEmpty()) { dao.delete(row.id); dao.deleteAttachments(row.id) }
        }
    }

    suspend fun discard(e: Editing) {
        val row = dao.get(e.draft.id)
        dao.delete(e.draft.id)
        dao.deleteAttachments(e.draft.id)
        row?.serverEmailId?.let { id ->
            runCatching { app.accounts.withEngine(e.account) { it.client.destroyEmails(listOf(id)) } }
        }
    }

    internal suspend fun outgoing(e: Editing, identity: Identity): OutgoingMessage {
        val d = e.draft
        val own = remoteImageUrls(signatureHtml(identity))
        val clean = sanitizeComposeKeeping(d.html, own)
        val (html, inline) = extractInlineImages(clean, identity.email.substringAfter('@').ifBlank { "tern.local" })
        val rows = dao.attachments(d.id).associateBy { it.id }
        return OutgoingMessage(
            from = Address(identity.name.ifBlank { null }, identity.email),
            to = d.to, cc = d.cc, bcc = (d.bcc + identity.bcc).distinctBy { it.email.lowercase() },
            replyTo = identity.replyTo,
            subject = d.subject, html = html, text = htmlToText(html),
            inReplyTo = d.inReplyTo, references = d.references,
            inline = inline.map { OutgoingPart(it.mimeType, cid = it.cid, bytes = it.data) },
            attachments = d.attachments.map { a ->
                val r = rows[a.id]
                OutgoingPart(a.mimeType, a.name, blobId = a.blobId ?: r?.blobId, bytes = r?.data)
            },
            requestReceipt = d.requestReceipt,
            followUpAt = d.followUpAt,
            // Our Autocrypt key on ordinary sends when switched on (only sent mail carries it).
            sendHeaders = runCatching { dev.tern.beta.crypto.CryptoSend.autocryptHeaders(e.account, identity.email) }.getOrDefault(emptyList()),
        )
    }

    /**
     * Pushes changed local drafts of the engine's account to the server's Drafts folder,
     * replacing the previous copy (port of `SyncEngine::sync_drafts`). Attachment bytes are
     * uploaded once and replaced by their blob id. Runs inside the sync (no account lock here).
     */
    suspend fun syncToServer(engine: dev.tern.beta.sync.SyncEngine): Boolean {
        var changed = false
        for (row in dao.dirty(engine.account)) {
            val e = Editing(row.account, TernJson.decodeFromString(row.data))
            val d = e.draft
            if (d.pgpEncrypt) continue // encrypted drafts never go to the server in plain text
            val empty = d.to.isEmpty() && d.cc.isEmpty() && d.subject.isBlank() && org.jsoup.Jsoup.parse(d.html).text().isBlank() && d.attachments.isEmpty()
            if (empty) { dao.put(row.copy(dirty = false)); continue }
            // Upload local attachment bytes once.
            for (a in dao.attachments(d.id)) {
                val bytes = a.data ?: continue
                val up = engine.client.upload(bytes, a.type)
                dao.putAttachment(a.copy(data = null, blobId = up.blobId))
            }
            val ids = identities(e.account)
            val identity = ids.firstOrNull { it.id == d.identityId } ?: ids.firstOrNull() ?: continue
            val newId = engine.client.saveDraft(outgoing(e, identity), row.serverEmailId)
            // Only clean when nobody edited it meanwhile.
            val now = dao.get(d.id)
            if (now != null) dao.put(now.copy(serverEmailId = newId, dirty = now.updatedAt != row.updatedAt))
            // Sent or discarded while this copy was uploading: don't leave it in Drafts.
            else runCatching { engine.client.destroyEmails(listOf(newId)) }
            changed = true
        }
        return changed
    }

    /** A draft from the server's Drafts folder, opened for editing (port of `edit_server_draft`). */
    suspend fun fromServer(account: String, emailId: String): Editing {
        val engine = app.accounts.engine(account) ?: error("the account isn't connected")
        val e = engine.client.emailsFull(listOf(emailId)).firstOrNull() ?: error("the draft is no longer on the server")
        val html = e.body.joinToString("") { p ->
            when (p) {
                is dev.tern.core.model.BodyPart.Html -> p.html
                is dev.tern.core.model.BodyPart.Text -> textToHtml(p.text)
                else -> ""
            }
        }
        val ids = identities(account)
        val identity = ids.firstOrNull { i -> e.from.any { it.email.equals(i.email, true) } } ?: ids.firstOrNull()
        val draft = Draft(
            id = newId("d"), identityId = identity?.id, to = e.to, cc = e.cc, bcc = e.bcc, subject = e.subject,
            html = cleanHtml(html, remoteImageUrls(signatureHtml(identity))), inReplyTo = e.inReplyTo, references = e.references,
            attachments = e.attachments.filter { it.cid == null || it.disposition == "attachment" }.map {
                DraftAttachment(newId("a"), it.name ?: "attachment", it.mimeType, it.size, it.blobId)
            },
            serverEmailId = e.id, updatedAt = now(),
        )
        val editing = Editing(account, draft)
        dao.put(DraftRow(draft.id, account, TernJson.encodeToString(draft), draft.updatedAt, e.id, dirty = false))
        return editing
    }

    /** Sends (held [holdSeconds] for Undo, or until [at]). The local draft is removed. */
    suspend fun send(e: Editing, holdSeconds: Long, at: Long? = null): SentMessage {
        val ids = identities(e.account)
        val identity = ids.firstOrNull { it.id == e.draft.identityId } ?: ids.firstOrNull() ?: error("no sender address")
        val msg = outgoing(e, identity)
        val hold = when { at != null -> Hold.Until(at); holdSeconds > 0 -> Hold.For(holdSeconds); else -> Hold.Now }
        val attachments = dao.attachments(e.draft.id)
        // Under the account's lock: a draft sync running meanwhile could otherwise put a newer
        // server copy up after we read the old one, which would stay behind in Drafts.
        val submitted = app.accounts.withEngine(e.account) {
            val replace = dao.get(e.draft.id)?.serverEmailId
            val s = it.client.send(msg, identity.id, replace, hold)
            dao.delete(e.draft.id)
            dao.deleteAttachments(e.draft.id)
            s
        }
        recordRecipients(e.account, e.draft.to + e.draft.cc + e.draft.bcc)
        // People written to become Android conversation / share-sheet shortcuts (push/People.kt).
        app.scope.launch { for (a in e.draft.to.take(5)) runCatching { dev.tern.beta.push.People.remember(app, a.name, a.email) } }
        app.accounts.wake(e.account)
        return SentMessage(e.account, submitted, e.draft.copy(serverEmailId = null), attachments)
    }

    /** Undo send: cancel the held submission, remove the sent copy, bring the draft back. */
    suspend fun undo(s: SentMessage): Editing {
        app.accounts.withEngine(s.account) {
            if (s.merged.isNotEmpty()) {
                // Mail merge: stop every held copy (port of `undo_merge`).
                val stopped = it.client.cancelAndDestroy(s.merged.map { m -> m.emailId to m.submissionId })
                if (stopped == 0) error("Too late: it has already been sent.")
            } else {
                it.client.cancelSubmission(s.submitted.submissionId)
                runCatching { it.client.destroyEmails(listOf(s.submitted.emailId)) }
            }
        }
        s.archived?.let { a -> runCatching { ComposeExtras.unarchive(a) } }
        val e = Editing(s.account, s.draft)
        save(e)
        s.attachments.forEach { dao.putAttachment(it) }
        app.accounts.wake(s.account)
        return e
    }

    suspend fun recordRecipients(account: String, list: List<Address>) {
        val mail = app.db.mail()
        val t = now() / 1000
        for (a in list) {
            val k = a.email.lowercase()
            val r = mail.recipient(account, k)
            mail.putRecipient(dev.tern.beta.store.RecipientRow(account, k, a.name ?: r?.name, (r?.count ?: 0) + 1, t))
        }
    }

    /**
     * Moves a draft to another account (port of `move_draft`): the sender was changed to one
     * of that account's addresses. Attachment bytes are copied; blob-only ones are downloaded
     * from the old account (online only), since blob ids belong to an account. The old copy,
     * also its server copy, is discarded.
     */
    suspend fun moveDraft(from: Editing, to: String): Editing {
        if (from.account == to) { save(from); return from }
        val rows = dao.attachments(from.draft.id).associateBy { it.id }
        val bytes = from.draft.attachments.map { a ->
            val local = rows[a.id]?.data
            val data = when {
                local != null -> local
                (a.blobId ?: rows[a.id]?.blobId) != null -> {
                    val engine = app.accounts.engine(from.account)
                        ?: error("can only be moved to another account while online: ${a.name}")
                    engine.client.download(a.blobId ?: rows[a.id]!!.blobId!!, a.name, a.mimeType)
                }
                else -> error("attachment missing: ${a.name}")
            }
            a to data
        }
        val oldServer = dao.get(from.draft.id)?.serverEmailId
        for ((a, data) in bytes) dao.putAttachment(DraftAttachmentRow(a.id, from.draft.id, a.name, a.mimeType, data.size.toLong(), data, null))
        val draft = from.draft.copy(attachments = from.draft.attachments.map { it.copy(blobId = null) }, serverEmailId = null, updatedAt = now())
        // The old account's server copy isn't carried over.
        dao.put(DraftRow(draft.id, to, TernJson.encodeToString(draft), draft.updatedAt, null, dirty = true))
        oldServer?.let { id -> runCatching { app.accounts.withEngine(from.account) { it.client.destroyEmails(listOf(id)) } } }
        return Editing(to, draft)
    }

    /**
     * Suggestions for a recipient field: contact groups whose name matches first (with their
     * members' first addresses), then [suggest].
     */
    suspend fun suggestions(term: String, limit: Int = 8): List<Suggestion> {
        val t = term.trim().lowercase()
        if (t.isEmpty()) return emptyList()
        val candidates = app.db.objects().search("contact", t, 50).map { it.account to dev.tern.beta.contacts.ContactStore.view(it) }
        val found = candidates.filter { (_, c) -> c.isGroup && c.members.isNotEmpty() }
        // Members are looked up only when a group matches.
        val contacts = if (found.isEmpty()) emptyList() else app.db.objects().listAll("contact").map { it.account to dev.tern.beta.contacts.ContactStore.view(it) }
        val groups = found.filter { (_, c) ->
            c.isGroup && c.members.isNotEmpty() && c.displayName.lowercase().split(Regex("\\s+")).any { it.startsWith(t) }
        }.mapNotNull { (acc, g) ->
            val members = g.members.mapNotNull { uid ->
                contacts.firstOrNull { (a, c) -> a == acc && !c.isGroup && c.uid == uid }?.second?.let { c ->
                    c.emails.firstOrNull()?.value?.trim()?.takeIf { it.isNotEmpty() }?.let { Address(c.displayName.ifBlank { null }, it) }
                }
            }
            if (members.isEmpty()) null else Suggestion(Address(g.displayName, ""), members)
        }
        val inBook = contactAddresses(t)
        return (groups + suggest(t, limit).map { Suggestion(it, contact = it.email.lowercase() in inBook) }).take(limit)
    }

    /** Addresses of cached contacts matching [t] (lower case): the suggestions' "contact" tag. */
    private suspend fun contactAddresses(t: String): Set<String> = app.db.objects().search("contact", t, 50).flatMap { row ->
        runCatching { TernJson.decodeFromString<List<Address>>(row.search.substringAfter("\u0001", "[]")) }.getOrDefault(emptyList())
    }.map { it.email.lowercase() }.toSet()

    /** Address suggestions: people written to, then contacts (cache only). */
    suspend fun suggest(term: String, limit: Int = 8): List<Address> {
        val t = term.trim().lowercase()
        if (t.length < 1) return emptyList()
        fun hit(name: String?, email: String) = email.startsWith(t) || email.contains(".$t") ||
            (name ?: "").lowercase().split(Regex("\\s+")).any { it.startsWith(t) }
        val people = app.db.mail().recipients().filter { hit(it.name, it.email) }.map { Address(it.name, it.email) }
        val contacts = app.db.objects().search("contact", t, 50).flatMap { row ->
            runCatching { TernJson.decodeFromString<List<Address>>(row.search.substringAfter("\u0001", "[]")) }.getOrDefault(emptyList())
        }.filter { hit(it.name, it.email) }
        return (people + contacts).distinctBy { it.email.lowercase() }.take(limit)
    }
}
