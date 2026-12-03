package dev.tern.beta.crypto

import dev.tern.beta.TernApp
import dev.tern.beta.store.ObjectRow
import dev.tern.beta.store.SettingRow
import dev.tern.core.jmap.TernJson
import dev.tern.core.pgp.PublicKey
import dev.tern.core.pgp.SecretKey
import dev.tern.core.smime.Certificate
import dev.tern.core.smime.Identity
import dev.tern.core.smime.Smime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.Base64

/*
 * Where OpenPGP and S/MIME keys live (port of tern_store `pgp.rs` / `smime.rs` and the
 * keyring parts of src-tauri `pgp.rs` / `smime.rs`), without a Room schema change:
 *
 * - Secret halves only in [dev.tern.beta.auth.SecretStore] (Keystore AES-GCM):
 *   `pgp:<account>:<fingerprint>` (base64 of the binary key, still passphrase-protected if
 *   it is) and `smime:<account>:<fingerprint>` (base64 PKCS#8).
 * - Own public halves in the `setting` table (`pgp_own:<account>`, `smime_own:<account>`,
 *   JSON lists): like the desktop they outlive the account's removal (the secret store still
 *   has their secrets; signing in again finds them). Deleted from Settings › Encryption.
 * - Correspondents' keys / certificates in the `object` table, kinds `pgp_key` / `smime_cert`,
 *   id = address, account `*`: shared by all accounts (a person's key doesn't depend on the
 *   account writing to them).
 * - Preferences: setting `pgp` (`PgpPrefs`).
 *
 * Nothing decrypted ever comes here.
 */

internal const val SHARED = "*"
private const val KIND_KEY = "pgp_key"
private const val KIND_CERT = "smime_cert"

private fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
private fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)
internal fun nowSecs() = System.currentTimeMillis() / 1000

/** One of the account's own OpenPGP key pairs (public half; the secret is in the secret store). */
@Serializable
data class PgpOwnKey(
    val fingerprint: String,
    /** The sending address it was made or imported for (lower case). */
    val email: String,
    /** Base64 of the binary public key. */
    val publicKey: String,
    val protected: Boolean,
    val createdAt: Long,
) {
    fun public(): PublicKey? = runCatching { PublicKey.fromBytes(unb64(publicKey)) }.getOrNull()
}

/** A correspondent's key as stored (one per address). */
@Serializable
data class PgpKeyRow(
    /** Lower case. */
    val email: String,
    val fingerprint: String,
    /** Base64 of the binary key. */
    val key: String,
    /** The user compared the fingerprint with the owner's. */
    val verified: Boolean = false,
    /** "import", "autocrypt" or "wkd". */
    val source: String,
    val updatedAt: Long,
    /** The key replaced another one for this address (a warning until dismissed). */
    val previousFingerprint: String? = null,
    /** Another key was offered for this verified address (not used until accepted). */
    val pendingFingerprint: String? = null,
    val pendingKey: String? = null,
) {
    fun public(): PublicKey? = runCatching { PublicKey.fromBytes(unb64(key)) }.getOrNull()
}

/** What [CryptoStore.offerKey] did. */
enum class KeyOffer { ADDED, UNCHANGED, REPLACED, PENDING }

/** Per-device OpenPGP preferences (setting `pgp`). */
@Serializable
data class PgpPrefs(
    /** Put our key in an `Autocrypt` header on mail we send. */
    val autocrypt: Boolean = true,
    /** Sign new messages by default when the sender has a key. */
    val signByDefault: Boolean = false,
)

/** One of an account's own S/MIME certificates (the private key is in the secret store). */
@Serializable
data class SmimeOwn(
    val fingerprint: String,
    /** Lower case. */
    val emails: List<String>,
    val cert: String,
    /** Intermediate certificates (DER, base64), sent along with signatures. */
    val chain: List<String> = emptyList(),
    val notAfter: Long,
    val createdAt: Long,
) {
    fun certificate(): Certificate? = runCatching { Certificate.fromDer(unb64(cert)) }.getOrNull()
    fun chainCerts(): List<Certificate> = chain.mapNotNull { runCatching { Certificate.fromDer(unb64(it)) }.getOrNull() }
}

/** A correspondent's certificate (one per address). */
@Serializable
data class SmimeCert(
    val email: String,
    val fingerprint: String,
    val cert: String,
    val notAfter: Long,
    /** "mail" (from their signed mail) or "import". */
    val source: String,
    val updatedAt: Long,
) {
    fun certificate(): Certificate? = runCatching { Certificate.fromDer(unb64(cert)) }.getOrNull()
}

