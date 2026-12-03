package dev.tern.core.misc

/**
 * Port of `tern_core::shop`. Order cards for shops that put no schema.org data
 * in their mail (Amazon's European shops). Read from the message's own text
 * and links, only for mail from the shop's own domain; links are kept only
 * when they point to that shop (https). Delivery dates are left as the shop
 * wrote them ([ShopOrder.delivery]): the app reads them with the calendar's
 * date finder.
 */

/** One order found in a shop's mail. */
data class ShopOrder(
    val card: SmartCard,
    /** The delivery line as written ("Wordt bezorgd tussen 17 december en 22 december"). */
    val delivery: String?,
)

private const val MAX_ORDERS = 6
private const val MAX_TITLE = 90

private fun isAsciiAlpha(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
private fun isAsciiDigit(c: Char) = c in '0'..'9'
private fun isAsciiAlnum(c: Char) = isAsciiAlpha(c) || isAsciiDigit(c)

/**
 * `amazon.<tld>`, `amazon.co.<cc>` / `amazon.com.<cc>` (and their subdomains):
 * the shop's site domain for links, e.g. "amazon.com.be".
 */
internal fun amazonDomain(address: String): String? {
    val at = address.lastIndexOf('@')
    if (at < 0) return null
    val domain = txAsciiLower(address.substring(at + 1).trim())
    val labels = domain.split('.')
    val pos = labels.indexOfLast { it == "amazon" }
    if (pos < 0) return null
    val rest = labels.subList(pos + 1, labels.size)
    val ok = when (rest.size) {
        1 -> rest[0].length >= 2 && rest[0].all(::isAsciiAlpha)
        2 -> (rest[0] == "co" || rest[0] == "com") && rest[1].length == 2 && rest[1].all(::isAsciiAlpha)
        else -> false
    }
    return if (ok) labels.subList(pos, labels.size).joinToString(".") else null
}

/** Amazon order numbers: 3-7-7 digits ("403-0049404-9427520"), with their position. */
internal fun orderNumbers(text: String): List<Pair<Int, String>> {
    val out = ArrayList<Pair<Int, String>>()
    fun digits(from: Int, n: Int) = from + n <= text.length && (from until from + n).all { isAsciiDigit(text[it]) }
    var i = 0
    while (i + 19 <= text.length) {
        val starts = i == 0 || !isAsciiAlnum(text[i - 1])
        val ends = i + 19 == text.length || !isAsciiAlnum(text[i + 19])
        if (starts && ends && digits(i, 3) && text[i + 3] == '-' && digits(i + 4, 7) &&
            text[i + 11] == '-' && digits(i + 12, 7)
        ) {
            val n = text.substring(i, i + 19)
            if (out.none { it.second == n }) out.add(i to n)
            i += 19
        } else {
            i += 1
        }
    }
    return out
}

/** The status from the subject's first word ("Besteld: …", "Shipped: …"). */
internal fun subjectStatus(subject: String): String? {
    val head = subject.split(':', '|').first().trim().lowercase()
    fun has(words: List<String>) = words.any { head.startsWith(it) }
    return when {
        has(listOf("geannuleerd", "cancel", "storniert", "annul")) -> "Cancelled"
        has(listOf("bezorgd", "delivered", "zugestellt", "livré", "geleverd")) -> "Delivered"
        has(
            listOf(
                "onderweg voor bezorging",
                "wordt vandaag bezorgd",
                "out for delivery",
                "arriving today",
                "wird heute zugestellt",
                "en cours de livraison",
            ),
        ) -> "OutForDelivery"
        has(listOf("verzonden", "shipped", "versandt", "verschickt", "expédié")) -> "InTransit"
        has(listOf("besteld", "ordered", "bestellt", "commandé", "your amazon")) -> "Ordered"
        else -> null
    }
}

private val DELIVERY_WORDS = listOf(
    "bezorgd",
    "geleverd",
    "levering",
    "arriving",
    "arrives",
    "delivery",
    "delivered",
    "zustellung",
    "zugestellt",
    "lieferung",
    "livraison",
    "livré",
)

/** Lines that say when the order arrives. */
private fun isDeliveryLine(line: String): Boolean {
    val l = line.lowercase()
    return DELIVERY_WORDS.any { l.contains(it) } && txCharCount(l) <= 120
}

private val QUANTITY_WORDS = listOf(
    "aantal:",
    "quantity:",
    "qty:",
    "menge:",
    "anzahl:",
    "quantité",
)

private fun isQuantityLine(line: String): Boolean {
    val l = line.trim().lowercase()
    return QUANTITY_WORDS.any { l.startsWith(it) }
}

internal fun itemName(line0: String): String? {
    // Links written out after their text ("Name <https://…>") are left out.
    var line = line0
    while (true) {
        val start = line.indexOf("<http")
        if (start < 0) break
        val e = line.indexOf('>', start)
        val end = if (e < 0) line.length else e + 1
        line = line.substring(0, start) + " " + line.substring(end)
    }
    val name = txWords(line.trim().trimStart('*', '-', '•', '·')).joinToString(" ")
    if (txCharCount(name) < 3 || name.startsWith("http")) return null
    if (txCharCount(name) <= MAX_TITLE) return name
    // Shorten at a word, at a natural break when there is one.
    val cut = txTake(name, MAX_TITLE)
    val p = cut.indexOfFirst { it == ',' || it == '|' }
    val shortened = if (p >= 0 && txUtf8Len(cut.substring(0, p)) >= 20) {
        cut.substring(0, p)
    } else {
        val sp = cut.lastIndexOf(' ')
        if (sp >= 0) cut.substring(0, sp) else cut
    }
    return "${shortened.trimEnd()}…"
}

/** The https links of an HTML document whose host is `www.<domain>` or `<domain>`. */
private fun shopLinks(html: String, domain: String): List<String> {
    val lower = txAsciiLower(html)
    val out = ArrayList<String>()
    var from = 0
    while (true) {
        val p = lower.indexOf("href=", from)
        if (p < 0) break
        val start = p + 5
        val quote = html.getOrNull(start)
        val s: Int
        val end: Int?
        if (quote == '"' || quote == '\'') {
            s = start + 1
            end = html.indexOf(quote, start + 1).takeIf { it >= 0 }
        } else {
            s = start
            end = html.indexOfAny(charArrayOf(' ', '>'), start).takeIf { it >= 0 }
        }
        if (end == null) break
        from = end
        val href = html.substring(s, end).replace("&amp;", "&")
        val u = txHttpsUrl(href.trim()) ?: continue
        val host = runCatching { java.net.URI(u).host }.getOrNull()?.lowercase() ?: continue
        if (host == domain || host == "www.$domain") out.add(u)
    }
    return out
}

/** The link for one order: package tracking first, else the order's page. */
private fun orderLink(links: List<String>, number: String): String? {
    val about = links.filter { it.contains(number) }
    return about.firstOrNull { it.contains("ship-track") || it.contains("progress-tracker") }
        ?: about.firstOrNull { it.contains("order-details") }
        ?: about.firstOrNull()
}

/**
 * Order cards of an Amazon mail (`from` = the sender's address; `text` = the
 * message as plain text; `html` = its HTML for the links, may be empty).
 */
fun shopOrders(from: String, subject: String, text: String, html: String): List<ShopOrder> {
    val domain = amazonDomain(from) ?: return emptyList()
    val numbers = orderNumbers(text)
    val links = shopLinks(html, domain)
    val status = subjectStatus(subject)
    val out = ArrayList<ShopOrder>()
    for ((k, entry) in numbers.withIndex()) {
        val (at, number) = entry
        val previousEnd = if (k == 0) 0 else numbers[k - 1].first + 19
        val next = numbers.getOrNull(k + 1)?.first ?: text.length
        // The delivery line comes before the number, the items after it.
        val delivery = txLines(text.substring(previousEnd, at)).asReversed()
            .firstOrNull { isDeliveryLine(it) }
            ?.let { txWords(it).joinToString(" ") }
        val after = txLines(text.substring(at + 19, next))
        val items = ArrayList<String>()
        for ((i, line) in after.withIndex()) {
            if (isQuantityLine(line)) {
                val name = after.subList(0, i).asReversed().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                    ?.let(::itemName)
                if (name != null) items.add(name)
            }
        }
        val card = SmartCard(
            kind = CardKind.ORDER,
            title = items.firstOrNull(),
            moreItems = maxOf(items.size - 1, 0),
            provider = "Amazon",
            reference = number,
            trackingUrl = orderLink(links, number),
            status = status,
        )
        out.add(ShopOrder(card, delivery))
        if (out.size >= MAX_ORDERS) break
    }
    return out
}
