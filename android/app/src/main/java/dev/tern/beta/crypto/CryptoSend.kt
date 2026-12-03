package dev.tern.beta.crypto

import dev.tern.beta.TernApp
import dev.tern.beta.compose.Drafts
import dev.tern.beta.compose.Editing
import dev.tern.beta.compose.SentMessage
import dev.tern.beta.store.RecipientRow
import dev.tern.core.jmap.Hold
import dev.tern.core.jmap.JmapException
import dev.tern.core.jmap.sendRaw
import dev.tern.core.misc.Draft
import dev.tern.core.model.Address
import dev.tern.core.model.Identity
import dev.tern.core.pgp.*
import dev.tern.core.render.extractInlineImages
import dev.tern.core.render.htmlToText
import dev.tern.core.render.remoteImageUrls
import dev.tern.core.render.sanitizeComposeKeeping
import dev.tern.core.smime.Certificate
import dev.tern.core.smime.Identity as SmimeIdentity
import dev.tern.core.smime.Smime
import dev.tern.core.smime.SmimeMime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** The composer's Sign / Encrypt choice (maps to `Draft.pgpSign`, `pgpEncrypt`, `smime`). */
data class CryptoChoice(val sign: Boolean = false, val encrypt: Boolean = false, val smime: Boolean = false) {
    val any get() = sign || encrypt
}

fun Draft.cryptoChoice() = CryptoChoice(pgpSign, pgpEncrypt, smime)
fun Draft.withCrypto(c: CryptoChoice) = copy(pgpSign = c.sign || c.encrypt, pgpEncrypt = c.encrypt, smime = c.smime)

/** What the composer's toggles need for OpenPGP (port of `RecipientStatus`). */
data class PgpStatus(
    /** The sender's key pair (signing and encrypting possible). */
    val ownKey: String?,
    /** Its passphrase must be entered before sending. */
    val locked: Boolean,
    /** Recipients without a usable key (encrypting needs every one). */
    val missing: List<String>,
    /** Recipients whose key changed recently (unverified replacement). */
    val changed: List<String>,
    val signByDefault: Boolean,
)

/** What the composer's S/MIME choice needs. */
data class SmimeStatus(
    /** The sender's valid certificate (signing possible). */
    val own: String?,
    /** Recipients without a valid certificate. */
    val missing: List<String>,
)

/** Sending needs the passphrase of this key first (show [PassphraseDialog], then retry). */
class CryptoLocked(val account: String, val fingerprint: String, val userId: String) : Exception("your key needs its passphrase: $fingerprint")

/*
 * Composing protected mail (port of src-tauri `pgp.rs` / `smime.rs` send paths): statuses
 * for the toggles, the Autocrypt header for ordinary sends, building the signed / encrypted
 * RFC 5322 message here and sending it with [sendRaw] (upload + Email/import +
 * EmailSubmission). Encrypted drafts must stay on the device (never stored on the server in
 * plain text); nothing is uploaded unencrypted.
 */
object CryptoSend {
    private val app get() = TernApp.instance
    private val random = SecureRandom()
    private const val WKD_MAX = 512 * 1024

    private suspend fun ownKeyFor(account: String, email: String): PgpOwnKey? =
        CryptoStore.ownKeys(account).firstOrNull { it.email == email.lowercase() }

    /** Own public keys of every account by address: writing to yourself uses your own key. */
    private suspend fun ownPublics(): Map<String, PublicKey> =
        app.db.accounts().list().flatMap { CryptoStore.ownKeys(it.key) }
            .mapNotNull { k -> k.public()?.takeIf { it.usableForEncryption() }?.let { k.email to it } }.toMap()

