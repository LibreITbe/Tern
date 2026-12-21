package dev.tern.beta.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.tern.beta.TernApp
import dev.tern.beta.settings.StorageUse
import dev.tern.beta.sync.ConnState
import dev.tern.beta.ui.*
import dev.tern.core.jmap.*
import dev.tern.core.misc.*
import dev.tern.core.misc.ZoneRecord
import kotlinx.coroutines.*
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/*
 * Settings › Server: "My server" health (port of ServerHealth.svelte + src-tauri health.rs).
 * Read-only: the connection, the TLS certificate, what the session offers, Stalwart's
 * management data for administrators, and DNS checks (SPF / DKIM / DMARC / MX and, for
 * administrators, every domain's expected records) through a DNS-over-HTTPS resolver,
 * only when the user presses "Check DNS".
 */

private val FEATURES = listOf(
    "mail" to Cap.MAIL, "submission" to Cap.SUBMISSION, "calendars" to Cap.CALENDARS, "contacts" to Cap.CONTACTS,
    "files" to Cap.FILENODE, "sieve" to Cap.SIEVE, "vacation" to Cap.VACATION, "quota" to Cap.QUOTA, "mdn" to Cap.MDN,
    "sharing" to Cap.SHARE, "websocket" to "urn:ietf:params:jmap:websocket",
)
private val COMMON_SELECTORS = listOf("default", "mail", "dkim", "selector1", "selector2", "s1")
private const val MAX_DOMAINS = 20

private class Report(
    val checkedAt: Long,
    val server: String,
    val facts: SessionFacts,
    val tls: Finding,
    val cert: dev.tern.core.jmap.CertInfo?,
    val admin: AdminOverview?,
    val domain: String?,
)

private class OwnDns(val domain: String, val spf: Finding, val dkim: Finding, val dmarc: Finding, val mx: Finding, val selectors: List<String>)
private class RecordCheck(val record: ZoneRecord, val live: List<String>, val status: Match, val level: Level, val error: String?)
private class DnsReport(val checkedAt: Long, val own: OwnDns?, val domains: Map<String, List<RecordCheck>>)

private fun now() = System.currentTimeMillis() / 1000

private fun featureName(id: String) = when (id) {
    "mail" -> tr("Mail"); "submission" -> tr("Sending"); "calendars" -> tr("Calendars"); "contacts" -> tr("Contacts")
    "files" -> tr("Files"); "sieve" -> tr("Filters"); "vacation" -> tr("Out of office"); "quota" -> tr("Storage quota")
    "mdn" -> tr("Read receipts"); "sharing" -> tr("Sharing"); "websocket" -> tr("WebSocket push"); else -> id
}

private fun purposeName(p: String) = when (p) {
    "mx" -> tr("Mail delivery (MX)"); "spf" -> "SPF"; "dkim" -> "DKIM"; "dmarc" -> "DMARC"; "mtaSts" -> "MTA-STS"
    "tlsRpt" -> tr("TLS reports"); "srv" -> tr("Service discovery (SRV)"); "autoconfig" -> tr("Automatic setup"); else -> tr("Other")
}

private fun managementName(kind: String) = when (kind) {
    "Manual" -> tr("Manual"); "Automatic" -> tr("Automatic"); "" -> tr("Not set"); else -> kind
}

