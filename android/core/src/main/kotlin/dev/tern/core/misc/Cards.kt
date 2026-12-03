package dev.tern.core.misc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Port of `tern_core::cards`. Smart cards: the schema.org data that airlines,
 * hotels, ticket shops and carriers put in their mail
 * (`<script type="application/ld+json">`), read locally into a few plain
 * fields the reader shows above the message. Nothing is looked up anywhere.
 * Only JSON-LD is read (not microdata). Every value is text for the UI; links
 * are kept only when they are https.
 */

@Serializable
enum class CardKind {
    @SerialName("flight") FLIGHT,
    @SerialName("train") TRAIN,
    @SerialName("bus") BUS,
    @SerialName("hotel") HOTEL,
    @SerialName("restaurant") RESTAURANT,
    @SerialName("event") EVENT,
    @SerialName("rentalCar") RENTAL_CAR,
    @SerialName("parcel") PARCEL,
    /** A shop order (`Shop.kt`: shops without schema.org data). */
    @SerialName("order") ORDER,
}

@Serializable
data class SmartCard(
    val kind: CardKind? = null,
    /** Hotel, restaurant, event or car name; flight/train number. */
    val title: String? = null,
    /** Airline, railway, carrier, rental company. */
    val provider: String? = null,
    /** Departure airport/station (flights, trains, buses). */
    val from: String? = null,
    val to: String? = null,
    /** ISO 8601 as the sender wrote it (with or without an offset). */
    val start: String? = null,
    val end: String? = null,
    val location: String? = null,
    /** Booking / reservation number. */
    val reference: String? = null,
    val partySize: Int? = null,
    val trackingNumber: String? = null,
    /** https only. */
    val trackingUrl: String? = null,
    /** "InTransit", "Delivered", "Confirmed", "Cancelled", … (schema.org names, last part). */
    val status: String? = null,
    /** Orders: how many more items than `title`. */
    val moreItems: Int = 0,
)

private const val MAX_CARDS = 6
private const val MAX_JSON = 256 * 1024
private const val MAX_TEXT = 200

/** Lower-cases ASCII letters only (keeps every index, like Rust's `to_ascii_lowercase`). */
internal fun txAsciiLower(s: String): String {
    val b = StringBuilder(s.length)
    for (c in s) b.append(if (c in 'A'..'Z') c + 32 else c)
    return b.toString()
}

/** Rust's `char::is_whitespace` (Unicode White_Space). */
internal fun txIsWhitespace(cp: Int): Boolean =
    Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85

/** Rust's `split_whitespace`. */
internal fun txWords(s: String): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        if (txIsWhitespace(cp)) {
            if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
        } else cur.appendCodePoint(cp)
        i += Character.charCount(cp)
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out
}

/** The first `n` characters (code points). */
internal fun txTake(s: String, n: Int): String {
    val count = s.codePointCount(0, s.length)
    if (count <= n) return s
    return s.substring(0, s.offsetByCodePoints(0, n))
}

internal fun txCharCount(s: String): Int = s.codePointCount(0, s.length)

/** Rust's `str::lines`: split at `\n`, a trailing `\r` dropped, no last empty line. */
internal fun txLines(s: String): List<String> {
    if (s.isEmpty()) return emptyList()
    val parts = s.split('\n').toMutableList()
    if (s.endsWith('\n')) parts.removeAt(parts.size - 1)
    return parts.map { it.removeSuffix("\r") }
}

internal fun txUtf8Len(s: String): Int = s.toByteArray(Charsets.UTF_8).size

/**
 * `url::Url::parse(s)` limited to https with a host, written back normalised
 * (scheme and host lower case, an empty path becomes "/", default port dropped).
 */
