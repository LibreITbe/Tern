package dev.tern.beta.crypto

import dev.tern.beta.TernApp
import dev.tern.core.mail.SenderVerdict
import dev.tern.core.mail.senderCheck
import dev.tern.core.model.Attachment
import dev.tern.core.model.BodyPart
import dev.tern.core.model.FullEmail
import dev.tern.core.pgp.*
import dev.tern.core.smime.Certificate
import dev.tern.core.smime.Smime
import dev.tern.core.smime.SmimeException
import dev.tern.core.smime.SmimeMime
import dev.tern.core.smime.Trust
import dev.tern.core.smime.Verified
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * Reading protected mail (port of src-tauri `pgp.rs` `open` and `smime.rs` `open`):
 * PGP/MIME encrypted, multipart/signed (checked on the raw message), inline armor in text
 * bodies, Stalwart's encryption at rest, and S/MIME signed / enveloped / opaque signed.
 *
 * Decrypted content is kept in memory only ([CryptoMemory], bounded): the body/blob/FTS
 * caches keep the message as the server has it. Decrypted parts get pseudo blob ids
 * `pgp:<email id>:<n>` that [CryptoMemory.blob] resolves and that must never be sent to the
 * server. Decrypted HTML goes through the normal render pipeline like any mail.
 */
object CryptoOpen {
    private val app get() = TernApp.instance

    /** Blob ids of decrypted parts: they exist only in memory. */
    fun isPseudo(blobId: String) = blobId.startsWith("pgp:")

    private fun pseudoId(emailId: String, n: Int) = "pgp:$emailId:$n"

    private enum class PgpKind { ENCRYPTED, SIGNED, INLINE }
    private enum class SmimeKind { SIGNED, ENVELOPED }

    private fun pgpKind(e: FullEmail): PgpKind? {
        fun has(m: String) = e.attachments.any { it.mimeType == m }
        return when {
            has("application/pgp-encrypted") -> PgpKind.ENCRYPTED
            has("application/pgp-signature") -> PgpKind.SIGNED
            e.body.any { it is BodyPart.Text && ("-----BEGIN PGP MESSAGE-----" in it.text || "-----BEGIN PGP SIGNED MESSAGE-----" in it.text) } -> PgpKind.INLINE
            else -> null
        }
    }

    private fun smimeKind(e: FullEmail): SmimeKind? {
        var kind: SmimeKind? = null
        for (a in e.attachments) {
            when (SmimeMime.kind(a.mimeType, null, a.name)) {
                SmimeMime.Kind.SIGNATURE -> if (kind == null) kind = SmimeKind.SIGNED
                null -> {}
                else -> return SmimeKind.ENVELOPED
            }
        }
        return kind
    }

    /** Is the email signed or encrypted (OpenPGP or S/MIME), so [open] has something to do? */
    fun applies(email: FullEmail): Boolean = smimeKind(email) != null || pgpKind(email) != null

    /** The whole message (raw RFC 5322): given, or the blob cache / server. Null offline. */
    private suspend fun rawOf(account: String, email: FullEmail, raw: ByteArray?): ByteArray? {
        raw?.let { return it }
        val blob = email.blobId ?: return null
        val engine = app.accounts.engine(account) ?: return null
        return runCatching { engine.blob(blob, "message.eml", "message/rfc822") }.getOrNull()
    }

    private suspend fun partOf(account: String, a: Attachment): ByteArray? {
        val engine = app.accounts.engine(account) ?: return null
        return runCatching { engine.blob(a.blobId, a.name ?: "part", a.mimeType) }.getOrNull()
    }

    /**
     * Decrypt / check an email for the reader. Returns the email to render (the decrypted
     * one, with pseudo blob ids for its parts) and the badge (null: not protected). [raw] is
     * the whole message if the caller has it; otherwise it is fetched when needed.
     * Results are remembered for the session (not while a passphrase is missing).
     */
    suspend fun open(account: String, email: FullEmail, raw: ByteArray? = null): Opened {
        val smime = smimeKind(email)
        if (smime == null) autocryptSeen(account, email)
        val pgp = if (smime == null) pgpKind(email) else null
        if (smime == null && pgp == null) return Opened(email, null)
        CryptoMemory.opened(account, email.id)?.let { return it }
        val from = email.from.firstOrNull()?.email?.lowercase() ?: ""
        val opened = if (smime != null) openSmime(account, email, raw, smime, from) else {
            val signers = Signers.load()
            when (pgp!!) {
                PgpKind.ENCRYPTED -> openEncrypted(account, email, raw, signers, from)
                PgpKind.SIGNED -> checkSigned(account, email, raw, signers, from)
                PgpKind.INLINE -> openInline(account, email, signers, from)
            }
        }
        // Nothing found (e.g. a stray signature.asc): no badge.
        val result = if (opened.view?.isEmpty == true) Opened(opened.email, null, opened.blobs, opened.size) else opened
        if (result.view?.problem !is CryptoProblem.Locked) CryptoMemory.remember(account, result)
        return result
    }

