package dev.tern.core.pgp

import dev.tern.core.model.Address
import java.security.SecureRandom
import java.util.Base64

/*
 * Port of tern_pgp `mime.rs`: building the RFC 5322 message Tern sends itself (the server
 * can't build a PGP/MIME message from a body structure, RFC 3156), and a small reader for
 * what comes out of a decrypted message or a multipart/signed one (headers, multiparts,
 * transfer encodings, charsets).
 *
 * Everything built is 7-bit with CRLF line ends, as RFC 3156 requires for signed content:
 * text is quoted-printable (lines starting with "From ", "-" or "." encoded too), everything
 * else base64. S/MIME uses the same builder and reader.
 */

/** A part of the outgoing content: an inline image (with Content-ID) or an attachment. */
class Leaf(
    val mimeType: String,
    val name: String? = null,
    /** Content-ID without `<>`. */
    val cid: String? = null,
    val data: ByteArray,
) {
    override fun equals(other: Any?) = other is Leaf && other.mimeType == mimeType && other.name == name &&
        other.cid == cid && other.data.contentEquals(data)
    override fun hashCode() = mimeType.hashCode() * 31 + data.contentHashCode()
    override fun toString() = "Leaf($mimeType, $name, $cid, ${data.size} bytes)"
}

/** What goes into the message headers. */
data class Envelope(
    val from: Address? = null,
    val to: List<Address> = emptyList(),
    val cc: List<Address> = emptyList(),
    val subject: String = "",
    /** Without `<>`. */
    val messageId: String = "",
    val inReplyTo: List<String> = emptyList(),
    val references: List<String> = emptyList(),
    /** Unix seconds. */
    val date: Long = 0,
    /** More headers, values already folded/encoded as needed (Autocrypt, Disposition-Notification-To). */
    val extra: List<Pair<String, String>> = emptyList(),
)

object Mime {
    private val random = SecureRandom()
    private val B64 = Base64.getEncoder()

    private fun boundary(): String = "=_tern_%016x%016x".format(random.nextLong(), random.nextLong())

    // --- encoding ------------------------------------------------------------------------

    /** Normalise line ends to CRLF. */
    fun crlf(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(data.size + data.size / 32)
        var prev = 0.toByte()
        for (b in data) {
            if (b == '\n'.code.toByte() && prev != '\r'.code.toByte()) out.write('\r'.code)
            out.write(b.toInt())
            prev = b
        }
        return out.toByteArray()
    }

    private fun startsWith(b: ByteArray, at: Int, prefix: String): Boolean {
        if (at + prefix.length > b.size) return false
        for (i in prefix.indices) if (b[at + i] != prefix[i].code.toByte()) return false
        return true
    }

