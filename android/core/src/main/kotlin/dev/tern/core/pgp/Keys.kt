package dev.tern.core.pgp

import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.CompressionAlgorithmTags
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.bcpg.SecretKeyPacket
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.Features
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.openpgp.*
import org.bouncycastle.openpgp.operator.PBESecretKeyDecryptor
import org.bouncycastle.openpgp.operator.bc.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.Base64
import java.util.Date

/*
 * Port of tern_pgp `keys.rs` on BouncyCastle (lightweight `Bc*` operators only, no JCA
 * provider): generating, importing, exporting and describing keys, and picking the
 * component key for a job (signing, encrypting) by its key flags.
 */

/** Errors of the OpenPGP layer (messages in the desktop's wording, translated in the UI). */
sealed class PgpException(message: String) : Exception(message) {
    class Invalid(message: String) : PgpException(message)
    class BadPassphrase : PgpException("wrong passphrase")
    class NoKey : PgpException("none of your keys can open this message")
    class Failed(message: String) : PgpException(message)
    class Internal(message: String) : PgpException("internal error: $message")
}

/** Upper bound for anything parsed as a key. */
const val MAX_KEY_BYTES = 1024 * 1024

/** The kind of key pair to generate. */
enum class KeyKind {
    /** Ed25519 (signing, certifying) + Cv25519 (encryption): small, read by GnuPG 2.1+, Thunderbird, Proton… */
    CURVE25519,
    /** RSA 4096 primary (sign, certify) + RSA 4096 encryption subkey, for very old software. */
    RSA4096,
}

/** What the UI shows about a key. */
data class KeyInfo(
    /** Upper-case hex. */
    val fingerprint: String,
    val userIds: List<String>,
    /** Lower-cased addresses from the user ids. */
    val emails: List<String>,
    /** e.g. "Ed25519", "RSA 4096". */
    val algorithm: String,
    /** Unix seconds. */
    val created: Long,
    /** Unix seconds; null: never. */
    val expires: Long?,
    val revoked: Boolean,
    val canEncrypt: Boolean,
    val canSign: Boolean,
)

internal val random = SecureRandom()
internal val fpCalc = BcKeyFingerprintCalculator()
internal val digests = BcPGPDigestCalculatorProvider()

internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02X".format(it.toInt() and 0xff) }
internal fun keyIdHex(id: Long) = "%016X".format(id)
private fun nowSecs() = System.currentTimeMillis() / 1000

/** Strict UTF-8 (like Rust's `str::from_utf8`), or null. */
internal fun utf8(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
}.getOrNull()

internal fun decryptor(pass: String?): PBESecretKeyDecryptor =
    BcPBESecretKeyDecryptorBuilder(digests).build((pass ?: "").toCharArray())

internal fun armor(encoded: ByteArray): String {
    val out = ByteArrayOutputStream()
    val a = ArmoredOutputStream(out)
    a.clearHeaders()
    a.write(encoded)
    a.close()
    return out.toString(Charsets.US_ASCII.name())
}

/** `Name <addr>` → `addr` (lower case); a bare address is taken as is. */
fun emailOfUserId(uid: String): String? {
    val a = uid.lastIndexOf('<'); val b = uid.lastIndexOf('>')
    val addr = (if (a >= 0 && b >= 0 && a < b) uid.substring(a + 1, b) else uid).trim()
    return if (addr.contains('@') && addr.none { it.isWhitespace() }) addr.lowercase() else null
}

private fun algorithmName(k: PGPPublicKey): String = when (k.algorithm) {
    PublicKeyAlgorithmTags.RSA_GENERAL, PublicKeyAlgorithmTags.RSA_ENCRYPT, PublicKeyAlgorithmTags.RSA_SIGN -> "RSA ${k.bitStrength}"
    PublicKeyAlgorithmTags.EDDSA_LEGACY, PublicKeyAlgorithmTags.Ed25519 -> "Ed25519"
    PublicKeyAlgorithmTags.ECDH, PublicKeyAlgorithmTags.X25519 -> "Cv25519"
    PublicKeyAlgorithmTags.Ed448 -> "Ed448"
    PublicKeyAlgorithmTags.X448 -> "X448"
    PublicKeyAlgorithmTags.ECDSA -> "ECDSA"
    PublicKeyAlgorithmTags.DSA -> "DSA"
    PublicKeyAlgorithmTags.ELGAMAL_ENCRYPT, PublicKeyAlgorithmTags.ELGAMAL_GENERAL -> "ElGamal"
    else -> "algorithm ${k.algorithm}"
}

