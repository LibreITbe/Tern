package dev.tern.beta.settings.pages

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.compose.Drafts
import dev.tern.beta.crypto.*
import dev.tern.beta.ui.*
import dev.tern.core.jmap.AtRest
import dev.tern.core.jmap.atRest
import dev.tern.core.jmap.disableAtRest
import dev.tern.core.jmap.enableAtRest
import dev.tern.core.model.Identity
import dev.tern.core.pgp.KeyKind
import dev.tern.core.smime.Trust
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/*
 * Settings › Encryption (port of EncryptionPane.svelte + SmimePane.svelte): own OpenPGP keys
 * (create, import, export the public half, back up the private one, unlock, delete),
 * other people's keys (verify, key changes, delete, WKD lookup, import), Autocrypt and
 * "sign by default"; own S/MIME certificates (.p12 import, delete) and other people's
 * certificates (collected from their signed mail, or imported). Secret halves stay in the
 * Keystore-encrypted secret store on this device.
 */

private const val MAX_FILE = 1024 * 1024

private fun readUri(context: Context, uri: Uri): ByteArray? = context.contentResolver.openInputStream(uri)?.use { input ->
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > MAX_FILE) return null
    }
    out.toByteArray()
}

private fun writeUri(context: Context, uri: Uri, text: String) {
    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
}

private fun date(unix: Long): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(I18n.locale)
    .format(Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()))

private val PGP_SOURCE = mapOf("import" to "Imported", "autocrypt" to "From their mail (Autocrypt)", "wkd" to "From their domain (WKD)")
private val SMIME_SOURCE = mapOf("mail" to "From their signed mail", "import" to "Imported")

@Composable
private fun Fingerprint(fp: String) {
    SelectionContainer {
        Text(groupedFingerprint(fp), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = LocalTokens.current.muted,
            modifier = Modifier.padding(vertical = 4.dp))
    }
}

@Composable
private fun KeyHead(title: String, sub: String? = null, chips: @Composable () -> Unit = {}) {
    val tk = LocalTokens.current
    Text(title, color = tk.fg, fontWeight = FontWeight.SemiBold)
    sub?.let { Text(it, color = tk.muted, fontSize = 13.sp) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(top = 4.dp)) { chips() }
}

