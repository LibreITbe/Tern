package dev.tern.beta.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.calendar.CalendarData
import dev.tern.beta.compose.Drafts
import dev.tern.beta.contacts.ContactStore
import dev.tern.beta.contacts.ContactsData
import dev.tern.beta.contacts.KIND_CONTACT
import dev.tern.beta.settings.Prefs
import dev.tern.beta.settings.pages.knownPeople
import dev.tern.beta.settings.pages.ownAddresses
import dev.tern.beta.settings.pages.saveRules
import dev.tern.beta.store.DraftRow
import dev.tern.beta.store.SettingRow
import dev.tern.beta.sync.EmailOp
import dev.tern.beta.sync.Target
import dev.tern.core.calendar.ParticipationStatus
import dev.tern.core.contact.Contact
import dev.tern.core.contact.ContactEntry
import dev.tern.core.contact.Label
import dev.tern.core.filters.Action
import dev.tern.core.filters.MaskedAddress
import dev.tern.core.filters.senderRule
import dev.tern.core.filters.tagOf
import dev.tern.core.jmap.Cap
import dev.tern.core.jmap.Hold
import dev.tern.core.jmap.JmapException
import dev.tern.core.jmap.MaskedEmail
import dev.tern.core.jmap.OutgoingMessage
import dev.tern.core.jmap.Receipt
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.cancelSend
import dev.tern.core.jmap.declineReceipt
import dev.tern.core.jmap.emailsFrom
import dev.tern.core.jmap.findByMessageId
import dev.tern.core.jmap.loadFilters
import dev.tern.core.jmap.maskedEmails
import dev.tern.core.jmap.parseReceipt
import dev.tern.core.jmap.pendingSubmissions
import dev.tern.core.jmap.saveFiltersWith
import dev.tern.core.jmap.send
import dev.tern.core.jmap.sendReceipt
import dev.tern.core.jmap.setMaskedEnabled
import dev.tern.core.mail.Bounce
import dev.tern.core.mail.BounceReason
import dev.tern.core.mail.FOLLOW_UP
import dev.tern.core.mail.UnsubscribeMethod
import dev.tern.core.mail.isAutomatedSender
import dev.tern.core.mail.oneTimeCode
import dev.tern.core.mail.parseBounce
import dev.tern.core.mail.returnedHeaders
import dev.tern.core.mail.unsubscribeMethod
import dev.tern.core.misc.CardKind
import dev.tern.core.misc.SmartCard
import dev.tern.core.misc.shopOrders
import dev.tern.core.misc.signatureDetails
import dev.tern.core.misc.smartCards
import dev.tern.core.model.Address
import dev.tern.core.model.Attachment
import dev.tern.core.model.BodyPart
import dev.tern.core.model.FullEmail
import dev.tern.core.render.htmlToText
import dev.tern.core.settings.ReceiptPolicy
import dev.tern.core.text.DateMention
import dev.tern.core.text.findDates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.TimeUnit

/*
 * The reader's notices (Reader.svelte, "Reader notices" in CLAUDE.md), in four layers between
 * the header and the body: 1. warnings, 2. things to decide, 3. about the content, 4. quiet
 * grey lines. What they show is worked out like `render_email` in src-tauri/src/mail.rs.
 */

/** The app shell's Nav, for screens that are not handed one (the reader). */
val LocalNav = staticCompositionLocalOf<Nav?> { null }

/** A new event to prefill in the calendar's editor ("Add to calendar"). Times in unix seconds. */
data class EventHint(val title: String, val description: String, val start: Long, val end: Long?, val allDay: Boolean, val location: String = "")

/** Requests other modules pick up when they are shown. */
object ShellRequests {
    val event = MutableStateFlow<EventHint?>(null)
    /** (account, contact id) to open in Contacts. */
    val contact = MutableStateFlow<Pair<String, String>?>(null)
}

// --- what a message offers (port of render_email's EmailView fields) ---

/** What the sender's signature adds to their contact in this account (`SignatureOffer`). */
data class SignatureOffer(val contact: Contact?, val phones: List<ContactEntry>, val title: String?, val organization: String?)

class MessageFacts(
    val text: String,
    val fromMe: Boolean,
    val shared: Boolean,
    /** Roles of the folders the email is in. */
    val roles: Set<String>,
    val inboxId: String?,
    val code: String?,
    val dates: List<DateMention>,
    val cards: List<SmartCard>,
    val receiptRequested: Address?,
    val maskedTag: String?,
    /** Other To/Cc addresses (checked against Stalwart's masked addresses). */
    val maybeMasked: List<String>,
    val signature: SignatureOffer?,
    val unsubscribe: UnsubscribeMethod?,
    val followUp: Boolean,
    /** Account to add the sender to (this one if it has contacts, else the first that has). */
    val contactAccount: String?,
    /** The sender's contact in any account. */
    val senderContact: Pair<String, Contact>?,
) {
    val inScheduled get() = "scheduled" in roles
    val inDrafts get() = "drafts" in roles
    val inJunk get() = "junk" in roles
}

private val DELIVERY_STATUS = setOf("message/delivery-status", "message/global-delivery-status")
private val RETURNED = setOf("message/rfc822", "message/global", "text/rfc822-headers", "message/global-headers")

fun isReportPart(mime: String) = mime.lowercase() in DELIVERY_STATUS || mime.lowercase() in RETURNED

/** The message's text (HTML parts as text), as the Rust side reads it. */
fun bodyText(e: FullEmail): String = e.body.joinToString("\n") { p ->
    when (p) {
        is BodyPart.Html -> runCatching { htmlToText(p.html) }.getOrDefault("")
        is BodyPart.Text -> p.text
        else -> ""
    }
}

private fun tail9(p: String): String = p.filter { it.isDigit() }.takeLast(9)

private suspend fun contactsOf(account: String): List<Contact> =
    TernApp.instance.db.objects().list(account, KIND_CONTACT).filter { !it.deleted }.map { ContactStore.view(it) }.filter { !it.isGroup }

