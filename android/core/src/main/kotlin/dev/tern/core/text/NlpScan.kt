package dev.tern.core.text

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Small helpers that give Kotlin strings the semantics of the Rust originals
 * (`split_whitespace`, `lines`, `str::parse`, chrono's `Local` and `earliest()`).
 */
internal object NlpScan {
    /** Rust `split_whitespace` (Unicode White_Space; Kotlin's isWhitespace matches it). */
    fun words(s: String): List<String> {
        val out = ArrayList<String>()
        var start = -1
        for (i in s.indices) {
            if (s[i].isWhitespace()) {
                if (start >= 0) {
                    out.add(s.substring(start, i))
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0) out.add(s.substring(start))
        return out
    }

    /** Rust `str::lines`: split on `\n`, a trailing `\r` removed, no final empty line. */
    fun lines(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        val parts = s.split('\n').toMutableList()
        if (s.endsWith('\n')) parts.removeAt(parts.size - 1)
        return parts.map { it.removeSuffix("\r") }
    }

    private val UNSIGNED = Regex("^\\+?[0-9]+$")
    private val SIGNED = Regex("^[+-]?[0-9]+$")
    private val FLOAT = Regex("^[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?$")

    /** Rust `parse::<u32>()`. */
    fun u32(s: String): Long? {
        if (!UNSIGNED.matches(s)) return null
        val v = s.removePrefix("+").toBigInteger()
        return if (v <= 4294967295L.toBigInteger()) v.toLong() else null
    }

    /** Rust `parse::<i32>()`. */
    fun i32(s: String): Int? = if (SIGNED.matches(s)) s.toIntOrNull() else null

    /** Rust `parse::<i64>()`. */
    fun i64(s: String): Long? = if (SIGNED.matches(s)) s.toLongOrNull() else null

    /** Rust `parse::<f64>()` for plain decimal numbers. */
    fun f64(s: String): Double? = if (FLOAT.matches(s)) s.toDoubleOrNull() else null

    /** The first `n` code points. */
    fun take(s: String, n: Int): String {
        val cps = s.codePointCount(0, s.length)
        return if (cps <= n) s else s.substring(0, s.offsetByCodePoints(0, n))
    }

    fun charCount(s: String): Int = s.codePointCount(0, s.length)

    /** Rust's `char::to_uppercase` of the first character, then the rest. */
    fun capitalizeFirst(s: String): String {
        if (s.isEmpty()) return s
        val first = s.codePointAt(0)
        val len = Character.charCount(first)
        return String(Character.toChars(first)).uppercase() + s.substring(len)
    }

    /** UTF-8 length (Rust `str::len`). */
    fun byteLen(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** Rust `char::is_alphanumeric`. */
    fun isAlnum(c: Char): Boolean = Character.isLetterOrDigit(c) || Character.isAlphabetic(c.code)

    fun trimEnd(s: String, vararg cs: Char): String = s.trimEnd { it in cs }
    fun trimBoth(s: String, vararg cs: Char): String = s.trim { it in cs }

    fun zone(): ZoneId = ZoneId.systemDefault()

    /** chrono `Local` naive wall time of unix seconds. */
    fun localOf(t: Long): LocalDateTime? = runCatching {
        LocalDateTime.ofInstant(Instant.ofEpochSecond(t), zone())
    }.getOrNull()

    /** chrono `Local.from_local_datetime(t).earliest()`: null in a DST gap. */
    fun localToUtc(t: LocalDateTime): Long? {
        val offsets = zone().rules.getValidOffsets(t)
        if (offsets.isEmpty()) return null
        return offsets.minOf { t.toEpochSecond(it) }
    }
}
