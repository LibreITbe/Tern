package dev.tern.beta.crypto

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.settings.pages.*
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.TernIcon
import dev.tern.beta.ui.tr
import dev.tern.beta.ui.tn
import dev.tern.beta.ui.translateMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A fingerprint in groups of four, as people compare them. */
fun groupedFingerprint(fp: String): String = fp.chunked(4).joinToString(" ")

@Composable
internal fun CryptoChip(text: String, icon: String? = null, tint: Color? = null, method: String? = null, onClick: (() -> Unit)? = null) {
    val tk = LocalTokens.current
    val c = tint ?: tk.fg
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier.clip(shape).background(c.copy(alpha = 0.10f)).border(1.dp, c.copy(alpha = 0.28f), shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        icon?.let { TernIcon(it, null, size = 14.dp, tint = c) }
        method?.let { Text(it, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = c) }
        Text(text, fontSize = 13.sp, color = c, fontWeight = FontWeight.Medium)
    }
}

/**
 * The reader's OpenPGP / S/MIME strip (port of PgpBadge.svelte): encrypted / signed status,
 * problems (no key, passphrase needed, bad signature) and the signer's fingerprint. Put it
 * between the reply buttons and the body, in the warnings layer. [onChanged]: keys or
 * passphrases changed, open the message again ([CryptoMemory.changes] also ticks).
 */
@Composable
fun CryptoBadge(account: String, view: CryptoView, onChanged: () -> Unit = {}) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var details by remember(view) { mutableStateOf(false) }
    var unlocking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val sig = view.signature
    val problem = view.problem
    val sigLabel = sig?.let {
        when {
            it.state == "bad" -> tr("Bad signature")
            it.state == "unknownKey" -> tr("Signed with an unknown key")
            !it.matchesSender -> tr("Signed by {signer}, not the sender", "signer" to (it.signer ?: "?"))
            view.smime -> when {
                it.trust == "expired" -> tr("Signed (expired certificate)")
                it.verified -> tr("Signed (S/MIME certificate)")
                else -> tr("Signed (unknown certificate authority)")
            }
            it.verified -> tr("Signed (verified key)")
            else -> tr("Signed (unverified key)")
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            if (view.encrypted) {
                CryptoChip(
                    if (view.decrypted && view.atRest) tr("Encrypted on your server") else tr("Encrypted"),
                    icon = "lock", tint = if (view.decrypted) tk.ok else tk.muted, method = if (view.smime) "S/MIME" else null,
                )
            }
            if (sig != null && sigLabel != null) {
                val good = sig.state == "good" && sig.matchesSender
                val color = when {
                    sig.state == "bad" -> tk.danger
                    good && sig.verified -> tk.ok
                    else -> tk.fg
                }
                CryptoChip(
                    sigLabel, icon = if (good) "shieldCheck" else if (sig.state == "bad") "shieldAlert" else "shield", tint = color,
                    method = if (view.smime && !view.encrypted) "S/MIME" else null, onClick = { details = !details },
                )
            }
            when (problem) {
                is CryptoProblem.Locked -> {
                    Text(tr("Enter your passphrase to read this message."), color = tk.fg, fontSize = 14.sp)
                    Btn(tr("Unlock"), { unlocking = true }, small = true, icon = "key")
                }
                CryptoProblem.NoKey -> Text(
                    if (view.smime) tr("Can't decrypt: none of your S/MIME certificates can open this message. Import yours in Settings › Encryption.")
                    else tr("Can't decrypt: none of your keys can open this message."),
                    color = tk.fg, fontSize = 14.sp,
                )
                is CryptoProblem.Failed -> Text(
                    tr("Couldn't open the encryption: {reason}", "reason" to translateMessage(problem.message)), color = tk.danger, fontSize = 14.sp,
                )
                null -> {}
            }
        }
        error?.let { ErrorLine(it) }
        if (details && sig != null) {
            Column(
                Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(10.dp)).background(tk.surface2)
                    .border(1.dp, tk.border, RoundedCornerShape(10.dp)).padding(12.dp),
            ) {
                val signer = sig.signer ?: ""
                val text = when {
                    sig.state == "bad" -> tr("The message was changed after it was signed, or the signature is broken. Don't trust its contents.")
                    sig.state == "unknownKey" -> if (view.smime) tr("The message doesn't include the certificate that signed it, so the signature can't be checked.")
                    else tr("You don't have the key that signed this message. Import it in Settings › Encryption to check the signature.")
                    view.smime && sig.verified -> tr("Signed with a certificate for {signer}, issued by {issuer}.", "signer" to signer, "issuer" to (sig.issuer ?: "?"))
                    view.smime && sig.trust == "expired" -> tr("The signature is valid, but the certificate for {signer} has expired.", "signer" to signer)
                    view.smime -> tr("The signature is valid, but the certificate for {signer} was issued by {issuer}, which this device doesn't know as a certificate authority. Ask the sender if in doubt.",
                        "signer" to signer, "issuer" to (sig.issuer ?: "?"))
                    sig.verified -> tr("Signed with the key you verified for {signer}.", "signer" to signer)
                    else -> tr("The signature is valid, but you haven't confirmed that the key really belongs to {signer}. Compare the fingerprint with them (in person or by phone), then mark it verified.", "signer" to signer)
                }
                Text(text, color = tk.fg, fontSize = 14.sp)
                sig.fingerprint?.let { fp ->
                    Text(tr("Fingerprint"), color = tk.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    SelectionContainer { Text(groupedFingerprint(fp), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = tk.fg) }
                }
                if (sig.state == "good" && !sig.verified && sig.signer != null && sig.fingerprint != null && !view.smime) {
                    Btn(tr("Mark key as verified"), {
                        scope.launch {
                            runCatching {
                                CryptoStore.setVerified(sig.signer, sig.fingerprint, true)
                                CryptoMemory.forgetOpened()
                            }.onFailure { error = it.message }.onSuccess { onChanged() }
                        }
                    }, kind = Kind.SECONDARY, small = true, modifier = Modifier.padding(top = 10.dp))
                }
            }
        }
    }
    if (unlocking && problem is CryptoProblem.Locked) {
        PassphraseDialog(account, problem.fingerprint, problem.userId, tr("This message is encrypted to your key.")) { ok ->
            unlocking = false
            if (ok) onChanged()
        }
    }
}