suspend fun messageFacts(account: String, e: FullEmail, failedCheck: Boolean): MessageFacts = withContext(Dispatchers.Default) {
    val app = TernApp.instance
    val db = app.db
    val accounts = db.accounts().list()
    val acc = accounts.firstOrNull { it.key == account }
    val shared = acc?.sharedFrom != null
    val boxes = db.mail().mailboxes(account).first()
    val roles = boxes.filter { it.id in e.mailboxIds }.mapNotNull { it.role }.toSet()
    val inbox = boxes.firstOrNull { it.role == "inbox" }?.id
    val text = bodyText(e)
    val code = oneTimeCode(e.subject, text)
    val now = System.currentTimeMillis() / 1000
    val sent = e.sentAt ?: e.receivedAt
    // Not for one-time codes (their "valid until" times aren't plans).
    val dates = if (code == null) runCatching { findDates(text, sent, now, 3) }.getOrDefault(emptyList()) else emptyList()
    val htmls = e.body.filterIsInstance<BodyPart.Html>().map { it.html }
    var cards = htmls.flatMap { runCatching { smartCards(it) }.getOrDefault(emptyList()) }.take(6)
    // Shops without schema.org data (Amazon), not when the sender check failed.
    val sender = e.from.firstOrNull()
    if (cards.isEmpty() && !failedCheck && sender != null) {
        val html = htmls.joinToString("\n")
        cards = runCatching { shopOrders(sender.email, e.subject, htmlToText(html), html).map { it.card } }.getOrDefault(emptyList())
    }
    val identities = runCatching { Drafts.identities(acc?.sharedFrom ?: account) }.getOrDefault(emptyList())
    val own = runCatching { Drafts.ownAddresses() }.getOrDefault(emptySet())
    val fromMe = e.from.any { it.email.lowercase() in own }
    val receiptRequested = e.receiptTo.firstOrNull()?.takeIf { !e.mdnSent && !fromMe && !shared && e.id !in Receipts.answered }
    val toCc = e.to + e.cc
    val maskedTag = if (fromMe) null else toCc.firstNotNullOfOrNull { a -> identities.firstNotNullOfOrNull { i -> tagOf(a.email, i.email) } }
    val maybeMasked = if (fromMe || shared) emptyList() else toCc.map { it.email.lowercase() }.filter { it !in own }
    // The list cache knows the unsubscribe headers and the follow-up mark.
    val summary = db.mail().email(account, e.id)?.let { app.accounts.store.summaryOf(it) }
    val unsubscribe = (summary?.unsubscribe ?: dev.tern.core.mail.unsubscribeInfo(e.listHeaders))?.let { unsubscribeMethod(it) }
    val followUp = summary?.followUp ?: e.has(FOLLOW_UP)
    // Contacts: the account that takes new ones, and the sender's card anywhere.
    val contactsHere = acc != null && !shared && acc.capabilities.contains(Cap.CONTACTS)
    val contactAccount = if (contactsHere) account else accounts.firstOrNull { it.sharedFrom == null && it.capabilities.contains(Cap.CONTACTS) }?.key
    var senderContact: Pair<String, Contact>? = null
    if (sender != null) {
        val ordered = accounts.filter { it.sharedFrom == null }.sortedBy { if (it.key == account) 0 else 1 }
        for (a in ordered) {
            val c = contactsOf(a.key).firstOrNull { c -> c.emails.any { it.value.equals(sender.email, true) } } ?: continue
            senderContact = a.key to c
            break
        }
    }
    val signature = if (sender != null && contactsHere && !fromMe && !isAutomatedSender(sender.email) && unsubscribe == null) {
        val found = runCatching { signatureDetails(text, sender.name, sender.email) }.getOrNull()
        if (found == null || found.isEmpty()) null else {
            val contact = senderContact?.takeIf { it.first == account }?.second
            val known = contact?.phones.orEmpty().map { tail9(it.value) }
            val offer = SignatureOffer(
                contact = contact,
                phones = found.phones.filter { tail9(it.number) !in known }.map { ContactEntry(null, it.number, Label.valueOf(it.label.name)) },
                title = found.title?.takeIf { contact == null || contact.title.isBlank() },
                organization = found.organization?.takeIf { contact == null || contact.organization.isBlank() },
            )
            if (offer.phones.isEmpty() && offer.title == null && offer.organization == null) null else offer
        }
    } else null
    MessageFacts(
        text, fromMe, shared, roles, inbox, code, dates, cards, receiptRequested, maskedTag, maybeMasked,
        signature, unsubscribe, followUp, contactAccount, senderContact,
    )
}

/** A bounce: its delivery-status part, the returned message's headers, and (online) the original. */
suspend fun bounceOf(account: String, e: FullEmail, text: String): Bounce? {
    val part = e.attachments.firstOrNull { it.mimeType.lowercase() in DELIVERY_STATUS && it.size <= 64 * 1024 } ?: return null
    val engine = TernApp.instance.accounts.engine(account) ?: return null
    val status = runCatching { engine.blob(part.blobId, "status", part.mimeType) }.getOrNull() ?: return null
    val recipients = parseBounce(String(status, Charsets.UTF_8), text)
    if (recipients.isEmpty()) return null
    var bounce = Bounce(recipients = recipients)
    e.attachments.firstOrNull { it.mimeType.lowercase() in RETURNED && it.size <= 25L * 1024 * 1024 }?.let { r ->
        runCatching { engine.blob(r.blobId, "message", r.mimeType) }.getOrNull()?.let { raw ->
            val (id, subject) = returnedHeaders(String(raw, 0, minOf(raw.size, 64 * 1024), Charsets.UTF_8))
            bounce = bounce.copy(originalMessageId = id, originalSubject = subject)
        }
    }
    val id = bounce.originalMessageId
    val subject = bounce.originalSubject
    if (id != null && subject != null) {
        val found = withTimeoutOrNull(5000) { runCatching { engine.client.findByMessageId(subject, id) }.getOrNull() }
        if (found != null) bounce = bounce.copy(originalEmailId = found.first, originalThreadId = found.second)
    }
    return bounce
}

// --- read receipts ---

object Receipts {
    /** Answered here (the list cache learns `$mdnsent` with the next sync). */
    val answered: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** Send or decline a receipt, then mark the cached body (port of receipts.rs `answer`). */
    suspend fun answer(account: String, e: FullEmail, send: Boolean) {
        val app = TernApp.instance
        val engine = app.accounts.engine(account) ?: throw JmapException.Network("you're offline")
        if (send) {
            val ids = Drafts.identities(account)
            val to = (e.to + e.cc).map { it.email.lowercase() }
            val identity = ids.firstOrNull { it.email.lowercase() in to } ?: ids.firstOrNull() ?: throw JmapException.Rejected("refused", "no sending address")
            engine.client.sendReceipt(e.id, identity.id, e.subject)
        } else engine.client.declineReceipt(e.id)
        answered += e.id
        runCatching { app.accounts.store.putBody(account, e.copy(keywords = (e.keywords + "\$mdnsent").distinct())) }
    }
}

// --- masked addresses (cached per account for offline) ---

@Serializable
private data class MaskedCacheData(val tags: List<MaskedAddress> = emptyList(), val server: List<MaskedEmail> = emptyList())

object MaskedCache {
    private val fetched = mutableMapOf<String, Long>()
    private fun key(account: String) = "masked:$account"

    private suspend fun stored(account: String): MaskedCacheData =
        TernApp.instance.db.settings().get(key(account))?.let { runCatching { TernJson.decodeFromString<MaskedCacheData>(it) }.getOrNull() } ?: MaskedCacheData()

    /** The +tag notes and Stalwart's masked addresses; refreshed online at most every 10 minutes. */
    suspend fun lists(account: String, force: Boolean = false): Pair<List<MaskedAddress>, List<MaskedEmail>> {
        val now = System.currentTimeMillis()
        val due = force || now - (synchronized(fetched) { fetched[account] } ?: 0L) > 10 * 60_000
        val engine = TernApp.instance.accounts.engine(account)
        if (due && engine != null) {
            synchronized(fetched) { fetched[account] = now }
            runCatching {
                val c = engine.client
                val tags = runCatching { c.loadFilters().filters.masked }.getOrDefault(emptyList())
                val server = if (c.session?.has(Cap.STALWART) == true) runCatching { c.maskedEmails() }.getOrDefault(emptyList()) else emptyList()
                val data = MaskedCacheData(tags, server)
                TernApp.instance.db.settings().put(SettingRow(key(account), TernJson.encodeToString(MaskedCacheData.serializer(), data)))
            }
        }
        val s = stored(account)
        return s.tags to s.server
    }

