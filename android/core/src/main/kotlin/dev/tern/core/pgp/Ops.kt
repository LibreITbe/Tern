package dev.tern.core.pgp

import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.openpgp.*
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory
import org.bouncycastle.openpgp.operator.bc.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Date

/* Port of tern_pgp `ops.rs`: signing, verifying, encrypting and decrypting OpenPGP data. */

/** Upper bound for an OpenPGP message Tern decrypts or verifies. */
const val MAX_MESSAGE_BYTES = 64 * 1024 * 1024

/** The outcome of checking one signature. */
sealed class SigCheck {
    /** Made by this key (primary fingerprint) and the content is unchanged. */
    data class Good(val fingerprint: String) : SigCheck()
    /** A key we know made it, but the content doesn't match (or the signature is broken). */
    data class Bad(val fingerprint: String) : SigCheck()
    /** Made by a key we don't have (issuer fingerprint or key id, hex). */
    data class UnknownKey(val issuer: String?) : SigCheck()

    internal val rank get() = when (this) { is Good -> 2; is Bad -> 1; is UnknownKey -> 0 }
}

/** A decrypted message. */
class Decrypted(val data: ByteArray, /** Signatures inside (sign + encrypt in one, RFC 3156 §6.2). */ val signature: SigCheck?)

object Pgp {
    private fun failed(what: String, e: Throwable) = PgpException.Failed("$what: ${e.message ?: e.javaClass.simpleName}")

