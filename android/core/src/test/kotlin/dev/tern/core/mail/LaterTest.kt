package dev.tern.core.mail

import dev.tern.core.jmap.parseUtc
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LaterTest {
    @Test
    fun utcRoundTrip() {
        for (t in listOf(0L, 951_782_400L, 1_795_641_588L, 4_102_444_799L)) {
            assertEquals(t, parseUtc(formatUtc(t)), formatUtc(t))
        }
        assertEquals("2026-11-25T21:19:48Z", formatUtc(1_795_641_588))
        assertEquals("2000-02-29T00:00:00Z", formatUtc(951_782_400))
    }

    @Test
    fun snoozeKeywords() {
        assertEquals("\$snoozed-1795641588", snoozeKeyword(1_795_641_588))
        assertEquals(1_795_641_588L, snoozeUntil("\$SNOOZED-1795641588"))
        assertNull(snoozeUntil("\$snoozed"))
        assertNull(snoozeUntil("\$snoozed-soon"))
        assertNull(snoozeUntil("\$seen"))
    }

    @Test
    fun followUpKeywords() {
        assertEquals("\$followup-1795641588", followUpKeyword(1_795_641_588))
        assertEquals(1_795_641_588L, followUpDue("\$FollowUp-1795641588"))
        assertNull(followUpDue(FOLLOW_UP))
        assertNull(followUpDue("\$followup-x"))
    }
}
