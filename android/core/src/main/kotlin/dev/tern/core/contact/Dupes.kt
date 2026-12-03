package dev.tern.core.contact

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Port of `tern_core::dupes`: duplicate contacts, cards that are probably the same
// person (a shared email address, phone number, or the same full name), and merging
// them into one that keeps every detail.

/** Why contacts were put together (the strongest reason found; declaration order = strength). */
@Serializable
enum class DuplicateReason {
    @SerialName("email") EMAIL,
    @SerialName("phone") PHONE,
    @SerialName("name") NAME,
}

/** A phone number's last 9 digits ("+32 470 12 34 56" = "0470/12.34.56"). */
fun phoneKey(p: String): String? {
    val d = p.filter { it in '0'..'9' }
    return if (d.length >= 8) d.substring(maxOf(d.length - 9, 0)) else null
}

private fun nameKey(c: Contact): String? {
    val name = if (c.given.trim().isEmpty() && c.surname.trim().isEmpty()) c.displayName else "${c.given} ${c.surname}"
    val words = splitWhitespace(name).filter { '@' !in it }.map { it.lowercase() }
    // One word ("Jan") is too common to mean the same person.
    return if (words.size >= 2) words.joinToString(" ") else null
}

/** Rust's `split_whitespace`. */
private fun splitWhitespace(s: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    for (c in s) {
        if (c.isWhitespace()) {
            if (cur.isNotEmpty()) out += cur.toString()
            cur.clear()
        } else {
            cur.append(c)
        }
    }
    if (cur.isNotEmpty()) out += cur.toString()
    return out
}

private fun find(parent: IntArray, i: Int): Int {
    var r = i
    while (parent[r] != r) r = parent[r]
    var x = i
    while (parent[x] != r) {
        val next = parent[x]
        parent[x] = r
        x = next
    }
    return r
}

/** A group of probable duplicates: indexes into the list (two or more) and the strongest reason. */
data class DuplicateGroup(val indexes: List<Int>, val reason: DuplicateReason)

/**
 * Groups (indexes into `contacts`, two or more each) of probable duplicates, with the
 * strongest reason linking them. Groups are left out.
 */
fun duplicateGroups(contacts: List<Contact>): List<DuplicateGroup> {
    val parent = IntArray(contacts.size) { it }
    val reason = HashMap<Int, DuplicateReason>()
    val seen = HashMap<Pair<DuplicateReason, String>, Int>()
    contacts.forEachIndexed { i, c ->
        if (c.isGroup) return@forEachIndexed
        val keys = mutableListOf<Pair<DuplicateReason, String>>()
        keys += c.emails.map { it.value.trim().lowercase() }.filter { '@' in it }.map { DuplicateReason.EMAIL to it }
        keys += c.phones.mapNotNull { phoneKey(it.value) }.map { DuplicateReason.PHONE to it }
        nameKey(c)?.let { keys += DuplicateReason.NAME to it }
        for (key in keys) {
            val why = key.first
            val j = seen[key]
            if (j != null) {
                val a = find(parent, i)
                val b = find(parent, j)
                if (a != b) parent[a] = b
                val r = find(parent, i)
                val best = listOfNotNull(reason[a], reason[b], why).min()
                reason[r] = best
            } else {
                seen[key] = i
            }
        }
    }
    val groups = LinkedHashMap<Int, MutableList<Int>>()
    contacts.forEachIndexed { i, c ->
        if (!c.isGroup) groups.getOrPut(find(parent, i)) { mutableListOf() } += i
    }
    return groups.filter { it.value.size > 1 }
        .map { (r, g) -> DuplicateGroup(g, reason[r] ?: DuplicateReason.NAME) }
        .sortedWith(compareBy({ it.reason }, { it.indexes[0] }))
}

/**
 * `keep` with everything the others add: their addresses and numbers (not already
 * there), and name, company, title and birthday where `keep` has none; notes are joined.
 * Photos stay as they are.
 */
fun mergeContacts(keep: Contact, others: List<Contact>): Contact {
    var m = keep
    for (o in others) {
        val emails = m.emails.toMutableList()
        for (e in o.emails) {
            val v = e.value.trim().lowercase()
            if (v.isNotEmpty() && emails.none { it.value.trim().lowercase() == v }) emails += e.copy(key = null)
        }
        val phones = m.phones.toMutableList()
        for (p in o.phones) {
            val k = phoneKey(p.value)
            val known = phones.any { (k != null && phoneKey(it.value) == k) || it.value.trim() == p.value.trim() }
            if (p.value.trim().isNotEmpty() && !known) phones += p.copy(key = null)
        }
        fun pick(mine: String, theirs: String) = if (mine.trim().isEmpty() && theirs.trim().isNotEmpty()) theirs else mine
        var note = m.note
        val theirNote = o.note.trim()
        if (theirNote.isNotEmpty() && theirNote !in note) {
            note = if (note.trim().isEmpty()) theirNote else "${note.trim()}\n\n$theirNote"
        }
        m = m.copy(
            emails = emails,
            phones = phones,
            given = pick(m.given, o.given),
            surname = pick(m.surname, o.surname),
            organization = pick(m.organization, o.organization),
            title = pick(m.title, o.title),
            birthday = pick(m.birthday, o.birthday),
            note = note,
        )
    }
    return m
}