    private fun signatureGenerator(key: SecretKey, pass: String?, type: Int): PGPSignatureGenerator {
        val sk = key.signingKey()
        val priv = try { sk.extractPrivateKey(decryptor(pass)) } catch (e: Exception) { throw failed("signing failed", e) }
            ?: throw PgpException.Failed("signing failed: no private key")
        val gen = PGPSignatureGenerator(BcPGPContentSignerBuilder(sk.publicKey.algorithm, HashAlgorithmTags.SHA256), sk.publicKey)
        gen.init(type, priv)
        gen.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply {
            setSignatureCreationTime(true, Date())
            setIssuerFingerprint(false, sk.publicKey)
        }.generate())
        return gen
    }

    /** A detached, armored signature over [data] (RFC 3156: the canonical, CRLF-terminated first part). */
    fun signDetached(key: SecretKey, pass: String?, data: ByteArray): String {
        val gen = signatureGenerator(key, pass, PGPSignature.BINARY_DOCUMENT)
        gen.update(data)
        return try { armor(gen.generate().encoded) } catch (e: Exception) { throw failed("signing failed", e) }
    }

    /** The issuer of a signature: fingerprint if given, else the key id (hex). */
    private fun issuerFingerprint(sig: PGPSignature): ByteArray? =
        sig.hashedSubPackets?.issuerFingerprint?.fingerprint ?: sig.unhashedSubPackets?.issuerFingerprint?.fingerprint

    private fun issuer(sig: PGPSignature): String? =
        issuerFingerprint(sig)?.let(::hex) ?: sig.keyID.takeIf { it != 0L }?.let(::keyIdHex)

    private fun issuedBy(sig: PGPSignature, key: PublicKey): Boolean {
        issuerFingerprint(sig)?.let { fp -> return key.hasFingerprint(hex(fp)) }
        return sig.keyID != 0L && key.hasKeyId(sig.keyID)
    }

    /** Check [sig] with whichever of [keys] issued it; [verify] runs one attempt with one component key. */
    private fun check(sig: PGPSignature, keys: List<PublicKey>, verify: (PGPPublicKey) -> Boolean): SigCheck {
        val key = keys.firstOrNull { issuedBy(sig, it) } ?: return SigCheck.UnknownKey(issuer(sig))
        val signing = signingSubkeyIds(key.ring)
        val candidates = listOf(key.ring.publicKey) + key.ring.publicKeys.asSequence().drop(1).filter { it.keyID in signing }
        val ok = candidates.any { k -> runCatching { verify(k) }.getOrDefault(false) }
        return if (ok) SigCheck.Good(key.fingerprint) else SigCheck.Bad(key.fingerprint)
    }

    private fun verifyWith(sig: PGPSignature, data: ByteArray): (PGPPublicKey) -> Boolean = { k ->
        sig.init(BcPGPContentVerifierBuilderProvider(), k)
        sig.update(data)
        sig.verify()
    }

    private fun decoder(bytes: ByteArray) = PGPUtil.getDecoderStream(ByteArrayInputStream(bytes))

    /** Verify a detached signature (armored or binary) over [data]. */
    fun verifyDetached(signature: ByteArray, data: ByteArray, keys: List<PublicKey>): SigCheck {
        val sig = runCatching {
            var obj = BcPGPObjectFactory(decoder(signature)).nextObject()
            if (obj is PGPCompressedData) obj = BcPGPObjectFactory(obj.dataStream).nextObject()
            (obj as? PGPSignatureList)?.firstOrNull()
        }.getOrNull() ?: return SigCheck.Bad("")
        return check(sig, keys, verifyWith(sig, data))
    }

    /**
     * Encrypt [data] to every key in [to] (each key's newest valid encryption subkey),
     * optionally signed inside (one OpenPGP message, RFC 3156 §6.2). SEIPDv1 / AES-256, as
     * the desktop does, for GnuPG compatibility. Returns the armored message.
     */
    fun encrypt(data: ByteArray, to: List<PublicKey>, signer: Pair<SecretKey, String?>? = null): String {
        if (to.isEmpty()) throw PgpException.Invalid("no recipients to encrypt to")
        val enc = PGPEncryptedDataGenerator(
            BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256).setWithIntegrityPacket(true).setSecureRandom(random),
        )
        for (key in to) {
            val sub = encryptionSubkeys(key.ring).maxByOrNull { it.creationTime }
                ?: key.ring.publicKey.takeIf { key.info().canEncrypt }
                ?: throw PgpException.Invalid("this key can't encrypt: ${key.fingerprint}")
            enc.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(sub).setSecureRandom(random))
        }
        val sigGen = signer?.let { (k, p) -> signatureGenerator(k, p, PGPSignature.BINARY_DOCUMENT) }
        try {
            val buf = ByteArrayOutputStream()
            val armored = org.bouncycastle.bcpg.ArmoredOutputStream(buf).apply { clearHeaders() }
            val encOut = enc.open(armored, ByteArray(1 shl 16))
            sigGen?.generateOnePassVersion(false)?.encode(encOut)
            val lit = PGPLiteralDataGenerator()
            val litOut = lit.open(encOut, PGPLiteralData.BINARY, "", data.size.toLong(), Date())
            litOut.write(data)
            sigGen?.update(data)
            lit.close()
            sigGen?.generate()?.encode(encOut)
            encOut.close()
            armored.close()
            return buf.toString(Charsets.US_ASCII.name())
        } catch (e: PgpException) {
            throw e
        } catch (e: Exception) {
            throw failed("encrypting failed", e)
        }
    }

    private fun encryptedList(message: ByteArray): PGPEncryptedDataList? {
        val f = BcPGPObjectFactory(decoder(message))
        while (true) {
            when (val o = f.nextObject() ?: return null) {
                is PGPEncryptedDataList -> return o
                is PGPMarker -> continue
                else -> return null
            }
        }
    }

    /** The key ids (hex) a message is encrypted to; empty if it isn't (or can't be read). */
    fun recipients(message: ByteArray): List<String> = runCatching {
        encryptedList(message)?.encryptedDataObjects?.asSequence()?.filterIsInstance<PGPPublicKeyEncryptedData>()
            ?.map { keyIdHex(it.keyID) }?.toList()
    }.getOrNull() ?: emptyList()

    /** Is [key] (one of its component keys) among [ids] (from [recipients])? */
    fun isRecipient(key: SecretKey, ids: List<String>): Boolean {
        val mine = key.keyIds().map(::keyIdHex)
        return ids.any { id -> mine.any { it.equals(id, ignoreCase = true) } }
    }

    /**
     * Decrypt an OpenPGP message (armored or binary) with any of [keys] (passphrases already
     * checked), verifying signatures inside against [verify].
     */
    fun decrypt(message: ByteArray, keys: List<Pair<SecretKey, String?>>, verify: List<PublicKey>): Decrypted {
        if (message.size > MAX_MESSAGE_BYTES) throw PgpException.Invalid("the message is too large")
        val list = try {
            encryptedList(message)
        } catch (e: Exception) {
            throw PgpException.Invalid("not an OpenPGP message: ${e.message ?: e.javaClass.simpleName}")
        } ?: throw PgpException.Invalid("the message isn't encrypted")
        var matched = false
        var lastError: Throwable? = null
        for (pked in list.encryptedDataObjects.asSequence().filterIsInstance<PGPPublicKeyEncryptedData>()) {
            for ((key, pass) in keys) {
                val candidates = key.ring.secretKeys.asSequence().filter { pked.keyID == 0L || it.keyID == pked.keyID }
                for (sk in candidates) {
                    matched = true
                    val stream = try {
                        val priv = sk.extractPrivateKey(decryptor(pass)) ?: continue
                        pked.getDataStream(BcPublicKeyDataDecryptorFactory(priv))
                    } catch (e: Exception) {
                        lastError = e
                        continue
                    }
                    return readLiteral(stream, pked, verify)
                }
            }
        }
        if (!matched) throw PgpException.NoKey()
        throw failed("decrypting failed", lastError ?: Exception("no key could open it"))
    }

    /** Read a decrypted message to the end; check its signatures if signed. */
    private fun readLiteral(stream: java.io.InputStream, pked: PGPPublicKeyEncryptedData, verify: List<PublicKey>): Decrypted {
        var data: ByteArray? = null
        val sigs = mutableListOf<PGPSignature>()
        try {
            var f = BcPGPObjectFactory(stream)
            while (true) {
                when (val o = f.nextObject() ?: break) {
                    is PGPCompressedData -> f = BcPGPObjectFactory(o.dataStream)
                    is PGPLiteralData -> {
                        val out = ByteArrayOutputStream()
                        val input = o.inputStream
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > MAX_MESSAGE_BYTES) throw PgpException.Invalid("the message is too large")
                        }
                        data = out.toByteArray()
                    }
                    is PGPSignatureList -> sigs += o.toList()
                    else -> {}
                }
            }
            if (pked.isIntegrityProtected) {
                if (!pked.verify()) throw PgpException.Failed("decrypting failed: the message was changed")
            } else {
                throw PgpException.Failed("decrypting failed: the message isn't integrity protected")
            }
        } catch (e: PgpException) {
            throw e
        } catch (e: Exception) {
            throw failed("reading the message failed", e)
        }
        val plain = data ?: throw PgpException.Failed("reading the message failed: no content")
        var best: SigCheck? = null
        for (sig in sigs) {
            val result = check(sig, verify, verifyWith(sig, plain))
            if (best == null || result.rank > best.rank) best = result
        }
        return Decrypted(plain, best)
    }

    /**
     * A cleartext-signed text (`-----BEGIN PGP SIGNED MESSAGE-----`): the text and its
     * signature check. Null if it isn't one.
     */
    fun verifyCleartext(armored: String, keys: List<PublicKey>): Pair<String, SigCheck>? {
        val lines = armored.replace("\r\n", "\n").split('\n')
        var i = lines.indexOfFirst { it.trimEnd() == "-----BEGIN PGP SIGNED MESSAGE-----" }
        if (i < 0) return null
        i++
        while (i < lines.size && lines[i].isNotBlank()) i++ // Hash: headers
        i++
        val text = mutableListOf<String>()
        while (i < lines.size && !lines[i].startsWith("-----BEGIN PGP SIGNATURE-----")) {
            val l = lines[i]
            text += if (l.startsWith("- ")) l.substring(2) else l
            i++
        }
        if (i >= lines.size) return null
        val end = lines.indexOfFirst { it.startsWith("-----END PGP SIGNATURE-----") }.takeIf { it >= i } ?: return null
        val sigBlock = lines.subList(i, end + 1).joinToString("\n").toByteArray()
        val signed = text.joinToString("\r\n") { it.trimEnd(' ', '\t') }.toByteArray(Charsets.UTF_8)
        val sig = runCatching { (BcPGPObjectFactory(decoder(sigBlock)).nextObject() as? PGPSignatureList)?.firstOrNull() }.getOrNull()
            ?: return null
        return text.joinToString("\n") to check(sig, keys, verifyWith(sig, signed))
    }
}
