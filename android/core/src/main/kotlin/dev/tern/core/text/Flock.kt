package dev.tern.core.text

import dev.tern.core.model.Address
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Port of `tern_store` flock.rs `compute` (everyone you mail with in a period) and
 * FlockView.svelte's layout (deterministic: sectors per group, golden-ratio angles,
 * distance from closeness). Positions are in a unit square: (0.5, 0.5) is you.
 */

data class FlockPerson(
    val email: String,
    val name: String? = null,
    /** Conversations with them in the period / the period of the same length before it. */
    val conversations: Int = 0,
    val previous: Int = 0,
    /** Messages from them / from you to them, in the period. */
    val received: Int = 0,
    val sent: Int = 0,
    /** Newest contact up to the end of the period (unix seconds), also before it. */
    val last: Long = 0,
)

data class FlockLink(val a: String, val b: String, val weight: Int)

data class Flock(val people: List<FlockPerson> = emptyList(), val links: List<FlockLink> = emptyList())

/** One cached message: account, thread, time, sender, recipients, category, sent by me. */
data class FlockMail(
    val account: String,
    val thread: String,
    val at: Long,
    val from: List<Address>,
    val to: List<Address>,
    val category: String,
    val mine: Boolean,
)

private val AUTOMATED = listOf("noreply", "no-reply", "donotreply", "do-not-reply", "mailer-daemon", "postmaster", "notifications", "bounce")

fun automatedAddress(email: String): Boolean {
    val local = email.substringBefore('@')
    return AUTOMATED.any { local.contains(it) }
}

/** `compute`: `mails` from `from - (until - from)` to `until`. */
fun computeFlock(mails: List<FlockMail>, own: Set<String>, from: Long, limit: Int): Flock {
    class Tally {
        val names = HashMap<String, Int>()
        val now = HashSet<String>()
        val before = HashSet<String>()
        var received = 0
        var sent = 0
        var last = 0L
    }
    val people = HashMap<String, Tally>()
    val threads = HashMap<String, MutableSet<String>>()
    for (m in mails) {
        if (!m.mine && m.category != "people") continue
        val others = (m.from + m.to).filter { a ->
            val e = a.email.lowercase()
            a.email.contains('@') && e !in own && !automatedAddress(e)
        }
        val key = m.account + "\u0000" + m.thread
        for (a in others) {
            val email = a.email.lowercase()
            val t = people.getOrPut(email) { Tally() }
            a.name?.trim()?.takeIf { it.isNotEmpty() && !it.contains('@') }?.let { t.names[it] = (t.names[it] ?: 0) + 1 }
            t.last = max(t.last, m.at)
            if (m.at >= from) {
                t.now += key
                if (m.mine) t.sent++ else if (m.from.any { it.email.equals(email, ignoreCase = true) }) t.received++
                threads.getOrPut(key) { HashSet() } += email
            } else t.before += key
        }
    }
    val list = people.map { (email, t) ->
        FlockPerson(
            email = email,
            name = t.names.entries.maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key })?.key,
            conversations = t.now.size, previous = t.before.size, received = t.received, sent = t.sent, last = t.last,
        )
    }.filter { it.conversations > 0 || it.previous >= 3 }
        .sortedWith(compareByDescending<FlockPerson> { it.conversations }.thenByDescending { it.last }.thenBy { it.email })
    val active = list.filter { it.conversations > 0 }.take(limit)
    val drifting = list.filter { it.conversations == 0 }
        .sortedWith(compareByDescending<FlockPerson> { it.previous }.thenBy { it.email }).take(12)
    val listed = (active + drifting).map { it.email }.toSet()
    val pairs = HashMap<Pair<String, String>, Int>()
    for (members in threads.values) {
        // Big announcements say little about who works with whom.
        if (members.size < 2 || members.size > 8) continue
        val m = members.filter { it in listed }.sorted()
        for (i in m.indices) for (j in i + 1 until m.size) {
            val k = m[i] to m[j]
            pairs[k] = (pairs[k] ?: 0) + 1
        }
    }
    val links = pairs.map { (k, w) -> FlockLink(k.first, k.second, w) }
        .sortedWith(compareByDescending<FlockLink> { it.weight }.thenBy { it.a }.thenBy { it.b }).take(300)
    return Flock(active + drifting, links)
}