private fun fileSize(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "$bytes B" else String.format(I18n.locale, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
}

/** A short sentence for a finding (health.svelte.ts `findingText`). */
private fun findingText(f: Finding): String {
    val n = f.detail?.toIntOrNull() ?: 0
    return when (f.code) {
        "certNone" -> tr("No TLS (a local test server over plain http)")
        "certValid" -> tn("Valid for {n} more day", "Valid for {n} more days", n)
        "certExpiresSoon" -> if (n <= 0) tr("The certificate expires today") else tn("The certificate expires in {n} day", "The certificate expires in {n} days", n)
        "certExpired" -> tr("The certificate has expired")
        "certNotYetValid" -> tr("The certificate isn't valid yet (check the computer's clock)")
        "certError" -> tr("The secure connection failed")
        "storageOk" -> tr("{percent}% used", "percent" to (f.detail ?: ""))
        "storageAlmostFull" -> tr("Storage is almost full ({percent}% used)", "percent" to (f.detail ?: ""))
        "storageFull" -> tr("Storage is full ({percent}% used): new mail may be refused", "percent" to (f.detail ?: ""))
        "storageNoLimit" -> tr("No storage limit is set for this account")
        "queueEmpty" -> tr("Nothing waiting to be sent")
        "queueBusy" -> tn("{n} message waiting to be sent", "{n} messages waiting to be sent", n)
        "queueOld" -> tr("Messages have been waiting to be sent for more than a day")
        "queueRetrying" -> tn("Delivery to {n} recipient is being retried", "Delivery to {n} recipients is being retried", n)
        "queueBounced" -> tn("Delivery to {n} recipient failed", "Delivery to {n} recipients failed", n)
        "spfMissing" -> tr("No SPF record: other servers can't tell which servers may send for this domain")
        "spfMultiple" -> tr("Several SPF records: only one is allowed, so SPF fails")
        "spfPassAll" -> tr("SPF allows every server in the world to send for this domain (+all)")
        "spfNeutral" -> tr("SPF doesn't end in -all or ~all, so it doesn't reject other senders")
        "spfStrict" -> tr("SPF is set up and rejects other senders (-all)")
        "spfSoft" -> tr("SPF is set up and marks other senders as suspicious (~all)")
        "spfRedirect" -> tr("SPF is set up (delegated with redirect=)")
        "dmarcMissing" -> tr("No DMARC record: forged mail from this domain isn't refused")
        "dmarcMultiple" -> tr("Several DMARC records: receivers ignore them all")
        "dmarcMonitorOnly" -> tr("DMARC only monitors (p=none): forged mail is still delivered")
        "dmarcNoReports" -> tr("DMARC protects the domain but asks for no reports (rua=)")
        "dmarcPartial" -> tr("DMARC applies to only part of the mail (pct= below 100)")
        "dmarcGood" -> tr("DMARC refuses forged mail and asks for reports")
        "dkimFound" -> tr("DKIM key published")
        "dkimSomeMissing" -> tr("Some DKIM keys the server signs with aren't published")
        "dkimRevoked" -> tr("The DKIM key is published empty (revoked)")
        "dkimNoSelector" -> tr("No DKIM selector known to look up")
        "dkimMissing" -> tr("The DKIM key the server signs with isn't published")
        "dkimNotFound" -> tr("No DKIM key found under the usual names: enter the selector your server uses")
        "mxMissing" -> tr("No MX record: other servers may not find where to deliver mail")
        "mxNull" -> tr("The MX record says this domain accepts no mail")
        "mxOk" -> tr("Mail for this domain is delivered to the listed servers")
        "dnsError" -> tr("The DNS lookup failed")
        else -> f.code
    }
}

/** health.rs `storage_finding`: ≥ 95 % problem, ≥ 85 % warning. */
private fun storageFinding(u: StorageUse.Usage): Finding {
    val limit = u.limit?.takeIf { it > 0 } ?: return Finding(Level.INFO, "storageNoLimit")
    val share = u.used.toDouble() / limit
    val percent = Math.round(share * 100).toString()
    return when {
        share >= 0.95 -> Finding(Level.PROBLEM, "storageFull", percent)
        share >= 0.85 -> Finding(Level.WARNING, "storageAlmostFull", percent)
        else -> Finding(Level.OK, "storageOk", percent)
    }
}

private fun queueFinding(q: QueueSummary): Finding = when {
    q.permanentFailures > 0 -> Finding(Level.WARNING, "queueBounced", q.permanentFailures.toString())
    q.temporaryFailures > 0 -> Finding(Level.WARNING, "queueRetrying", q.temporaryFailures.toString())
    q.oldest != null && now() - q.oldest!! > 24 * 3600 -> Finding(Level.WARNING, "queueOld", q.messages.toString())
    q.messages > 0 -> Finding(Level.OK, "queueBusy", q.messages.toString())
    else -> Finding(Level.OK, "queueEmpty")
}

private fun domainOf(address: String?): String? =
    address?.substringAfterLast('@', "")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && validName(it) }