    suspend fun pgpStatus(account: String, from: String, recipients: List<String>): PgpStatus {
        val own = ownKeyFor(account, from)
        val mine = ownPublics()
        val rows = CryptoStore.keys().associateBy { it.email }
        val missing = mutableListOf<String>()
        val changed = mutableListOf<String>()
        for (r in recipients.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()) {
            val k = rows[r]
            if (r in mine) continue
            if (k != null && k.public()?.usableForEncryption() == true) {
                if (k.previousFingerprint != null) changed += r
            } else missing += r
        }
        return PgpStatus(
            ownKey = own?.fingerprint,
            locked = own != null && own.protected && CryptoMemory.passphrase(own.fingerprint) == null,
            missing = missing, changed = changed, signByDefault = CryptoStore.prefs().signByDefault,
        )
    }

    private suspend fun smimeOwnFor(account: String, email: String): SmimeOwn? {
        val e = email.lowercase()
        val now = nowSecs()
        return CryptoStore.smimeOwn(account).filter { e in it.emails && it.notAfter > now }.maxByOrNull { it.notAfter }
    }

    /** Certificates to encrypt to, by address: correspondents' (valid now) and our own (any account). */
    private suspend fun encryptionCerts(): Map<String, Certificate> {
        val now = nowSecs()
        val out = mutableMapOf<String, Certificate>()
        for (r in CryptoStore.certs().filter { it.notAfter > now }) r.certificate()?.let { out[r.email] = it }
        for (r in CryptoStore.allSmimeOwn().filter { it.notAfter > now }) r.certificate()?.let { c -> r.emails.forEach { out[it] = c } }
        return out
    }