    suspend fun switchOffTag(account: String, tag: String) {
        TernApp.instance.accounts.withEngine(account) { e ->
            val f = e.client.loadFilters().filters
            e.client.saveFiltersWith(f.copy(masked = f.masked.map { if (it.tag == tag) it.copy(blocked = true) else it }), ownAddresses(account, e), knownPeople(account))
        }
        lists(account, force = true)
    }

    suspend fun switchOffServer(account: String, id: String) {
        TernApp.instance.accounts.withEngine(account) { e -> e.client.setMaskedEnabled(id, false) }
        lists(account, force = true)
    }
}

// --- unsubscribe (port of src-tauri/src/unsubscribe.rs) ---

object Unsubscribing {
    private val http by lazy {
        okhttp3.OkHttpClient.Builder()
            .callTimeout(15, TimeUnit.SECONDS).connectTimeout(8, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .build()
    }

    /** RFC 8058 one-click: POST `List-Unsubscribe=One-Click` (https only, no redirects, no cookies). */
    private suspend fun postOneClick(url: String) = withContext(Dispatchers.IO) {
        val u = url.toHttpUrlOrNull() ?: throw JmapException.Rejected("refused", "not a valid unsubscribe link")
        if (u.scheme != "https") throw JmapException.Rejected("refused", "one-click unsubscribe needs an https link")
        val req = okhttp3.Request.Builder().url(u)
            .post("List-Unsubscribe=One-Click".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val code = try {
            http.newCall(req).execute().use { it.code }
        } catch (e: java.io.IOException) {
            throw JmapException.Network("the list's server didn't answer: " + if (e is java.io.InterruptedIOException) "timeout" else "no connection")
        }
        if (code !in 200..399) throw JmapException.Rejected("refused", "the list's server refused to unsubscribe: $code")
    }

    /** Returns true when only a page was opened (the user finishes there). */
    suspend fun run(context: Context, account: String, e: FullEmail, method: UnsubscribeMethod): Boolean = when (method) {
        is UnsubscribeMethod.OneClick -> { postOneClick(method.url); false }
        is UnsubscribeMethod.OpenPage -> {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(method.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }
        is UnsubscribeMethod.Mailto -> {
            val engine = TernApp.instance.accounts.engine(account) ?: throw JmapException.Network("you're offline")
            val ids = Drafts.identities(account)
            val received = (e.to + e.cc).map { it.email.lowercase() }
            val identity = ids.firstOrNull { it.email.lowercase() in received } ?: ids.firstOrNull()
                ?: throw JmapException.Rejected("refused", "no sending address")
            val html = "<p>" + method.body.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>") + "</p>"
            val msg = OutgoingMessage(
                from = Address(identity.name.ifBlank { null }, identity.email), to = listOf(Address(null, method.to)),
                subject = method.subject, html = html, text = method.body,
            )
            engine.client.send(msg, identity.id, null, Hold.Now)
            false
        }
    }
}

// --- the look: `.banner`, `.quiet-line`, buttons ---

enum class Tone { ACCENT, DANGER, WARNING }

private val AMBER = Color(0xFFD97706)

/** Reader.svelte `.banner` (accent-soft), `.banner.danger` and `.banner.warning`. */
@Composable
fun Banner(icon: String?, tone: Tone = Tone.ACCENT, actions: (@Composable FlowRowScope.() -> Unit)? = null, text: @Composable () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    val (bg, edge, iconTint) = when (tone) {
        Tone.ACCENT -> Triple(tk.accentSoft, Color.Transparent, tk.accent)
        Tone.DANGER -> Triple(lerp(tk.surface, tk.danger, 0.10f), lerp(tk.border, tk.danger, 0.45f), tk.danger)
        Tone.WARNING -> Triple(lerp(tk.surface, AMBER, 0.12f), lerp(tk.border, AMBER, 0.5f), AMBER)
    }
    Row(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.8.rem).fillMaxWidth().clip(shape).background(bg)
            .border(1.dp, edge, shape).padding(horizontal = 0.8.rem, vertical = 0.5.rem),
        horizontalArrangement = Arrangement.spacedBy(0.5.rem), verticalAlignment = Alignment.Top,
    ) {
        if (icon != null) TernIcon(icon, null, size = 18.dp, tint = iconTint, modifier = Modifier.padding(top = 1.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.45.rem)) {
            ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(fontSize = 0.87.remSp, lineHeight = 1.25.remSp, color = tk.fg)) { text() }
            if (actions != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) { actions() }
        }
    }
}

/** `button.small` (primary, secondary, ghost, danger). */
@Composable
fun SmallButton(text: String, kind: String = "primary", icon: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    val base = Modifier.clip(shape)
    val styled = when (kind) {
        "primary" -> base.background(primaryBrush())
        "danger" -> base.background(tk.danger)
        "ghost" -> base
        else -> base.background(tk.surface).border(1.dp, tk.border, shape)
    }
    val fg = when (kind) { "primary", "danger" -> Color.White; "ghost" -> tk.muted; else -> tk.fg }
    Row(
        styled.clickable(enabled = enabled, onClick = onClick).padding(horizontal = 0.6.rem, vertical = 0.3.rem),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.35.rem),
    ) {
        icon?.let { TernIcon(it, null, size = 14.dp, tint = fg) }
        Text(text, color = if (enabled) fg else fg.copy(alpha = 0.55f), fontSize = 0.82.remSp, fontWeight = if (kind == "primary" || kind == "danger") FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** `.quiet-line`: one grey line with an icon and optional small buttons. */
@Composable
fun QuietLine(icon: String, text: String, error: String? = null, buttons: @Composable RowScope.() -> Unit = {}) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.45.rem).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.45.rem),
    ) {
        TernIcon(icon, null, size = 15.dp, tint = tk.muted)
        Column(Modifier.weight(1f)) {
            Text(text, color = tk.muted, fontSize = 0.84.remSp, lineHeight = 1.2.remSp)
            if (error != null) Text(error, color = tk.danger, fontSize = 0.8.remSp)
        }
        buttons()
    }
}

// --- layer 1: warnings ---

/** `.banner.warning`: links that don't go where they say (when the sender check didn't fail). */
@Composable
fun LinkWarningBanner() {
    Banner("shieldAlert", Tone.WARNING) {
        Text(androidx.compose.ui.text.buildAnnotatedString {
            pushStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold)); append(tr("This message has links that don't go where they say.")); pop()
            append(" ")
            append(tr("They're marked with the site they really open. Don't enter passwords or payment details there."))
        })
    }
}

/** Saving a program, script or macro document is confirmed first. */
@Composable
fun RiskyBanner(name: String?, onSave: () -> Unit, onCancel: () -> Unit) {
    Banner("shieldAlert", Tone.DANGER, actions = {
        SmallButton(tr("Save anyway"), "danger", onClick = onSave)
        SmallButton(tr("Cancel"), "secondary", onClick = onCancel)
    }) {
        Text(tr("{name} can run programs. Only save it if you were expecting it from this sender.", "name" to (name ?: tr("attachment"))))
    }
}