    /** Quoted-printable (RFC 2045 §6.7) of text, hard line breaks as CRLF. */
    fun quotedPrintable(text: String): String {
        val t = text.replace("\r\n", "\n").replace('\r', '\n')
        val out = StringBuilder(t.length + t.length / 8)
        for ((n, line) in t.split('\n').withIndex()) {
            if (n > 0) out.append("\r\n")
            val bytes = line.toByteArray(Charsets.UTF_8)
            var col = 0
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xff
                val last = i + 1 == bytes.size
                val atStart = col == 0
                val encode = !(b == ' '.code || b == '\t'.code || b in 33..126) ||
                    b == '='.code ||
                    ((b == ' '.code || b == '\t'.code) && last) ||
                    // Keep signed text safe from "From " mangling and dash-escaping.
                    (atStart && b == '-'.code) ||
                    (atStart && b == 'F'.code && startsWith(bytes, i, "From ")) ||
                    (atStart && b == '.'.code)
                val piece = if (encode) "=%02X".format(b) else b.toChar().toString()
                // Soft line break: keep lines at most 76 characters (incl. "=").
                if (col + piece.length > 75) {
                    out.append("=\r\n")
                    col = 0
                    if (!encode && (b == '-'.code || b == '.'.code || startsWith(bytes, i, "From "))) {
                        val p = "=%02X".format(b)
                        col += p.length
                        out.append(p)
                        continue
                    }
                }
                col += piece.length
                out.append(piece)
            }
        }
        return out.toString()
    }

    /** Base64 in lines of 76 (no trailing line break). */
    fun base64Lines(data: ByteArray): String = B64.encodeToString(data).chunked(76).joinToString("\r\n")

    /** An RFC 2047 encoded word for non-ASCII header text; ASCII stays as is. */
    fun encodeWord(text: String): String {
        if (text.all { it.code < 128 } && !text.contains("=?") && text.none { it == '\r' || it == '\n' }) return text
        // Encoded words are at most 75 characters: chunks of at most 45 bytes, on char boundaries.
        val words = mutableListOf<String>()
        val chunk = StringBuilder()
        var size = 0
        var i = 0
        val clean = text.filter { it != '\r' && it != '\n' }
        while (i < clean.length) {
            val cp = clean.codePointAt(i)
            val s = String(Character.toChars(cp))
            val len = s.toByteArray(Charsets.UTF_8).size
            if (size + len > 45) {
                words += "=?utf-8?B?" + B64.encodeToString(chunk.toString().toByteArray(Charsets.UTF_8)) + "?="
                chunk.setLength(0); size = 0
            }
            chunk.append(s); size += len
            i += Character.charCount(cp)
        }
        if (chunk.isNotEmpty()) words += "=?utf-8?B?" + B64.encodeToString(chunk.toString().toByteArray(Charsets.UTF_8)) + "?="
        return words.joinToString("\r\n ")
    }

    private fun isAscii(s: String) = s.all { it.code < 128 }

    private fun quoteParam(value: String): String =
        if (isAscii(value)) "\"" + value.replace("\r", "").replace("\n", "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        else "\"" + encodeWord(value) + "\""

    /** `"Name" <addr>` (name encoded when needed). */
    fun formatAddress(a: Address): String {
        val email = a.email.filterNot { it in "\r\n<>, " }
        val name = a.name?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            name == null -> "<$email>"
            isAscii(name) -> "${quoteParam(name)} <$email>"
            else -> "${encodeWord(name)} <$email>"
        }
    }

    private fun addressList(list: List<Address>) = list.joinToString(",\r\n ") { formatAddress(it) }

    private fun ids(list: List<String>) = list.joinToString("\r\n ") { "<" + it.trim('<', '>').replace("\r", "").replace("\n", "") + ">" }

    /** RFC 5322 date (UTC) for unix seconds. */
    fun rfc2822Date(secs: Long): String {
        val d = java.time.Instant.ofEpochSecond(secs).atZone(java.time.ZoneOffset.UTC)
        val days = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val months = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        return "%s, %d %s %d %02d:%02d:%02d +0000".format(
            days[d.dayOfWeek.value - 1], d.dayOfMonth, months[d.monthValue - 1], d.year, d.hour, d.minute, d.second,
        )
    }

    private fun textPart(mime: String, text: String): ByteArray =
        "Content-Type: $mime; charset=\"utf-8\"\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n${quotedPrintable(text)}\r\n"
            .toByteArray(Charsets.US_ASCII)

    private fun leafPart(leaf: Leaf, inline: Boolean): ByteArray {
        val mime = leaf.mimeType.filterNot { it in "\r\n;\"" }
        val h = StringBuilder()
        if (leaf.name != null) h.append("Content-Type: $mime; name=${quoteParam(leaf.name)}\r\n") else h.append("Content-Type: $mime\r\n")
        h.append("Content-Transfer-Encoding: base64\r\n")
        leaf.cid?.let { h.append("Content-ID: <${it.filterNot { c -> c in "\r\n<>" }}>\r\n") }
        val disposition = if (inline) "inline" else "attachment"
        if (leaf.name != null) h.append("Content-Disposition: $disposition; filename=${quoteParam(leaf.name)}\r\n")
        else h.append("Content-Disposition: $disposition\r\n")
        h.append("\r\n").append(base64Lines(leaf.data)).append("\r\n")
        return h.toString().toByteArray(Charsets.US_ASCII)
    }

    private fun multipart(subtype: String, extra: String, parts: List<ByteArray>): ByteArray {
        val b = boundary()
        val out = java.io.ByteArrayOutputStream()
        out.write("Content-Type: multipart/$subtype; boundary=\"$b\"$extra\r\n\r\n".toByteArray())
        for (p in parts) {
            out.write("--$b\r\n".toByteArray())
            out.write(p)
            out.write("\r\n".toByteArray())
        }
        out.write("--$b--\r\n".toByteArray())
        return out.toByteArray()
    }

    /** Headers repeated inside an encrypted part (protected headers v1). */
    private fun protectedHeaders(env: Envelope): String {
        val h = StringBuilder("Subject: ${encodeWord(env.subject)}\r\n")
        env.from?.let { h.append("From: ${formatAddress(it)}\r\n") }
        if (env.to.isNotEmpty()) h.append("To: ${addressList(env.to)}\r\n")
        if (env.cc.isNotEmpty()) h.append("Cc: ${addressList(env.cc)}\r\n")
        return h.toString()
    }

    /**
     * The message content as one MIME entity: alternative[text, html], inside related[…, inline
     * images] if any, inside mixed[…, attachments] if any. With [protect], the envelope's
     * headers are repeated in it (for encrypted mail).
     */
    fun contentEntity(text: String, html: String, inline: List<Leaf>, attachments: List<Leaf>, protect: Envelope?): ByteArray {
        var entity = multipart("alternative", "", listOf(textPart("text/plain", text), textPart("text/html", html)))
        if (inline.isNotEmpty()) entity = multipart("related", "", listOf(entity) + inline.map { leafPart(it, true) })
        if (attachments.isNotEmpty()) entity = multipart("mixed", "", listOf(entity) + attachments.map { leafPart(it, false) })
        if (protect == null) return entity
        val split = findHeaderEnd(entity) ?: (0 to 0)
        val head = String(entity, 0, split.first, Charsets.US_ASCII).trimEnd()
        val out = java.io.ByteArrayOutputStream()
        out.write("$head; protected-headers=\"v1\"\r\n${protectedHeaders(protect)}\r\n".toByteArray(Charsets.US_ASCII))
        out.write(entity, split.second, entity.size - split.second)
        return out.toByteArray()
    }

    /** multipart/signed (RFC 3156 §5) around [entity], with the armored detached [signature] over exactly it. */
    fun signedEntity(entity: ByteArray, signature: String): ByteArray {
        val b = boundary()
        val out = java.io.ByteArrayOutputStream()
        out.write(("Content-Type: multipart/signed; micalg=pgp-sha256;\r\n protocol=\"application/pgp-signature\"; boundary=\"$b\"\r\n\r\n" +
            "This is an OpenPGP/MIME signed message (RFC 4880 and 3156)\r\n--$b\r\n").toByteArray())
        out.write(entity)
        out.write(("\r\n--$b\r\nContent-Type: application/pgp-signature; name=\"signature.asc\"\r\n" +
            "Content-Description: OpenPGP digital signature\r\n" +
            "Content-Disposition: attachment; filename=\"signature.asc\"\r\n\r\n").toByteArray())
        out.write(crlf(signature.trimEnd().toByteArray()))
        out.write("\r\n--$b--\r\n".toByteArray())
        return out.toByteArray()
    }

    /** multipart/encrypted (RFC 3156 §4) holding the armored OpenPGP message. */
    fun encryptedEntity(armored: String): ByteArray {
        val b = boundary()
        val out = java.io.ByteArrayOutputStream()
        out.write(("Content-Type: multipart/encrypted;\r\n protocol=\"application/pgp-encrypted\"; boundary=\"$b\"\r\n\r\n" +
            "This is an OpenPGP/MIME encrypted message (RFC 4880 and 3156)\r\n" +
            "--$b\r\nContent-Type: application/pgp-encrypted\r\n" +
            "Content-Description: PGP/MIME version identification\r\n\r\nVersion: 1\r\n\r\n" +
            "--$b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n" +
            "Content-Description: OpenPGP encrypted message\r\n" +
            "Content-Disposition: inline; filename=\"encrypted.asc\"\r\n\r\n").toByteArray())
        out.write(crlf(armored.trimEnd().toByteArray()))
        out.write("\r\n--$b--\r\n".toByteArray())
        return out.toByteArray()
    }

    /** The whole RFC 5322 message: envelope headers, then [entity] (which starts with its own Content-Type). */
    fun message(env: Envelope, entity: ByteArray): ByteArray {
        val h = StringBuilder()
        env.from?.let { h.append("From: ${formatAddress(it)}\r\n") }
        if (env.to.isNotEmpty()) h.append("To: ${addressList(env.to)}\r\n")
        if (env.cc.isNotEmpty()) h.append("Cc: ${addressList(env.cc)}\r\n")
        h.append("Subject: ${encodeWord(env.subject)}\r\n")
        h.append("Date: ${rfc2822Date(env.date)}\r\n")
        h.append("Message-ID: ${ids(listOf(env.messageId))}\r\n")
        if (env.inReplyTo.isNotEmpty()) h.append("In-Reply-To: ${ids(env.inReplyTo)}\r\n")
        if (env.references.isNotEmpty()) h.append("References: ${ids(env.references)}\r\n")
        for ((name, value) in env.extra) h.append("$name: $value\r\n")
        h.append("MIME-Version: 1.0\r\n")
        return h.toString().toByteArray(Charsets.UTF_8) + entity
    }

    // --- reading --------------------------------------------------------------------------

    /** (end of the header block, start of the body), or null without a blank line. */
    internal fun findHeaderEnd(raw: ByteArray, from: Int = 0, to: Int = raw.size): Pair<Int, Int>? {
        val cr = '\r'.code.toByte(); val lf = '\n'.code.toByte()
        if (to - from >= 2 && raw[from] == cr && raw[from + 1] == lf) return from to from + 2
        if (to - from >= 1 && raw[from] == lf) return from to from + 1
        var i = from
        while (i < to) {
            if (raw[i] == lf) {
                if (i + 2 < to && raw[i + 1] == cr && raw[i + 2] == lf) return i + 1 to i + 3
                if (i + 1 < to && raw[i + 1] == lf) return i + 1 to i + 2
            }
            i++
        }
        return null
    }

    /** Decode a body in a charset Tern knows (UTF-8, ASCII, Latin-1, Windows-1252); else UTF-8. */
    fun decodeCharset(bytes: ByteArray, charset: String): String = when (charset.trim().lowercase()) {
        "iso-8859-1", "latin1", "iso_8859-1", "l1" -> String(CharArray(bytes.size) { (bytes[it].toInt() and 0xff).toChar() })
        "windows-1252", "cp1252" -> String(CharArray(bytes.size) { cp1252(bytes[it].toInt() and 0xff) })
        else -> String(bytes, Charsets.UTF_8)
    }

    private val HIGH = charArrayOf(
        '€', '\u0081', '‚', 'ƒ', '„', '…', '†', '‡', 'ˆ', '‰', 'Š', '‹', 'Œ', '\u008d', 'Ž', '\u008f',
        '\u0090', '‘', '’', '“', '”', '•', '–', '—', '˜', '™', 'š', '›', 'œ', '\u009d', 'ž', 'Ÿ',
    )

    private fun cp1252(b: Int): Char = if (b in 0x80 until 0xa0) HIGH[b - 0x80] else b.toChar()

    /** Decode RFC 2047 encoded words (`=?utf-8?B?…?=`, `=?iso-8859-1?Q?…?=`). */
    fun decodeWords(s: String): String {
        if (!s.contains("=?")) return s
        val out = StringBuilder()
        var rest = s
        var lastWasWord = false
        while (true) {
            val start = rest.indexOf("=?")
            if (start < 0) break
            val before = rest.substring(0, start)
            val from = rest.substring(start)
            val decoded = parseWord(from)
            if (decoded != null) {
                // Whitespace between two encoded words is dropped.
                if (!(lastWasWord && before.isBlank())) out.append(before)
                out.append(decoded.first)
                rest = from.substring(decoded.second)
                lastWasWord = true
            } else {
                out.append(before).append("=?")
                rest = from.substring(2)
                lastWasWord = false
            }
        }
        out.append(rest)
        return out.toString()
    }

    private fun parseWord(s: String): Pair<String, Int>? {
        if (!s.startsWith("=?")) return null
        val inner = s.substring(2)
        val q1 = inner.indexOf('?').takeIf { it >= 0 } ?: return null
        val charsetRaw = inner.substring(0, q1)
        val rest1 = inner.substring(q1 + 1)
        val q2 = rest1.indexOf('?').takeIf { it >= 0 } ?: return null
        val enc = rest1.substring(0, q2)
        val rest = rest1.substring(q2 + 1)
        val end = rest.indexOf("?=").takeIf { it >= 0 } ?: return null
        val text = rest.substring(0, end)
        val used = 2 + charsetRaw.length + 1 + enc.length + 1 + end + 2
        val charset = charsetRaw.split('*').first()
        val bytes: ByteArray = when (enc.uppercase()) {
            "B" -> runCatching { Base64.getDecoder().decode(text.trim()) }.getOrNull() ?: return null
            "Q" -> {
                val out = java.io.ByteArrayOutputStream()
                var i = 0
                while (i < text.length) {
                    when (val c = text[i]) {
                        '_' -> out.write(' '.code)
                        '=' -> {
                            if (i + 3 > text.length) return null
                            out.write(text.substring(i + 1, i + 3).toIntOrNull(16) ?: return null)
                            i += 2
                        }
                        else -> out.write(c.code)
                    }
                    i++
                }
                out.toByteArray()
            }
            else -> return null
        }
        return decodeCharset(bytes, charset) to used
    }

    /** Undo quoted-printable (RFC 2045 §6.7). */
    fun decodeQuotedPrintable(body: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(body.size)
        var i = 0
        while (i < body.size) {
            val b = body[i]
            if (b == '='.code.toByte()) {
                var j = i + 1
                while (j < body.size && (body[j] == ' '.code.toByte() || body[j] == '\t'.code.toByte())) j++
                if (j + 1 < body.size && body[j] == '\r'.code.toByte() && body[j + 1] == '\n'.code.toByte()) { i = j + 2; continue }
                if (j < body.size && body[j] == '\n'.code.toByte()) { i = j + 1; continue }
                if (i + 2 < body.size) {
                    val v = String(body, i + 1, 2, Charsets.ISO_8859_1).toIntOrNull(16)
                    if (v != null) { out.write(v); i += 3; continue }
                }
            }
            out.write(b.toInt())
            i++
        }
        return out.toByteArray()
    }

    /** The detached-signature pieces of a multipart/signed entity: (exact signed bytes in CRLF form, signature). */
    fun signedParts(entity: Entity): Pair<ByteArray, ByteArray>? {
        if (entity.contentType().value != "multipart/signed") return null
        val children = entity.children()
        if (children.size < 2) return null
        if (!children[1].contentType().value.contains("pgp-signature")) return null
        return crlf(children[0].raw) to children[1].decoded()
    }

    /** The armored (or binary) OpenPGP message of a multipart/encrypted entity. */
    fun encryptedPayload(entity: Entity): ByteArray? {
        val ct = entity.contentType()
        if (ct.value != "multipart/encrypted" || ct.param("protocol")?.contains("pgp") != true) return null
        return entity.children().firstOrNull { it.contentType().value == "application/octet-stream" }?.decoded()
    }

    /** Read decrypted (or signed) content into body pieces and parts. */
    fun readContent(raw: ByteArray): Content {
        val top = Entity.parse(raw)
        val content = Content()
        if (top.contentType().param("protected-headers") != null || top.header("Subject") != null) {
            content.subject = top.header("Subject")?.let(::decodeWords)
        }
        walk(top, content, 0)
        return content
    }

    private fun isAttachment(e: Entity) = e.disposition()?.value == "attachment"

    private fun walk(e: Entity, out: Content, depth: Int) {
        if (depth > 20) return
        val v = e.contentType().value
        when {
            v == "multipart/alternative" -> {
                val children = e.children()
                val pick = children.lastOrNull { val t = it.contentType().value; t == "text/html" || t == "multipart/related" || t == "multipart/mixed" }
                    ?: children.lastOrNull { it.contentType().value == "text/plain" } ?: children.firstOrNull()
                pick?.let { walk(it, out, depth + 1) }
            }
            v == "multipart/related" -> {
                val children = e.children()
                if (children.isNotEmpty()) {
                    walk(children[0], out, depth + 1)
                    children.drop(1).forEach { out.parts += leafOf(it) }
                }
            }
            v == "multipart/signed" -> {
                if (out.signed == null) out.signed = signedParts(e)
                e.children().firstOrNull()?.let { walk(it, out, depth + 1) }
            }
            v == "multipart/encrypted" -> if (out.nestedEncrypted == null) out.nestedEncrypted = encryptedPayload(e)
            v.startsWith("multipart/") -> e.children().forEach { walk(it, out, depth + 1) }
            // Legacy display of protected headers (Thunderbird): the subject comes from the headers.
            v == "text/rfc822-headers" -> {}
            v == "text/html" && !isAttachment(e) -> out.body += Piece.Html(e.text())
            v == "text/plain" && !isAttachment(e) -> out.body += Piece.Text(e.text())
            v.startsWith("image/") && !isAttachment(e) && e.header("Content-ID") == null -> {
                out.parts += leafOf(e)
                out.body += Piece.Image(out.parts.size - 1)
            }
            else -> out.parts += leafOf(e)
        }
    }

    private fun leafOf(e: Entity) = Leaf(
        mimeType = e.contentType().value,
        name = e.fileName(),
        cid = e.header("Content-ID")?.trim()?.trimStart('<')?.trimEnd('>')?.takeIf { it.isNotEmpty() },
        data = e.decoded(),
    )
}

