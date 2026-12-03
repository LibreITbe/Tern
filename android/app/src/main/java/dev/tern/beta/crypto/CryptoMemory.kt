package dev.tern.beta.crypto

import dev.tern.beta.compose.Editing
import dev.tern.core.model.FullEmail
import dev.tern.core.pgp.SecretKey
import dev.tern.core.smime.Identity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/** Why a protected message couldn't be opened (port of `PgpProblem`). */
sealed class CryptoProblem {
    /** None of the account's keys / certificates is a recipient. */
    data object NoKey : CryptoProblem()
    /** Our key needs its passphrase first. */
    data class Locked(val fingerprint: String, val userId: String) : CryptoProblem()
    /** Decrypting failed (corrupt or unsupported message, or not available offline). */
    data class Failed(val message: String) : CryptoProblem()
}

/** A signature as the reader shows it (port of `PgpSignature`). */
data class CryptoSignature(
    /** "good", "bad" or "unknownKey". */
    val state: String,
    /** Primary fingerprint of the signing key / the certificate's SHA-256 (when known). */
    val fingerprint: String? = null,
    /** The key's address (or the certificate's) the signature belongs to. */
    val signer: String? = null,
    /** OpenPGP: the user verified the key. S/MIME: good, the sender's, trusted chain. */
    val verified: Boolean = false,
    /** The key / certificate belongs to the From address. */
    val matchesSender: Boolean = false,
    /** S/MIME: who issued the signer's certificate. */
    val issuer: String? = null,
    /** S/MIME: "trusted", "expired" or "unknown". */
    val trust: String? = null,
)

/** The reader's encryption / signature status (port of `PgpView`). */
data class CryptoView(
    /** The message was encrypted (PGP/MIME, inline, or S/MIME). */
    val encrypted: Boolean = false,
    /** … and Tern opened it (the body shown is the decrypted one, kept in memory only). */
    val decrypted: Boolean = false,
    val problem: CryptoProblem? = null,
    val signature: CryptoSignature? = null,
    /** Stalwart encrypted it on arrival (encryption at rest), not the sender. */
    val atRest: Boolean = false,
    /** S/MIME (certificates) rather than OpenPGP. */
    val smime: Boolean = false,
) {
    val isEmpty get() = this == CryptoView()
}

/** A decrypted (or signature-checked) message, kept in memory only. */
class Opened(
    /** The email to render: the decrypted one, with pseudo blob ids (`pgp:<email id>:<n>`) for its parts. */
    val email: FullEmail,
    /** Null: nothing to show (not protected). */
    val view: CryptoView?,
    /** Pseudo blob id → (media type, bytes). */
    internal val blobs: Map<String, Pair<String, ByteArray>> = emptyMap(),
    internal val size: Long = 0,
)

/**
 * Memory-only state (port of src-tauri `pgp.rs` `Memory`): parsed secret keys, passphrases
 * (for the session, or 60 s), decrypted messages (bounded: 64 / 200 MB), the local drafts of
 * messages just sent signed/encrypted (Undo). Never persisted, never logged.
 */
object CryptoMemory {
    private const val MAX_OPENED = 64
    private const val MAX_OPENED_BYTES = 200L * 1024 * 1024
    /** A passphrase not remembered for the session still opens the rest of the conversation for this long. */
    const val PASSPHRASE_BRIEFLY_MS = 60_000L

    internal val keys = ConcurrentHashMap<Pair<String, String>, SecretKey>()
    internal val identities = ConcurrentHashMap<Pair<String, String>, Identity>()
    private val passphrases = ConcurrentHashMap<String, Pair<String, Long?>>()
    private val opened = LinkedHashMap<Pair<String, String>, Opened>()
    private val sent = ConcurrentHashMap<Pair<String, String>, Editing>()
    internal val autocryptSeen: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val _changes = MutableStateFlow(0)
    /** Bumped when keys, passphrases or trust change: open messages should be opened again. */
    val changes: StateFlow<Int> = _changes

    fun passphrase(fingerprint: String): String? {
        val (p, until) = passphrases[fingerprint] ?: return null
        if (until != null && until < System.currentTimeMillis()) {
            passphrases.remove(fingerprint)
            return null
        }
        return p
    }

    internal fun rememberPassphrase(fingerprint: String, pass: String, session: Boolean) {
        passphrases[fingerprint] = pass to if (session) null else System.currentTimeMillis() + PASSPHRASE_BRIEFLY_MS
    }

    internal fun forgetPassphrase(fingerprint: String) { passphrases.remove(fingerprint) }

    /** Forget decrypted messages and signature results (keys or trust changed). */
    fun forgetOpened() {
        synchronized(opened) { opened.clear() }
        _changes.value++
    }

    /** Forget every cached passphrase and decrypted message. */
    fun lockAll() {
        passphrases.clear()
        forgetOpened()
    }

    internal fun remember(account: String, o: Opened) = synchronized(opened) {
        val k = account to o.email.id
        opened.remove(k)
        opened[k] = o
        while (opened.size > MAX_OPENED || opened.values.sumOf { it.size } > MAX_OPENED_BYTES) {
            val first = opened.keys.firstOrNull() ?: break
            opened.remove(first)
        }
    }

    internal fun opened(account: String, emailId: String): Opened? = synchronized(opened) { opened[account to emailId] }

    /** A decrypted part (pseudo blob id) from memory: (media type, bytes). */
    fun blob(account: String, blobId: String): Pair<String, ByteArray>? {
        if (!CryptoOpen.isPseudo(blobId)) return null
        return synchronized(opened) { opened.entries.filter { it.key.first == account }.firstNotNullOfOrNull { it.value.blobs[blobId] } }
    }

    /** The opened message was S/MIME (replies to it use S/MIME too). */
    fun wasSmime(account: String, emailId: String): Boolean = opened(account, emailId)?.view?.smime == true

    /** The decrypted version of an email, if it was opened this session (for replies / forwards). */
    fun decrypted(account: String, emailId: String): FullEmail? =
        opened(account, emailId)?.takeIf { it.view?.decrypted == true }?.email

    internal fun rememberSent(account: String, emailId: String, editing: Editing) {
        if (sent.size > 32) sent.clear()
        sent[account to emailId] = editing
    }

    /** The local draft of a signed/encrypted message that was just sent (Undo restores this one). */
    fun takeSent(account: String, emailId: String): Editing? = sent.remove(account to emailId)
}