private fun algorithmCanEncrypt(alg: Int) = alg in setOf(
    PublicKeyAlgorithmTags.RSA_GENERAL, PublicKeyAlgorithmTags.RSA_ENCRYPT, PublicKeyAlgorithmTags.ECDH,
    PublicKeyAlgorithmTags.ELGAMAL_ENCRYPT, PublicKeyAlgorithmTags.ELGAMAL_GENERAL,
    PublicKeyAlgorithmTags.X25519, PublicKeyAlgorithmTags.X448,
)

private fun flagsOf(sig: PGPSignature?): Int = sig?.hashedSubPackets?.keyFlags ?: 0

/** The newest binding signature of a subkey. */
internal fun bindingSig(sub: PGPPublicKey): PGPSignature? =
    sub.getSignaturesOfType(PGPSignature.SUBKEY_BINDING).asSequence().maxByOrNull { it.creationTime }

/** Key flags and expiry of the primary key: its newest (primary) user id self-signature or direct signature. */
internal fun primarySig(primary: PGPPublicKey): PGPSignature? {
    val sigs = mutableListOf<PGPSignature>()
    for (uid in primary.rawUserIDs.asSequence()) {
        sigs += primary.getSignaturesForID(uid).asSequence().filter { it.keyID == primary.keyID && it.isCertification }
    }
    sigs += primary.getSignaturesOfType(PGPSignature.DIRECT_KEY).asSequence().filter { it.keyID == primary.keyID }
    return sigs.maxWithOrNull(compareBy<PGPSignature>({ it.hashedSubPackets?.isPrimaryUserID == true }, { it.creationTime }))
}

private fun subkeys(ring: PGPPublicKeyRing): List<PGPPublicKey> = ring.publicKeys.asSequence().drop(1).toList()

internal fun encryptionSubkeys(ring: PGPPublicKeyRing): List<PGPPublicKey> {
    val t = nowSecs()
    return subkeys(ring).filter { s ->
        val sig = bindingSig(s) ?: return@filter false
        val flags = flagsOf(sig)
        val created = s.creationTime.time / 1000
        val exp = sig.hashedSubPackets?.keyExpirationTime ?: 0
        val alive = exp <= 0 || created + exp > t
        (flags and (KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE)) != 0 && alive && algorithmCanEncrypt(s.algorithm)
    }
}

internal fun signingSubkeyIds(ring: PGPPublicKeyRing): Set<Long> =
    subkeys(ring).filter { (flagsOf(bindingSig(it)) and KeyFlags.SIGN_DATA) != 0 }.map { it.keyID }.toSet()

private fun userIds(primary: PGPPublicKey): List<String> =
    primary.rawUserIDs.asSequence().map { String(it, Charsets.UTF_8) }.toList()

private fun describe(ring: PGPPublicKeyRing): KeyInfo {
    val primary = ring.publicKey
    val uids = userIds(primary)
    val emails = uids.mapNotNull(::emailOfUserId).distinct()
    val created = primary.creationTime.time / 1000
    val sig = primarySig(primary)
    val exp = sig?.hashedSubPackets?.keyExpirationTime ?: 0
    val flags = flagsOf(sig)
    val primaryCanEncrypt = (flags and KeyFlags.ENCRYPT_COMMS) != 0 && algorithmCanEncrypt(primary.algorithm)
    return KeyInfo(
        fingerprint = hex(primary.fingerprint),
        userIds = uids,
        emails = emails,
        algorithm = algorithmName(primary),
        created = created,
        expires = if (exp > 0) created + exp else null,
        revoked = primary.hasRevocation(),
        canEncrypt = primaryCanEncrypt || encryptionSubkeys(ring).isNotEmpty(),
        canSign = (flags and KeyFlags.SIGN_DATA) != 0 || signingSubkeyIds(ring).isNotEmpty(),
    )
}

private fun invalid(e: Throwable) = PgpException.Invalid("not a usable OpenPGP key: ${e.message ?: e.javaClass.simpleName}")

/** Self-signatures (user ids, subkey bindings) must verify, as rPGP's `verify_bindings`. */
internal fun verifyBindings(ring: PGPPublicKeyRing) {
    val primary = ring.publicKey
    val verifier = BcPGPContentVerifierBuilderProvider()
    for (uid in primary.rawUserIDs.asSequence().toList()) {
        for (sig in primary.getSignaturesForID(uid).asSequence().filter { it.keyID == primary.keyID && it.isCertification }) {
            sig.init(verifier, primary)
            if (!sig.verifyCertification(uid, primary)) throw PgpException.Invalid("not a usable OpenPGP key: bad user id signature")
        }
    }
    for (sub in subkeys(ring)) {
        for (sig in sub.getSignaturesOfType(PGPSignature.SUBKEY_BINDING).asSequence().filter { it.keyID == primary.keyID }) {
            sig.init(verifier, primary)
            if (!sig.verifyCertification(primary, sub)) throw PgpException.Invalid("not a usable OpenPGP key: bad subkey binding")
        }
    }
}

