package dev.tern.core.text

/*
 * Port of the pure parts of `tern_store` stats.rs `week_summary` (week in review)
 * and spaces.rs `pulse` (a space's Pulse tab).
 */

private const val DAY = 86_400L

/** Messages received / sent in one week starting `start` (local Monday 00:00, unix seconds). */
data class WeekStat(val start: Long, val received: Int = 0, val sent: Int = 0)

/** One cached message for the week in review: conversation key, time, sent by me, category. */
data class WeekItem(val thread: String, val at: Long, val sent: Boolean, val category: String)

data class WeekMail(
    val received: Int = 0,
    /** Received in the People tab (not newsletters or notifications). */
    val receivedPeople: Int = 0,
    val sent: Int = 0,
    /** Median minutes to your reply this week, and over the twelve weeks before. */
    val replyMinutes: Int? = null,
    val usualReplyMinutes: Int? = null,
    /** Your usual week: messages sent per week over the twelve weeks before. */
    val usualSent: Int = 0,
)

private fun median(v: List<Long>): Int? {
    if (v.isEmpty()) return null
    val s = v.sorted()
    return (s[s.size / 2] / 60).toInt()
}

/** `week_summary`: the week [from, until) against the twelve weeks before. */
fun weekSummary(items: List<WeekItem>, from: Long, until: Long): WeekMail {
    val baseFrom = from - 84 * DAY
    var received = 0
    var people = 0
    var sent = 0
    var baseSent = 0
    val byThread = HashMap<String, MutableList<Pair<Long, Boolean>>>()
    for (i in items) {
        if (i.at in from until until) {
            if (i.sent) sent++ else {
                received++
                if (i.category == "people") people++
            }
        } else if (i.at in baseFrom until from && i.sent) baseSent++
        if (i.at in baseFrom until until) byThread.getOrPut(i.thread) { ArrayList() } += i.at to i.sent
    }
    val now = ArrayList<Long>()
    val before = ArrayList<Long>()
    for (list in byThread.values) {
        list.sortWith(compareBy({ it.first }, { it.second }))
        var lastReceived: Long? = null
        for ((at, s) in list) {
            if (s) {
                val r = lastReceived
                lastReceived = null
                if (r != null && at - r <= 14 * DAY) {
                    if (at >= from) now += at - r else before += at - r
                }
            } else lastReceived = at
        }
    }
    return WeekMail(received, people, sent, median(now), median(before), baseSent / 12)
}

/** One message with a space: conversation key, time, sent by me. */
data class PulseItem(val thread: String, val at: Long, val mine: Boolean)

/** How the relationship with a space is going (the Pulse tab). */
data class SpacePulse(
    /** Messages with them per week, oldest first. */
    val weeks: List<WeekStat> = emptyList(),
    /** Conversations with mail in the last 91 days / the 91 days before. */
    val conversationsNow: Int = 0,
    val conversationsBefore: Int = 0,
    /** Median minutes from their message to your next one (within 14 days), now / before. */
    val youReply: Int? = null,
    val youReplyBefore: Int? = null,
    /** The same from your message to their next one. */
    val theyReply: Int? = null,
    val theyReplyBefore: Int? = null,
    /** Newest message with them (unix seconds). */
    val last: Long? = null,
    /** When their messages came in, last 182 days (newest first, at most 2000): "best time to reach them". */
    val theirs: List<Long> = emptyList(),
)

/** `pulse`: weeks, conversations now / before, and reply turns both ways. */
fun pulse(items: List<PulseItem>, weekStarts: List<Long>, now: Long): SpacePulse {
    val period = 91 * DAY
    val weeks = weekStarts.map { intArrayOf(0, 0) }
    val threadsNow = HashSet<String>()
    val threadsBefore = HashSet<String>()
    val byThread = HashMap<String, MutableList<Pair<Long, Boolean>>>()
    for (i in items) {
        val w = weekStarts.indices.lastOrNull { i.at >= weekStarts[it] }
        if (w != null && i.at < weekStarts[w] + 7 * DAY) {
            if (i.mine) weeks[w][1]++ else weeks[w][0]++
        }
        if (i.at >= now - period) threadsNow += i.thread
        else if (i.at >= now - 2 * period) threadsBefore += i.thread
        byThread.getOrPut(i.thread) { ArrayList() } += i.at to i.mine
    }
    val you = ArrayList<Long>()
    val youBefore = ArrayList<Long>()
    val they = ArrayList<Long>()
    val theyBefore = ArrayList<Long>()
    for (list in byThread.values) {
        list.sortWith(compareBy({ it.first }, { it.second }))
        var waiting: Pair<Long, Boolean>? = null
        for ((at, mine) in list) {
            val w = waiting
            if (w == null) waiting = at to mine
            else if (w.second != mine) {
                val delta = at - w.first
                if (delta <= 14 * DAY && at >= now - 2 * period) {
                    val recent = at >= now - period
                    when {
                        mine && recent -> you += delta
                        mine -> youBefore += delta
                        recent -> they += delta
                        else -> theyBefore += delta
                    }
                }
                waiting = at to mine
            }
        }
    }
    return SpacePulse(
        weeks = weekStarts.mapIndexed { i, s -> WeekStat(s, weeks[i][0], weeks[i][1]) },
        conversationsNow = threadsNow.size,
        conversationsBefore = threadsBefore.size,
        youReply = median(you), youReplyBefore = median(youBefore),
        theyReply = median(they), theyReplyBefore = median(theyBefore),
        last = items.maxOfOrNull { it.at },
        theirs = items.filter { !it.mine && it.at >= now - 182 * DAY }.map { it.at }.sortedDescending().take(2000),
    )
}
