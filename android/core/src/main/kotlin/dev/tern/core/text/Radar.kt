package dev.tern.core.text

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * Port of `tern_calendar::radar`. Inbox radar: how close to the centre (how urgent)
 * something that needs you is. Pure: the app collects open questions, mail to you alone,
 * sent mail nobody answered, promises and unanswered invitations, and asks for an urgency
 * in 0.05..1 (1 = the centre: now).
 */

/** What a blip on the radar is (one sector each). */
@Serializable
enum class RadarKind {
    /** A question to you nobody answered. */
    @SerialName("question") QUESTION,

    /** Mail to you alone waiting for an answer (from someone you know). */
    @SerialName("forYou") FOR_YOU,

    /** Your mail came back: nobody replied (follow-up reminder). */
    @SerialName("noReply") NO_REPLY,

    /** Something you promised, due soon or overdue. */
    @SerialName("myPromise") MY_PROMISE,

    /** Something promised to you, overdue. */
    @SerialName("theirPromise") THEIR_PROMISE,

    /** An invitation you haven't answered. */
    @SerialName("invite") INVITE,
}

private const val HOUR = 3600.0f
private const val DAY = 86_400.0f

/**
 * How urgent a blip is. [at] = when it started (the message), [due] = a promise's date, an
 * invitation's start, or when a follow-up came back. Reply later ([parked]) pulls it
 * outward a little, a VIP pulls it inward.
 */
fun radarUrgency(kind: RadarKind, now: Long, at: Long, due: Long?, vip: Boolean, parked: Boolean): Float {
    fun daysSince(t: Long) = (now - t).coerceAtLeast(0).toFloat() / DAY
    fun hoursUntil(t: Long) = (t - now).coerceAtLeast(0).toFloat() / HOUR
    val base = when (kind) {
        RadarKind.QUESTION -> 0.5f + 0.06f * daysSince(at)
        // Plain mail never reaches the centre on age alone.
        RadarKind.FOR_YOU -> minOf(0.25f + 0.035f * daysSince(at), 0.7f)
        RadarKind.NO_REPLY -> 0.35f + 0.06f * daysSince(due ?: at)
        RadarKind.MY_PROMISE -> when {
            due == null -> 0.3f
            due <= now -> 0.9f + 0.02f * daysSince(due)
            else -> 0.95f - minOf(hoursUntil(due) / (7.0f * 24.0f), 1.0f) * 0.65f
        }
        RadarKind.THEIR_PROMISE -> 0.3f + 0.06f * daysSince(due ?: at)
        RadarKind.INVITE -> when (due) {
            null -> 0.3f
            else -> 0.95f - minOf(hoursUntil(due) / (14.0f * 24.0f), 1.0f) * 0.7f
        }
    }
    var u = base
    if (vip) u += 0.2f
    if (parked) u *= 0.75f
    return u.coerceIn(0.05f, 1.0f)
}
