package dev.tern.core.mail

/*
 * Small string helpers that behave like Rust's `str` methods the ported code relies on
 * (ASCII-only case changes, Unicode whitespace, counting code points).
 */

/** Rust `to_ascii_lowercase`: only A–Z change, so indices stay the same. */
internal fun String.asciiLower(): String {
    if (none { it in 'A'..'Z' }) return this
    val sb = StringBuilder(length)
    for (c in this) sb.append(if (c in 'A'..'Z') c + 32 else c)
    return sb.toString()
}

/** Rust `eq_ignore_ascii_case`. */
internal fun String.eqIgnoreAsciiCase(other: String): Boolean =
    length == other.length && asciiLower() == other.asciiLower()

internal fun Char.isAsciiDigit() = this in '0'..'9'
internal fun Char.isAsciiUpper() = this in 'A'..'Z'
internal fun Char.isAsciiAlpha() = this in 'a'..'z' || this in 'A'..'Z'
internal fun Char.isAsciiAlnum() = isAsciiAlpha() || isAsciiDigit()
internal fun Char.isAsciiHex() = isAsciiDigit() || this in 'a'..'f' || this in 'A'..'F'

/** Rust `char::is_alphanumeric` (Alphabetic or Numeric) for a code point. */
internal fun isAlphanumeric(cp: Int): Boolean {
    if (Character.isAlphabetic(cp)) return true
    return when (Character.getType(cp).toByte()) {
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }
}

internal fun Char.isAlphanumeric(): Boolean = isAlphanumeric(code)

/** Rust `split_whitespace`. */
internal fun String.splitWhitespace(): List<String> {
    val out = ArrayList<String>()
    var start = -1
    for (i in indices) {
        if (this[i].isWhitespace()) {
            if (start >= 0) out.add(substring(start, i))
            start = -1
        } else if (start < 0) {
            start = i
        }
    }
    if (start >= 0) out.add(substring(start))
    return out
}

/** The first `n` characters (code points, like Rust's `chars().take(n)`). */
internal fun String.takeChars(n: Int): String {
    if (n <= 0) return ""
    if (length <= n) return this
    val count = codePointCount(0, length)
    if (count <= n) return this
    return substring(0, offsetByCodePoints(0, n))
}

/** Characters (code points) in `[from, to)`. */
internal fun String.charCount(from: Int = 0, to: Int = length): Int = codePointCount(from, to)

/** UTF-8 size in bytes (Rust's `str::len`). */
internal fun String.byteLen(): Int = toByteArray(Charsets.UTF_8).size

/** Rust `u8::from_str_radix(s, 16)` for a two-character slice (a leading `+` is allowed). */
private fun hexByte(a: Byte, b: Byte): Int? {
    val ca = a.toInt().toChar()
    val cb = b.toInt().toChar()
    if (a < 0 || b < 0) return null
    return when {
        ca.isAsciiHex() && cb.isAsciiHex() -> ca.digitToInt(16) * 16 + cb.digitToInt(16)
        ca == '+' && cb.isAsciiHex() -> cb.digitToInt(16)
        else -> null
    }
}

/**
 * Percent-decoding (UTF-8; invalid bytes become U+FFFD). Unlike form encoding, `+` stays a plus.
 * Broken escapes stay as they are.
 */
internal fun percentDecode(s: String): String {
    val bytes = s.toByteArray(Charsets.UTF_8)
    val out = java.io.ByteArrayOutputStream(bytes.size)
    var i = 0
    while (i < bytes.size) {
        val v = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) {
            hexByte(bytes[i + 1], bytes[i + 2])
        } else {
            null
        }
        if (v != null) {
            out.write(v)
            i += 3
        } else {
            out.write(bytes[i].toInt())
            i += 1
        }
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

/** `application/x-www-form-urlencoded` decoding of one name or value (`+` is a space). */
internal fun formDecode(s: String): String = percentDecode(s.replace('+', ' '))