internal fun txHttpsUrl(s: String): String? {
    val u = runCatching { java.net.URI(s.trim()) }.getOrNull() ?: return null
    if (!u.scheme.equals("https", ignoreCase = true)) return null
    val host = u.host ?: return null
    if (host.isEmpty()) return null
    val b = StringBuilder("https://")
    u.rawUserInfo?.let { b.append(it).append('@') }
    b.append(host.lowercase())
    if (u.port != -1 && u.port != 443) b.append(':').append(u.port)
    b.append(u.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
    u.rawQuery?.let { b.append('?').append(it) }
    u.rawFragment?.let { b.append('#').append(it) }
    return b.toString()
}

private fun utf8Len(s: String): Int = s.toByteArray(Charsets.UTF_8).size

/** The JSON-LD blocks of an HTML document (case-insensitive tag search). */
private fun jsonLdBlocks(html: String): List<String> {
    val lower = txAsciiLower(html)
    val out = ArrayList<String>()
    var from = 0
    while (true) {
        val tagStart = lower.indexOf("<script", from)
        if (tagStart < 0) break
        val tagEnd = lower.indexOf('>', tagStart)
        if (tagEnd < 0) break
        val tag = lower.substring(tagStart, tagEnd)
        val close = lower.indexOf("</script", tagEnd)
        if (close < 0) break
        if (tag.contains("application/ld+json") && utf8Len(html.substring(tagEnd + 1, close)) <= MAX_JSON) {
            out.add(html.substring(tagEnd + 1, close))
        }
        from = close + 8
    }
    return out
}

private fun lastPart(s: String): String = s.substring(maxOf(s.lastIndexOf('/'), s.lastIndexOf(':')) + 1)

private fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

private fun JsonElement?.asStr(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun types(v: JsonElement?): List<String> = when (val t = v.get("@type")) {
    is JsonPrimitive -> if (t.isString) listOf(lastPart(t.content)) else emptyList()
    is JsonArray -> t.mapNotNull { it.asStr() }.map(::lastPart)
    else -> emptyList()
}

private fun isType(v: JsonElement?, t: String): Boolean = types(v).any { it.equals(t, ignoreCase = true) }

private fun clean(s: String): String? {
    val noControl = s.filter { !it.isISOControl() }
    val joined = txWords(noControl).joinToString(" ")
    return if (joined.isEmpty()) null else txTake(joined, MAX_TEXT)
}

/** A text value: a string, a number, or an object's `name`. */
private fun text(v: JsonElement?): String? = when (v) {
    null, JsonNull -> null
    is JsonPrimitive -> when {
        v.isString -> clean(v.content)
        v.content == "true" || v.content == "false" -> null
        else -> v.content
    }
    is JsonObject -> text(v["name"])
    is JsonArray -> text(v.firstOrNull())
}

/** An address: a string, or a PostalAddress's parts. */
private fun address(v: JsonElement?): String? {
    if (v == null) return null
    v.asStr()?.let { return clean(it) }
    val parts = listOf("streetAddress", "postalCode", "addressLocality", "addressCountry")
        .mapNotNull { text(v.get(it)) }
    return clean(parts.joinToString(", "))
}

/** A place: its name and address ("Hotel X, Main St 1, City"). */
private fun place(v: JsonElement?): String? {
    if (v == null) return null
    v.asStr()?.let { return clean(it) }
    val name = text(v.get("name"))
    val addr = address(v.get("address"))
    return if (name != null && addr != null && !addr.contains(name)) "$name, $addr" else addr ?: name
}

/** An airport/station: "Amsterdam (AMS)". */
private fun stop(v: JsonElement?): String? {
    if (v == null) return null
    val name = text(v.get("name")) ?: address(v.get("address"))
    val code = text(v.get("iataCode"))
    return if (name != null && code != null) "$name ($code)" else name ?: code
}

private fun date(v: JsonElement?): String? {
    val s = text(v) ?: return null
    // Only something that starts like a date (YYYY-MM-DD).
    val b = s.toByteArray(Charsets.UTF_8)
    val ok = b.size >= 10 && b[4] == '-'.code.toByte() && b[7] == '-'.code.toByte() &&
        (0 until 4).all { b[it] in '0'.code.toByte()..'9'.code.toByte() }
    return if (ok) s else null
}

private fun https(v: JsonElement?): String? = text(v)?.let(::txHttpsUrl)

private fun status(v: JsonElement?): String? = text(v)?.let { clean(lastPart(it)) }

private fun reservation(r: JsonElement): SmartCard? {
    val f: JsonElement = r.get("reservationFor") ?: JsonNull
    var c = SmartCard(reference = text(r.get("reservationNumber")), status = status(r.get("reservationStatus")))
    if (isType(r, "FlightReservation")) {
        val airline = f.get("airline")
        val code = airline?.let { text(it.get("iataCode")) }
        val number = text(f.get("flightNumber"))
        c = c.copy(
            kind = CardKind.FLIGHT,
            title = if (code != null && number != null && !number.startsWith(code)) "$code $number" else number ?: code,
            provider = text(airline),
            from = stop(f.get("departureAirport")),
            to = stop(f.get("arrivalAirport")),
            start = date(f.get("departureTime")),
            end = date(f.get("arrivalTime")),
        )
    } else if (isType(r, "TrainReservation") || isType(r, "BusReservation")) {
        val train = isType(r, "TrainReservation")
        c = c.copy(
            kind = if (train) CardKind.TRAIN else CardKind.BUS,
            title = text(f.get(if (train) "trainNumber" else "busNumber"))
                ?: text(f.get(if (train) "trainName" else "busName")),
            provider = text(f.get("provider")) ?: text(r.get("provider")),
            from = stop(f.get(if (train) "departureStation" else "departureBusStop")),
            to = stop(f.get(if (train) "arrivalStation" else "arrivalBusStop")),
            start = date(f.get("departureTime")),
            end = date(f.get("arrivalTime")),
        )
    } else if (isType(r, "LodgingReservation")) {
        c = c.copy(
            kind = CardKind.HOTEL,
            title = text(f.get("name")),
            location = address(f.get("address")),
            start = date(r.get("checkinTime")) ?: date(r.get("checkinDate")),
            end = date(r.get("checkoutTime")) ?: date(r.get("checkoutDate")),
        )
    } else if (isType(r, "FoodEstablishmentReservation")) {
        val party = (r.get("partySize") as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toULongOrNull()
        c = c.copy(
            kind = CardKind.RESTAURANT,
            title = text(f.get("name")),
            location = address(f.get("address")),
            start = date(r.get("startTime")),
            end = date(r.get("endTime")),
            partySize = party?.let { minOf(it, 999uL).toInt() },
        )
    } else if (isType(r, "EventReservation")) {
        c = c.copy(
            kind = CardKind.EVENT,
            title = text(f.get("name")),
            location = place(f.get("location")),
            start = date(f.get("startDate")),
            end = date(f.get("endDate")),
        )
    } else if (isType(r, "RentalCarReservation")) {
        c = c.copy(
            kind = CardKind.RENTAL_CAR,
            title = text(f.get("name")) ?: text(f.get("brand")),
            provider = text(r.get("provider")) ?: text(f.get("rentalCompany")),
            location = place(r.get("pickupLocation")),
            start = date(r.get("pickupTime")),
            end = date(r.get("dropoffTime")),
        )
    } else {
        return null
    }
    return c
}

private fun parcel(p: JsonElement) = SmartCard(
    kind = CardKind.PARCEL,
    title = text(p.get("itemShipped")),
    provider = text(p.get("carrier")) ?: text(p.get("provider")),
    start = date(p.get("expectedArrivalFrom")),
    end = date(p.get("expectedArrivalUntil")),
    trackingNumber = text(p.get("trackingNumber")),
    trackingUrl = https(p.get("trackingUrl")),
    status = status(p.get("deliveryStatus")),
)

private fun event(e: JsonElement) = SmartCard(
    kind = CardKind.EVENT,
    title = text(e.get("name")),
    location = place(e.get("location")),
    start = date(e.get("startDate")),
    end = date(e.get("endDate")),
)

private fun walk(v: JsonElement, out: MutableList<SmartCard>, depth: Int) {
    if (depth > 4 || out.size >= MAX_CARDS) return
    when (v) {
        is JsonArray -> v.forEach { walk(it, out, depth + 1) }
        is JsonObject -> {
            v["@graph"]?.let { walk(it, out, depth + 1) }
            val card = if (types(v).any { it.endsWith("Reservation") }) {
                reservation(v)
            } else if (isType(v, "ParcelDelivery")) {
                parcel(v)
            } else if (isType(v, "Order")) {
                // An order carries its delivery (or several).
                v["orderDelivery"]?.let { walk(it, out, depth + 1) }
                null
            } else if (types(v).any { it.endsWith("Event") }) {
                event(v)
            } else null
            // A card needs something to show beyond its kind.
            if (card != null &&
                (card.title != null || card.start != null || card.trackingUrl != null || card.trackingNumber != null) &&
                card !in out
            ) out.add(card)
        }
        else -> {}
    }
}

private val parser = Json

/** The smart cards of a message's HTML. */
fun smartCards(html: String): List<SmartCard> {
    val out = ArrayList<SmartCard>()
    for (block in jsonLdBlocks(html)) {
        val v = runCatching { parser.parseToJsonElement(block.trim()) }.getOrNull() ?: continue
        walk(v, out, 0)
    }
    return out
}