/** A Content-Type (or Content-Disposition) value: lower-cased value and parameters. */
data class HeaderValue(val value: String, val params: List<Pair<String, String>>) {
    fun param(name: String): String? = params.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    companion object {
        /** Parse `value; a=b; c="d e"; name*=utf-8''%C3%A9` (RFC 2045, 2231). */
        fun parse(raw: String): HeaderValue {
            val parts = splitParams(raw).toMutableList()
            val value = parts.firstOrNull()?.trim()?.lowercase() ?: ""
            if (parts.isNotEmpty()) parts.removeAt(0)
            val params = mutableListOf<Pair<String, String>>()
            data class Cont(val name: String, val index: Int, val extended: Boolean, val v: String)
            val continued = mutableListOf<Cont>()
            for (p in parts) {
                val eq = p.indexOf('=').takeIf { it >= 0 } ?: continue
                val k = p.substring(0, eq).trim().lowercase()
                val v = unquote(p.substring(eq + 1).trim())
                val star = k.indexOf('*')
                if (star >= 0) {
                    val base = k.substring(0, star)
                    val rest = k.substring(star + 1)
                    val extended = rest.endsWith("*") || rest.isEmpty()
                    val index = rest.trimEnd('*').toIntOrNull() ?: 0
                    continued += Cont(base, index, extended, v)
                } else params += k to v
            }
            continued.sortWith(compareBy({ it.name }, { it.index }))
            var i = 0
            while (i < continued.size) {
                val name = continued[i].name
                val bytes = java.io.ByteArrayOutputStream()
                var charset = "utf-8"
                while (i < continued.size && continued[i].name == name) {
                    val c = continued[i]
                    var v = c.v
                    if (c.extended && c.index == 0) {
                        val pieces = v.split('\'', limit = 3)
                        if (pieces.size == 3) { charset = pieces[0].lowercase(); v = pieces[2] }
                    }
                    if (c.extended) bytes.write(percentDecode(v)) else bytes.write(v.toByteArray(Charsets.UTF_8))
                    i++
                }
                params.removeAll { it.first == name }
                params += name to Mime.decodeCharset(bytes.toByteArray(), charset)
            }
            return HeaderValue(value, params)
        }

        private fun percentDecode(s: String): ByteArray {
            val b = s.toByteArray(Charsets.UTF_8)
            val out = java.io.ByteArrayOutputStream(b.size)
            var i = 0
            while (i < b.size) {
                if (b[i] == '%'.code.toByte() && i + 2 < b.size) {
                    val v = String(b, i + 1, 2, Charsets.ISO_8859_1).toIntOrNull(16)
                    if (v != null) { out.write(v); i += 3; continue }
                }
                out.write(b[i].toInt()); i++
            }
            return out.toByteArray()
        }

        private fun unquote(v: String): String {
            if (v.length >= 2 && v.startsWith('"') && v.endsWith('"')) {
                val inner = v.substring(1, v.length - 1)
                val out = StringBuilder(inner.length)
                var escaped = false
                for (c in inner) {
                    when {
                        escaped -> { out.append(c); escaped = false }
                        c == '\\' -> escaped = true
                        else -> out.append(c)
                    }
                }
                return Mime.decodeWords(out.toString())
            }
            return Mime.decodeWords(v)
        }

        /** Split on `;` outside quotes. */
        private fun splitParams(s: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var quoted = false; var escaped = false
            for (c in s) {
                if (escaped) { cur.append(c); escaped = false; continue }
                when {
                    c == '\\' && quoted -> { cur.append(c); escaped = true }
                    c == '"' -> { quoted = !quoted; cur.append(c) }
                    c == ';' && !quoted -> { out += cur.toString(); cur.setLength(0) }
                    else -> cur.append(c)
                }
            }
            out += cur.toString()
            return out
        }
    }
}

