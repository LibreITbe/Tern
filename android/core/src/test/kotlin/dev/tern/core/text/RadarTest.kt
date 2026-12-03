package dev.tern.core.text

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RadarTest {
    private val now = 1_800_000_000L
    private val d = 86_400L

    private fun u(kind: RadarKind, at: Long, due: Long?) = radarUrgency(kind, now, at, due, false, false)

    @Test
    fun olderQuestionsComeCloser() {
        assertTrue(u(RadarKind.QUESTION, now - 5 * d, null) > u(RadarKind.QUESTION, now, null))
        assertEquals(1.0f, u(RadarKind.QUESTION, now - 30 * d, null))
        // A question weighs more than plain mail of the same age.
        assertTrue(u(RadarKind.QUESTION, now - d, null) > u(RadarKind.FOR_YOU, now - d, null))
    }

    @Test
    fun promisesByTheirDate() {
        val overdue = u(RadarKind.MY_PROMISE, now - 3 * d, now - d)
        val tomorrow = u(RadarKind.MY_PROMISE, now - 3 * d, now + d)
        val nextWeek = u(RadarKind.MY_PROMISE, now - 3 * d, now + 7 * d)
        assertTrue(overdue >= 0.9f)
        assertTrue(tomorrow > nextWeek)
        assertTrue(overdue > tomorrow)
        assertTrue(abs(nextWeek - 0.3f) < 1e-4f)
    }

    @Test
    fun invitationsByHowSoon() {
        val tomorrow = u(RadarKind.INVITE, now - d, now + d)
        val later = u(RadarKind.INVITE, now - d, now + 10 * d)
        assertTrue(tomorrow > later)
        assertTrue(u(RadarKind.INVITE, now - d, now + 30 * d) >= 0.25f)
    }

    @Test
    fun vipAndReplyLater() {
        val plain = u(RadarKind.FOR_YOU, now - d, null)
        val vip = radarUrgency(RadarKind.FOR_YOU, now, now - d, null, true, false)
        val parked = radarUrgency(RadarKind.FOR_YOU, now, now - d, null, false, true)
        assertTrue(vip > plain)
        assertTrue(parked < plain)
        assertTrue(radarUrgency(RadarKind.QUESTION, now, now - 60 * d, null, true, false) <= 1.0f)
    }
}