/**
 * Asks for an OpenPGP key's passphrase (port of PassphraseDialog.svelte): checked, then kept
 * in memory only, for the session if the user ticks it, else for a minute.
 */
@Composable
fun PassphraseDialog(account: String, fingerprint: String, userId: String? = null, reason: String? = null, onDone: (Boolean) -> Unit) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf("") }
    var remember by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit() {
        if (busy || value.isEmpty()) return
        busy = true; error = null
        scope.launch {
            try {
                CryptoSend.unlock(account, fingerprint, value, remember)
                onDone(true)
            } catch (e: Exception) {
                error = translateMessage(e.message ?: "wrong passphrase").replaceFirstChar { it.uppercase() }
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDone(false) },
        containerColor = tk.surface,
        title = { Text(tr("Passphrase for your key"), color = tk.fg) },
        text = {
            Column {
                reason?.let { Text(it, color = tk.fg, modifier = Modifier.padding(bottom = 8.dp)) }
                userId?.let { Text(it, color = tk.fg, fontWeight = FontWeight.SemiBold) }
                Text(groupedFingerprint(fingerprint), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = tk.muted,
                    modifier = Modifier.padding(bottom = 10.dp))
                Field(value, { value = it }, label = tr("Passphrase"), password = true)
                CheckLine(tr("Remember until Tern closes"), remember) { remember = it }
                Hint(tr("Tern never saves your passphrase. It is kept in memory only."))
                ErrorLine(error)
            }
        },
        confirmButton = { Btn(if (busy) tr("One moment…") else tr("Unlock"), ::submit, enabled = !busy && value.isNotEmpty()) },
        dismissButton = { Btn(tr("Cancel"), { onDone(false) }, kind = Kind.SECONDARY, enabled = !busy) },
    )
}

/**
 * The composer's "Sign" and "Encrypt", with OpenPGP or S/MIME (whichever the sender has; a
 * choice when both). Encrypting needs a key / certificate for every recipient; missing ones
 * are listed, with (OpenPGP) a Web Key Directory lookup the user starts. Port of
 * PgpToggles.svelte. [recipients]: every To, Cc and Bcc address. [fresh]: a new draft, where
 * "sign by default" applies. Nothing shows while the sender has no key or certificate.
 */
