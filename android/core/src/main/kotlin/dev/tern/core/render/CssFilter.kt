package dev.tern.core.render

/*
 * ammonia's `filter_style_attribute` (style.rs): a style attribute reduced to the allowed
 * properties, re-serialized from CSS tokens ("name:value;name:value", tokens of a value
 * joined by single spaces, strings double-quoted). Error recovery follows cssparser: a
 * declaration that doesn't parse is skipped up to the next `;` (or past a `{}` block).
 *
 * Deliberately stricter than ammonia (never looser): any `url(...)`, bare `()`/`[]`/`{}`
 * block or stray closing bracket in a value drops that declaration (ammonia would keep a
 * re-serialized or vetted form), and pathologically nested values drop the whole style.
 */

private sealed class Css {
    data object Ws : Css()
    data class Ident(val text: String) : Css()
    data class Func(val name: String, val inner: List<Css>) : Css()
    data class AtKw(val name: String) : Css()
    data class Hash(val name: String) : Css()
    data class Str(val value: String) : Css()
    data object BadStr : Css()
    /** Number, percentage or dimension, as written. */
    data class Num(val text: String) : Css()
    data class Delim(val c: Char) : Css()
    data object Comma : Css()
    data object Colon : Css()
    data object Semi : Css()
    data class Block(val open: Char, val inner: List<Css>) : Css()
    data class Close(val c: Char) : Css()
    data object Cdo : Css()
    data object Cdc : Css()
}

private class TooDeep : RuntimeException()

private const val MAX_NESTING = 32

private class CssTokenizer(private val s: String) {
    var i = 0

    fun tokens(close: Char?, depth: Int): List<Css> {
        if (depth > MAX_NESTING) throw TooDeep()
        val out = mutableListOf<Css>()
        while (i < s.length) {
            val c = s[i]
            if (close != null && c == close) {
                i++
                return out
            }
            out += next(depth)
        }
        return out
    }

    private fun next(depth: Int): Css {
        val c = s[i]
        when {
            c == '/' && s.startsWith("/*", i) -> {
                val end = s.indexOf("*/", i + 2)
                i = if (end < 0) s.length else end + 2
                return Css.Ws
            }
            c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C' -> {
                while (i < s.length && s[i] in " \t\n\r\u000C") i++
                return Css.Ws
            }
            c == '"' || c == '\'' -> return string(c)
            c == '#' -> {
                i++
                return if (i < s.length && isNameChar(s[i])) Css.Hash(name()) else Css.Delim('#')
            }
            c == '(' -> { i++; return Css.Block('(', tokens(')', depth + 1)) }
            c == '[' -> { i++; return Css.Block('[', tokens(']', depth + 1)) }
            c == '{' -> { i++; return Css.Block('{', tokens('}', depth + 1)) }
            c == ')' || c == ']' || c == '}' -> { i++; return Css.Close(c) }
            c == ',' -> { i++; return Css.Comma }
            c == ':' -> { i++; return Css.Colon }
            c == ';' -> { i++; return Css.Semi }
            c == '<' && s.startsWith("<!--", i) -> { i += 4; return Css.Cdo }
            c == '-' && s.startsWith("-->", i) -> { i += 3; return Css.Cdc }
            startsNumber(i) -> return number()
            c == '@' && startsIdent(i + 1) -> { i++; return Css.AtKw(name()) }
            startsIdent(i) -> {
                val n = name()
                if (i < s.length && s[i] == '(') {
                    i++
                    return Css.Func(n, tokens(')', depth + 1))
                }
                return Css.Ident(n)
            }
            else -> { i++; return Css.Delim(c) }
        }
    }

    private fun string(quote: Char): Css {
        i++
        val sb = StringBuilder()
        while (i < s.length) {
            val c = s[i]
            when {
                c == quote -> { i++; return Css.Str(sb.toString()) }
                c == '\n' || c == '\r' || c == '\u000C' -> return Css.BadStr
                c == '\\' && i + 1 < s.length -> {
                    val n = s[i + 1]
                    if (n != '\n') sb.append(n)
                    i += 2
                }
                else -> { sb.append(c); i++ }
            }
        }
        return Css.Str(sb.toString())
    }

    private fun isNameStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c.code >= 0x80
    private fun isNameChar(c: Char) = isNameStart(c) || c in '0'..'9' || c == '-'

    private fun startsIdent(at: Int): Boolean {
        if (at >= s.length) return false
        val c = s[at]
        if (isNameStart(c)) return true
        if (c == '-' && at + 1 < s.length) {
            val n = s[at + 1]
            return isNameStart(n) || n == '-'
        }
        return false
    }

    private fun startsNumber(at: Int): Boolean {
        var j = at
        if (j < s.length && (s[j] == '+' || s[j] == '-')) j++
        if (j < s.length && s[j] in '0'..'9') return true
        return j + 1 < s.length && s[j] == '.' && s[j + 1] in '0'..'9'
    }

    private fun name(): String {
        val start = i
        while (i < s.length && isNameChar(s[i])) i++
        return s.substring(start, i)
    }

    private fun number(): Css {
        val start = i
        if (s[i] == '+' || s[i] == '-') i++
        while (i < s.length && s[i] in '0'..'9') i++
        if (i + 1 < s.length && s[i] == '.' && s[i + 1] in '0'..'9') {
            i++
            while (i < s.length && s[i] in '0'..'9') i++
        }
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
            var j = i + 1
            if (j < s.length && (s[j] == '+' || s[j] == '-')) j++
            if (j < s.length && s[j] in '0'..'9') {
                i = j
                while (i < s.length && s[i] in '0'..'9') i++
            }
        }
        if (i < s.length && s[i] == '%') i++ else if (startsIdent(i)) name()
        return Css.Num(s.substring(start, i))
    }
}