private suspend fun loadReport(key: String): Report {
    val row = TernApp.instance.db.accounts().get(key) ?: throw JmapException.Protocol("the account isn't connected")
    val (facts, admin) = online(key) { e ->
        val facts = e.client.sessionFacts()
        val admin = runCatching { e.client.adminOverview() }.getOrNull()
        facts to admin
    }
    var cert: dev.tern.core.jmap.CertInfo? = null
    val tls = try {
        cert = tlsCertificate(row.server)
        cert?.let { c -> checkCertificate(dev.tern.core.misc.CertInfo(c.issuer, c.subject, c.notBefore, c.notAfter), now()) }
            ?: Finding(Level.INFO, "certNone")
    } catch (e: Exception) {
        Finding(Level.PROBLEM, "certError", e.message)
    }
    val ids = TernApp.instance.db.mail().identities(key).mapNotNull {
        runCatching { TernJson.decodeFromString(dev.tern.core.model.Identity.serializer(), it.data) }.getOrNull()
    }
    val domain = domainOf(row.username) ?: ids.firstNotNullOfOrNull { domainOf(it.email) }
    return Report(now(), row.server, facts, tls, cert, admin, domain)
}

private val dohHttp: OkHttpClient by lazy {
    OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false).build()
}

/** One DNS-over-HTTPS lookup (desktop `health::lookup`). */
internal fun dohLookup(resolver: Resolver, name: String, type: RecordType): Result<List<String>> {
    val wire = resolver.wireFormat()
    val url = resolver.endpoint().toHttpUrl().newBuilder().apply {
        if (wire) addQueryParameter("dns", wireQuery(name, type))
        else addQueryParameter("name", name).addQueryParameter("type", type.typeName())
    }.build()
    val req = Request.Builder().url(url).header("accept", if (wire) "application/dns-message" else "application/dns-json").get().build()
    return try {
        dohHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return Result.failure(Exception("DNS lookup failed: HTTP ${resp.code}"))
            val bytes = resp.body.byteStream().readNBytesCompat(256 * 1024 + 1)
            if (bytes.size > 256 * 1024) return Result.failure(Exception("DNS lookup failed: answer too large"))
            if (wire) parseWire(bytes, type) else parseDoh(bytes, type)
        }
    } catch (e: java.io.IOException) {
        Result.failure(Exception("DNS lookup failed: ${e.message ?: "no connection"}"))
    }
}

private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

private fun toZone(r: dev.tern.core.jmap.ZoneRecord): ZoneRecord? =
    RecordType.parse(r.rtype)?.let { ZoneRecord(r.name.lowercase(), it, r.value) }

private suspend fun checkDns(key: String, report: Report, resolver: Resolver, typed: String): DnsReport {
    val domains = report.admin?.domains.orEmpty().filter { validName(it.name) }.take(MAX_DOMAINS)
        .map { d -> d.name.lowercase() to d.zone.mapNotNull(::toZone).filter { validName(it.name) } }
    val domain = report.domain
    val selectors = mutableListOf<String>()
    if (domain != null) {
        val suffix = "._domainkey.$domain"
        domains.forEach { (_, zone) -> zone.forEach { r -> if (r.name.endsWith(suffix)) selectors += r.name.removeSuffix(suffix) } }
        runCatching { online(key) { it.client.recentDkimSignatures() } }.getOrNull()?.let { selectors += dkimSelectors(it, domain) }
    }
    val s = typed.trim().lowercase()
    if (s.isNotEmpty()) {
        if (!validName(s) || s.contains("_domainkey")) throw JmapException.Protocol("not a valid DKIM selector")
        selectors += s
    }
    val known = selectors.isNotEmpty()
    val chosen = if (known) selectors.distinct() else COMMON_SELECTORS
    val wanted = mutableListOf<Pair<String, RecordType>>()
    if (domain != null) {
        wanted += domain to RecordType.TXT
        wanted += "_dmarc.$domain" to RecordType.TXT
        wanted += domain to RecordType.MX
        chosen.forEach { wanted += "$it._domainkey.$domain" to RecordType.TXT }
    }
    domains.forEach { (_, zone) -> zone.forEach { wanted += it.name to it.rtype } }
    val found: Map<Pair<String, RecordType>, Result<List<String>>> = coroutineScope {
        val sem = kotlinx.coroutines.sync.Semaphore(6)
        wanted.distinct().map { w -> async(Dispatchers.IO) { sem.acquire(); try { w to dohLookup(resolver, w.first, w.second) } finally { sem.release() } } }
            .awaitAll().toMap()
    }
    val own = domain?.let { d ->
        fun judged(r: Result<List<String>>?, f: (List<String>) -> Finding): Finding = when {
            r == null -> Finding(Level.WARNING, "dnsError")
            r.isSuccess -> f(r.getOrThrow())
            else -> Finding(Level.WARNING, "dnsError", r.exceptionOrNull()?.message)
        }
        val dkimFound = mutableListOf<Pair<String, List<String>>>()
        var dkimError: String? = null
        chosen.forEach { sel ->
            found["$sel._domainkey.$d" to RecordType.TXT]?.let { r ->
                r.onSuccess { dkimFound += sel to it }.onFailure { dkimError = it.message }
            }
        }
        val dkim = if (dkimError != null && dkimFound.isEmpty()) Finding(Level.WARNING, "dnsError", dkimError) else checkDkim(dkimFound, known)
        OwnDns(d, judged(found[d to RecordType.TXT], ::checkSpf), dkim, judged(found["_dmarc.$d" to RecordType.TXT], ::checkDmarc),
            judged(found[d to RecordType.MX], ::checkMx), if (known) chosen else emptyList())
    }
    val checks = domains.associate { (name, zone) ->
        name to zone.map { r ->
            val live = found[r.name to r.rtype]
            val err = live?.exceptionOrNull()?.message ?: if (live == null) "DNS lookup failed" else null
            val list = live?.getOrNull().orEmpty()
            val status = if (err != null) Match.MISSING else compare(r, list)
            val level = when {
                err != null -> Level.WARNING
                status == Match.SAME -> Level.OK
                else -> importance(r)
            }
            RecordCheck(r, list, status, level, err)
        }
    }
    return DnsReport(now(), own, checks)
}

