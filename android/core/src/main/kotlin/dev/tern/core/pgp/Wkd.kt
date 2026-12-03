package dev.tern.core.pgp

import java.security.MessageDigest

/** Port of tern_pgp `wkd.rs`: Web Key Directory lookup URLs (the app fetches, only when asked). */
object Wkd {
    /** z-base-32 (RFC 6189 alphabet), as WKD hashes the local part. */
    internal fun zbase32(data: ByteArray): String {
        val alphabet = "ybndrfg8ejkmcpqxot1uwisza345h769"
        val out = StringBuilder()
        var buffer = 0L
        var bits = 0
        for (b in data) {
            buffer = ((buffer shl 8) or (b.toLong() and 0xff)) and 0xffffL
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[((buffer shr bits) and 31).toInt()])
            }
        }
        if (bits > 0) out.append(alphabet[((buffer shl (5 - bits)) and 31).toInt()])
        return out.toString()
    }

    private fun percent(s: String): String = s.toByteArray(Charsets.UTF_8).joinToString("") { byte ->
        val b = byte.toInt() and 0xff
        val c = b.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") c.toString() else "%%%02X".format(b)
    }

    /** The advanced and the direct lookup URL for [email], in that order; null for a non-address. */
    fun urls(email: String): List<String>? {
        val e = email.trim()
        val at = e.lastIndexOf('@').takeIf { it >= 0 } ?: return null
        val local = e.substring(0, at)
        val domain = e.substring(at + 1).lowercase()
        val valid = domain.all { (it.code < 128 && it.isLetterOrDigit()) || it == '-' || it == '.' }
        if (local.isEmpty() || domain.isEmpty() || !domain.contains('.') || !valid) return null
        val digest = MessageDigest.getInstance("SHA-1").digest(local.lowercase().toByteArray(Charsets.UTF_8))
        val hash = zbase32(digest)
        val l = percent(local)
        return listOf(
            "https://openpgpkey.$domain/.well-known/openpgpkey/$domain/hu/$hash?l=$l",
            "https://$domain/.well-known/openpgpkey/hu/$hash?l=$l",
        )
    }
}