    // --- OpenPGP -------------------------------------------------------------------------

    /** Public keys to check signatures with, and who they belong to (address, verified). */
    private class Signers(val all: List<Triple<PublicKey, String, Boolean>>) {
        val keys get() = all.map { it.first }

        fun view(check: SigCheck, from: String): CryptoSignature {
            val (state, fp) = when (check) {
                is SigCheck.Good -> "good" to check.fingerprint
                is SigCheck.Bad -> "bad" to check.fingerprint.takeIf { it.isNotEmpty() }
                is SigCheck.UnknownKey -> "unknownKey" to check.issuer
            }
            val found = fp?.let { f ->
                all.filter { it.first.hasFingerprint(f) }
                    .maxWithOrNull(compareBy({ it.third }, { it.second == from }, { it.first.fingerprint == f }))
            }
            val matches = found != null && (found.second == from || from in found.first.info().emails)
            return CryptoSignature(
                state = state,
                fingerprint = found?.first?.fingerprint ?: fp,
                signer = found?.second,
                verified = found?.third == true && state == "good",
                matchesSender = matches,
            )
        }

        companion object {
            suspend fun load(): Signers {
                val out = mutableListOf<Triple<PublicKey, String, Boolean>>()
                for (k in CryptoStore.keys()) k.public()?.let { out += Triple(it, k.email, k.verified) }
                for (k in CryptoStore.allOwnKeys()) k.public()?.let { out += Triple(it, k.email, true) }
                return Signers(out)
            }
        }
    }

    /**
     * Store the key from an Autocrypt header (unverified), unless the sender failed its
     * checks (likely forged) or it's our own address.
     */
    private suspend fun autocryptSeen(account: String, email: FullEmail) {
        val header = email.autocrypt ?: return
        val fromAddr = email.from.firstOrNull()?.email ?: return
        if (senderCheck(email.authResults, fromAddr)?.verdict == SenderVerdict.FAILED) return
        val from = fromAddr.lowercase()
        if (!CryptoMemory.autocryptSeen.add("$from\n$header")) return
        val ac = withContext(Dispatchers.Default) { Autocrypt.parse(header) } ?: return
        if (ac.addr != from) return
        val mine = app.db.mail().identities(account).any {
            runCatching { dev.tern.core.jmap.TernJson.decodeFromString<dev.tern.core.model.Identity>(it.data).email.equals(from, true) }.getOrDefault(false)
        } ||
            CryptoStore.ownKeys(account).any { it.email == from }
        if (mine) return
        val offered = CryptoStore.offerKey(from, ac.key.fingerprint, ac.key.toBytes(), "autocrypt", false)
        if (offered != KeyOffer.UNCHANGED) CryptoMemory.forgetOpened()
    }

    private fun notPgpParts(e: FullEmail): FullEmail = e.copy(attachments = e.attachments.filterNot {
        it.mimeType == "application/pgp-encrypted" || it.mimeType == "application/pgp-signature" ||
            (it.mimeType == "application/octet-stream" && it.name == "encrypted.asc")
    })

    /** The secret keys that may open a message, with passphrases; or the problem. */
    private suspend fun keysFor(account: String, message: ByteArray): Result<List<Pair<SecretKey, String?>>> {
        val recipients = Pgp.recipients(message)
        val anonymous = recipients.isEmpty() || recipients.any { r -> r.all { it == '0' } }
        val usable = mutableListOf<Pair<SecretKey, String?>>()
        var locked: CryptoProblem? = null
        for (row in CryptoStore.ownKeys(account)) {
            val key = CryptoStore.secretKey(account, row.fingerprint) ?: continue
            if (!anonymous && !Pgp.isRecipient(key, recipients)) continue
            if (key.isProtected) {
                val p = CryptoMemory.passphrase(row.fingerprint)
                if (p != null) usable += key to p
                else if (locked == null) locked = CryptoProblem.Locked(row.fingerprint, key.info().userIds.firstOrNull() ?: row.email)
            } else usable += key to null
        }
        if (usable.isEmpty()) return Result.failure(ProblemException(locked ?: CryptoProblem.NoKey))
        return Result.success(usable)
    }

