package dev.tern.core.misc

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/*
 * Port of `tern_core::server_url`. The Rust version uses the `url` crate (WHATWG URL
 * parsing); this one follows the same rules for what matters here: scheme lower-cased,
 * host lower-cased (IDN → punycode), IPv4 in WHATWG's number forms, IPv6 compressed,
 * default ports dropped, path/query/fragment dropped.
 */

enum class ServerUrlError(val message: String) {
    EMPTY("enter a server address"),
    INVALID("not a valid server address"),
    UNSUPPORTED_SCHEME("only https:// addresses are supported"),
    INSECURE_REMOTE("plain http is only allowed for localhost; use https://"),
    HAS_CREDENTIALS("server address must not contain a username or password"),
}

class ServerUrlException(val error: ServerUrlError) : Exception(error.message)

/**
 * Base URL of a JMAP server (scheme + host + optional port), as typed by the user.
 *
 * Normalisation: a bare host gets `https://`; path, query and fragment are dropped
 * (discovery always goes through `/.well-known/jmap`). Plain `http` is only allowed for
 * loopback hosts, i.e. a local test server.
 */
@Serializable(with = ServerUrlSerializer::class)
class ServerUrl private constructor(
    val scheme: String,
    /** Host name, used e.g. as the only trusted host for discovery redirects (IPv6 in brackets). */
    val host: String,
    val port: Int?,
) {
    /** The URL without trailing slash, e.g. `https://mail.example.com:8443`. */
    fun asStr(): String = "$scheme://$host" + (port?.let { ":$it" } ?: "")

    override fun toString(): String = asStr()
    override fun equals(other: Any?): Boolean = other is ServerUrl && other.asStr() == asStr()
    override fun hashCode(): Int = asStr().hashCode()

    companion object {
        /** Parse, or the reason it isn't a usable server address. */
        fun parseOrError(input0: String): Result<ServerUrl> {
            fun err(e: ServerUrlError) = Result.failure<ServerUrl>(ServerUrlException(e))
            val input = input0.trim()
            if (input.isEmpty()) return err(ServerUrlError.EMPTY)
            val withScheme = if (input.contains("://")) input else "https://$input"
            val sep = withScheme.indexOf("://")
            val scheme = withScheme.substring(0, sep).lowercase()
            if (scheme.isEmpty() || !scheme[0].isAsciiLetter() ||
                !scheme.all { it.isAsciiLetter() || it in '0'..'9' || it in "+-." }
            ) return err(ServerUrlError.INVALID)
            val special = scheme in SPECIAL
            val rest = withScheme.substring(sep + 3)
            val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' || (special && it == '\\') }
            val authority = if (end >= 0) rest.substring(0, end) else rest
            val at = authority.lastIndexOf('@')
            val userinfo = if (at >= 0) authority.substring(0, at) else ""
            val hostPort = if (at >= 0) authority.substring(at + 1) else authority
            val (rawHost, rawPort) = splitHostPort(hostPort) ?: return err(ServerUrlError.INVALID)
            val port = when {
                rawPort.isNullOrEmpty() -> null
                rawPort.all { it in '0'..'9' } -> rawPort.toIntOrNull()?.takeIf { it <= 65535 }
                    ?: return err(ServerUrlError.INVALID)
                else -> return err(ServerUrlError.INVALID)
            }
            val host = parseHost(rawHost, special) ?: return err(ServerUrlError.INVALID)
            if (host.isEmpty()) return err(ServerUrlError.INVALID)
            if (userinfo.isNotEmpty()) {
                // `user@`, `:pw@`, `user:pw@`: anything but an empty username without password.
                return err(ServerUrlError.HAS_CREDENTIALS)
            }
            when {
                scheme == "https" -> {}
                scheme == "http" && isLoopback(host) -> {}
                scheme == "http" -> return err(ServerUrlError.INSECURE_REMOTE)
                else -> return err(ServerUrlError.UNSUPPORTED_SCHEME)
            }
            val effectivePort = if (port != null && port == DEFAULT_PORTS[scheme]) null else port
            return Result.success(ServerUrl(scheme, host, effectivePort))
        }

        /** Parse; throws [ServerUrlException]. */
        fun parse(input: String): ServerUrl = parseOrError(input).getOrThrow()

        /** The error of [parseOrError], or null when it parses. */
        fun errorOf(input: String): ServerUrlError? =
            (parseOrError(input).exceptionOrNull() as? ServerUrlException)?.error

        private val SPECIAL = setOf("http", "https", "ftp", "ws", "wss", "file")
        private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443, "ftp" to 21, "ws" to 80, "wss" to 443)
    }
}

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