private fun quoted(value: String): String {
    val sb = StringBuilder("\"")
    for (c in value) {
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c.code < 0x20 || c.code == 0x7F -> sb.append('\\').append(Integer.toHexString(c.code)).append(' ')
            else -> sb.append(c)
        }
    }
    return sb.append('"').toString()
}

/** Serialize one value token; false when the declaration must be dropped. */
private fun toCss(t: Css, out: StringBuilder): Boolean {
    when (t) {
        is Css.Ident -> out.append(t.text)
        is Css.AtKw -> out.append('@').append(t.name)
        is Css.Hash -> out.append('#').append(t.name)
        is Css.Str -> out.append(quoted(t.value))
        is Css.Num -> out.append(t.text)
        is Css.Delim -> out.append(t.c)
        Css.Comma -> out.append(',')
        Css.Colon -> out.append(':')
        Css.Cdo -> out.append("<!--")
        Css.Cdc -> out.append("-->")
        is Css.Func -> {
            if (t.name.equals("url", ignoreCase = true)) return false
            out.append(t.name).append('(')
            var first = true
            for (inner in t.inner) {
                if (inner == Css.Ws) continue
                if (!first && inner != Css.Comma) out.append(' ')
                if (!toCss(inner, out)) return false
                first = false
            }
            out.append(')')
        }
        Css.Ws -> Unit
        Css.Semi, Css.BadStr, is Css.Block, is Css.Close -> return false
    }
    return true
}

/** Keep only [allowed] properties of a style attribute (ammonia's `filter_style_attribute`). */
internal fun filterStyleAttribute(style: String, allowed: Set<String>): String {
    val toks = try {
        CssTokenizer(style).tokens(null, 0)
    } catch (_: TooDeep) {
        return ""
    }
    val out = StringBuilder()
    var i = 0
    fun skipWs() {
        while (i < toks.size && toks[i] == Css.Ws) i++
    }
    // Skip to just past the next `;` (or a `{}` block, or the end).
    fun advance() {
        while (i < toks.size) {
            val t = toks[i++]
            if (t == Css.Semi || (t is Css.Block && t.open == '{')) return
        }
    }
    fun recover(failed: Css) {
        if (failed != Css.Semi) advance()
    }
    while (true) {
        skipWs()
        if (i >= toks.size) break
        val nameTok = toks[i++]
        if (nameTok !is Css.Ident) {
            recover(nameTok)
            continue
        }
        if (nameTok.text !in allowed) {
            advance()
            continue
        }
        skipWs()
        if (i >= toks.size) break
        val colon = toks[i++]
        if (colon != Css.Colon) {
            recover(colon)
            continue
        }
        val value = StringBuilder()
        var failed: Css? = null
        while (i < toks.size) {
            val t = toks[i++]
            if (t == Css.Ws) continue
            if (t == Css.Semi) break
            if (value.isNotEmpty() && value.last() != ' ') value.append(' ')
            if (!toCss(t, value)) {
                failed = t
                break
            }
        }
        if (failed != null) {
            recover(failed)
            continue
        }
        if (value.all(::isRustWhitespace)) continue
        out.append(nameTok.text).append(':').append(value).append(';')
    }
    if (out.isNotEmpty()) out.setLength(out.length - 1)
    return out.toString()
}