// --- remote images (layer 2) and trackers (layer 4), from the rendered body ---

@Composable
fun RemoteImagesBanner(state: BodyState) {
    val d = state.doc ?: return
    if (d.remoteBlocked <= 0 || state.allowed) return
    val scope = rememberCoroutineScope()
    val saved = TernApp.instance.db.settings()
    val sender = state.e.from.firstOrNull()?.email
    Banner(null, actions = {
        SmallButton(tr("Load images"), "secondary") { scope.launch { saved.put(SettingRow("remote:message:${state.e.id}", "1")); state.allowed = true } }
        if (sender != null) SmallButton(tr("Always from {sender}", "sender" to sender), "secondary") {
            scope.launch { saved.put(SettingRow("remote:sender:${sender.lowercase()}", "1")); state.allowed = true }
        }
    }) {
        Text(tn("{n} remote image was blocked to protect your privacy.", "{n} remote images were blocked to protect your privacy.", d.remoteBlocked))
    }
}

@Composable
fun TrackersLine(state: BodyState) {
    val t = state.doc?.trackers.orEmpty()
    if (t.isEmpty()) return
    val names = t.take(3).joinToString(", ") + if (t.size > 3) "…" else ""
    QuietLine("shieldCheck", tn("Blocked a tracker from {names}: the sender can't see that you opened this.",
        "Blocked {n} trackers from {names}: the sender can't see that you opened this.", t.size, "names" to names))
}

// --- the notices of one message ---

/** Per-message state of the notices (kept while the message is shown). */
class NoticeState {
    var facts by mutableStateOf<MessageFacts?>(null)
    var bounce by mutableStateOf<Bounce?>(null)
    var invite by mutableStateOf<CalendarData.Invitation?>(null)
    var inviteBlob by mutableStateOf<String?>(null)
    var receipt by mutableStateOf<Receipt?>(null)
    var askReceipt by mutableStateOf(false)
    var sendAt by mutableStateOf<Long?>(null)
    var followUpDone by mutableStateOf(false)
    /** null, "confirm", "busy", "opened", "done", "cleaned". */
    var unsub by mutableStateOf<String?>(null)
    var signatureDone by mutableStateOf(false)
    var masked by mutableStateOf<Pair<List<MaskedAddress>, List<MaskedEmail>>?>(null)
    var busy by mutableStateOf(false)
    var codeCopied by mutableStateOf(false)
}

/** Works out the notices of `e` (as shown: decrypted when it was). */
@Composable
fun rememberNotices(account: String, e: FullEmail, failedCheck: Boolean, active: Boolean = true): NoticeState {
    val s = remember(e.id) { NoticeState() }
    // Only for expanded messages (collapsed ones show none), once per version of the message.
    var doneFor by remember(e.id) { mutableStateOf<FullEmail?>(null) }
    LaunchedEffect(e, active) {
        if (!active || doneFor === e) return@LaunchedEffect
        val f = runCatching { messageFacts(account, e, failedCheck) }.getOrNull() ?: return@LaunchedEffect
        s.facts = f
        doneFor = e
        // Read receipts: asked for (answered per settings), or one that came back.
        if (f.receiptRequested != null) {
            when (Prefs.current.readReceipts) {
                ReceiptPolicy.ASK -> s.askReceipt = true
                // Never answer automatically for junk: that would confirm the address to a spammer.
                ReceiptPolicy.ALWAYS -> if (f.inJunk) s.askReceipt = true else launch { runCatching { Receipts.answer(account, e, true) } }
                ReceiptPolicy.NEVER -> launch { runCatching { Receipts.answer(account, e, false) } }
            }
        }
        val engine = TernApp.instance.accounts.engine(account)
        if (e.isReceipt && e.blobId != null && engine != null) launch { s.receipt = runCatching { engine.client.parseReceipt(e.blobId!!) }.getOrNull() }
        if (f.inScheduled && engine != null) launch {
            s.sendAt = runCatching { engine.client.pendingSubmissions(e.id).firstOrNull()?.second }.getOrNull()
        }
        // An invitation (calendar attachment); needs the server to read it.
        val ics = e.attachments.firstOrNull { it.mimeType == "text/calendar" || it.mimeType == "application/ics" || it.name?.lowercase()?.endsWith(".ics") == true }
        if (ics != null && !f.shared) launch {
            s.inviteBlob = ics.blobId
            s.invite = runCatching { CalendarData.parseInvitation(account, ics.blobId) }.getOrNull()
        }
        launch { s.bounce = runCatching { bounceOf(account, e, f.text) }.getOrNull() }
        if (f.maskedTag != null || f.maybeMasked.isNotEmpty()) launch { s.masked = runCatching { MaskedCache.lists(account) }.getOrNull() }
    }
    return s
}

private fun fmt(unix: Long, style: DateTimeFormatter): String = Instant.ofEpochSecond(unix).atZone(ZoneId.systemDefault()).format(style.withLocale(I18n.locale))
private fun longDate(unix: Long) = fmt(unix, DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))

/** "Email: "<subject>" from <address>": links an event back to its mail. */
private fun mailLine(e: FullEmail) = "Email: \"${e.subject.replace('"', '\'')}\" from ${e.from.firstOrNull()?.email ?: ""}"

private fun addToCalendar(nav: Nav?, hint: EventHint) {
    ShellRequests.event.value = hint
    nav?.module(Module.CALENDAR)
}