@Composable
private fun Dot(level: Level) {
    val tk = LocalTokens.current
    val c = when (level) {
        Level.OK -> tk.ok
        Level.WARNING -> Color(0xFFD97706)
        Level.PROBLEM -> tk.danger
        Level.INFO -> tk.muted
    }
    val name = when (level) {
        Level.OK -> tr("OK"); Level.WARNING -> tr("Warning"); Level.PROBLEM -> tr("Problem"); Level.INFO -> tr("Information")
    }
    Box(Modifier.padding(top = 5.dp, end = 10.dp).size(10.dp).clip(CircleShape).background(c).semantics { contentDescription = name })
}

/** A health row: name on top (phone), a status dot and the value. */
@Composable
private fun HealthRow(label: String, level: Level?, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(label, color = tk.fg, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 3.dp))
        Row {
            level?.let { Dot(it) }
            Column(Modifier.weight(1f), content = content)
        }
    }
    HorizontalDivider(color = tk.border.copy(alpha = 0.7f))
}

@Composable
private fun Muted(text: String) = Text(text, color = LocalTokens.current.muted, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Code(text: String) = Text(text, color = LocalTokens.current.fg, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
    modifier = Modifier.padding(top = 2.dp))

@Composable
fun ServerPage(nav: Nav) {
    val accounts = ownAccounts()
    var key by rememberAccount(accounts)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val statuses by TernApp.instance.accounts.status.collectAsState()
    var report by remember { mutableStateOf<Report?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var resolver by remember { mutableStateOf(Resolver.DEFAULT) }
    var selector by remember { mutableStateOf("") }
    var dns by remember { mutableStateOf<DnsReport?>(null) }
    var dnsBusy by remember { mutableStateOf(false) }
    var dnsError by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<String?>(null) }
    var again by remember { mutableIntStateOf(0) }
    // Storage: null = not known yet; loading until the first answer.
    var storage by remember { mutableStateOf<StorageUse.Usage?>(null) }

    LaunchedEffect(key, again) {
        val k = key ?: return@LaunchedEffect
        busy = true; error = null
        try { report = loadReport(k) } catch (e: Exception) { error = errorText(e) } finally { busy = false }
    }
    LaunchedEffect(key, again) {
        val k = key ?: return@LaunchedEffect
        storage = StorageUse.cached(k)
        storage = StorageUse.of(k) ?: storage
    }
    LaunchedEffect(copied) { if (copied != null) { delay(2000); copied = null } }

    PageColumn {
        if (accounts.isEmpty()) {
            Hint(tr("Add an account to see how its server is doing."))
            return@PageColumn
        }
        Hint(tr("How your mail server is doing, for people who run their own. Tern only reads; nothing on the server is changed."))
        AccountPicker(accounts, key) { key = it; report = null; dns = null; dnsError = null }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(if (busy) tr("Checking…") else tr("Check again"), { again++ }, kind = Kind.SECONDARY, enabled = !busy, icon = "refresh")
            report?.let { Muted(tr("Checked {when}", "when" to fmtDateTime(it.checkedAt))) }
        }
        ErrorLine(error)
        val r = report
        if (r == null) {
            if (busy) Hint(tr("Checking…"), Modifier.padding(top = 10.dp))
            return@PageColumn
        }
        val st = statuses[key]

        Label(tr("Connection"))
        HealthRow(tr("Server"), when (st?.state) { ConnState.ONLINE -> Level.OK; ConnState.OFFLINE -> Level.PROBLEM; ConnState.AUTH_FAILED -> Level.WARNING; else -> Level.INFO }) {
            Code(r.server)
            Muted(when (st?.state) {
                null, ConnState.CONNECTING -> tr("Connecting…")
                ConnState.OFFLINE -> tr("Offline: {reason}", "reason" to translateMessage(st.message ?: ""))
                ConnState.AUTH_FAILED -> tr("Not connected")
                ConnState.ONLINE -> tr("Connected")
            })
        }
        HealthRow(tr("Live updates"), if (st?.state == ConnState.ONLINE) Level.OK else Level.WARNING) {
            Text(if (st?.state == ConnState.ONLINE) tr("On: new mail appears at once") else tr("Off while not connected"), color = LocalTokens.current.fg)
            if (r.facts.websocketPush) Muted(tr("The server also offers push over WebSocket."))
        }
        HealthRow(tr("Last sync"), null) {
            Text(key?.let(StorageUse::lastSync)?.let(::fmtDateTime) ?: tr("Not since the app started"), color = LocalTokens.current.fg)
        }
        HealthRow(tr("Server software"), null) {
            Text(r.facts.software ?: tr("Not named by the server"), color = LocalTokens.current.fg)
            Muted(tr("The server doesn't publish its version number."))
        }
        HealthRow(tr("Features"), null) {
            FEATURES.forEach { (id, cap) ->
                val on = cap in r.facts.capabilities
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                    TernIcon(if (on) "check" else "close", if (on) tr("available") else tr("not available"), size = 14.dp,
                        tint = if (on) LocalTokens.current.ok else LocalTokens.current.faint)
                    Spacer(Modifier.width(6.dp))
                    Text(featureName(id), color = if (on) LocalTokens.current.fg else LocalTokens.current.muted, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        Label(tr("Certificate"))
        HealthRow(tr("TLS certificate"), r.tls.level) {
            Text(findingText(r.tls), color = LocalTokens.current.fg)
            r.cert?.let { c ->
                val day = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.LONG).withLocale(I18n.locale)
                    .format(java.time.Instant.ofEpochSecond(c.notAfter).atZone(java.time.ZoneId.systemDefault()))
                Muted(tr("Issued by {issuer} for {name}, valid until {date}", "issuer" to c.issuer.ifBlank { "?" }, "name" to c.subject.ifBlank { "?" }, "date" to day))
            } ?: run { if (r.tls.code == "certError") r.tls.detail?.let { Muted(translateMessage(it)) } }
        }

        Label(tr("Storage"))
        val use = storage
        val storageFinding = use?.let(::storageFinding)
        HealthRow(tr("Used"), if (use != null) storageFinding?.level ?: Level.INFO else null) {
            if (use == null) Muted(tr("Not known yet (connect first)"))
            else {
                Text(if (use.limit != null) tr("{used} of {limit}", "used" to fileSize(use.used), "limit" to fileSize(use.limit))
                    else tr("{usage} used", "usage" to fileSize(use.used)), color = LocalTokens.current.fg)
                storageFinding?.let { Muted(findingText(it)) }
            }
        }

        Label(tr("Mail authentication (DNS)"))
        Hint(listOfNotNull(
            r.domain?.let { tr("Checks SPF, DKIM, DMARC and MX of {domain} as other mail servers see them.", "domain" to it) },
            tr("Looking these up asks a public DNS resolver, which learns which domains you look up. Nothing is sent until you choose Check DNS."),
        ).joinToString(" "))
        LabeledRow(tr("Resolver")) {
            Segmented(listOf(Resolver.CLOUDFLARE to "Cloudflare", Resolver.QUAD9 to "Quad9", Resolver.GOOGLE to "Google"), resolver, { resolver = it })
        }
        if (r.domain != null) LabeledRow(tr("DKIM selector")) { Field(selector, { selector = it }, placeholder = tr("Optional, e.g. default")) }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(if (dnsBusy) tr("Looking up…") else tr("Check DNS"), {
                val k = key ?: return@Btn
                dnsBusy = true; dnsError = null
                scope.launch {
                    try { dns = checkDns(k, r, resolver, selector) } catch (e: Exception) { dnsError = errorText(e) } finally { dnsBusy = false }
                }
            }, enabled = !dnsBusy && (r.domain != null || r.admin != null), icon = "search")
            dns?.let { Muted(tr("Checked {when}", "when" to fmtDateTime(it.checkedAt))) }
        }
        ErrorLine(dnsError)
        dns?.own?.let { o ->
            listOf("SPF" to o.spf, "DKIM" to o.dkim, "DMARC" to o.dmarc, "MX" to o.mx).forEach { (name, f) ->
                HealthRow(name, f.level) {
                    Text(findingText(f), color = LocalTokens.current.fg)
                    f.detail?.let { Code(if (f.code == "dnsError") translateMessage(it) else it) }
                    if (name == "DKIM" && o.selectors.isNotEmpty()) Muted(tr("Selectors: {list}", "list" to o.selectors.joinToString(", ")))
                }
            }
        }

        r.admin?.let { a ->
            Label(tr("Server administration"))
            Hint(tr("You're signed in as an administrator, so Tern also reads the server's management data (it never changes it)."))
            val q = a.queue
            HealthRow(tr("Outgoing queue"), q?.let { queueFinding(it).level }) {
                if (q == null) Muted(tr("Not readable with this sign-in"))
                else {
                    Text(findingText(queueFinding(q)), color = LocalTokens.current.fg)
                    q.oldest?.let { Muted(tr("Oldest since {when}", "when" to fmtDateTime(it))) }
                    q.failing.forEach { f ->
                        Muted(tn("{domain}: {n} retry", "{domain}: {n} retries", f.retries.toInt(), "domain" to f.domain.ifBlank { "?" }) + (f.reason?.let { " · $it" } ?: ""))
                    }
                }
            }
            HealthRow(tr("Reports received"), null) {
                a.reports?.let { Text(tr("DMARC: {dmarc} · TLS: {tls} · Abuse: {arf}", "dmarc" to it.dmarc, "tls" to it.tls, "arf" to it.arf), color = LocalTokens.current.fg) }
                    ?: Muted(tr("Not readable with this sign-in"))
            }
            HealthRow(tr("Disk use"), null) {
                a.storage?.let {
                    Text(tn("{size} in {n} account", "{size} in {n} accounts", it.accounts.toInt(), "size" to fileSize(it.used)) + if (it.partial) "+" else "", color = LocalTokens.current.fg)
                } ?: Muted(tr("Not readable with this sign-in"))
            }
            a.domains.forEach { d ->
                val checked = dns?.domains?.get(d.name.lowercase())
                Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Text(d.name, fontWeight = FontWeight.SemiBold, color = LocalTokens.current.fg)
                    Muted(tr("Certificates: {mode} · DNS: {dns} · DKIM keys: {dkim}", "mode" to managementName(d.certificateManagement),
                        "dns" to managementName(d.dnsManagement), "dkim" to managementName(d.dkimManagement)))
                    if (checked == null) {
                        Muted(tn("The server expects {n} DNS record. Choose Check DNS to compare them with what the internet sees.",
                            "The server expects {n} DNS records. Choose Check DNS to compare them with what the internet sees.", d.zone.size))
                    } else checked.forEach { rc ->
                        Row(Modifier.padding(top = 8.dp)) {
                            Dot(rc.level)
                            Column(Modifier.weight(1f)) {
                                Text(purposeName(purpose(rc.record)), fontWeight = FontWeight.SemiBold, color = LocalTokens.current.fg, style = MaterialTheme.typography.bodyMedium)
                                Muted("${rc.record.rtype.typeName()} · ${rc.record.name}")
                                Muted(when {
                                    rc.error != null -> tr("Couldn't look it up") + " (" + translateMessage(rc.error) + ")"
                                    rc.status == Match.SAME -> tr("Matches")
                                    rc.status == Match.DIFFERENT -> tr("Different from what the server expects")
                                    else -> tr("Missing")
                                })
                                if (rc.status != Match.SAME) {
                                    Code(rc.record.value)
                                    Btn(if (copied == rc.record.value) tr("Copied") else tr("Copy"), { copyText(context, rc.record.value); copied = rc.record.value },
                                        kind = Kind.SECONDARY, small = true, icon = "copy", modifier = Modifier.padding(top = 4.dp))
                                    rc.live.forEach { l -> Muted(tr("Now in DNS:") + " " + l) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