@Composable
fun EncryptionPage(nav: Nav) {
    val accounts = ownAccounts()
    var key by rememberAccount(accounts)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var method by remember { mutableStateOf("pgp") }
    var prefs by remember { mutableStateOf(PgpPrefs()) }
    var own by remember { mutableStateOf<List<Pair<PgpOwnKey, Boolean>>>(emptyList()) } // key, secret present
    var people by remember { mutableStateOf<List<PgpKeyRow>>(emptyList()) }
    var smimeOwn by remember { mutableStateOf<List<SmimeOwn>>(emptyList()) }
    var smimePeople by remember { mutableStateOf<List<SmimeCert>>(emptyList()) }
    var identities by remember { mutableStateOf<List<Identity>>(emptyList()) }
    val changes by CryptoMemory.changes.collectAsState()

    LaunchedEffect(key, reload, changes) {
        val k = key ?: return@LaunchedEffect
        prefs = CryptoStore.prefs()
        own = CryptoStore.ownKeys(k).map { it to (CryptoStore.secretKey(k, it.fingerprint) != null) }
        people = CryptoStore.keys()
        smimeOwn = CryptoStore.smimeOwn(k)
        smimePeople = CryptoStore.certs()
        identities = Drafts.identities(k)
    }

    fun run(done: String? = null, block: suspend () -> Unit) {
        busy = true; error = null; notice = null
        scope.launch {
            try {
                block()
                notice = done
                reload++
            } catch (e: Exception) {
                error = errorText(e)
            } finally { busy = false }
        }
    }

    fun savePrefs(p: PgpPrefs) { prefs = p; scope.launch { CryptoStore.setPrefs(p) } }

    // Files: export / back up (create a document), import (open one).
    var exportText by remember { mutableStateOf<String?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pgp-keys")) { uri ->
        val t = exportText
        exportText = null
        if (uri != null && t != null) run(tr("Saved.")) { withContext(Dispatchers.IO) { writeUri(context, uri, t) } }
    }
    var onPicked by remember { mutableStateOf<((ByteArray) -> Unit)?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val f = onPicked
        onPicked = null
        if (uri != null && f != null) scope.launch {
            val data = withContext(Dispatchers.IO) { runCatching { readUri(context, uri) }.getOrNull() }
            if (data == null) error = tr("That file is too large.") else f(data)
        }
    }
    fun pick(types: Array<String>, then: (ByteArray) -> Unit) { onPicked = then; picker.launch(types) }

    PageColumn {
        AccountPicker(accounts, key) { key = it }
        Hint(tr("Signing shows recipients that a message really comes from you and wasn't changed; encrypting makes sure only the recipients can read it. There are two standards for this, and they don't work together: use the one the people you write to use. You can set up both; the composer then lets you choose per message."))
        notice?.let { OkLine(it) }
        ErrorLine(error)
        CheckLine(tr("Sign new messages by default (with OpenPGP or S/MIME, whichever the sender has)"), prefs.signByDefault) {
            savePrefs(prefs.copy(signByDefault = it))
        }
        Spacer(Modifier.height(8.dp))
        Segmented(
            listOf(
                "pgp" to "OpenPGP · " + (if (own.isEmpty()) tr("Not set up") else tn("{n} key", "{n} keys", own.size)),
                "smime" to "S/MIME · " + (if (smimeOwn.isEmpty()) tr("Not set up") else tn("{n} certificate", "{n} certificates", smimeOwn.size)),
            ),
            method, { method = it },
        )
        val k = key ?: return@PageColumn
        if (method == "pgp") {
            Hint(tr("Keys you make yourself, free. Used by Thunderbird, Proton Mail, GnuPG and many privacy-minded people."), Modifier.padding(top = 10.dp))
            PgpPanel(
                k, own, people, identities, prefs, busy,
                run = ::run, savePrefs = ::savePrefs,
                export = { text, name -> exportText = text; exporter.launch(name) },
                pick = ::pick,
                onUnlocked = { reload++ },
            )
        } else {
            Hint(tr("A certificate from a certificate provider. Used by many companies and governments, Outlook and Apple Mail."), Modifier.padding(top = 10.dp))
            SmimePanel(k, smimeOwn, smimePeople, busy, run = ::run, pick = ::pick)
        }
    }
}

