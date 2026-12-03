package dev.tern.core.text

/*
 * Port of ui/src/spacematch.ts's documents part: versions of one document grouped
 * ("Offerte v2 (1).PDF" and "offerte_final.pdf" are the same document).
 */

/** Words that mark a version, not a different document (English + Dutch). */
private val VERSION_WORDS = Regex(
    "\\b(v|ver|versie|version|rev|revision|final|finaal|definitief|definitieve|def|concept|draft|ontwerp|signed|getekend|ondertekend|copy|kopie|new|nieuw|nieuwe|updated|update|aangepast|corrected|gecorrigeerd|latest|laatste)\\b",
)

/** "Offerte v2 (1).PDF" and "offerte_final.pdf" → "offerte.pdf". */
fun documentKey(name: String): String {
    val lower = name.trim().lowercase()
    val dot = lower.lastIndexOf('.')
    val ext = if (dot > 0 && lower.length - dot <= 6) lower.substring(dot + 1) else ""
    val base = if (ext.isNotEmpty()) lower.substring(0, dot) else lower
    val stem = base
        .replace(Regex("\\(\\d+\\)"), " ")
        .replace(Regex("\\b\\d{4}[-_.]?\\d{2}[-_.]?\\d{2}\\b"), " ")
        .replace(Regex("\\b\\d{1,2}[-_.]\\d{1,2}[-_.]\\d{2,4}\\b"), " ")
        .replace(Regex("[-_.]+"), " ")
        .replace(Regex("\\bv\\s?\\d+(\\s\\d+)*\\b"), " ")
        .replace(VERSION_WORDS, " ")
        .replace(Regex("\\s+"), " ")
        .trim()
    return "${stem.ifEmpty { base }}.$ext"
}

/** One document and its versions, newest first. */
data class DocumentGroup<T>(val key: String, val versions: List<T>)

/**
 * Attachments grouped into documents (newest version first), newest documents first.
 * The same file sent twice (same name and size) is one version; nameless ones are left out.
 */
fun <T> groupDocuments(rows: List<T>, name: (T) -> String?, size: (T) -> Long, at: (T) -> Long): List<DocumentGroup<T>> {
    val map = LinkedHashMap<String, MutableList<T>>()
    for (r in rows) {
        val n = name(r)?.takeIf { it.isNotEmpty() } ?: continue
        map.getOrPut(documentKey(n)) { ArrayList() } += r
    }
    return map.map { (key, list) ->
        val seen = HashSet<String>()
        DocumentGroup(key, list.sortedByDescending(at).filter { seen.add("${name(it)}|${size(it)}") })
    }.sortedByDescending { at(it.versions.first()) }
}