/** Armored blocks of [text] that start with `-----BEGIN PGP` (several keys can follow each other). */
private fun armoredBlocks(text: String): List<ByteArray> {
    val out = mutableListOf<ByteArray>()
    var at = text.indexOf("-----BEGIN PGP")
    while (at >= 0) {
        val next = text.indexOf("-----BEGIN PGP", at + 1)
        out += text.substring(at, if (next < 0) text.length else next).toByteArray()
        at = next
    }
    return out
}

/** Parse every public key in [input] (armored, or binary). Secret key blocks are refused here. */
fun parsePublicKeys(input: ByteArray): List<PublicKey> {
    if (input.size > MAX_KEY_BYTES) throw PgpException.Invalid("that key is too large")
    val text = utf8(input)
    if (text != null && text.contains("PRIVATE KEY BLOCK")) throw PgpException.Invalid("this is a private key: import it as your own key")
    val blocks = if (text != null && text.contains("-----BEGIN PGP")) armoredBlocks(text) else listOf(input)
    val out = mutableListOf<PublicKey>()
    try {
        for (b in blocks) {
            val coll = PGPPublicKeyRingCollection(PGPUtil.getDecoderStream(ByteArrayInputStream(b)), fpCalc)
            for (ring in coll.keyRings.asSequence()) {
                verifyBindings(ring)
                out += PublicKey(ring)
            }
        }
    } catch (e: PgpException) {
        throw e
    } catch (e: Exception) {
        throw invalid(e)
    }
    if (out.isEmpty()) throw PgpException.Invalid("no public key found")
    return out
}

/** A correspondent's (or our own) public key. */
class PublicKey(val ring: PGPPublicKeyRing) {
    val fingerprint: String get() = hex(ring.publicKey.fingerprint)
    fun info(): KeyInfo = describe(ring)

    /** ASCII-armored, for export. */
    fun armored(): String = armor(ring.encoded)

    /** The binary key (Autocrypt `keydata`, the store). */
    fun toBytes(): ByteArray = ring.encoded

    /** Does this key (primary or a subkey) have this fingerprint? */
    fun hasFingerprint(fp: String): Boolean = ring.publicKeys.asSequence().any { hex(it.fingerprint).equals(fp, ignoreCase = true) }

    internal fun hasKeyId(id: Long): Boolean = ring.publicKeys.asSequence().any { it.keyID == id }

    /** Can mail be encrypted to it (valid, not revoked, an encryption key)? */
    fun usableForEncryption(): Boolean {
        val i = info()
        return !i.revoked && (i.expires == null || i.expires > nowSecs()) && i.canEncrypt
    }

    override fun equals(other: Any?) = other is PublicKey && other.fingerprint == fingerprint
    override fun hashCode() = fingerprint.hashCode()

    companion object {
        fun fromBytes(data: ByteArray): PublicKey = parsePublicKeys(data).first()
    }
}

/** One of our own key pairs. The secret parts may be passphrase-protected. */
class SecretKey(val ring: PGPSecretKeyRing) {
    val fingerprint: String get() = hex(ring.publicKey.fingerprint)
    fun public(): PublicKey = PublicKey(ring.toCertificate())
    fun info(): KeyInfo = describe(ring.toCertificate())

    /** Does any secret part need a passphrase? */
    val isProtected: Boolean get() = ring.secretKeys.asSequence().any { it.s2KUsage != SecretKeyPacket.USAGE_NONE }

    /** Throws [PgpException.BadPassphrase] unless [pass] unlocks the key. */
    fun checkPassphrase(pass: String) {
        val ok = runCatching { ring.secretKey.extractPrivateKey(decryptor(pass)) != null }.getOrDefault(false)
        if (!ok) throw PgpException.BadPassphrase()
    }

    /** The binary transferable secret key (what goes into the secret store). */
    fun toBytes(): ByteArray = ring.encoded

    /** The key as stored: base64 of the binary key (still passphrase-protected if it is). */
    fun toStorage(): String = Base64.getEncoder().encodeToString(toBytes())

    /** ASCII-armored private key (for a backup the user asked for). */
    fun armored(): String = armor(ring.encoded)

    /** Does the primary key carry the sign flag (else a signing subkey signs)? */
    internal fun primarySigns(): Boolean = (flagsOf(primarySig(ring.publicKey)) and KeyFlags.SIGN_DATA) != 0

    /** The secret key that signs: the primary, else the newest signing subkey. */
    internal fun signingKey(): PGPSecretKey {
        if (primarySigns()) return ring.secretKey
        val ids = signingSubkeyIds(ring.toCertificate())
        return ring.secretKeys.asSequence().filter { it.keyID in ids }.maxByOrNull { it.publicKey.creationTime }
            ?: throw PgpException.Invalid("this key can't sign")
    }

