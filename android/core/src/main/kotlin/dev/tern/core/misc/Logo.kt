package dev.tern.core.misc

import java.net.URI

/**
 * The mail server's logo as the account icon (port of src-tauri logo.rs, pure parts).
 * Stalwart (Enterprise branding) serves `/logo.svg` on its own host; Community has none.
 */
object Logo {
    const val MAX_BYTES = 512 * 1024
    const val MAX_REDIRECTS = 3
    /** Ask the server again after this long (seconds). */
    const val REFRESH_EVERY = 24 * 60 * 60L
    /** Don't retry a failed fetch more often than this (ms). */
    const val RETRY_EVERY_MS = 10 * 60_000L

    /** Redirects stay on the server's own host (never https → http), at most [MAX_REDIRECTS]. */
    fun redirectAllowed(origin: URI, to: URI, hops: Int): Boolean {
        val host = to.host ?: return false
        val scheme = to.scheme?.lowercase()
        return hops <= MAX_REDIRECTS &&
            host.equals(origin.host, ignoreCase = true) &&
            (scheme == "http" || scheme == "https") &&
            !(origin.scheme.equals("https", true) && scheme == "http")
    }

    /** The image type from the bytes (the server's content type is ignored). */
    fun logoType(data: ByteArray): String? = raster(data) ?: if (isSvg(data)) "image/svg+xml" else null

    /** Raster magic bytes (like `remote::sniff_image`). */
    fun raster(b: ByteArray): String? {
        fun at(i: Int, vararg v: Int) = b.size >= i + v.size && v.indices.all { b[i + it].toInt() and 0xFF == v[it] }
        return when {
            at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
            at(0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
            at(0, 0x47, 0x49, 0x46, 0x38) -> "image/gif"
            at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> "image/webp"
            else -> null
        }
    }

    /**
     * An SVG document: optional BOM, whitespace, `<?xml …?>`, comments and a doctype (without
     * internal subset), then the `<svg` root element.
     */
    fun isSvg(data: ByteArray): Boolean {
        var i = if (data.size >= 3 && data[0] == 0xEF.toByte() && data[1] == 0xBB.toByte() && data[2] == 0xBF.toByte()) 3 else 0
        fun ch(j: Int) = (data[j].toInt() and 0xFF).toChar()
        fun startsWith(p: String, ignoreCase: Boolean = false): Boolean =
            data.size - i >= p.length && p.indices.all { ch(i + it).equals(p[it], ignoreCase) }
        fun after(from: Int, needle: String): Int? {
            var j = from
            while (j + needle.length <= data.size) {
                if (needle.indices.all { ch(j + it) == needle[it] }) return j + needle.length
                j++
            }
            return null
        }
        while (true) {
            while (i < data.size && ch(i) in " \t\r\n\u000c") i++
            i = when {
                startsWith("<?xml") -> after(i + 5, "?>") ?: return false
                startsWith("<!--") -> after(i + 4, "-->") ?: return false
                startsWith("<!doctype", ignoreCase = true) -> {
                    var j = i + 9
                    while (j < data.size && ch(j) != '>') {
                        // An internal subset could declare entities: not a logo.
                        if (ch(j) == '[') return false
                        j++
                    }
                    if (j >= data.size) return false
                    j + 1
                }
                else -> break
            }
        }
        if (!startsWith("<svg")) return false
        return data.size > i + 4 && ch(i + 4) in " \t\r\n>/"
    }
}
