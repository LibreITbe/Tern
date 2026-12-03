package dev.tern.core.misc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/*
 * Port of `tern_core::files`: file storage (JMAP FileNode, still an IETF draft): folders and
 * files as Tern shows them, parsed from the server's node JSON.
 */

@Serializable
data class FileNode(
    val id: String,
    /** None for top-level nodes. */
    val parentId: String? = null,
    val name: String,
    val isFolder: Boolean,
    /** File content (None for folders). */
    val blobId: String? = null,
    val size: Long,
    val mediaType: String? = null,
    /** Unix seconds. */
    val modified: Long,
) {
    companion object {
        fun fromJson(v: JsonObject): FileNode? {
            fun str(k: String): String? = (v[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun isNull(k: String): Boolean = v[k] == null || v[k] is JsonNull
            val type = v["@type"]
            return FileNode(
                id = str("id") ?: return null,
                parentId = str("parentId"),
                name = str("name") ?: "",
                isFolder = (type is JsonPrimitive && type.isString && type.content == "Directory") ||
                    (isNull("@type") && isNull("blobId")),
                blobId = str("blobId"),
                size = (v["size"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 } ?: 0,
                mediaType = str("mediaType"),
                modified = str("modified")?.let { parseUtc(it) } ?: 0,
            )
        }

        fun fromJson(v: JsonElement): FileNode? = (v as? JsonObject)?.let { fromJson(it) }
    }
}

/** "2026-11-25T20:23:00Z" → unix seconds (0 when missing or malformed). */
fun parseUtc(s: String): Long {
    val t = s.indexOf('T')
    val date = if (t >= 0) s.substring(0, t) else s
    val time = if (t >= 0) s.substring(t + 1) else "00:00:00Z"
    val day = parseDateStandIn(date) ?: return 0
    val parts = time.trimEnd('Z').split(':').iterator()
    fun next(): Long {
        if (!parts.hasNext()) return 0
        val p = parts.next()
        if (p.length < 2) return 0
        return rustParseI64(p.substring(0, 2)) ?: 0
    }
    val h = next()
    val m = next()
    val sec = next()
    return day + h * 3600 + m * 60 + sec
}

/** Rust `str::parse::<i64>`: optional sign, then ASCII digits only. */
private fun rustParseI64(s: String): Long? {
    val body = s.removePrefix("+").let { if (it.length < s.length) it else s }
    if (body.isEmpty()) return null
    val digits = if (body.startsWith('-')) body.substring(1) else body
    if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
    return body.toLongOrNull()
}

/**
 * Stand-in for `tern_core::parse_date` (ported in dev.tern.core.mail): "YYYY-MM-DD" →
 * unix seconds of that UTC day (years 1970–9999).
 */
private fun parseDateStandIn(s: String): Long? {
    val parts = s.split('-', limit = 3)
    if (parts.size < 3) return null
    val y = rustParseI64(parts[0]) ?: return null
    val m = rustParseI64(parts[1]) ?: return null
    val d = rustParseI64(parts[2]) ?: return null
    if (m !in 1..12 || d !in 1..31 || y !in 1970..9999) return null
    return daysFromCivil(y, m, d) * 86_400
}

/** Is this a usable file or folder name (the server has its own rules too)? */
fun checkFileName(name: String): Result<String> {
    val n = name.trim()
    if (n.isEmpty()) return Result.failure(IllegalArgumentException("give it a name"))
    if (n == "." || n == "..") return Result.failure(IllegalArgumentException("not allowed as a name: $n"))
    n.firstOrNull { it in "/\\<>:\"|?*" || it.isISOControl() }?.let {
        return Result.failure(IllegalArgumentException("names can't contain this character: $it"))
    }
    if (n.toByteArray(Charsets.UTF_8).size > 255) return Result.failure(IllegalArgumentException("that name is too long"))
    return Result.success(n)
}

/** "report.pdf" → "report (2).pdf" (for name clashes). */
fun numberedName(name: String, n: Int): String {
    val dot = name.lastIndexOf('.')
    return if (dot > 0) "${name.substring(0, dot)} ($n).${name.substring(dot + 1)}" else "$name ($n)"
}