/** Layer 2: things to decide or act on (above the remote-images banner). */
@Composable
fun DecideNotices(account: String, e: FullEmail, s: NoticeState) {
    val f = s.facts ?: return
    val tk = LocalTokens.current
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    fun fail(t: Throwable) { nav?.toast(translateMessage(t.message ?: "error")) }

    // Scheduled: when it goes out, and stopping it.
    if (f.inScheduled) {
        Banner("clock", actions = {
            SmallButton(tr("Cancel sending"), "secondary", enabled = !s.busy) {
                s.busy = true
                scope.launch {
                    try {
                        TernApp.instance.accounts.withEngine(account) { it.client.cancelSend(e.id, null) }
                        val draft = Drafts.fromServer(account, e.id)
                        TernApp.instance.accounts.wake(account)
                        nav?.back()
                        nav?.openDraft(draft.account, draft.draft.id)
                        nav?.toast(tr("Not sent. It's back in the editor."))
                    } catch (t: Throwable) { fail(t) } finally { s.busy = false }
                }
            }
        }) {
            Text(s.sendAt?.let { tr("Will be sent {when}.", "when" to fmt(it, DateTimeFormatter.ofLocalizedDateTime(FormatStyle.FULL, FormatStyle.SHORT))) } ?: tr("Scheduled to be sent."))
        }
    }

    s.invite?.let { InvitationBar(account, it, s) }
    s.bounce?.let { BounceNotice(account, it, f.shared) }

    s.receipt?.let { r ->
        InviteBox("check") {
            Text(if (r.kind == "displayed") tr("{name} opened your message", "name" to r.reader) else "${r.reader}: ${r.kind}", fontWeight = FontWeight.Bold)
            r.subject?.let { Text(it.replace(Regex("^Read:\\s*", RegexOption.IGNORE_CASE), ""), color = tk.muted, fontSize = 0.85.remSp) }
        }
    }

    f.code?.let { code -> CodeBar(code, s.codeCopied, canDelete = !f.shared, onCopy = {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("code", code))
        s.codeCopied = true
    }, onDelete = {
        scope.launch {
            val row = TernApp.instance.db.mail().email(account, e.id)?.let { Row(account, TernApp.instance.accounts.store.summaryOf(it)) } ?: return@launch
            MailData.act(row, "trash", e.mailboxIds.firstOrNull(), only = true)
        }
        nav?.back()
    }) }

    if (s.askReceipt && f.receiptRequested != null) {
        val who = e.from.firstOrNull() ?: f.receiptRequested
        Banner("check", actions = {
            for ((send, label) in listOf(true to tr("Send receipt"), false to tr("Don't send"))) {
                SmallButton(label, if (send) "primary" else "secondary", enabled = !s.busy) {
                    s.busy = true
                    scope.launch {
                        try {
                            Receipts.answer(account, e, send)
                            s.askReceipt = false
                            if (send) nav?.toast(tr("Read receipt sent."))
                        } catch (t: Throwable) { fail(t) } finally { s.busy = false }
                    }
                }
            }
        }) { Text(tr("{name} asked to be told when you've read this.", "name" to (who.name ?: who.email))) }
    }

    if (f.followUp && !s.followUpDone) {
        Banner("bell", actions = {
            SmallButton(tr("Done"), "secondary") {
                s.followUpDone = true
                scope.launch {
                    val q = TernApp.instance.accounts.engine(account)?.queue ?: return@launch
                    runCatching { q.enqueue(account, EmailOp.SetKeyword(listOf(e.id), FOLLOW_UP, false)) }.onFailure { s.followUpDone = false; fail(it) }
                    TernApp.instance.accounts.wake(account)
                }
            }
        }) { Text(tr("No reply yet — sent {date}.", "date" to longDate(e.sentAt ?: e.receivedAt))) }
    }

    val step = s.unsub
    val method = f.unsubscribe
    if (method != null && !f.inDrafts && !f.inScheduled && step != null) {
        val page = method is UnsubscribeMethod.OpenPage
        Banner("mail", actions = {
            when (step) {
                "confirm" -> {
                    SmallButton(if (page) tr("Open unsubscribe page") else tr("Unsubscribe")) {
                        s.unsub = "busy"
                        scope.launch {
                            try {
                                s.unsub = if (Unsubscribing.run(ctx, account, e, method)) "opened" else "done"
                            } catch (t: Throwable) { s.unsub = null; fail(t) }
                        }
                    }
                    SmallButton(tr("Cancel"), "secondary") { s.unsub = null }
                }
                "done" -> if (f.inboxId != null && !f.shared) {
                    for ((kind, label) in listOf("archive" to tr("Archive their mail"), "trash" to tr("Move their mail to Trash"))) {
                        SmallButton(label, "secondary") {
                            val sender = e.from.firstOrNull()?.email ?: return@SmallButton
                            s.unsub = "busy"
                            scope.launch {
                                try {
                                    val ids = TernApp.instance.accounts.withEngine(account) { it.client.emailsFrom(sender, f.inboxId, false) }
                                    val q = TernApp.instance.accounts.engine(account)?.queue
                                    if (q != null) for (chunk in ids.chunked(250)) q.enqueue(account, EmailOp.Move(chunk, f.inboxId, Target(role = kind)))
                                    TernApp.instance.accounts.wake(account)
                                    s.unsub = "cleaned"
                                    val n = ids.map { TernApp.instance.db.mail().email(account, it)?.threadId ?: it }.distinct().size
                                    nav?.toast(tn("{n} conversation moved.", "{n} conversations moved.", n))
                                } catch (t: Throwable) { s.unsub = "done"; fail(t) }
                            }
                        }
                    }
                }
                else -> {}
            }
        }) {
            Text(when (step) {
                "confirm" -> if (page) tr("Open this list's unsubscribe page in your browser?") else tr("Unsubscribe from this mailing list?")
                "busy" -> tr("One moment…")
                "opened" -> tr("Finish unsubscribing on the page in your browser.")
                else -> tr("Unsubscribed.")
            })
        }
    }
}

/** `.invite`: an accent-tinted box with a big icon (invitations, receipts). */
@Composable
private fun InviteBox(icon: String, actions: (@Composable FlowRowScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val tk = LocalTokens.current
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Row(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.8.rem).fillMaxWidth().clip(shape)
            .background(lerp(tk.surface, tk.accent, 0.08f)).border(1.dp, lerp(tk.border, tk.accent, 0.35f), shape)
            .padding(horizontal = 0.9.rem, vertical = 0.7.rem),
        horizontalArrangement = Arrangement.spacedBy(0.8.rem), verticalAlignment = Alignment.Top,
    ) {
        TernIcon(icon, null, size = 22.dp, tint = tk.accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.2.rem)) {
            content()
            if (actions != null) FlowRow(Modifier.padding(top = 0.3.rem), horizontalArrangement = Arrangement.spacedBy(0.35.rem), verticalArrangement = Arrangement.spacedBy(0.35.rem)) { actions() }
        }
    }
}