/** A parsed MIME entity (copies of its bytes). */
class Entity private constructor(
    /** The whole entity (headers and body) exactly as it came. */
    val raw: ByteArray,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun contentType(): HeaderValue = header("Content-Type")?.let(HeaderValue::parse)
        ?: HeaderValue("text/plain", listOf("charset" to "us-ascii"))

    fun disposition(): HeaderValue? = header("Content-Disposition")?.let(HeaderValue::parse)

    /** The file name (disposition `filename`, else type `name`). */
    fun fileName(): String? = (disposition()?.param("filename") ?: contentType().param("name"))?.takeIf { it.isNotBlank() }

    /** The parts of a multipart entity (empty for anything else). */
    fun children(): List<Entity> {
        val ct = contentType()
        if (!ct.value.startsWith("multipart/")) return emptyList()
        val b = ct.param("boundary")?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val delim = "--$b".toByteArray(Charsets.ISO_8859_1)
        val lf = '\n'.code.toByte(); val cr = '\r'.code.toByte()
        data class Line(val start: Int, val next: Int, val closing: Boolean)
        val lines = mutableListOf<Line>()
        var pos = 0
        while (pos <= body.size) {
            var end = pos
            while (end < body.size && body[end] != lf) end++
            var lineEnd = end
            if (lineEnd > pos && body[lineEnd - 1] == cr) lineEnd--
            if (lineEnd - pos >= delim.size && (delim.indices).all { body[pos + it] == delim[it] }) {
                var restEnd = lineEnd
                val restStart = pos + delim.size
                while (restEnd > restStart && (body[restEnd - 1].toInt().toChar()).isWhitespace()) restEnd--
                val rest = String(body, restStart, restEnd - restStart, Charsets.ISO_8859_1)
                if (rest.isEmpty()) lines += Line(pos, minOf(end + 1, body.size), false)
                else if (rest == "--") lines += Line(pos, minOf(end + 1, body.size), true)
            }
            if (end >= body.size) break
            pos = end + 1
        }
        val parts = mutableListOf<Entity>()
        for (w in lines.windowed(2)) {
            if (w[0].closing) break
            val start = w[0].next
            var end = w[1].start
            // The line break before a delimiter belongs to the delimiter.
            if (end > start && body[end - 1] == lf) {
                end--
                if (end > start && body[end - 1] == cr) end--
            }
            parts += parse(body.copyOfRange(start, maxOf(end, start)))
        }
        return parts
    }

    /** The body with its transfer encoding undone. */
    fun decoded(): ByteArray = when (header("Content-Transfer-Encoding")?.trim()?.lowercase()) {
        "base64" -> {
            val clean = String(body, Charsets.ISO_8859_1).filterNot { it.isWhitespace() }.trimEnd('=')
            runCatching { Base64.getDecoder().decode(padded(clean)) }.getOrDefault(ByteArray(0))
        }
        "quoted-printable" -> Mime.decodeQuotedPrintable(body)
        else -> body.copyOf()
    }

    private fun padded(s: String): String = when (s.length % 4) { 2 -> "$s=="; 3 -> "$s="; else -> s }

    /** The decoded body as text in its charset. */
    fun text(): String = Mime.decodeCharset(decoded(), contentType().param("charset") ?: "utf-8")

    companion object {
        fun parse(raw: ByteArray): Entity {
            val split = Mime.findHeaderEnd(raw)
            val (head, body) = when {
                split != null -> raw.copyOfRange(0, split.first) to raw.copyOfRange(split.second, raw.size)
                // No blank line: all headers if it looks like headers, else all body.
                raw.take(200).any { it == ':'.code.toByte() } -> raw to ByteArray(0)
                else -> ByteArray(0) to raw
            }
            val headers = mutableListOf<Pair<String, String>>()
            for (l in String(head, Charsets.UTF_8).split('\n')) {
                val line = l.trimEnd('\r')
                if (line.startsWith(' ') || line.startsWith('\t')) {
                    if (headers.isNotEmpty()) {
                        val last = headers.removeAt(headers.size - 1)
                        headers += last.first to (last.second + " " + line.trim())
                    }
                } else {
                    val c = line.indexOf(':')
                    if (c >= 0) headers += line.substring(0, c).trim() to line.substring(c + 1).trim()
                }
            }
            return Entity(raw, headers, body)
        }
    }
}

/** One displayable piece of a decrypted message, in order. */
sealed class Piece {
    data class Html(val html: String) : Piece()
    data class Text(val text: String) : Piece()
    /** An image shown in the body: index into [Content.parts]. */
    data class Image(val index: Int) : Piece()
}

/** A message's content, read for the reader. */
class Content {
    val body = mutableListOf<Piece>()
    /** Every non-body part (inline images with their cid, attachments). */
    val parts = mutableListOf<Leaf>()
    /** The protected Subject inside an encrypted message, if it has one. */
    var subject: String? = null
    /** A multipart/signed found inside: (signed bytes, signature). */
    var signed: Pair<ByteArray, ByteArray>? = null
    /** An encrypted part nested inside (e.g. a forwarded encrypted message). */
    var nestedEncrypted: ByteArray? = null
}
