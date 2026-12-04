package dev.tern.beta.today

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.orderCandidates
import dev.tern.core.misc.CardKind
import dev.tern.core.misc.SmartCard
import dev.tern.core.misc.shopOrders
import dev.tern.core.misc.smartCards
import dev.tern.core.model.Address
import dev.tern.core.render.htmlToText
import kotlinx.serialization.Serializable
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Serializable
data class OrderEntry(
    val account: String = "",
    val emailId: String,
    val threadId: String,
    val subject: String = "",
    val from: Address? = null,
    val receivedAt: Long = 0,
    val cards: List<SmartCard> = emptyList(),
)

@Serializable
data class OrdersCache(val scannedUntil: Long = 0, val entries: List<OrderEntry> = emptyList())

/** Port of `orders.rs`: order / parcel / booking mail, found by subject on the server, read locally. */
internal object OrdersData {
    private val app get() = TernApp.instance
    private val lastRefresh = HashMap<String, Long>()
    private fun key(account: String) = "orders:$account"

    suspend fun cache(account: String): OrdersCache =
        app.db.settings().get(key(account))?.let { runCatching { TernJson.decodeFromString<OrdersCache>(it) }.getOrNull() } ?: OrdersCache()

    suspend fun all(): List<OrderEntry> = Db.ownAccounts().flatMap { cache(it).entries }.sortedByDescending { it.receivedAt }

    /** Fetches new candidates (≤ every 10 minutes per account); true when something changed. */
    suspend fun refresh(account: String, force: Boolean = false): Boolean {
        val now = nowSecs()
        if (!force && now - (lastRefresh[account] ?: 0) < 600) return false
        lastRefresh[account] = now
        val roles = Db.roles()[account].orEmpty()
        val exclude = listOf("trash", "junk", "drafts", "sent").mapNotNull { roles[it] }
        var c = cache(account)
        var after = if (c.scannedUntil > 0) c.scannedUntil else now - 182 * 86_400
        val found = ArrayList<OrderEntry>()
        for (round in 0 until 4) {
            val batch = app.accounts.withEngine(account) { it.client.orderCandidates(exclude, after, 50) }
            for (m in batch) {
                var cards = runCatching { smartCards(m.html) }.getOrDefault(emptyList())
                if (cards.isEmpty()) cards = runCatching {
                    shopOrders(m.from?.email ?: "", m.subject, htmlToText(m.html), m.html).map { it.card }
                }.getOrDefault(emptyList())
                if (cards.isNotEmpty()) found += OrderEntry(account, m.id, m.threadId, m.subject, m.from, m.receivedAt, cards)
            }
            if (batch.isNotEmpty()) after = batch.maxOf { it.receivedAt } + 1
            if (batch.size < 50) break
        }
        val keep = now - 400 * 86_400
        val entries = (found + c.entries).distinctBy { it.emailId }.filter { it.receivedAt >= keep }.sortedByDescending { it.receivedAt }.take(500)
        c = OrdersCache(maxOf(after, c.scannedUntil), entries)
        app.db.settings().put(dev.tern.beta.store.SettingRow(key(account), TernJson.encodeToString(OrdersCache.serializer(), c)))
        return found.isNotEmpty()
    }
}

/** A card's start as unix seconds (with an offset, a local time, or a date). */
internal fun cardStart(s: String?): Long? {
    s ?: return null
    val zone = ZoneId.systemDefault()
    return runCatching { OffsetDateTime.parse(s).toEpochSecond() }.getOrNull()
        ?: runCatching { ZonedDateTime.parse(s).toEpochSecond() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(s).atZone(zone).toEpochSecond() }.getOrNull()
        ?: runCatching { LocalDate.parse(s.take(10)).atStartOfDay(zone).toEpochSecond() }.getOrNull()
}

private fun cardWhen(s: String?): String? {
    val t = cardStart(s) ?: return null
    val dt = Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault())
    val dateOnly = s != null && s.length <= 10
    return if (dateOnly) dt.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(I18n.locale))
    else dt.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(I18n.locale))
}

internal fun kindName(k: CardKind?): Pair<String, String> = when (k) {
    CardKind.FLIGHT -> tr("Flight") to "send"
    CardKind.TRAIN -> tr("Train") to "right"
    CardKind.BUS -> tr("Bus") to "right"
    CardKind.HOTEL -> tr("Hotel") to "pin"
    CardKind.RESTAURANT -> tr("Table booked") to "pin"
    CardKind.EVENT -> tr("Event") to "calendar"
    CardKind.RENTAL_CAR -> tr("Rental car") to "pin"
    CardKind.PARCEL -> tr("Parcel") to "archive"
    CardKind.ORDER, null -> tr("Order") to "archive"
}

/** SmartCards.svelte `statusLabel`: schema.org's status, "Reservation"/"Order" prefix dropped. */
private fun statusName(s: String?): String? {
    s ?: return null
    if (s.equals("Ordered", ignoreCase = true)) return tr("Ordered")
    return when (s.replace(Regex("^(?i)(Reservation|Order)"), "").lowercase()) {
        "confirmed" -> tr("Confirmed")
        "cancelled" -> tr("Cancelled")
        "pending", "hold" -> tr("Not confirmed yet")
        "intransit" -> tr("On its way")
        "outfordelivery" -> tr("Arrives today")
        "delivered" -> tr("Delivered")
        "pickupavailable" -> tr("Ready for pickup")
        "processing" -> tr("Being prepared")
        "problem", "deliveryproblem" -> tr("Delivery problem")
        else -> null
    }
}