@Composable
fun CryptoToggles(
    account: String,
    from: String,
    recipients: List<String>,
    choice: CryptoChoice,
    onChange: (CryptoChoice) -> Unit,
    fresh: Boolean = false,
) {
    val tk = LocalTokens.current
    val scope = rememberCoroutineScope()
    var pgp by remember { mutableStateOf<PgpStatus?>(null) }
    var sm by remember { mutableStateOf<SmimeStatus?>(null) }
    var lookingUp by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var unlock by remember { mutableStateOf<String?>(null) }
    var defaulted by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showMissing by remember { mutableStateOf(false) }
    val current by rememberUpdatedState(choice)
    val changes by CryptoMemory.changes.collectAsState()
    val emails = recipients.map { it.trim().lowercase() }.filter { it.contains('@') }.distinct()

    LaunchedEffect(account, from, emails, refreshTick, changes) {
        if (from.isBlank()) return@LaunchedEffect
        delay(400) // debounced while typing
        val p = runCatching { CryptoSend.pgpStatus(account, from, emails) }.getOrNull()
        val s = runCatching { CryptoSend.smimeStatus(account, from, emails) }.getOrNull()
        pgp = p; sm = s
        var c = current
        // Only one of the two for this sender: that one.
        if (p?.ownKey == null && s?.own != null && !c.smime) c = c.copy(smime = true)
        else if (p?.ownKey != null && s?.own == null && c.smime) c = c.copy(smime = false)
        if (fresh && !defaulted && (p?.ownKey != null || s?.own != null) && p?.signByDefault == true && !c.any) c = c.copy(sign = true)
        defaulted = true
        if (c != current) onChange(c)
    }

    val own = if (choice.smime) sm?.own != null else pgp?.ownKey != null
    val missing = (if (choice.smime) sm?.missing else pgp?.missing) ?: emptyList()
    val both = pgp?.ownKey != null && sm?.own != null
    val canEncrypt = own && emails.isNotEmpty() && missing.isEmpty()
    if (pgp?.ownKey == null && sm?.own == null && !choice.any) return

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            if (both) {
                Segmented(listOf(false to "OpenPGP", true to "S/MIME"), choice.smime, { onChange(choice.copy(smime = it)) },
                    Modifier.width(190.dp))
            }
            // PgpToggles.svelte: two checkboxes side by side.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(choice.sign || choice.encrypt, { v ->
                    if (own || !v) onChange(choice.copy(sign = v, encrypt = if (!v) false else choice.encrypt))
                })
                Text(tr("Sign"), color = tk.fg, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(0.6.rem))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(choice.encrypt, { v -> onChange(choice.copy(encrypt = v, sign = choice.sign || v)) }, enabled = canEncrypt || choice.encrypt)
                TernIcon("lock", null, size = 14.dp, tint = tk.fg)
                Spacer(Modifier.width(4.dp))
                Text(tr("Encrypt"), color = tk.fg, style = MaterialTheme.typography.bodyMedium)
            }
            // Not encrypting: who lacks a key is a short note in this row (a list below it made the
            // composer jump as addresses were added); the list shows once Encrypt is on.
            if (!choice.encrypt && own && missing.isNotEmpty()) {
                Text(tn("No key for {n} recipient", "No key for {n} recipients", missing.size).let {
                    if (choice.smime) tn("No certificate for {n} recipient", "No certificate for {n} recipients", missing.size) else it
                }, color = tk.accent, fontSize = 12.sp, maxLines = 1,
                    modifier = Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                        .clickable { showMissing = !showMissing }.padding(horizontal = 6.dp, vertical = 4.dp))
            }
            if (!choice.smime && choice.any && pgp?.locked == true && pgp?.ownKey != null) {
                Btn(tr("Unlock"), { unlock = pgp?.ownKey }, kind = Kind.SECONDARY, small = true, icon = "key")
            }
        }
        if ((choice.encrypt || showMissing) && missing.isNotEmpty()) {
            Text(if (choice.smime) tr("No certificate for:") else tr("No key for:"), color = tk.muted, fontSize = 13.sp)
            missing.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m, color = if (choice.encrypt) tk.danger else tk.fg, fontSize = 13.sp, modifier = Modifier.weight(1f, fill = false))
                    if (!choice.smime) {
                        Btn(if (lookingUp == m) tr("Looking…") else tr("Look up key"), {
                            lookingUp = m; message = null
                            scope.launch {
                                try { CryptoSend.lookupWkd(m); refreshTick++ } catch (e: Exception) { message = translateMessage(e.message ?: "") }
                                finally { lookingUp = null }
                            }
                        }, kind = Kind.GHOST, small = true, enabled = lookingUp == null)
                    }
                }
            }
            if (choice.smime) Text(tr("Their certificate arrives with a signed message from them."), color = tk.muted, fontSize = 12.sp)
        }
        if (!choice.smime && choice.encrypt && pgp?.changed?.isNotEmpty() == true) {
            Text(tr("The key changed recently for: {addresses}", "addresses" to pgp!!.changed.joinToString(", ")), color = tk.danger, fontSize = 13.sp)
        }
        message?.let { ErrorLine(it) }
    }
    unlock?.let { fp ->
        PassphraseDialog(account, fp, from, tr("Your key signs the message.")) { ok ->
            unlock = null
            if (ok) refreshTick++
        }
    }
}

/**
 * Before sending: why the chosen signing / encrypting can't go ahead (translated), or null.
 * The passphrase case is [CryptoLocked] from [CryptoSend.sendEncrypted] (show [PassphraseDialog]).
 */
suspend fun cryptoBlocker(account: String, from: String, recipients: List<String>, choice: CryptoChoice): String? {
    if (!choice.any) return null
    val emails = recipients.map { it.trim().lowercase() }.filter { it.contains('@') }.distinct()
    if (choice.smime) {
        val s = CryptoSend.smimeStatus(account, from, emails)
        if (s.own == null) return tr("There's no S/MIME certificate for {address}. Import one in Settings › Encryption.", "address" to from)
        if (choice.encrypt && s.missing.isNotEmpty()) return tr("No certificate to encrypt to: {addresses}", "addresses" to s.missing.joinToString(", "))
        return null
    }
    val p = CryptoSend.pgpStatus(account, from, emails)
    if (p.ownKey == null) return tr("There's no OpenPGP key for {address}. Create or import one in Settings › Encryption.", "address" to from)
    if (choice.encrypt && p.missing.isNotEmpty()) return tr("No key to encrypt to: {addresses}", "addresses" to p.missing.joinToString(", "))
    return null
}
