package dev.tern.core.text

import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NextSlotTest {
    private fun at(d: Int, h: Int, m: Int): ZonedDateTime = ZonedDateTime.of(2026, 11, d, h, m, 0, 0, ZoneOffset.ofHours(1))

    @Test
    fun nextSlotTodayOrTomorrow() {
        val slots = listOf("17:00", "09:00", "13:00")
        assertEquals(at(26, 13, 0).toEpochSecond(), nextSlotIn(slots, at(26, 9, 0)))
        assertEquals(at(26, 9, 0).toEpochSecond(), nextSlotIn(slots, at(26, 7, 30)))
        // After the last slot: tomorrow's first.
        assertEquals(at(27, 9, 0).toEpochSecond(), nextSlotIn(slots, at(26, 18, 0)))
        assertNull(nextSlotIn(emptyList(), at(26, 7, 0)))
        assertNull(nextSlotIn(listOf("nonsense"), at(26, 7, 0)))
    }
}