@Composable
private fun PgpPanel(
    account: String,
    own: List<Pair<PgpOwnKey, Boolean>>,
    people: List<PgpKeyRow>,
    identities: List<Identity>,
    prefs: PgpPrefs,
    busy: Boolean,
    run: (String?, suspend () -> Unit) -> Unit,
    savePrefs: (PgpPrefs) -> Unit,
    export: (String, String) -> Unit,
    pick: (Array<String>, (ByteArray) -> Unit) -> Unit,
    onUnlocked: () -> Unit,
) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    var confirm by remember { mutableStateOf<String?>(null) }
    var unlocking by remember { mutableStateOf<PgpOwnKey?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var newEmail by remember(identities) { mutableStateOf(identities.firstOrNull()?.email ?: "") }
    var newKind by remember { mutableStateOf(KeyKind.CURVE25519) }
    var newPass by remember { mutableStateOf("") }
    var newPass2 by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var importBytes by remember { mutableStateOf<ByteArray?>(null) }
    var importPass by remember { mutableStateOf("") }
    var importEmail by remember { mutableStateOf("") }
    var lookup by remember { mutableStateOf("") }
    var publicText by remember { mutableStateOf("") }
    var formError by remember { mutableStateOf<String?>(null) }

    Hint(tr("Create a key here (or import one you already have). Your private key stays in this device's encrypted key store; give people your public key, or let Tern attach it to your mail."))
    Label(tr("Your OpenPGP keys"))
    if (own.isEmpty()) Empty(tr("No key yet for this account."))
    own.forEach { (row, present) ->
        val info = row.public()?.info()
        val unlocked = !row.protected || CryptoMemory.passphrase(row.fingerprint) != null
        Card {
            KeyHead(row.email, listOfNotNull(info?.algorithm, info?.created?.let(::date)).joinToString(" · ").ifBlank { null }) {
                when {
                    !present -> CryptoChip(tr("Private key missing"), tint = tk.danger)
                    row.protected -> CryptoChip(if (unlocked) tr("Unlocked") else tr("Passphrase protected"))
                }
                info?.expires?.let { CryptoChip(tr("Expires {date}", "date" to date(it))) }
            }
            Fingerprint(row.fingerprint)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Btn(tr("Export public key…"), { row.public()?.let { export(it.armored(), "${row.email}-public.asc") } },
                    kind = Kind.SECONDARY, small = true, enabled = !busy)
                Btn(tr("Copy public key"), { row.public()?.let { copyText(context, it.armored()) } }, kind = Kind.SECONDARY, small = true, enabled = !busy)
                if (present) Btn(tr("Back up private key…"), {
                    run(null) { CryptoStore.secretKey(account, row.fingerprint)?.let { export(it.armored(), "${row.email}-private.asc") } }
                }, kind = Kind.SECONDARY, small = true, enabled = !busy)
                if (row.protected && !unlocked && present) Btn(tr("Unlock"), { unlocking = row }, kind = Kind.SECONDARY, small = true, enabled = !busy)
                if (confirm == row.fingerprint) {
                    Btn(tr("Delete for good"), { run(null) { CryptoSend.deleteOwn(account, row.fingerprint); confirm = null } }, kind = Kind.DANGER, small = true, enabled = !busy)
                    Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                } else Btn(tr("Delete"), { confirm = row.fingerprint }, kind = Kind.GHOST, small = true, enabled = !busy)
            }
            if (confirm == row.fingerprint) WarningBox(tr("Without this key, mail encrypted to it can't be read anymore. Back it up first if you might need it."))
        }
    }

    if (identities.isNotEmpty()) {
        H4(tr("Create a key"))
        Card {
            LabeledRow(tr("For")) { Select(identities.map { it.email to it.email }, newEmail, { newEmail = it }) }
            LabeledRow(tr("Type")) {
                Select(listOf(KeyKind.CURVE25519 to tr("Ed25519 / Cv25519 (recommended)"), KeyKind.RSA4096 to tr("RSA 4096 (for old software)")),
                    newKind, { newKind = it })
            }
            Field(newPass, { newPass = it }, label = tr("Passphrase (optional)"), password = true, modifier = Modifier.padding(vertical = 4.dp))
            Field(newPass2, { newPass2 = it }, label = tr("Repeat passphrase"), password = true, modifier = Modifier.padding(vertical = 4.dp))
            Hint(tr("A passphrase protects the key if someone gets hold of it; Tern then asks for it when it's needed."))
            ErrorLine(formError)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Btn(if (busy) tr("One moment…") else tr("Create key"), {
                    formError = null
                    if (newPass != newPass2) { formError = tr("The passphrases don't match."); return@Btn }
                    val name = identities.firstOrNull { it.email == newEmail }?.name ?: ""
                    run(tr("Key created.")) {
                        CryptoSend.generate(account, name, newEmail, newKind, newPass.ifEmpty { null })
                        newPass = ""; newPass2 = ""
                    }
                }, enabled = !busy && newEmail.isNotEmpty())
                Btn(tr("Import a private key…"), { importing = !importing }, kind = Kind.SECONDARY)
            }
        }
    }

    if (importing) {
        H4(tr("Import your private key"))
        Card {
            Btn(if (importBytes != null) tr("File chosen") else tr("Key file (.asc)"), {
                pick(arrayOf("*/*")) { importBytes = it; importText = "" }
            }, kind = Kind.SECONDARY, small = true, icon = "upload")
            Field(importText, { importText = it; importBytes = null }, placeholder = "-----BEGIN PGP PRIVATE KEY BLOCK-----",
                singleLine = false, minLines = 3, mono = true, modifier = Modifier.padding(vertical = 6.dp))
            Field(importPass, { importPass = it }, label = tr("Passphrase"), password = true, modifier = Modifier.padding(vertical = 4.dp))
            LabeledRow(tr("For")) {
                Select(listOf("" to tr("The address in the key")) + identities.map { it.email to it.email }, importEmail, { importEmail = it })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn(tr("Import"), {
                    val data = importBytes ?: importText.toByteArray()
                    run(tr("Key imported.")) {
                        CryptoSend.importSecret(account, importEmail.ifEmpty { null }, data, importPass.ifEmpty { null })
                        importing = false; importText = ""; importBytes = null; importPass = ""
                    }
                }, enabled = !busy && (importBytes != null || importText.isNotBlank()))
                Btn(tr("Cancel"), { importing = false }, kind = Kind.SECONDARY)
            }
        }
    }

    Label(tr("Other people's OpenPGP keys"))
    Hint(tr("Keys come from their mail (Autocrypt), from their domain when you look one up, or from a file. Compare the fingerprint with the person (in person or by phone) before you mark a key verified."))
    if (people.isEmpty()) Empty(tr("No keys yet."))
    people.forEach { p ->
        val info = remember(p.key) { p.public()?.info() }
        Card {
            KeyHead(p.email, tr(PGP_SOURCE[p.source] ?: p.source)) {
                if (p.verified) CryptoChip(tr("Verified"), icon = "shieldCheck", tint = tk.ok)
                if (info != null && !info.canEncrypt) CryptoChip(tr("Can't be used to encrypt"), tint = tk.danger)
                CryptoChip(tr("Details"), onClick = { expanded = if (expanded == p.email) null else p.email })
            }
            Fingerprint(p.fingerprint)
            p.previousFingerprint?.let { prev ->
                WarningBox(tr("This key changed (it was {fingerprint}). If you didn't expect that, check with them.", "fingerprint" to groupedFingerprint(prev)))
                Btn(tr("OK"), { run(null) { CryptoStore.dismissKeyChange(p.email); CryptoMemory.forgetOpened() } }, kind = Kind.SECONDARY, small = true, enabled = !busy)
            }
            p.pendingFingerprint?.let { pend ->
                WarningBox(tr("Their mail carried a different key: {fingerprint}. Your verified key is still used.", "fingerprint" to groupedFingerprint(pend)))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Btn(tr("Use the new key"), { run(null) { CryptoStore.acceptPendingKey(p.email); CryptoMemory.forgetOpened() } }, kind = Kind.SECONDARY, small = true, enabled = !busy)
                    Btn(tr("Keep mine"), { run(null) { CryptoStore.dismissKeyChange(p.email); CryptoMemory.forgetOpened() } }, kind = Kind.SECONDARY, small = true, enabled = !busy)
                }
            }
            if (expanded == p.email) {
                info?.let { Text("${it.userIds.joinToString(", ")} · ${it.algorithm}", color = tk.muted, fontSize = 13.sp) }
                CheckLine(tr("I compared the fingerprint: verified"), p.verified) { v ->
                    run(null) { CryptoStore.setVerified(p.email, p.fingerprint, v); CryptoMemory.forgetOpened() }
                }
                if (confirm == "person:" + p.email) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Btn(tr("Delete for good"), { run(null) { CryptoStore.deleteKey(p.email); CryptoMemory.forgetOpened(); confirm = null } }, kind = Kind.DANGER, small = true, enabled = !busy)
                        Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                    }
                } else Btn(tr("Delete"), { confirm = "person:" + p.email }, kind = Kind.GHOST, small = true, enabled = !busy)
            }
        }
    }

    H4(tr("Look up a key"))
    Hint(tr("Asks the person's mail domain for their published key (Web Key Directory). Only when you tap: it tells that domain whose key you looked for."))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Field(lookup, { lookup = it }, placeholder = tr("Their email address"), keyboard = androidx.compose.ui.text.input.KeyboardType.Email,
            modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Btn(tr("Look up key"), { val e = lookup.trim(); run(tr("Key found.")) { CryptoSend.lookupWkd(e); lookup = "" } },
            enabled = !busy && lookup.contains('@'))
    }

    H4(tr("Import someone's public key"))
    Card {
        Btn(tr("Key file (.asc)"), {
            pick(arrayOf("*/*")) { data -> run(tr("Key imported.")) { CryptoSend.importPublic(data) } }
        }, kind = Kind.SECONDARY, small = true, icon = "upload")
        Field(publicText, { publicText = it }, placeholder = "-----BEGIN PGP PUBLIC KEY BLOCK-----", singleLine = false, minLines = 3, mono = true,
            modifier = Modifier.padding(vertical = 6.dp))
        Btn(tr("Import"), { val t = publicText; run(tr("Key imported.")) { CryptoSend.importPublic(t.toByteArray()); publicText = "" } },
            enabled = !busy && publicText.isNotBlank())
    }

    Label(tr("OpenPGP options"))
    SwitchLine(tr("Attach my public key to messages I send (Autocrypt), so others can write to me encrypted"), prefs.autocrypt) {
        savePrefs(prefs.copy(autocrypt = it))
    }
    Btn(tr("Forget passphrases now"), { CryptoMemory.lockAll(); run(tr("Passphrases forgotten.")) {} }, kind = Kind.SECONDARY, small = true)

    AtRestSection(account, own.map { it.first }, busy, run)

    unlocking?.let { k ->
        PassphraseDialog(account, k.fingerprint, k.email) { ok ->
            unlocking = null
            if (ok) onUnlocked()
        }
    }
}

