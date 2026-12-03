package dev.tern.core.misc

/*
 * The reader's conversation structure (port of Reader.svelte's `tree` / `passing` and
 * ThreadMap.svelte's parents/forks, plus spacematch.ts `documentKey`). Pure.
 */

/** One message of a conversation, as the tree needs it. */
data class ThreadMsg(val id: String, val messageId: String?, val references: List<String>)

data class ConversationTree(
    /** Indentation per message (0 = none, at most [MAX_THREAD_DEPTH]). */
    val depth: Map<String, Int>,
    /** Only the indented (branching) links, child → parent: these get a connector. */
    val parent: Map<String, String>,
    /** Every reply link, child → parent (the last of its References in this conversation). */
    val parentOf: Map<String, String>,
    /** Messages that answer a message that already had an answer (someone went back to it). */
    val forks: Set<String>,
)

const val MAX_THREAD_DEPTH = 4

/**
 * The reply tree of [oldestFirst]. A plain back-and-forth (each reply right after the message it
 * answers) stays one straight column; a reply is indented when its message has several answers
 * or isn't the one right before it.
 */
fun conversationTree(oldestFirst: List<ThreadMsg>): ConversationTree {
    val byMessageId = HashMap<String, String>()
    for (e in oldestFirst) if (!e.messageId.isNullOrEmpty()) byMessageId[e.messageId] = e.id
    val parentOf = LinkedHashMap<String, String>()
    val answers = HashMap<String, Int>()
    val forks = HashSet<String>()
    for (e in oldestFirst) {
        val p = e.references.asReversed().asSequence().mapNotNull { byMessageId[it] }.firstOrNull { it != e.id } ?: continue
        parentOf[e.id] = p
        if ((answers[p] ?: 0) > 0) forks += e.id
        answers[p] = (answers[p] ?: 0) + 1
    }
    val depth = HashMap<String, Int>()
    val parent = LinkedHashMap<String, String>()
    for ((i, e) in oldestFirst.withIndex()) {
        val p = parentOf[e.id]
        val base = p?.let { depth[it] } ?: 0
        val adjacent = p != null && oldestFirst.getOrNull(i - 1)?.id == p
        if (p != null && ((answers[p] ?: 0) > 1 || !adjacent)) {
            parent[e.id] = p
            depth[e.id] = minOf(base + 1, MAX_THREAD_DEPTH)
        } else depth[e.id] = base
    }
    return ConversationTree(depth, parent, parentOf, forks)
}

/** How the connectors are drawn in the newest-first list. */
data class Connectors(
    /** Per message: connector levels passing by it (a reply above, its parent below). */
    val passing: Map<String, List<Int>>,
    /** Replies whose parent is further down: their own hook runs on below them. */
    val elbows: Set<String>,
)

fun connectors(tree: ConversationTree, newestFirst: List<String>): Connectors {
    val index = newestFirst.withIndex().associate { it.value to it.index }
    val passing = HashMap<String, MutableList<Int>>()
    val elbows = HashSet<String>()
    for ((child, p) in tree.parent) {
        val from = index[child] ?: continue
        val to = index[p] ?: continue
        if (to <= from) continue
        elbows += child
        val level = (tree.depth[child] ?: 1) - 1
        for (i in from + 1 until to) {
            val list = passing.getOrPut(newestFirst[i]) { mutableListOf() }
            if (level !in list) list += level
        }
    }
    return Connectors(passing, elbows)
}

private val VERSION_WORDS = Regex(
    "\\b(v|ver|versie|version|rev|revision|final|finaal|definitief|definitieve|def|concept|draft|ontwerp|signed|getekend|ondertekend|copy|kopie|new|nieuw|nieuwe|updated|update|aangepast|corrected|gecorrigeerd|latest|laatste)\\b",
)

/** "Offerte v2 (1).PDF" and "offerte_final.pdf" → "offerte.pdf" (versions of one document). */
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