/** The reader's invitation bar (Reader.svelte `.invite`): what, when, Join, Yes / Maybe / No. */
@Composable
private fun InvitationBar(account: String, i: CalendarData.Invitation, s: NoticeState) {
    val tk = LocalTokens.current
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = i.event.title.ifBlank { tr("(no title)") }
    val cancel = i.method == "cancel"
    val request = i.method == null || i.method == "request"
    InviteBox("calendar", actions = if (i.myStatus != null && request) ({
        for ((st, label) in listOf(ParticipationStatus.ACCEPTED to "Yes", ParticipationStatus.TENTATIVE to "Maybe", ParticipationStatus.DECLINED to "No")) {
            SmallButton(tr(label), if (i.myStatus == st) "primary" else "secondary", enabled = !s.busy) {
                val blob = s.inviteBlob ?: return@SmallButton
                s.busy = true
                scope.launch {
                    try {
                        CalendarData.rsvp(account, blob, st)
                        s.invite = i.copy(myStatus = st)
                        nav?.toast(when (st) {
                            ParticipationStatus.ACCEPTED -> tr("You're going. The organizer was told.")
                            ParticipationStatus.DECLINED -> tr("You declined. The organizer was told.")
                            else -> tr("Answered maybe. The organizer was told.")
                        })
                    } catch (t: Throwable) { nav?.toast(translateMessage(t.message ?: "error")) } finally { s.busy = false }
                }
            }
        }
    }) else null) {
        Text(if (cancel) tr("Cancelled: {title}", "title" to title) else title, fontWeight = FontWeight.Bold)
        i.first?.let { o ->
            val day = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", I18n.locale)
            val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(I18n.locale)
            val zone = ZoneId.systemDefault()
            val st = Instant.ofEpochSecond(o.startUtc).atZone(zone)
            val en = Instant.ofEpochSecond(o.endUtc).atZone(zone)
            val whenText = if (o.allDay) tr("{day} · all day", "day" to st.format(day)) else "${st.format(day)} · ${st.format(time)} – ${en.format(time)}"
            Text(whenText + (i.event.location.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""), fontSize = 0.9.remSp)
        }
        if (i.meeting != null && !cancel) {
            Box(Modifier.padding(vertical = 0.2.rem)) {
                SmallButton(tr("Join"), "primary", icon = "video") {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(i.meeting!!.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            }
        }
        val organizer = i.event.organizer?.let { o -> i.event.participants.firstOrNull { it.email.equals(o, true) }?.name?.ifBlank { null } ?: o }
        when {
            i.method == "reply" -> Text(tr("An answer to your invitation (your calendar is updated)."), color = tk.muted, fontSize = 0.82.remSp)
            cancel -> Text(tr("The organizer cancelled this event."), color = tk.muted, fontSize = 0.82.remSp)
            organizer != null -> Text(tr("From {name}", "name" to organizer), color = tk.muted, fontSize = 0.82.remSp)
        }
    }
}

/** BounceNotice.svelte: who wasn't reached and why, fixes for typos, Send again. */
@Composable
private fun BounceNotice(account: String, b: Bounce, shared: Boolean) {
    val tk = LocalTokens.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val failed = b.recipients.filter { it.reason != BounceReason.DELAYED }
    val delayedOnly = failed.isEmpty()
    val tone = if (delayedOnly) AMBER else tk.danger
    val useFix = remember { mutableStateMapOf<String, Boolean>() }
    var details by remember { mutableStateOf(false) }
    fun fixed(address: String, suggestion: String?) = if (suggestion != null && useFix[address] != false) suggestion else address
    fun why(r: BounceReason) = when (r) {
        BounceReason.NO_SUCH_USER -> tr("this address doesn't exist")
        BounceReason.NO_SUCH_DOMAIN -> tr("this domain has no mail server (it doesn't exist, or it's misspelled)")
        BounceReason.MAILBOX_FULL -> tr("their mailbox is full")
        BounceReason.TOO_BIG -> tr("the message is too big for their server")
        BounceReason.REFUSED -> tr("their server refused it (spam filter or policy)")
        BounceReason.DELAYED -> tr("not delivered yet; the server keeps trying")
        BounceReason.OTHER -> tr("their server didn't accept it")
    }
    val shape = RoundedCornerShape(tk.radius * 0.55f)
    Row(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.8.rem).fillMaxWidth().clip(shape)
            .background(lerp(tk.surface, tone, 0.09f)).border(1.dp, lerp(tk.border, tone, 0.45f), shape)
            .padding(horizontal = 0.9.rem, vertical = 0.7.rem),
        horizontalArrangement = Arrangement.spacedBy(0.7.rem),
    ) {
        TernIcon(if (delayedOnly) "clock" else "spam", null, size = 20.dp, tint = tone, modifier = Modifier.padding(top = 2.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.35.rem)) {
            Text(if (delayedOnly) tr("Your message hasn't been delivered yet")
                else tn("Your message didn't reach {n} person", "Your message didn't reach {n} people", failed.size), fontWeight = FontWeight.Bold, fontSize = 0.9.remSp)
            b.originalSubject?.let { Text("“$it”", color = tk.muted, fontSize = 0.9.remSp) }
            for (r in b.recipients) {
                Column {
                    Text(androidx.compose.ui.text.buildAnnotatedString {
                        pushStyle(androidx.compose.ui.text.SpanStyle(fontFamily = FontFamily.Monospace)); append(r.address); pop()
                        append(": " + why(r.reason))
                    }, fontSize = 0.9.remSp)
                    r.suggestion?.let { sug ->
                        Row(Modifier.clickable { useFix[r.address] = useFix[r.address] == false }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(useFix[r.address] != false, { useFix[r.address] = it }, Modifier.size(32.dp))
                            Text(tr("Did you mean {address}?", "address" to sug), fontWeight = FontWeight.SemiBold, fontSize = 0.88.remSp)
                        }
                    }
                }
            }
            if (details) for (r in b.recipients.filter { it.detail.isNotBlank() }) {
                Text("${r.address}: ${r.detail}", color = tk.muted, fontSize = 0.82.remSp)
            }
            FlowRow(Modifier.padding(top = 0.2.rem), horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
                val original = b.originalEmailId
                val thread = b.originalThreadId
                if (original != null && thread != null && !shared && !delayedOnly) {
                    val anyFix = failed.any { it.suggestion != null && useFix[it.address] != false }
                    SmallButton(if (anyFix) tr("Fix and send again") else tr("Send again"), icon = "sent") {
                        val to = failed.map { Address(null, fixed(it.address, it.suggestion)) }
                        scope.launch {
                            try {
                                // The original as a new local draft to those people only (port of `resend_draft`).
                                val ed = Drafts.fromServer(account, original)
                                val d = ed.draft.copy(id = Drafts.newId("d"), to = to, cc = emptyList(), bcc = emptyList(), serverEmailId = null)
                                TernApp.instance.db.drafts().put(DraftRow(d.id, ed.account, TernJson.encodeToString(dev.tern.core.misc.Draft.serializer(), d), System.currentTimeMillis(), null, dirty = true))
                                TernApp.instance.db.drafts().delete(ed.draft.id)
                                nav?.openDraft(ed.account, d.id)
                            } catch (t: Throwable) { nav?.toast(translateMessage(t.message ?: "error")) }
                        }
                    }
                }
                if (original != null && thread != null) SmallButton(tr("Open the original"), "secondary") { nav?.openMail(account, original, thread) }
                if (b.recipients.any { it.detail.isNotBlank() }) {
                    SmallButton(if (details) tr("Hide the server's message") else tr("The server's message"), "ghost") { details = !details }
                }
            }
        }
    }
}

/** `.otp`: the one-time code with Copy, then "Delete message". */
@Composable
private fun CodeBar(code: String, copied: Boolean, canDelete: Boolean, onCopy: () -> Unit, onDelete: () -> Unit) {
    val tk = LocalTokens.current
    Row(
        Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.7.rem).fillMaxWidth().clip(RoundedCornerShape(tk.radius * 0.55f))
            .background(tk.accent.copy(alpha = 0.10f)).padding(horizontal = 0.8.rem, vertical = 0.55.rem)
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.6.rem),
    ) {
        TernIcon("key", null, size = 18.dp, tint = tk.accent)
        Text(tr("Code"), color = tk.muted)
        Text(code, fontSize = 18.9.sp, fontWeight = FontWeight(650), letterSpacing = 2.3.sp, fontFamily = FontFamily.Monospace)
        SmallButton(if (copied) tr("Copied") else tr("Copy code"), icon = if (copied) "check" else "copy", onClick = onCopy)
        if (copied && canDelete) SmallButton(tr("Delete message"), "secondary", onClick = onDelete)
    }
}

