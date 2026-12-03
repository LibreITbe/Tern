package dev.tern.core.pgp

import java.util.Base64

/** Port of tern_pgp `autocrypt.rs`: `Autocrypt: addr=…; [prefer-encrypt=mutual;] keydata=<base64 key>`. */
data class Autocrypt(
    /** Lower case. */
    val addr: String,
    val preferEncrypt: Boolean,
    val key: PublicKey,
) {
    companion object {
        /**
         * Parse an Autocrypt header value (folding whitespace allowed). Null when it is
         * malformed, has an unknown critical attribute, or the key doesn't carry `addr`.
         */
        fun parse(value: String): Autocrypt? {
            var addr: String? = null
            var prefer = false
            var keydata: String? = null
            for (attr in value.split(';')) {
                val eq = attr.indexOf('=').takeIf { it >= 0 } ?: return null
                val k = attr.substring(0, eq).trim().lowercase()
                val v = attr.substring(eq + 1).trim()
                when {
                    k == "addr" -> addr = v.trim('<', '>').lowercase()
                    k == "prefer-encrypt" -> prefer = v.equals("mutual", ignoreCase = true)
                    k == "keydata" -> keydata = v
                    // Non-critical attributes start with an underscore; others make the header invalid.
                    k.startsWith("_") -> {}
                    else -> return null
                }
            }
            val a = addr?.takeIf { it.contains('@') } ?: return null
            val clean = keydata?.filterNot { it.isWhitespace() } ?: return null
            val bytes = runCatching { Base64.getDecoder().decode(clean) }.getOrNull() ?: return null
            val key = runCatching { PublicKey.fromBytes(bytes) }.getOrNull() ?: return null
            return if (a in key.info().emails) Autocrypt(a, prefer, key) else null
        }

        /** Our header value for [addr] with [key]: keydata folded in lines of 76. Starts with `addr=`. */
        fun header(addr: String, key: PublicKey, preferEncrypt: Boolean): String {
            val data = Base64.getEncoder().encodeToString(key.toBytes())
            val out = StringBuilder("addr=${addr.trim().lowercase()}; ")
            if (preferEncrypt) out.append("prefer-encrypt=mutual; ")
            out.append("keydata=")
            for (chunk in data.chunked(76)) out.append("\r\n ").append(chunk)
            return out.toString()
        }
    }
}