object CryptoStore {
    private val app get() = TernApp.instance
    private val settings get() = app.db.settings()
    private val objects get() = app.db.objects()
    private val secrets get() = app.accounts.secrets

    private suspend inline fun <reified T> readList(key: String): List<T> =
        settings.get(key)?.let { runCatching { TernJson.decodeFromString<List<T>>(it) }.getOrNull() } ?: emptyList()

    // --- OpenPGP: own keys ---------------------------------------------------------------

    suspend fun ownKeys(account: String): List<PgpOwnKey> = readList("pgp_own:$account")

    /** Own keys of every account (signature checks: our own signatures count as verified). */
    suspend fun allOwnKeys(): List<PgpOwnKey> =
        app.db.accounts().list().flatMap { ownKeys(it.key) }

    suspend fun putOwnKey(account: String, key: SecretKey, email: String): PgpOwnKey {
        withContext(Dispatchers.IO) { secrets.put("pgp:$account:${key.fingerprint}", key.toStorage()) }
        val row = PgpOwnKey(key.fingerprint, email.trim().lowercase(), b64(key.public().toBytes()), key.isProtected, key.info().created)
        val list = ownKeys(account).filter { it.fingerprint != row.fingerprint } + row
        settings.put(SettingRow("pgp_own:$account", TernJson.encodeToString(list)))
        CryptoMemory.keys[account to key.fingerprint] = key
        return row
    }

    suspend fun deleteOwnKey(account: String, fingerprint: String) {
        withContext(Dispatchers.IO) { secrets.delete("pgp:$account:$fingerprint") }
        CryptoMemory.keys.remove(account to fingerprint)
        val list = ownKeys(account).filter { it.fingerprint != fingerprint }
        settings.put(SettingRow("pgp_own:$account", TernJson.encodeToString(list)))
    }

    /** The secret key (parsed once, then from memory); null when it's gone from the secret store. */
    suspend fun secretKey(account: String, fingerprint: String): SecretKey? {
        CryptoMemory.keys[account to fingerprint]?.let { return it }
        val stored = withContext(Dispatchers.IO) { secrets.get("pgp:$account:$fingerprint") } ?: return null
        val key = withContext(Dispatchers.Default) { runCatching { SecretKey.fromStorage(stored) }.getOrNull() } ?: return null
        CryptoMemory.keys[account to fingerprint] = key
        return key
    }

    // --- OpenPGP: correspondents ---------------------------------------------------------

    suspend fun keys(): List<PgpKeyRow> = objects.list(SHARED, KIND_KEY).mapNotNull { r ->
        r.data?.let { runCatching { TernJson.decodeFromString<PgpKeyRow>(it) }.getOrNull() }
    }.sortedBy { it.email }

    suspend fun key(email: String): PgpKeyRow? = objects.get(SHARED, KIND_KEY, email.lowercase())?.data
        ?.let { runCatching { TernJson.decodeFromString<PgpKeyRow>(it) }.getOrNull() }

    private suspend fun putKey(row: PgpKeyRow) =
        objects.put(listOf(ObjectRow(SHARED, KIND_KEY, row.email, TernJson.encodeToString(row), sortKey = row.email, search = row.email)))

    /**
     * Store a key for [email] as the trust model says: new addresses get it; the same key is
     * refreshed; another key replaces an unverified one (remembering the old fingerprint) or
     * waits beside a verified one. [replaceVerified]: an explicit import (replaces even a
     * verified key, and isn't verified itself).
     */
    suspend fun offerKey(email: String, fingerprint: String, key: ByteArray, source: String, replaceVerified: Boolean): KeyOffer {
        val e = email.lowercase()
        val now = nowSecs()
        val old = key(e)
        if (old == null) {
            putKey(PgpKeyRow(e, fingerprint, b64(key), false, source, now))
            return KeyOffer.ADDED
        }
        if (old.fingerprint.equals(fingerprint, ignoreCase = true)) {
            putKey(old.copy(key = b64(key), updatedAt = now))
            return KeyOffer.UNCHANGED
        }
        if (old.verified && !replaceVerified) {
            if (old.pendingFingerprint?.equals(fingerprint, ignoreCase = true) != true) {
                putKey(old.copy(pendingKey = b64(key), pendingFingerprint = fingerprint))
            }
            return KeyOffer.PENDING
        }
        putKey(PgpKeyRow(e, fingerprint, b64(key), false, source, now, previousFingerprint = old.fingerprint))
        return KeyOffer.REPLACED
    }

    /** Use the key that was offered for a verified address instead (unverified). */
    suspend fun acceptPendingKey(email: String) {
        val old = key(email) ?: return
        val pk = old.pendingKey ?: return
        putKey(old.copy(previousFingerprint = old.fingerprint, fingerprint = old.pendingFingerprint ?: return, key = pk,
            verified = false, updatedAt = nowSecs(), pendingKey = null, pendingFingerprint = null))
    }