/** Layer 3: smart cards and dates in the mail. */
@Composable
fun ContentNotices(e: FullEmail, s: NoticeState) {
    val f = s.facts ?: return
    val tk = LocalTokens.current
    val nav = LocalNav.current
    if (f.cards.isNotEmpty()) Column(Modifier.padding(horizontal = 1.1.rem)) {
        for (c in f.cards) {
            val start = dev.tern.beta.today.cardStart(c.start)
            val canAdd = c.kind != CardKind.PARCEL && c.kind != CardKind.ORDER && start != null && c.status?.endsWith("Cancelled") != true
            dev.tern.beta.today.SmartCardView(c, onOpen = null, onAddToCalendar = if (!canAdd) null else ({
                val route = if (c.from != null && c.to != null) "${c.from} → ${c.to}" else null
                val title = listOfNotNull(dev.tern.beta.today.kindName(c.kind).first, c.title, route).joinToString(" · ")
                val lines = listOfNotNull(mailLine(e), c.reference?.let { tr("Booking {ref}", "ref" to it) }, c.provider)
                val day = (c.start?.length ?: 0) <= 10
                addToCalendar(nav, EventHint(title, lines.joinToString("\n"), start!!, dev.tern.beta.today.cardStart(c.end)?.takeIf { it > start }, day, c.location ?: c.from ?: ""))
            }))
        }
    }
    if (f.dates.isNotEmpty() && !f.inDrafts && f.unsubscribe == null) {
        Row(
            Modifier.padding(start = 1.1.rem, end = 1.1.rem, bottom = 0.8.rem).fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.4.rem),
        ) {
            TernIcon("calendar", tr("Dates in this message"), size = 15.dp, tint = tk.muted)
            for (d in f.dates) {
                val label = fmt(d.startUtc, DateTimeFormatter.ofPattern(if (d.allDay) "EEE d MMM" else "EEE d MMM HH:mm", I18n.locale))
                Row(
                    Modifier.clip(RoundedCornerShape(50)).border(1.dp, tk.border, RoundedCornerShape(50))
                        .clickable { addToCalendar(nav, EventHint(e.subject, mailLine(e), d.startUtc, d.endUtc.takeIf { it > d.startUtc }, d.allDay)) }
                        .padding(horizontal = 0.6.rem, vertical = 0.2.rem),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.3.rem),
                ) {
                    Text(label, fontSize = 0.85.remSp, fontWeight = FontWeight.Medium, color = tk.fg)
                    TernIcon("plus", tr("Add “{phrase}” to your calendar", "phrase" to d.phrase), size = 13.dp, tint = tk.muted)
                }
            }
        }
    }
}

/** Layer 4 (before the trackers line): mailing list, masked address, signature details. */
@Composable
fun QuietNotices(account: String, e: FullEmail, s: NoticeState, trackers: @Composable () -> Unit = {}) {
    val f = s.facts ?: return trackers()
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val method = f.unsubscribe
    if (method != null && !f.inDrafts && !f.inScheduled && s.unsub == null) {
        QuietLine("mail", tr("From a mailing list.")) {
            SmallButton(if (method is UnsubscribeMethod.OpenPage) tr("Open unsubscribe page") else tr("Unsubscribe"), "ghost") { s.unsub = "confirm" }
        }
    }

    trackers()

    var maskError by remember(e.id) { mutableStateOf<String?>(null) }
    val tag = f.maskedTag
    val lists = s.masked
    if (tag != null) {
        val m = lists?.first?.firstOrNull { it.tag == tag }
        val text = (if (!m?.note.isNullOrBlank()) tr("Sent to your masked address for {what}", "what" to m!!.note) else tr("Sent to your masked address +{tag}", "tag" to tag)) +
            if (m?.blocked == true) " · " + tr("switched off") else ""
        QuietLine("shield", text, maskError) {
            if (m?.blocked != true && !f.shared) SmallButton(tr("Switch it off"), "ghost", enabled = !s.busy) {
                s.busy = true; maskError = null
                scope.launch {
                    try { MaskedCache.switchOffTag(account, tag); s.masked = MaskedCache.lists(account) }
                    catch (t: Throwable) { maskError = translateMessage(t.message ?: "error") } finally { s.busy = false }
                }
            }
        }
    } else {
        val m = lists?.second?.firstOrNull { me -> f.maybeMasked.any { it.equals(me.email, true) } }
        if (m != null) {
            val text = (if (m.description.isNotBlank()) tr("Sent to your masked address for {what}", "what" to m.description) else tr("Sent to your masked address {address}", "address" to m.email)) +
                if (!m.enabled) " · " + tr("switched off") else ""
            QuietLine("shield", text, maskError) {
                if (m.enabled) SmallButton(tr("Switch it off"), "ghost", enabled = !s.busy) {
                    s.busy = true; maskError = null
                    scope.launch {
                        try { MaskedCache.switchOffServer(account, m.id); s.masked = MaskedCache.lists(account) }
                        catch (t: Throwable) { maskError = translateMessage(t.message ?: "error") } finally { s.busy = false }
                    }
                }
            }
        }
    }

    val sig = f.signature
    val who = e.from.firstOrNull()
    if (sig != null && who != null && !s.signatureDone) {
        val details = (sig.phones.map { it.value } + listOfNotNull(sig.title, sig.organization)).joinToString(" · ")
        QuietLine("contacts", tr("In the signature: {details}", "details" to details)) {
            SmallButton(if (sig.contact != null) tr("Add to contact") else tr("Save as contact"), "ghost", enabled = !s.busy) {
                s.busy = true
                scope.launch {
                    try {
                        val base = sig.contact ?: newPerson(who)
                        ContactsData.save(account, base.copy(
                            phones = base.phones + sig.phones,
                            title = base.title.ifBlank { sig.title ?: "" },
                            organization = base.organization.ifBlank { sig.organization ?: "" },
                        ))
                        s.signatureDone = true
                        nav?.toast(if (sig.contact != null) tr("Added to {name}'s contact.", "name" to (who.name ?: who.email))
                            else tr("{name} was added to your contacts.", "name" to (who.name ?: who.email)))
                    } catch (t: Throwable) { nav?.toast(translateMessage(t.message ?: "error")) } finally { s.busy = false }
                }
            }
            Box(Modifier.size(24.dp).clip(RoundedCornerShape(50)).clickable { s.signatureDone = true }, contentAlignment = Alignment.Center) {
                TernIcon("close", tr("Dismiss"), size = 12.dp, tint = LocalTokens.current.muted)
            }
        }
    }
}

/** Layer 4's last line: a shortened message. */
@Composable
fun TruncatedNotice(e: FullEmail) {
    if (e.truncated) Banner(null) { Text(tr("This message is very large and was shortened.")) }
}

/** A new contact from a sender (port of `contacts::add_person`): "Carol Jones" → Carol / Jones. */
fun newPerson(a: Address): Contact {
    val name = a.name?.trim().orEmpty()
    val (given, surname) = when {
        name.contains('@') -> "" to ""
        name.contains(' ') -> name.substringBeforeLast(' ').trim() to name.substringAfterLast(' ').trim()
        else -> name to ""
    }
    return Contact(given = given, surname = surname, emails = listOf(ContactEntry(null, a.email.trim(), Label.OTHER)))
}

// --- the sender's header buttons: contacts and rules ---