    private class ProblemException(val problem: CryptoProblem) : Exception()

    /** Build the email to render from decrypted (or signed) content. */
    internal fun fromContent(email: FullEmail, content: Content, blobs: MutableMap<String, Pair<String, ByteArray>>): FullEmail {
        val body = content.body.map { p ->
            when (p) {
                is Piece.Html -> BodyPart.Html(p.html)
                is Piece.Text -> BodyPart.Text(p.text)
                is Piece.Image -> BodyPart.Image(pseudoId(email.id, p.index), content.parts[p.index].mimeType, content.parts[p.index].data.size.toLong())
            }
        }
        val attachments = mutableListOf<Attachment>()
        content.parts.forEachIndexed { i, p ->
            if (p.mimeType == "application/pgp-signature" || SmimeMime.kind(p.mimeType, null, p.name) == SmimeMime.Kind.SIGNATURE) return@forEachIndexed
            val id = pseudoId(email.id, i)
            blobs[id] = p.mimeType to p.data
            attachments += Attachment(id, p.name, p.mimeType, p.data.size.toLong(), p.cid, if (p.cid != null) "inline" else "attachment")
        }
        // Neither the outer message's blob nor its receipt data fits the inner content.
        return email.copy(
            body = body,
            attachments = attachments,
            subject = content.subject ?: email.subject,
            blobId = null,
            autocrypt = null,
            receiptTo = emptyList(),
            truncated = false,
        )
    }

    private fun undecrypted(email: FullEmail, view: CryptoView) = Opened(notPgpParts(email), view)

    private suspend fun decrypt(data: ByteArray, keys: List<Pair<SecretKey, String?>>, signers: Signers): Result<Decrypted> =
        withContext(Dispatchers.Default) { runCatching { Pgp.decrypt(data, keys, signers.keys) } }

    private fun problemOf(e: Throwable): CryptoProblem = when (e) {
        is ProblemException -> e.problem
        is PgpException.NoKey -> CryptoProblem.NoKey
        else -> CryptoProblem.Failed(e.message ?: "decrypting failed")
    }

    private suspend fun openEncrypted(account: String, email: FullEmail, raw: ByteArray?, signers: Signers, from: String): Opened {
        // The whole message (to recognise Stalwart's encryption at rest), else the part.
        var atRest = false
        var payload: ByteArray? = null
        rawOf(account, email, raw)?.let { r ->
            val top = Entity.parse(r)
            atRest = String(top.body, 0, minOf(top.body.size, 400), Charsets.UTF_8).contains("Automatically encrypted by Stalwart")
            payload = Mime.encryptedPayload(top)
        }
        if (payload == null) email.attachments.firstOrNull { it.mimeType == "application/octet-stream" }?.let { payload = partOf(account, it) }
        val data0 = payload ?: return undecrypted(email, CryptoView(encrypted = true, problem = CryptoProblem.Failed("the encrypted part isn't available offline")))
        var view = CryptoView(encrypted = true, atRest = atRest)
        var data: ByteArray = data0
        // Up to two layers: encryption at rest around a message that was already encrypted.
        repeat(2) {
            val keys = keysFor(account, data).getOrElse { return undecrypted(email, view.copy(problem = problemOf(it))) }
            val d = decrypt(data, keys, signers).getOrElse { return undecrypted(email, view.copy(problem = problemOf(it))) }
            d.signature?.let { view = view.copy(signature = signers.view(it, from)) }
            val content = Mime.readContent(d.data)
            val inner = content.nestedEncrypted
            if (content.body.isEmpty() && inner != null) {
                data = inner
                return@repeat
            }
            if (view.signature == null) content.signed?.let { (signed, sig) ->
                view = view.copy(signature = signers.view(Pgp.verifyDetached(sig, signed, signers.keys), from))
            }
            val blobs = mutableMapOf<String, Pair<String, ByteArray>>()
            val e = fromContent(email, content, blobs)
            return Opened(e, view.copy(decrypted = true), blobs, blobs.values.sumOf { it.second.size.toLong() } + d.data.size)
        }
        return undecrypted(email, view.copy(problem = CryptoProblem.Failed("too many layers of encryption")))
    }