    /** Keep the current key and drop the offered one / forget the change warning. */
    suspend fun dismissKeyChange(email: String) {
        val old = key(email) ?: return
        putKey(old.copy(previousFingerprint = null, pendingKey = null, pendingFingerprint = null))
    }

    /** Mark the key verified (only if it still has this fingerprint). */
    suspend fun setVerified(email: String, fingerprint: String, verified: Boolean) {
        val old = key(email)?.takeIf { it.fingerprint == fingerprint } ?: return
        putKey(old.copy(verified = verified, previousFingerprint = null))
    }

    suspend fun deleteKey(email: String) = objects.delete(SHARED, KIND_KEY, listOf(email.lowercase()))

    suspend fun prefs(): PgpPrefs = settings.get("pgp")?.let { runCatching { TernJson.decodeFromString<PgpPrefs>(it) }.getOrNull() } ?: PgpPrefs()
    suspend fun setPrefs(p: PgpPrefs) = settings.put(SettingRow("pgp", TernJson.encodeToString(p)))

    // --- S/MIME ----------------------------------------------------------------------------

    suspend fun smimeOwn(account: String): List<SmimeOwn> = readList("smime_own:$account")

    suspend fun allSmimeOwn(): List<SmimeOwn> = app.db.accounts().list().flatMap { smimeOwn(it.key) }

    suspend fun putSmimeOwn(account: String, id: Identity): SmimeOwn {
        val c = id.certificate
        withContext(Dispatchers.IO) { secrets.put("smime:$account:${c.fingerprint}", Smime.toBase64(id.keyPkcs8())) }
        val row = SmimeOwn(c.fingerprint, c.emails(), b64(c.der), id.chain.map { b64(it.der) }, c.validity().second, nowSecs())
        val list = smimeOwn(account).filter { it.fingerprint != row.fingerprint } + row
        settings.put(SettingRow("smime_own:$account", TernJson.encodeToString(list)))
        CryptoMemory.identities[account to row.fingerprint] = id
        return row
    }

    suspend fun deleteSmimeOwn(account: String, fingerprint: String) {
        withContext(Dispatchers.IO) { secrets.delete("smime:$account:$fingerprint") }
        CryptoMemory.identities.remove(account to fingerprint)
        settings.put(SettingRow("smime_own:$account", TernJson.encodeToString(smimeOwn(account).filter { it.fingerprint != fingerprint })))
    }

    /** The identity (certificate + key) for an own certificate; null when the key is gone. */
    suspend fun identity(account: String, row: SmimeOwn): Identity? {
        CryptoMemory.identities[account to row.fingerprint]?.let { return it }
        val stored = withContext(Dispatchers.IO) { secrets.get("smime:$account:${row.fingerprint}") } ?: return null
        val id = runCatching { Identity.fromParts(unb64(row.cert), row.chain.map(::unb64), Smime.fromBase64(stored)) }.getOrNull() ?: return null
        CryptoMemory.identities[account to row.fingerprint] = id
        return id
    }

    suspend fun certs(): List<SmimeCert> = objects.list(SHARED, KIND_CERT).mapNotNull { r ->
        r.data?.let { runCatching { TernJson.decodeFromString<SmimeCert>(it) }.getOrNull() }
    }.sortedBy { it.email }

    suspend fun cert(email: String): SmimeCert? = objects.get(SHARED, KIND_CERT, email.lowercase())?.data
        ?.let { runCatching { TernJson.decodeFromString<SmimeCert>(it) }.getOrNull() }

    /**
     * Keep [cert] for [email]: a new address is added, the same certificate refreshed, one
     * valid for longer replaces the stored one (renewal), an older one is ignored. An import
     * always replaces.
     */
    suspend fun offerCert(email: String, cert: Certificate, source: String) {
        val e = email.lowercase()
        val current = cert(e)
        val notAfter = cert.validity().second
        val keepSource = current != null && current.fingerprint == cert.fingerprint
        when {
            current == null -> {}
            current.fingerprint == cert.fingerprint -> {}
            source == "import" || notAfter > current.notAfter -> {}
            else -> return
        }
        val row = SmimeCert(e, cert.fingerprint, b64(cert.der), notAfter, if (keepSource) current!!.source else source, nowSecs())
        objects.put(listOf(ObjectRow(SHARED, KIND_CERT, e, TernJson.encodeToString(row), sortKey = e, search = e)))
    }

    suspend fun deleteCert(email: String) = objects.delete(SHARED, KIND_CERT, listOf(email.lowercase()))
}