/** A group (constellation) on the sky: a space, or a domain in a space's flock. */
data class FlockGroup(val id: String, val name: String, val color: String)

data class FlockNode(
    val person: FlockPerson,
    /** In the unit square (0.5, 0.5 = you). */
    val x: Float,
    val y: Float,
    /** Radius as a share of the square's side. */
    val r: Float,
    val group: FlockGroup?,
    val drifting: Boolean,
)

data class FlockSector(val group: FlockGroup?, val start: Double, val end: Double)

data class FlockLayout(val nodes: List<FlockNode>, val sectors: List<FlockSector>, val inner: Float, val outer: Float)

/** A stable number in [0, 1) per string (FlockView's FNV-1a `hash`). */
fun flockHash(s: String): Double {
    var h = 2166136261u
    for (c in s) h = (h xor c.code.toUInt()) * 16777619u
    return (h % 10000u).toDouble() / 10000
}

/**
 * FlockView's layout on a unit square: groups in [order] get a share of the circle by
 * size (at least 3), the others after them; inside a sector golden-ratio steps, distance
 * from closeness (log conversations + recency); drifting people just outside the edge.
 */
fun flockLayout(people: List<FlockPerson>, groupOf: (String) -> FlockGroup?, order: List<String>, until: Long, window: Long): FlockLayout {
    val outer = 0.5f - 0.06f
    val inner = min(0.14f, outer * 0.32f)
    val maxConv = max(1, people.maxOfOrNull { it.conversations } ?: 0)
    val byGroup = LinkedHashMap<String, Pair<FlockGroup, MutableList<FlockPerson>>>()
    for (p in people) {
        val g = groupOf(p.email) ?: continue
        byGroup.getOrPut(g.id) { g to ArrayList() }.second += p
    }
    val groups = ArrayList<Pair<FlockGroup?, List<FlockPerson>>>()
    val ordered = order.mapNotNull { byGroup[it] } + byGroup.filterKeys { it !in order }.values
        .sortedWith(compareByDescending<Pair<FlockGroup, MutableList<FlockPerson>>> { it.second.size }.thenBy { it.first.name })
    ordered.forEach { groups += it.first to it.second }
    val rest = people.filter { groupOf(it.email) == null }
    if (rest.isNotEmpty()) groups += null to rest
    val total = groups.sumOf { max(it.second.size, 3) }.coerceAtLeast(1)
    var a = -PI / 2
    val nodes = ArrayList<FlockNode>()
    val sectors = ArrayList<FlockSector>()
    for ((g, members) in groups) {
        val share = max(members.size, 3).toDouble() / total * PI * 2
        sectors += FlockSector(g, a, a + share)
        val sorted = members.sortedWith(compareByDescending<FlockPerson> { it.conversations }.thenBy { it.email })
        sorted.forEachIndexed { i, p ->
            val drifting = p.conversations == 0
            val recency = ((until - p.last).toDouble() / window).coerceIn(0.0, 1.0)
            val strength = ln(1.0 + p.conversations) / ln(1.0 + maxConv)
            val closeness = if (drifting) 0.0 else 0.65 * strength + 0.35 * (1 - recency)
            val d = if (drifting) outer + 0.025 else inner + (1 - closeness) * (outer - inner)
            val step = if (sorted.size > 1) (i * 0.6180339887) % 1 else 0.5
            val angle = a + (0.04 + step * 0.92) * share + (flockHash(p.email) - 0.5) * (share / max(sorted.size, 6)) * 0.5
            val r = if (drifting) 0.007 else min(0.03, 0.008 + 0.0045 * sqrt(p.conversations.toDouble()))
            nodes += FlockNode(p, (0.5 + cos(angle) * d).toFloat(), (0.5 + sin(angle) * d).toFloat(), r.toFloat(), g, drifting)
        }
        a += share
    }
    return FlockLayout(nodes, sectors, inner, outer)
}