/**
 * Stalwart's encryption at rest (EncryptionPane.svelte): read from the server
 * (`x:AccountSettings/get`); hidden when the server doesn't offer it or can't be reached.
 */
@Composable
private fun AtRestSection(account: String, keys: List<PgpOwnKey>, busy: Boolean, run: (String?, suspend () -> Unit) -> Unit) {
    val tk = LocalTokens.current
    var loading by remember(account) { mutableStateOf(true) }
    // null after loading = not offered or unreachable: the section is hidden.
    var state by remember(account) { mutableStateOf<AtRest?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var pick by remember(account) { mutableStateOf("") }
    LaunchedEffect(account, reload) {
        state = runCatching { online(account) { it.client.atRest() } }.getOrNull()
        loading = false
    }
    LaunchedEffect(keys) { if (keys.none { it.fingerprint == pick }) pick = keys.firstOrNull()?.fingerprint ?: "" }
    val s = state
    if (!loading && s == null) return
    Label(tr("Encryption on the server"))
    Hint(tr("Your mail server can encrypt every message it receives with your OpenPGP public key before storing it. Then only apps with your private key can read your stored mail, and the server can't search its contents. Mail already stored stays as it is."))
    when {
        s == null -> Empty(tr("Loading…"))
        s.enabled -> {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                TernIcon("lock", null, size = 15.dp, tint = tk.fg)
                Spacer(Modifier.width(6.dp))
                Text(tr("On: new mail is stored encrypted with key {fingerprint}.", "fingerprint" to (s.fingerprint?.let(::groupedFingerprint) ?: "?")),
                    color = tk.fg, fontSize = 14.sp)
            }
            Btn(tr("Turn off"), {
                run(tr("Encryption on the server is off. Mail stored encrypted stays encrypted.")) {
                    online(account) { it.client.disableAtRest() }
                    reload++
                }
            }, kind = Kind.SECONDARY, small = true, enabled = !busy)
        }
        keys.isEmpty() -> Empty(tr("Create or import a key first."))
        else -> {
            Select(keys.map { it.fingerprint to "${it.email} · ${it.fingerprint.takeLast(8)}" }, pick, { pick = it }, description = tr("Key"))
            Spacer(Modifier.height(6.dp))
            Btn(tr("Encrypt mail stored on the server with this key"), {
                val k = keys.firstOrNull { it.fingerprint == pick }
                run(tr("New mail will be stored encrypted.")) {
                    val armored = k?.public()?.armored() ?: error("the key can't be read")
                    online(account) { it.client.enableAtRest(armored) }
                    reload++
                }
            }, small = true, enabled = !busy && pick.isNotEmpty())
            WarningBox(tr("Keep a backup of the private key: if it's lost, mail stored this way can't be read by anyone."))
        }
    }
}