/** `host[:port]` or `[v6][:port]`; null when malformed. */
private fun splitHostPort(s: String): Pair<String, String?>? {
    if (s.startsWith('[')) {
        val close = s.indexOf(']')
        if (close < 0) return null
        val after = s.substring(close + 1)
        return when {
            after.isEmpty() -> s.substring(0, close + 1) to null
            after.startsWith(':') -> s.substring(0, close + 1) to after.substring(1)
            else -> null
        }
    }
    val colon = s.indexOf(':')
    return if (colon >= 0) s.substring(0, colon) to s.substring(colon + 1) else s to null
}

/** WHATWG host parsing (the parts a server address needs); null = invalid. */
private fun parseHost(raw: String, special: Boolean): String? {
    if (raw.startsWith('[')) {
        if (!raw.endsWith(']')) return null
        return parseIpv6(raw.substring(1, raw.length - 1))?.let { "[${formatIpv6(it)}]" }
    }
    if (!special) {
        // Opaque host: kept as written (no forbidden code points).
        return if (raw.any { it in FORBIDDEN_HOST || it.isISOControl() }) null else raw
    }
    if (raw.isEmpty()) return ""
    val decoded = percentDecode(raw) ?: return null
    val ascii = try {
        java.net.IDN.toASCII(decoded, java.net.IDN.ALLOW_UNASSIGNED).lowercase()
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (ascii.isEmpty()) return null
    if (ascii.any { it in FORBIDDEN_DOMAIN || it.isISOControl() || it.code > 0x7e }) return null
    if (endsInNumber(ascii)) return parseIpv4(ascii)?.let { formatIpv4(it) }
    return ascii
}

private const val FORBIDDEN_HOST = "\u0000\t\n\r #/:<>?@[\\]^|"
private const val FORBIDDEN_DOMAIN = "\u0000\t\n\r #/:<>?@[\\]^|%"

private fun percentDecode(s: String): String? {
    if (!s.contains('%')) return s
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    val bytes = s.toByteArray(Charsets.UTF_8)
    while (i < bytes.size) {
        val b = bytes[i]
        if (b == '%'.code.toByte() && i + 2 < bytes.size) {
            val hex = String(bytes, i + 1, 2, Charsets.ISO_8859_1)
            val h = if (hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) hex.toInt(16) else null
            if (h != null) {
                out.write(h)
                i += 3
                continue
            }
        }
        out.write(b.toInt())
        i++
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

/** WHATWG "ends in a number": the last (non-empty) label is all digits or 0x-hex. */
private fun endsInNumber(host: String): Boolean {
    val parts = host.split('.').toMutableList()
    if (parts.last().isEmpty()) {
        if (parts.size == 1) return false
        parts.removeAt(parts.size - 1)
    }
    val last = parts.last()
    if (last.isNotEmpty() && last.all { it in '0'..'9' }) return true
    return ipv4Number(last) != null
}

private fun ipv4Number(s0: String): Long? {
    if (s0.isEmpty()) return null
    var s = s0
    var radix = 10
    if (s.length >= 2 && (s.startsWith("0x") || s.startsWith("0X"))) {
        s = s.substring(2)
        radix = 16
    } else if (s.length >= 2 && s.startsWith("0")) {
        s = s.substring(1)
        radix = 8
    }
    if (s.isEmpty()) return 0
    val ok = when (radix) {
        16 -> s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        8 -> s.all { it in '0'..'7' }
        else -> s.all { it in '0'..'9' }
    }
    if (!ok) return null
    return s.toBigInteger(radix).let { if (it > java.math.BigInteger.valueOf(0xffffffffL)) Long.MAX_VALUE else it.toLong() }
}

private fun parseIpv4(host: String): Long? {
    val parts = host.split('.').toMutableList()
    if (parts.last().isEmpty() && parts.size > 1) parts.removeAt(parts.size - 1)
    if (parts.size > 4) return null
    val numbers = parts.map { ipv4Number(it) ?: return null }
    if (numbers.dropLast(1).any { it > 255 }) return null
    val last = numbers.last()
    if (last >= 1L shl (8 * (5 - numbers.size))) return null
    var ipv4 = last
    numbers.dropLast(1).forEachIndexed { i, n -> ipv4 += n shl (8 * (3 - i)) }
    return ipv4
}

private fun formatIpv4(v: Long): String =
    (3 downTo 0).joinToString(".") { ((v shr (8 * it)) and 0xff).toString() }

/** IPv6 literal → 8 pieces, without any lookup; null when malformed. */
private fun parseIpv6(s: String): IntArray? {
    if (s.isEmpty() || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
    val bytes = try {
        java.net.InetAddress.getByName("[$s]").address
    } catch (_: Exception) {
        return null
    }
    val full = when (bytes.size) {
        16 -> bytes
        // IPv4-mapped forms come back as IPv4: map them back.
        4 -> ByteArray(10) + byteArrayOf(-1, -1) + bytes
        else -> return null
    }
    return IntArray(8) { ((full[2 * it].toInt() and 0xff) shl 8) or (full[2 * it + 1].toInt() and 0xff) }
}

/** WHATWG IPv6 serialisation: lower-case hex, the first longest run (≥ 2) of zeros as `::`. */
private fun formatIpv6(p: IntArray): String {
    var bestStart = -1
    var bestLen = 1
    var i = 0
    while (i < 8) {
        if (p[i] == 0) {
            var j = i
            while (j < 8 && p[j] == 0) j++
            if (j - i > bestLen) {
                bestStart = i
                bestLen = j - i
            }
            i = j
        } else {
            i++
        }
    }
    val sb = StringBuilder()
    i = 0
    while (i < 8) {
        if (i == bestStart) {
            sb.append(if (i == 0) "::" else ":")
            i += bestLen
            continue
        }
        sb.append(Integer.toHexString(p[i]))
        if (i < 7) sb.append(':')
        i++
    }
    return sb.toString()
}

private fun isLoopback(host: String): Boolean {
    if (host == "localhost") return true
    val h = host.trimStart('[').trimEnd(']')
    // Rust's IpAddr parsing: dotted-quad IPv4 or an IPv6 literal (no DNS here).
    val v4 = h.split('.')
    if (v4.size == 4 && v4.all { it.isNotEmpty() && it.length <= 3 && it.all { c -> c in '0'..'9' } }) {
        val n = v4.map { it.toInt() }
        return n.all { it <= 255 } && n[0] == 127
    }
    if (h.contains(':')) {
        val p = parseIpv6(h) ?: return false
        return (0 until 7).all { p[it] == 0 } && p[7] == 1
    }
    return false
}

object ServerUrlSerializer : KSerializer<ServerUrl> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("dev.tern.core.misc.ServerUrl", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ServerUrl) = encoder.encodeString(value.asStr())

    override fun deserialize(decoder: Decoder): ServerUrl =
        ServerUrl.parseOrError(decoder.decodeString()).getOrElse { throw SerializationException(it.message) }
}