/** By the sender's name: add to contacts (or open their contact) and rules for this sender. */
@Composable
fun SenderActions(account: String, who: Address, s: NoticeState) {
    val f = s.facts ?: return
    val tk = LocalTokens.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var rule by remember { mutableStateOf<String?>(null) }
    var added by remember(who.email) { mutableStateOf<Pair<String, Contact>?>(null) }
    val contact = f.senderContact ?: added
    if (contact != null) {
        Spacer(Modifier.width(0.4.rem))
        Box(Modifier.size(26.dp).clip(RoundedCornerShape(50)).clickable {
            ShellRequests.contact.value = contact.first to contact.second.id
            nav?.module(Module.CONTACTS)
        }, contentAlignment = Alignment.Center) {
            TernIcon("contacts", tr("In your contacts as {name}", "name" to contact.second.displayName.ifBlank { who.name ?: who.email }), size = 15.dp, tint = tk.muted)
        }
    } else if (f.contactAccount != null) {
        Spacer(Modifier.width(0.4.rem))
        Box(Modifier.size(26.dp).clip(RoundedCornerShape(50)).clickable {
            scope.launch {
                try {
                    val acc = f.contactAccount
                    val c = ContactsData.save(acc, newPerson(who))
                    added = acc to c
                    nav?.toast(tr("{name} was added to your contacts.", "name" to (who.name ?: who.email)))
                } catch (t: Throwable) { nav?.toast(translateMessage(t.message ?: "error")) }
            }
        }, contentAlignment = Alignment.Center) {
            TernIcon("userPlus", tr("Add {name} to contacts", "name" to (who.name ?: who.email)), size = 15.dp, tint = tk.muted)
        }
    }
    if (!f.shared && !f.inDrafts && !f.inScheduled) {
        Spacer(Modifier.width(0.3.rem))
        Box {
            Box(Modifier.size(26.dp).clip(RoundedCornerShape(50)).clickable { menu = true }, contentAlignment = Alignment.Center) {
                TernIcon("filter", tr("Rules for this sender"), size = 15.dp, tint = tk.muted)
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(tr("Rule: always move to…")) }, leadingIcon = { TernIcon("move", null) }, onClick = { menu = false; rule = "move" })
                DropdownMenuItem(text = { Text(tr("Rule: always mark as read")) }, leadingIcon = { TernIcon("check", null) }, onClick = { menu = false; rule = "markRead" })
                DropdownMenuItem(text = { Text(tr("Rule: always delete"), color = tk.danger) }, leadingIcon = { TernIcon("trash", null, tint = tk.danger) }, onClick = { menu = false; rule = "delete" })
            }
        }
    }
    rule?.let { kind -> SenderRuleDialog(account, who.email, kind, f.inboxId, onClose = { rule = null }) }
}

/** SenderRuleDialog.svelte: "Always move / mark read / delete mail from {sender}". */
@Composable
fun SenderRuleDialog(account: String, sender: String, kind: String, inboxId: String?, onClose: () -> Unit) {
    val tk = LocalTokens.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val boxes by TernApp.instance.db.mail().mailboxes(account).collectAsState(emptyList())
    val targets = folderTree(boxes).filter { it.first.role !in setOf("inbox", "drafts", "sent", "scheduled", "snoozed", "outbox") }
    var folder by remember { mutableStateOf<String?>(null) }
    var existing by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val title = when (kind) {
        "move" -> tr("Always move mail from {sender}", "sender" to sender)
        "markRead" -> tr("Always mark mail from {sender} as read", "sender" to sender)
        else -> tr("Always delete mail from {sender}", "sender" to sender)
    }
    fun submit() {
        val box = boxes.firstOrNull { it.id == folder }
        if (busy || (kind == "move" && box == null)) return
        busy = true; error = null
        scope.launch {
            try {
                val action = when (kind) { "move" -> Action.Move(box!!.id, box.name); "markRead" -> Action.MarkRead; else -> Action.Delete }
                val name = if (box != null) tr("Mail from {sender} to {folder}", "sender" to sender, "folder" to folderName(box)) else title
                val r = senderRule(name, sender, action) ?: throw JmapException.Rejected("invalid", "not a valid email address: $sender")
                val address = r.conditions.first().value
                val acc = TernApp.instance.db.accounts().get(account)
                if (acc?.sharedFrom != null) throw JmapException.Rejected("invalid", "that isn't possible in a shared folder")
                val state = TernApp.instance.accounts.withEngine(account) { it.client.loadFilters() }
                val next = state.filters.addRuleOnce(r)
                if (next != null) saveRules(account, next)
                var applied = 0
                if (existing) {
                    val inbox = inboxId ?: throw JmapException.Rejected("invalid", "this account has no Inbox")
                    val read = kind == "markRead"
                    val ids = TernApp.instance.accounts.withEngine(account) { it.client.emailsFrom(address, if (read) null else inbox, read) }
                    applied = ids.size
                    val q = TernApp.instance.accounts.engine(account)?.queue
                    if (q != null) for (chunk in ids.chunked(250)) q.enqueue(account, when (kind) {
                        "markRead" -> EmailOp.SetKeyword(chunk, "\$seen", true)
                        "move" -> EmailOp.Move(chunk, inbox, Target(id = box!!.id))
                        else -> EmailOp.Move(chunk, inbox, Target(role = "trash"))
                    })
                    TernApp.instance.accounts.wake(account)
                }
                val what = if (next != null) tr("Rule created.") else tr("This rule already exists.")
                nav?.toast(if (applied > 0) "$what ${tn("{n} existing message updated.", "{n} existing messages updated.", applied)}" else what)
                onClose()
            } catch (t: Throwable) {
                error = translateMessage(t.message ?: "error")
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(0.8.rem)) {
                Text(tr("Your mail server does this for new mail, on all your devices. You can change it in Settings › Filters."), color = tk.muted)
                if (kind == "move") {
                    Text(tr("Folder"), fontWeight = FontWeight.SemiBold)
                    LazyColumn(Modifier.heightIn(max = 240.dp).fillMaxWidth().border(1.dp, tk.border, RoundedCornerShape(tk.radius * 0.55f))) {
                        items(targets) { (m, depth) ->
                            Row(Modifier.fillMaxWidth().background(if (m.id == folder) tk.accentSoft else Color.Transparent).clickable { folder = m.id }
                                .padding(start = (12 + depth * 16).dp, top = 10.dp, bottom = 10.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                TernIcon(ICON_FOR_ROLE[m.role] ?: "folder", null, size = 18.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(folderName(m))
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().clickable { existing = !existing }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(existing, { existing = it })
                    Text(if (kind == "markRead") tr("Also mark their unread mail as read") else tr("Also apply to their mail in the Inbox"))
                }
                error?.let { Text(it, color = tk.danger) }
            }
        },
        confirmButton = {
            TextButton({ submit() }, enabled = !busy && (kind != "move" || folder != null)) {
                Text(if (busy) tr("One moment…") else tr("Create rule"), color = if (kind == "delete") tk.danger else Color.Unspecified)
            }
        },
        dismissButton = { TextButton({ onClose() }, enabled = !busy) { Text(tr("Cancel")) } },
    )
}