    suspend fun smimeStatus(account: String, from: String, recipients: List<String>): SmimeStatus {
        val own = smimeOwnFor(account, from)
        val certs = encryptionCerts()
        return SmimeStatus(own?.fingerprint, recipients.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it !in certs }.distinct())
    }

    /**
     * For an ordinary send: our Autocrypt header for this sender (when the sender has a key
     * and the preference is on). Pass it as `OutgoingMessage.sendHeaders` (never on drafts).
     */
    suspend fun autocryptHeaders(account: String, from: String): List<Pair<String, String>> {
        if (!CryptoStore.prefs().autocrypt) return emptyList()
        val key = ownKeyFor(account, from)?.public() ?: return emptyList()
        return listOf("Autocrypt" to Autocrypt.header(from, key, false))
    }

    /**
     * Look up a key in the address's Web Key Directory (advanced, then direct), only when the
     * user asks: it tells that domain whose key was looked for. No cookies or referer, 10 s,
     * 512 KB. Stored unverified (source "wkd").
     */
    suspend fun lookupWkd(email: String): PgpKeyRow = withContext(Dispatchers.IO) {
        val e = email.trim().lowercase()
        val urls = Wkd.urls(e) ?: throw IllegalArgumentException("not an address to look up")
        val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).followRedirects(true).followSslRedirects(false).build()
        var found: PublicKey? = null
        for (url in urls) {
            val bytes = runCatching {
                http.newCall(Request.Builder().url(url).header("User-Agent", "Tern").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val body = r.body
                    if (body.contentLength() > WKD_MAX) return@use null
                    val input = body.byteStream()
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (out.size() <= WKD_MAX) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }.getOrNull() ?: continue
            if (bytes.size > WKD_MAX) continue
            found = runCatching { parsePublicKeys(bytes) }.getOrNull()?.firstOrNull { e in it.info().emails }
            if (found != null) break
        }
        val key = found ?: throw JmapException.Rejected("notFound", "no key published for this address: $e")
        CryptoStore.offerKey(e, key.fingerprint, key.toBytes(), "wkd", false)
        CryptoMemory.forgetOpened()
        CryptoStore.key(e) ?: error("the key wasn't stored")
    }

    // --- sending -----------------------------------------------------------------------------

    /** The draft's body and parts as the composer has them (port of `Drafts.outgoing`, kept here). */
    private class Content(val html: String, val text: String, val inline: List<Leaf>, val attachments: List<Leaf>)

    private suspend fun content(e: Editing, identity: Identity): Content {
        val d = e.draft
        val own = remoteImageUrls(Drafts.signatureHtml(identity))
        val clean = sanitizeComposeKeeping(d.html, own)
        val (html, inline) = extractInlineImages(clean, identity.email.substringAfter('@').ifBlank { "tern.local" })
        val rows = app.db.drafts().attachments(d.id).associateBy { it.id }
        val attachments = d.attachments.mapNotNull { a ->
            val r = rows[a.id]
            val bytes = r?.data ?: run {
                val blob = a.blobId ?: r?.blobId ?: return@run null
                // Decrypted parts exist only in memory; forwarded server blobs are downloaded.
                if (CryptoOpen.isPseudo(blob)) CryptoMemory.blob(e.account, blob)?.second
                else app.accounts.engine(e.account)?.blob(blob, a.name, a.mimeType)
            } ?: throw IllegalStateException("an attachment isn't available")
            Leaf(a.mimeType, a.name, null, bytes)
        }
        return Content(html, htmlToText(html), inline.map { Leaf(it.mimeType, null, it.cid, it.data) }, attachments)
    }

    private fun envelope(identity: Identity, d: Draft, extra: List<Pair<String, String>>): Envelope {
        val domain = identity.email.substringAfter('@', "tern.invalid")
        val from = Address(identity.name.ifBlank { null }, identity.email)
        val more = extra.toMutableList()
        if (d.requestReceipt) more += "Disposition-Notification-To" to Mime.formatAddress(from)
        if (identity.replyTo.isNotEmpty()) more += "Reply-To" to identity.replyTo.joinToString(", ") { Mime.formatAddress(it) }
        return Envelope(
            from = from, to = d.to, cc = d.cc, subject = d.subject,
            messageId = "%016x%016x@%s".format(random.nextLong(), System.currentTimeMillis(), domain),
            inReplyTo = d.inReplyTo, references = d.references, date = nowSecs(), extra = more,
        )
    }

    private fun recipients(d: Draft, identity: Identity): List<Address> =
        (d.to + d.cc + d.bcc + identity.bcc).distinctBy { it.email.trim().lowercase() }

    /** Builds the OpenPGP message: signed (multipart/signed) or encrypted to everyone + self, signed inside. */
    private suspend fun buildPgp(account: String, d: Draft, identity: Identity, c: Content): ByteArray {
        val own = ownKeyFor(account, identity.email)
            ?: throw IllegalArgumentException("no OpenPGP key for this address: ${identity.email}")
        val secret = CryptoStore.secretKey(account, own.fingerprint)
            ?: throw IllegalArgumentException("your key is no longer on this device")
        val pass = if (secret.isProtected) CryptoMemory.passphrase(own.fingerprint)
            ?: throw CryptoLocked(account, own.fingerprint, secret.info().userIds.firstOrNull() ?: own.email) else null
        val to = mutableListOf<PublicKey>()
        if (d.pgpEncrypt) {
            val rows = CryptoStore.keys().associateBy { it.email }
            val mine = ownPublics()
            val missing = mutableListOf<String>()
            for (a in recipients(d, identity)) {
                val e = a.email.trim().lowercase()
                val k = mine[e] ?: rows[e]?.public()?.takeIf { it.usableForEncryption() }
                if (k != null) to += k else missing += e
            }
            if (missing.isNotEmpty()) throw IllegalArgumentException("no key to encrypt to: ${missing.joinToString(", ")}")
            to += secret.public() // our own copy in Sent
        }
        val autocrypt = autocryptHeaders(account, identity.email)
        val env = envelope(identity, d, autocrypt)
        return withContext(Dispatchers.Default) {
            val entity = Mime.contentEntity(c.text, c.html, c.inline, c.attachments, if (d.pgpEncrypt) env else null)
            val body = if (d.pgpEncrypt) Mime.encryptedEntity(Pgp.encrypt(entity, to, secret to pass))
            else Mime.signedEntity(entity, Pgp.signDetached(secret, pass, entity))
            Mime.message(env, body)
        }
    }

    /** Builds the S/MIME message: signed, and when encrypting, signed then encrypted to everyone + self. */
    private suspend fun buildSmime(account: String, d: Draft, identity: Identity, c: Content): ByteArray {
        val row = smimeOwnFor(account, identity.email)
            ?: throw IllegalArgumentException("no S/MIME certificate for this address: ${identity.email}")
        val own: SmimeIdentity = CryptoStore.identity(account, row)
            ?: throw IllegalArgumentException("your certificate's key is no longer on this device")
        val to = mutableListOf<Certificate>()
        if (d.pgpEncrypt) {
            val certs = encryptionCerts()
            val missing = mutableListOf<String>()
            for (a in recipients(d, identity)) {
                val e = a.email.trim().lowercase()
                val cert = certs[e]
                if (cert == null) missing += e else if (cert !in to) to += cert
            }
            if (missing.isNotEmpty()) throw IllegalArgumentException("no certificate to encrypt to: ${missing.joinToString(", ")}")
            if (own.certificate !in to) to += own.certificate // our own copy in Sent
        }
        val env = envelope(identity, d, emptyList())
        return withContext(Dispatchers.Default) {
            var entity = Mime.contentEntity(c.text, c.html, c.inline, c.attachments, null)
            // Encrypted mail is always signed too (the reader sees who sent it).
            entity = SmimeMime.signedEntity(entity, Smime.sign(entity, own))
            if (d.pgpEncrypt) entity = SmimeMime.encryptedEntity(Smime.encrypt(entity, to))
            Mime.message(env, entity)
        }
    }

    /**
     * Sends a draft signed and/or encrypted (OpenPGP, or S/MIME when `draft.smime`), held
     * [holdSeconds] for Undo or until [at]. The local draft is removed; [Drafts.undo] brings it
     * back from the returned [SentMessage] (the server copy is encrypted). Throws
     * [CryptoLocked] when the key needs its passphrase first.
     */
    suspend fun sendEncrypted(editing: Editing, identity: Identity? = null, holdSeconds: Long = 0, at: Long? = null): SentMessage {
        val d = editing.draft
        require(d.pgpSign || d.pgpEncrypt) { "neither signing nor encrypting was chosen" }
        val ids = Drafts.identities(editing.account)
        val id = identity ?: ids.firstOrNull { it.id == d.identityId } ?: ids.firstOrNull() ?: error("no sender address")
        val c = content(editing, id)
        val raw = if (d.smime) buildSmime(editing.account, d, id, c) else buildPgp(editing.account, d, id, c)
        val rcpt = recipients(d, id).map { it.email.trim().lowercase() }
        val hold = when { at != null -> Hold.Until(at); holdSeconds > 0 -> Hold.For(holdSeconds); else -> Hold.Now }
        val dao = app.db.drafts()
        val replace = dao.get(d.id)?.serverEmailId
        val attachments = dao.attachments(d.id)
        val submitted = app.accounts.withEngine(editing.account) {
            it.client.sendRaw(raw, id.email, rcpt, id.id, replace, hold, d.followUpAt)
        }
        dao.delete(d.id)
        dao.deleteAttachments(d.id)
        recordRecipients(editing.account, d.to + d.cc + d.bcc)
        CryptoMemory.rememberSent(editing.account, submitted.emailId, editing)
        app.accounts.wake(editing.account)
        return SentMessage(editing.account, submitted, d.copy(serverEmailId = null), attachments)
    }

    private suspend fun recordRecipients(account: String, list: List<Address>) {
        val mail = app.db.mail()
        val t = nowSecs()
        for (a in list) {
            val k = a.email.lowercase()
            val r = mail.recipient(account, k)
            mail.putRecipient(RecipientRow(account, k, a.name ?: r?.name, (r?.count ?: 0) + 1, t))
        }
    }

    // --- keys (Settings) ---------------------------------------------------------------------

    /** Generate a key pair for an own address and keep it (secret half in the secret store). */
    suspend fun generate(account: String, name: String, email: String, kind: KeyKind, passphrase: String?): PgpOwnKey {
        val key = withContext(Dispatchers.Default) { SecretKey.generate(name, email, kind, passphrase) }
        val row = CryptoStore.putOwnKey(account, key, email)
        CryptoMemory.forgetOpened()
        return row
    }

    /** Import an own private key (armored or binary); protected keys need their passphrase. */
    suspend fun importSecret(account: String, email: String?, data: ByteArray, passphrase: String?): PgpOwnKey {
        val key = withContext(Dispatchers.Default) { SecretKey.parse(data, passphrase?.takeIf { it.isNotEmpty() }) }
        if (key.isProtected && passphrase.isNullOrEmpty()) throw IllegalArgumentException("this key is protected: enter its passphrase")
        val addr = email?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: key.info().emails.firstOrNull()
            ?: throw IllegalArgumentException("the key has no email address")
        val row = CryptoStore.putOwnKey(account, key, addr)
        CryptoMemory.forgetOpened()
        return row
    }

    suspend fun deleteOwn(account: String, fingerprint: String) {
        CryptoStore.deleteOwnKey(account, fingerprint)
        CryptoMemory.forgetPassphrase(fingerprint)
        CryptoMemory.forgetOpened()
    }

    /** Check a passphrase and keep it in memory (for the session if [remember], else 60 s). */
    suspend fun unlock(account: String, fingerprint: String, pass: String, remember: Boolean) {
        val key = CryptoStore.secretKey(account, fingerprint) ?: throw IllegalArgumentException("this key is no longer on this device")
        withContext(Dispatchers.Default) { key.checkPassphrase(pass) }
        CryptoMemory.rememberPassphrase(fingerprint, pass, remember)
        CryptoMemory.forgetOpened()
    }

    /** Import public keys (one block or several); each goes to every address in its user ids. */
    suspend fun importPublic(data: ByteArray): List<String> {
        val keys = withContext(Dispatchers.Default) { parsePublicKeys(data) }
        val done = mutableListOf<String>()
        for (k in keys) {
            val emails = k.info().emails
            for (e in emails) CryptoStore.offerKey(e, k.fingerprint, k.toBytes(), "import", true)
            done += emails
        }
        if (done.isEmpty()) throw IllegalArgumentException("the key has no email address")
        CryptoMemory.forgetOpened()
        return done
    }

    /** Import an own S/MIME certificate with its key from a .p12 / .pfx file. */
    suspend fun importIdentity(account: String, data: ByteArray, password: String): SmimeOwn {
        if (data.size > 256 * 1024) throw IllegalArgumentException("not a certificate file")
        val id = withContext(Dispatchers.Default) { dev.tern.core.smime.importP12(data, password) }
        if (id.certificate.emails().isEmpty()) throw IllegalArgumentException("this certificate isn't for an email address")
        if (!id.certificate.forEmail()) throw IllegalArgumentException("this certificate isn't meant for email")
        val row = CryptoStore.putSmimeOwn(account, id)
        CryptoMemory.forgetOpened()
        return row
    }

    /** Import someone's certificate (.cer / .crt / .pem): kept for each address in it. */
    suspend fun importCert(data: ByteArray): Int {
        val certs = withContext(Dispatchers.Default) { dev.tern.core.smime.parseCertificates(data) }
        var n = 0
        for (c in certs.filter { !it.isCa && it.emails().isNotEmpty() }) {
            c.emails().forEach { CryptoStore.offerCert(it, c, "import") }
            n++
        }
        if (n == 0) throw IllegalArgumentException("no email certificate in this file")
        return n
    }
}