    internal fun keyIds(): List<Long> = ring.secretKeys.asSequence().map { it.keyID }.toList()

    companion object {
        /** Generate a key pair for `name <email>`, protected by [passphrase] if given. */
        fun generate(name: String, email: String, kind: KeyKind, passphrase: String? = null): SecretKey {
            val uid = if (name.isBlank()) "<${email.trim()}>" else "${name.trim().replace("<", "").replace(">", "")} <${email.trim()}>"
            val pass = passphrase?.takeIf { it.isNotEmpty() }
            val now = Date(nowSecs() * 1000)
            try {
                val (primary, encryption) = when (kind) {
                    KeyKind.CURVE25519 -> {
                        val ed = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(random)) }
                        val x = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(random)) }
                        BcPGPKeyPair(PublicKeyAlgorithmTags.EDDSA_LEGACY, ed.generateKeyPair(), now) to
                            BcPGPKeyPair(PublicKeyAlgorithmTags.ECDH, x.generateKeyPair(), now)
                    }
                    KeyKind.RSA4096 -> {
                        fun rsa() = RSAKeyPairGenerator().apply {
                            init(RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), random, 4096, 80))
                        }.generateKeyPair()
                        BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, rsa(), now) to BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, rsa(), now)
                    }
                }
                val hashed = PGPSignatureSubpacketGenerator().apply {
                    setKeyFlags(false, KeyFlags.CERTIFY_OTHER or KeyFlags.SIGN_DATA)
                    setPreferredSymmetricAlgorithms(false, intArrayOf(SymmetricKeyAlgorithmTags.AES_256, SymmetricKeyAlgorithmTags.AES_128))
                    setPreferredHashAlgorithms(false, intArrayOf(HashAlgorithmTags.SHA256, HashAlgorithmTags.SHA512))
                    setPreferredCompressionAlgorithms(false, intArrayOf(CompressionAlgorithmTags.ZLIB, CompressionAlgorithmTags.ZIP))
                    setFeature(false, Features.FEATURE_MODIFICATION_DETECTION)
                    setPrimaryUserID(false, true)
                    setIssuerFingerprint(false, primary.publicKey)
                }.generate()
                val subHashed = PGPSignatureSubpacketGenerator().apply {
                    setKeyFlags(false, KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE)
                    setIssuerFingerprint(false, primary.publicKey)
                }.generate()
                val encryptor = pass?.let {
                    BcPBESecretKeyEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256, digests.get(HashAlgorithmTags.SHA256), 0x60)
                        .setSecureRandom(random).build(it.toCharArray())
                }
                val gen = PGPKeyRingGenerator(
                    PGPSignature.POSITIVE_CERTIFICATION, primary, uid, digests.get(HashAlgorithmTags.SHA1), hashed, null,
                    BcPGPContentSignerBuilder(primary.publicKey.algorithm, HashAlgorithmTags.SHA256), encryptor,
                )
                gen.addSubKey(encryption, subHashed, null)
                return SecretKey(gen.generateSecretKeyRing())
            } catch (e: Exception) {
                throw PgpException.Internal("generating the key failed: ${e.message}")
            }
        }

        /**
         * Parse an armored (or binary) private key. With [passphrase], check that it unlocks
         * the key (wrong passphrase → [PgpException.BadPassphrase]).
         */
        fun parse(input: ByteArray, passphrase: String? = null): SecretKey {
            if (input.size > MAX_KEY_BYTES) throw PgpException.Invalid("that key is too large")
            val ring = try {
                val text = utf8(input)
                val bytes = if (text != null && text.contains("-----BEGIN PGP")) text.substring(text.indexOf("-----BEGIN PGP")).toByteArray() else input
                PGPSecretKeyRingCollection(PGPUtil.getDecoderStream(ByteArrayInputStream(bytes)), fpCalc).keyRings.asSequence().firstOrNull()
                    ?: throw PgpException.Invalid("not a usable OpenPGP private key: no key found")
            } catch (e: PgpException) {
                throw e
            } catch (e: Exception) {
                throw PgpException.Invalid("not a usable OpenPGP private key: ${e.message ?: e.javaClass.simpleName}")
            }
            try { verifyBindings(ring.toCertificate()) } catch (e: PgpException) { throw e } catch (e: Exception) { throw invalid(e) }
            val key = SecretKey(ring)
            if (key.isProtected && passphrase != null) key.checkPassphrase(passphrase)
            return key
        }

        fun fromStorage(stored: String): SecretKey {
            val bytes = runCatching { Base64.getDecoder().decode(stored.trim()) }.getOrNull()
                ?: throw PgpException.Invalid("the stored key is damaged")
            return parse(bytes, null)
        }
    }
}