@Composable
private fun SmimePanel(
    account: String,
    own: List<SmimeOwn>,
    people: List<SmimeCert>,
    busy: Boolean,
    run: (String?, suspend () -> Unit) -> Unit,
    pick: (Array<String>, (ByteArray) -> Unit) -> Unit,
) {
    val tk = LocalTokens.current
    var confirm by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var p12 by remember { mutableStateOf<ByteArray?>(null) }
    var password by remember { mutableStateOf("") }
    val now = System.currentTimeMillis() / 1000

    @Composable
    fun TrustChip(trust: Trust?, notAfter: Long) {
        val expired = trust == Trust.Expired || notAfter < now
        val text = when {
            expired -> tr("Expired")
            trust == Trust.Trusted -> tr("Known authority")
            else -> tr("Unknown authority")
        }
        CryptoChip(text, tint = if (expired || trust != Trust.Trusted) tk.danger else tk.ok)
    }

    Hint(tr("Get an email certificate from a certificate provider (your employer may give you one), then import the .p12 or .pfx file here. Its private key stays in this device's encrypted key store."))
    Label(tr("Your S/MIME certificates"))
    if (own.isEmpty()) Empty(tr("No certificate yet for this account."))
    own.forEach { c ->
        val cert = remember(c.cert) { c.certificate() }
        val trust = remember(c.cert) { cert?.let { SmimeTrust.of(it, c.chainCerts()) } }
        Card {
            KeyHead(c.emails.joinToString(", "), cert?.let { "${it.subjectName()} · ${it.issuerName()}" }) {
                TrustChip(trust, c.notAfter)
                CryptoChip(tr("Valid until {date}", "date" to date(c.notAfter)))
            }
            Fingerprint(c.fingerprint)
            if (confirm == c.fingerprint) {
                WarningBox(tr("Without this certificate's key, mail encrypted to it can't be read on this device. Keep your .p12 file safe if you might need it."))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Btn(tr("Delete for good"), {
                        run(null) { CryptoStore.deleteSmimeOwn(account, c.fingerprint); CryptoMemory.forgetOpened(); confirm = null }
                    }, kind = Kind.DANGER, small = true, enabled = !busy)
                    Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                }
            } else Btn(tr("Delete"), { confirm = c.fingerprint }, kind = Kind.GHOST, small = true, enabled = !busy)
        }
    }

    H4(tr("Import your certificate"))
    Card {
        Btn(if (p12 != null) tr("File chosen") else tr("Certificate file (.p12, .pfx)"), {
            pick(arrayOf("application/x-pkcs12", "application/octet-stream", "*/*")) { p12 = it }
        }, kind = Kind.SECONDARY, small = true, icon = "upload")
        Field(password, { password = it }, placeholder = tr("The file's password"), password = true, modifier = Modifier.padding(vertical = 6.dp))
        Btn(tr("Import"), {
            val data = p12 ?: return@Btn
            val pw = password
            run(tr("Certificate imported.")) { CryptoSend.importIdentity(account, data, pw); p12 = null; password = "" }
        }, enabled = !busy && p12 != null)
    }

    Label(tr("Other people's S/MIME certificates"))
    Hint(tr("When someone sends you a signed S/MIME message, their certificate is kept here, so you can encrypt to them."))
    if (people.isEmpty()) Empty(tr("No certificates yet."))
    people.forEach { p ->
        val cert = remember(p.cert) { p.certificate() }
        val trust = remember(p.cert) { cert?.let { SmimeTrust.of(it, emptyList()) } }
        Card {
            KeyHead(p.email, tr(SMIME_SOURCE[p.source] ?: "Imported")) {
                TrustChip(trust, p.notAfter)
                CryptoChip(tr("Details"), onClick = { expanded = if (expanded == p.email) null else p.email })
            }
            if (expanded == p.email) {
                cert?.let {
                    Text("${it.subjectName()} · ${tr("issued by {issuer}", "issuer" to it.issuerName())} · ${tr("Valid until {date}", "date" to date(p.notAfter))}",
                        color = tk.muted, fontSize = 13.sp)
                }
                Fingerprint(p.fingerprint)
                if (confirm == "cert:" + p.email) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Btn(tr("Delete for good"), { run(null) { CryptoStore.deleteCert(p.email); confirm = null } }, kind = Kind.DANGER, small = true, enabled = !busy)
                        Btn(tr("Cancel"), { confirm = null }, kind = Kind.SECONDARY, small = true)
                    }
                } else Btn(tr("Delete"), { confirm = "cert:" + p.email }, kind = Kind.GHOST, small = true, enabled = !busy)
            }
        }
    }

    H4(tr("Import someone's certificate"))
    Btn(tr("Certificate file (.cer, .crt, .pem)"), {
        pick(arrayOf("application/x-x509-ca-cert", "application/pkix-cert", "application/x-pem-file", "*/*")) { data ->
            run(tr("Certificate imported.")) { CryptoSend.importCert(data) }
        }
    }, kind = Kind.SECONDARY, small = true, icon = "upload", enabled = !busy)
}
