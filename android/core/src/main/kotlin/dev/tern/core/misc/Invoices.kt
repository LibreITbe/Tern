package dev.tern.core.misc

import dev.tern.core.model.Address
import kotlinx.serialization.Serializable

/**
 * Port of `tern_core::invoices`. Invoice collector: which incoming mail is an
 * invoice (a PDF attachment and an invoice word in the subject or the file
 * name), and where its PDF goes in Files (`<folder>/<year>/<month>`). Done
 * mail gets the keyword [INVOICE_KEYWORD], so another device doesn't file or
 * forward it again.
 */

const val INVOICE_KEYWORD = "\$tern-invoice"
const val DEFAULT_INVOICE_FOLDER = "Invoices"

/** The collector's preferences (synced). */
@Serializable
data class InvoiceCollector(
    val enabled: Boolean = false,
    /** Top-level folder in Files. */
    val folder: String = DEFAULT_INVOICE_FOLDER,
    /** Also forward each invoice here (an accountant or bookkeeping tool); "" = no. */
    val forwardTo: String = "",
) {
    fun normalized(): InvoiceCollector {
        val f = txTake(
            buildString {
                folder.trim().codePoints().forEach { cp ->
                    if (!Character.isISOControl(cp) && cp != '/'.code && cp != '\\'.code) appendCodePoint(cp)
                }
            },
            60,
        )
        val folder = if (f.isEmpty() || f.startsWith('.')) DEFAULT_INVOICE_FOLDER else f
        val list = invoiceParseAddresses(forwardTo.trim())
        val to = if (list != null && list.size == 1) list[0].email else ""
        return copy(folder = folder, forwardTo = to)
    }
}

/** Words that make a PDF an invoice (whole words, any case). */
private val WORDS = listOf(
    "invoice",
    "invoices",
    "factuur",
    "facturen",
    "faktuur",
    "facture",
    "factures",
    "rechnung",
    "fattura",
    "factura",
    "creditnota",
    "creditnote",
    "kreditnota",
    "receipt",
    "kwitantie",
    "betalingsbewijs",
    "aanslagbiljet",
)

private fun isAsciiDigitChar(c: Char) = c in '0'..'9'

private fun hasWord(text: String): Boolean {
    val lower = text.lowercase()
    // Split at every char that isn't alphanumeric (Unicode), like Rust.
    val words = ArrayList<String>()
    val cur = StringBuilder()
    lower.codePoints().forEach { cp ->
        if (Character.isAlphabetic(cp) || Character.isDigit(cp) ||
            Character.getType(cp) == Character.LETTER_NUMBER.toInt() ||
            Character.getType(cp) == Character.OTHER_NUMBER.toInt()
        ) {
            cur.appendCodePoint(cp)
        } else if (cur.isNotEmpty()) {
            words.add(cur.toString()); cur.setLength(0)
        }
    }
    if (cur.isNotEmpty()) words.add(cur.toString())
    return words.any { it in WORDS } ||
        lower.contains("credit note") ||
        // "Factuur2026-001.pdf", "INV-2026-01"
        words.any { w ->
            WORDS.any { k -> w.startsWith(k) && w.substring(k.length).all(::isAsciiDigitChar) } ||
                (w.startsWith("inv") && txUtf8Len(w) > 3 && w.substring(3).all(::isAsciiDigitChar))
        }
}

fun isPdf(mediaType: String, name: String?): Boolean =
    mediaType.equals("application/pdf", ignoreCase = true) ||
        (name != null && name.lowercase().endsWith(".pdf"))

/**
 * Whether a mail with this subject and these attachments (media type, name)
 * is an invoice: a PDF, and an invoice word in the subject or in a PDF's name.
 */
fun isInvoice(subject: String, attachments: List<Pair<String, String?>>): Boolean {
    val pdfs = attachments.filter { (t, n) -> isPdf(t, n) }.map { it.second }
    return pdfs.isNotEmpty() && (hasWord(subject) || pdfs.any { it != null && hasWord(it) })
}

/**
 * The file name in Files: the received date first, so a month's folder sorts
 * by date ("2026-11-27 factuur-123.pdf").
 */
fun invoiceFileName(date: String, original: String?, sender: String): String {
    val base0 = original?.trim()?.takeIf { it.isNotEmpty() } ?: "$sender.pdf"
    val base = if (base0.lowercase().endsWith(".pdf")) base0 else "$base0.pdf"
    val clean = buildString {
        base.codePoints().forEach { cp ->
            if (Character.isISOControl(cp) || cp == '/'.code || cp == '\\'.code) append('_') else appendCodePoint(cp)
        }
    }
    return "$date $clean"
}

// ---- Stand-in for `tern_core::parse_addresses` (compose.rs, ported by another port
// into this package); returns null where Rust returns an error.

private fun invoiceParseAddresses(input: String): List<Address>? {
    val out = ArrayList<Address>()
    for (raw in invoiceSplitOutsideQuotes(input)) {
        val item = raw.trim()
        if (item.isEmpty()) continue
        val lt = item.lastIndexOf('<')
        val name: String?
        val email: String
        if (lt >= 0 && item.endsWith('>')) {
            val n = item.substring(0, lt).trim().trim('"').trim()
            name = n.ifEmpty { null }
            email = item.substring(lt + 1, item.length - 1).trim()
        } else {
            name = null
            email = item
        }
        if (!invoiceValidEmail(email)) return null
        out.add(Address(name, email))
    }
    return out
}

private fun invoiceSplitOutsideQuotes(input: String): List<String> {
    val parts = ArrayList<String>()
    var start = 0
    var quoted = false
    var angle = false
    for ((i, c) in input.withIndex()) {
        when {
            c == '"' -> quoted = !quoted
            c == '<' && !quoted -> angle = true
            c == '>' && !quoted -> angle = false
            (c == ',' || c == ';') && !quoted && !angle -> {
                parts.add(input.substring(start, i)); start = i + 1
            }
        }
    }
    parts.add(input.substring(start))
    return parts
}

private fun invoiceValidEmail(email: String): Boolean {
    val at = email.indexOf('@')
    if (at < 0) return false
    val local = email.substring(0, at)
    val domain = email.substring(at + 1)
    return local.isNotEmpty() && domain.isNotEmpty() && !domain.contains('@') && domain.contains('.') &&
        !domain.startsWith('.') && !domain.endsWith('.') &&
        email.codePoints().noneMatch { txIsWhitespace(it) || it.toChar() in "<>,;\"()" && it < 0x80 }
}