    private suspend fun checkSigned(account: String, email: FullEmail, raw: ByteArray?, signers: Signers, from: String): Opened {
        val r = rawOf(account, email, raw)
            ?: return Opened(email, CryptoView(problem = CryptoProblem.Failed("the signature can't be checked offline")))
        // A signature.asc that isn't a PGP/MIME signature: leave the message as it is.
        val (signed, sig) = Mime.signedParts(Entity.parse(r)) ?: return Opened(email, CryptoView())
        val check = withContext(Dispatchers.Default) { Pgp.verifyDetached(sig, signed, signers.keys) }
        return Opened(notPgpParts(email), CryptoView(signature = signers.view(check, from)))
    }

    private fun block(text: String, begin: String, end: String): IntRange? {
        val s = text.indexOf(begin).takeIf { it >= 0 } ?: return null
        val e = text.indexOf(end, s).takeIf { it >= 0 } ?: return null
        return s until e + end.length
    }

    private suspend fun openInline(account: String, email: FullEmail, signers: Signers, from: String): Opened {
        var view = CryptoView()
        var size = 0L
        val body = email.body.map { part ->
            if (part !is BodyPart.Text) return@map part
            var text = part.text
            val enc = block(text, "-----BEGIN PGP MESSAGE-----", "-----END PGP MESSAGE-----")
            if (enc != null) {
                view = view.copy(encrypted = true)
                val armored = text.substring(enc).toByteArray()
                val keys = keysFor(account, armored)
                if (keys.isFailure) view = view.copy(problem = problemOf(keys.exceptionOrNull()!!))
                else decrypt(armored, keys.getOrThrow(), signers).fold({ d ->
                    d.signature?.let { view = view.copy(signature = signers.view(it, from)) }
                    size += d.data.size
                    text = text.substring(0, enc.first) + String(d.data, Charsets.UTF_8).replace("\r\n", "\n") + text.substring(enc.last + 1)
                    view = view.copy(decrypted = true)
                }, { view = view.copy(problem = problemOf(it)) })
            } else {
                block(text, "-----BEGIN PGP SIGNED MESSAGE-----", "-----END PGP SIGNATURE-----")?.let { r ->
                    val checked = withContext(Dispatchers.Default) { Pgp.verifyCleartext(text.substring(r), signers.keys) }
                    if (checked != null) {
                        view = view.copy(signature = signers.view(checked.second, from))
                        text = text.substring(0, r.first) + checked.first.replace("\r\n", "\n") + text.substring(r.last + 1)
                    }
                }
            }
            BodyPart.Text(text)
        }
        return Opened(email.copy(body = body), view, emptyMap(), size)
    }

    // --- S/MIME ----------------------------------------------------------------------------

    private fun withoutSmimeParts(e: FullEmail) = e.copy(attachments = e.attachments.filter { SmimeMime.kind(it.mimeType, null, it.name) == null })

    private fun shown(email: FullEmail, view: CryptoView, data: ByteArray?): Opened {
        if (data == null) return Opened(withoutSmimeParts(email), view)
        val blobs = mutableMapOf<String, Pair<String, ByteArray>>()
        val e = fromContent(email, Mime.readContent(data), blobs)
        return Opened(e, view, blobs, blobs.values.sumOf { it.second.size.toLong() } + data.size)
    }

    /**
     * The signer as the reader shows it; also keeps the sender's certificate (good signature,
     * their address, sender check not failed, meant for email encryption).
     */
    private suspend fun smimeSignature(email: FullEmail, v: Verified, from: String): CryptoSignature {
        val signer = v.signer ?: return CryptoSignature(state = "unknownKey")
        val emails = signer.emails()
        val matches = from in emails
        val trust = SmimeTrust.of(signer, v.certificates)
        val forged = senderCheck(email.authResults, email.from.firstOrNull()?.email)?.verdict == SenderVerdict.FAILED
        if (v.good && matches && !forged && signer.forEmail() && signer.usage().second) {
            runCatching { CryptoStore.offerCert(from, signer, "mail") }
        }
        return CryptoSignature(
            state = if (v.good) "good" else "bad",
            fingerprint = signer.fingerprint,
            signer = emails.firstOrNull() ?: signer.subjectName(),
            verified = v.good && matches && trust == Trust.Trusted,
            matchesSender = matches,
            issuer = signer.issuerName().takeIf { it.isNotEmpty() },
            trust = trust.word,
        )
    }

