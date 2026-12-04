package dev.tern.beta.compose

import dev.tern.beta.TernApp
import dev.tern.beta.contacts.ContactStore
import dev.tern.core.jmap.Hold
import dev.tern.core.jmap.JmapException
import dev.tern.core.jmap.OutgoingMessage
import dev.tern.core.jmap.OutgoingPart
import dev.tern.core.jmap.Submitted
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.destroyEmails
import dev.tern.core.jmap.send
import dev.tern.core.mail.MergePerson
import dev.tern.core.mail.fillMerge
import dev.tern.core.mail.firstNameFor
import dev.tern.core.model.Address
import kotlinx.serialization.encodeToString

/** What a mail merge did: [sent] of [total]; [stopped] = why it stopped early. */
data class MergeResult(val sent: Int, val total: Int, val stopped: String?, val message: SentMessage?)

/**
 * Mail merge (port of `compose::send_merge` + `SyncEngine::send_merge`): the draft goes to
 * every To recipient on their own, with `{first name}` / `{name}` / `{email}` filled in.
 * Attachments are uploaded once; every copy is held like any send, so Undo stops them all.
 */
object MailMerge {
    private val app get() = TernApp.instance

    suspend fun send(e: Editing): MergeResult {
        val d = e.draft
        if (d.pgpSign || d.pgpEncrypt) error("a mail merge can't be signed or encrypted")
        if (d.to.size > 500) error("a mail merge goes to at most 500 people")
        val to = d.to.distinctBy { it.email.lowercase() }
        if (to.isEmpty()) error("add at least one recipient")
        // First names from this account's contacts, else the name in the address.
        val contacts = app.db.objects().list(e.account, "contact").filter { !it.deleted }.map { ContactStore.view(it) }.filter { !it.isGroup }
        val people = to.map { a ->
            val c = contacts.firstOrNull { c -> c.emails.any { it.value.trim().equals(a.email, true) } }
            val name = a.name?.takeIf { it.isNotBlank() } ?: c?.displayName ?: ""
            a to MergePerson(firstNameFor(c?.given, name), name, a.email)
        }
        val ids = Drafts.identities(e.account)
        val identity = ids.firstOrNull { it.id == d.identityId } ?: ids.firstOrNull() ?: error("no sender address")
        val hold = Prefs().undoSendSecs.toLong().let { if (it > 0) Hold.For(it) else Hold.Now }
        val dao = app.db.drafts()
        val rows = dao.attachments(d.id)
        val sent = mutableListOf<Submitted>()
        var stopped: String? = null
        app.accounts.withEngine(e.account) { engine ->
            val c = engine.client
            // Read under the account's lock (a draft sync may have put a newer copy up).
            val oldServer = dao.get(d.id)?.serverEmailId
            val base = Drafts.outgoing(e, identity)
            // Upload once ("prepare"): every copy refers to the same blobs.
            suspend fun up(p: OutgoingPart) = if (p.blobId != null || p.bytes == null) p
                else OutgoingPart(p.mimeType, p.name, p.cid, c.upload(p.bytes!!, p.mimeType).blobId, null)
            val inline = base.inline.map { up(it) }
            val attachments = base.attachments.map { up(it) }
            for ((i, pair) in people.withIndex()) {
                val (addr, person) = pair
                val msg = OutgoingMessage(
                    from = base.from, to = listOf(addr), cc = emptyList(), bcc = base.bcc, replyTo = base.replyTo,
                    subject = fillMerge(base.subject, person, false), html = fillMerge(base.html, person, true),
                    text = fillMerge(base.text, person, false), inReplyTo = base.inReplyTo, references = base.references,
                    inline = inline, attachments = attachments, requestReceipt = base.requestReceipt,
                    followUpAt = base.followUpAt, sendHeaders = base.sendHeaders,
                )
                try {
                    sent += c.send(msg, identity.id, null, hold)
                } catch (ex: JmapException) {
                    // Keep the draft for the people not reached yet.
                    val left: List<Address> = people.drop(i).map { it.first }
                    val kept = d.copy(to = left, updatedAt = System.currentTimeMillis())
                    dao.get(d.id)?.let { r -> dao.put(r.copy(data = TernJson.encodeToString(kept), updatedAt = kept.updatedAt, dirty = true)) }
                    stopped = "stopped at ${addr.email}: ${ex.message ?: ex.javaClass.simpleName}"
                    break
                }
            }
            if (stopped == null && oldServer != null) runCatching { c.destroyEmails(listOf(oldServer)) }
            if (stopped == null) {
                dao.delete(d.id)
                dao.deleteAttachments(d.id)
            }
        }
        Drafts.recordRecipients(e.account, people.take(sent.size).map { it.first })
        app.accounts.wake(e.account)
        val undoable = hold is Hold.For && sent.isNotEmpty() && stopped == null
        val message = if (undoable) SentMessage(e.account, sent.first(), d.copy(serverEmailId = null), rows, merged = sent.toList(),
            sendAt = (hold as? Hold.For)?.let { System.currentTimeMillis() / 1000 + it.seconds }) else null
        return MergeResult(sent.size, people.size, stopped, message)
    }

    private fun Prefs() = dev.tern.beta.settings.Prefs.current
}