/** SmartCards.svelte `when`: parcels and orders say when they're expected. */
private fun cardTime(c: SmartCard): String? {
    val zone = ZoneId.systemDefault()
    fun day(s: String?, pattern: String) = cardStart(s)?.let {
        Instant.ofEpochSecond(it).atZone(zone).format(DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(I18n.locale, pattern), I18n.locale))
    }
    return when (c.kind) {
        CardKind.PARCEL -> day(c.end ?: c.start, "EEEdMMMyyyy")?.let { tr("Expected {when}", "when" to it) }
        CardKind.ORDER -> {
            val a = day(c.start, "EEEdMMM") ?: return null
            tr("Expected {when}", "when" to (day(c.end, "EEEdMMM")?.let { "$a – $it" } ?: a))
        }
        else -> cardWhen(c.start)?.let { it + (cardWhen(c.end)?.let { e -> " – $e" } ?: "") } ?: cardWhen(c.end)
    }
}

/** Orders: the shop's link is the order page, or tracking once it's on its way. */
private fun linkLabel(c: SmartCard): String =
    if (c.kind != CardKind.ORDER || Regex("InTransit|OutForDelivery", RegexOption.IGNORE_CASE).containsMatchIn(c.status ?: "")) tr("Track parcel") else tr("View order")

/** One smart card (the reader's SmartCards look). */
@Composable
internal fun SmartCardView(c: SmartCard, onOpen: (() -> Unit)?, onAddToCalendar: (() -> Unit)? = null) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val (kind, icon) = kindName(c.kind)
    val cancelled = c.status?.endsWith("Cancelled", ignoreCase = true) == true
    Column(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).alpha(if (cancelled) 0.7f else 1f).clip(RoundedCornerShape(tk.radius)).background(tk.surface.copy(alpha = tk.surface.alpha * 0.7f))
            .border(1.dp, tk.border, RoundedCornerShape(tk.radius)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TernIcon(icon, null, size = 16.dp, tint = tk.accent)
            Spacer(Modifier.width(8.dp))
            Text(listOfNotNull(kind, c.provider).joinToString(" · "), color = tk.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            statusName(c.status)?.let { Text(it, color = tk.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
        }
        val title = c.title ?: listOfNotNull(c.from, c.to).joinToString(" → ").ifBlank { null }
        if (title != null) Text(title + if (c.moreItems > 0) "  " + tr("+{n} more", "n" to c.moreItems) else "", fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textDecoration = if (cancelled) androidx.compose.ui.text.style.TextDecoration.LineThrough else null)
        if (c.title != null && (c.from != null || c.to != null)) Text(listOfNotNull(c.from, c.to).joinToString(" → "), fontSize = 14.sp)
        cardTime(c)?.let { Text(it, fontSize = 14.sp) }
        c.location?.let { Muted(it, maxLines = 2) }
        c.reference?.let { Muted(if (c.kind == CardKind.ORDER) tr("Order {ref}", "ref" to it) else tr("Booking {ref}", "ref" to it)) }
        c.partySize?.takeIf { it > 1 }?.let { Muted(tr("{n} people", "n" to it)) }
        c.trackingNumber?.let { Muted(tr("Tracking number {number}", "number" to it)) }
        Row {
            c.trackingUrl?.let { url ->
                Ghost(linkLabel(c), "popOut") {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                }
            }
            onAddToCalendar?.let { Ghost(tr("Add to calendar"), "calendar", onClick = it) }
            onOpen?.let { Ghost(tr("Open message"), "mail", onClick = it) }
        }
    }
}

/** Mail › Orders & trips. */
@Composable
fun OrdersScreen(nav: Nav) {
    var entries by remember { mutableStateOf<List<OrderEntry>?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        entries = OrdersData.all()
        busy = true
        var changed = false
        for (a in Db.ownAccounts()) changed = runCatching { OrdersData.refresh(a) }.getOrDefault(false) || changed
        if (changed || entries.isNullOrEmpty()) entries = OrdersData.all()
        busy = false
    }
    ViewScaffold(tr("Orders & trips"), nav, subtitle = tr("Bookings, orders and parcels from your mail, as the senders describe them. Not every shop includes this information.")) {
        val list = entries
        if (list == null || (busy && list.isEmpty())) { item { Loading(tr("Looking through your mail…")) }; return@ViewScaffold }
        if (list.isEmpty()) { item { Calm("archive", tr("No orders, parcels or bookings found in the last six months. New ones show up here as they arrive.")) }; return@ViewScaffold }
        val now = nowSecs()
        val cards = list.flatMap { e -> e.cards.map { e to it } }
        val coming = cards.filter { (cardStart(it.second.start) ?: 0) >= now - 12 * 3600 }.sortedBy { cardStart(it.second.start) }
        val rest = cards - coming.toSet()
        val recent = rest.filter { it.first.receivedAt >= now - 45 * 86_400 }
        val earlier = rest - recent.toSet()
        for ((title, part) in listOf(tr("Coming up") to coming, tr("Recent orders and parcels") to recent, tr("Earlier") to earlier)) {
            if (part.isEmpty()) continue
            item { SectionTitle(title) }
            for ((e, c) in part) item { SmartCardView(c, onOpen = { nav.openMail(e.account, e.emailId, e.threadId) }) }
        }
    }
}