    /** Unwrap what a decrypted (or opaque signed) entity holds, checking signatures inside. */
    private suspend fun unwrapSigned(email: FullEmail, input: ByteArray, from: String, setSig: (CryptoSignature) -> Unit): ByteArray {
        var data = input
        repeat(3) {
            val top = Entity.parse(data)
            val ct = top.contentType()
            if (ct.value == "multipart/signed") {
                val children = top.children()
                if (children.size >= 2 && SmimeMime.kind(children[1].contentType().value, null, children[1].fileName()) == SmimeMime.Kind.SIGNATURE) {
                    val content = Mime.crlf(children[0].raw)
                    val sig = children[1].decoded()
                    withContext(Dispatchers.Default) { runCatching { Smime.verify(sig, content) }.getOrNull() }
                        ?.let { setSig(smimeSignature(email, it, from)) }
                    return children[0].raw
                }
                return data
            }
            if (SmimeMime.kind(ct.value, ct.param("smime-type"), ct.param("name")) == SmimeMime.Kind.OPAQUE_SIGNED) {
                val v = withContext(Dispatchers.Default) { runCatching { Smime.verify(top.decoded(), null) }.getOrNull() } ?: return data
                setSig(smimeSignature(email, v, from))
                data = v.content ?: return data
                return@repeat
            }
            return data
        }
        return data
    }

    private suspend fun openSmime(account: String, email: FullEmail, raw: ByteArray?, kind: SmimeKind, from: String): Opened {
        var view = CryptoView(smime = true, encrypted = kind == SmimeKind.ENVELOPED)
        val r = rawOf(account, email, raw)
            ?: return shown(email, view.copy(problem = CryptoProblem.Failed("the message can't be checked offline")), null)
        if (kind == SmimeKind.SIGNED) {
            // The server's parts already show the message (only the signature part is left out).
            unwrapSigned(email, r, from) { view = view.copy(signature = it) }
            return shown(email, view, null)
        }
        // The enveloped data: the whole message's body, else its .p7m part.
        val top = Entity.parse(r)
        val ct = top.contentType()
        val topKind = SmimeMime.kind(ct.value, ct.param("smime-type"), ct.param("name"))
        if (topKind == SmimeMime.Kind.OPAQUE_SIGNED) {
            // Opaque signed (not encrypted) messages come here too.
            view = view.copy(encrypted = false)
            val data = unwrapSigned(email, r, from) { view = view.copy(signature = it) }
            return shown(email, view, data)
        }
        val payload = if (topKind != null) top.decoded() else top.children().firstOrNull {
            val c = it.contentType()
            SmimeMime.kind(c.value, c.param("smime-type"), it.fileName()) == SmimeMime.Kind.ENVELOPED
        }?.decoded()
        payload ?: return shown(email, view.copy(problem = CryptoProblem.Failed("the encrypted part is missing")), null)
        val ids = CryptoStore.smimeOwn(account).mapNotNull { CryptoStore.identity(account, it) }
        val decrypted = withContext(Dispatchers.Default) {
            var last: Exception = SmimeException.NoKey()
            for (id in ids) {
                try { return@withContext Result.success(Smime.decrypt(payload, id)) } catch (e: SmimeException.NoKey) {} catch (e: Exception) { last = e }
            }
            Result.failure<ByteArray>(last)
        }
        val plain = decrypted.getOrElse { e ->
            val problem = if (e is SmimeException.NoKey) CryptoProblem.NoKey else CryptoProblem.Failed(e.message ?: "decrypting failed")
            return shown(email, view.copy(problem = problem), null)
        }
        view = view.copy(decrypted = true)
        val inner = unwrapSigned(email, plain, from) { view = view.copy(signature = it) }
        return shown(email, view, inner)
    }
}

/** S/MIME trust: the signer's chain against Android's (or the JVM's) root certificates. */
object SmimeTrust {
    private val roots: List<java.security.cert.X509Certificate> by lazy {
        runCatching {
            val ks = java.security.KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            ks.aliases().toList().mapNotNull { ks.getCertificate(it) as? java.security.cert.X509Certificate }
        }.getOrElse {
            runCatching {
                val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
                tmf.init(null as java.security.KeyStore?)
                tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().flatMap { it.acceptedIssuers.toList() }
            }.getOrDefault(emptyList())
        }
    }

    fun of(signer: Certificate, others: List<Certificate>): Trust = Smime.checkChain(signer, others, roots, nowSecs())
}
