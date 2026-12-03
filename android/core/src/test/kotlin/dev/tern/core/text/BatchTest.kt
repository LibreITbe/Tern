package dev.tern.core.text

import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatchTest {
    private fun at(offsetSecs: Int, y: Int, mo: Int, d: Int, h: Int, mi: Int): ZonedDateTime =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, ZoneOffset.ofTotalSeconds(offsetSecs))

    @Test
    fun quietHoursPassMidnightAndCoverWeekends() {
        // 2026-11-26 is a Thursday.
        fun at(d: Int, h: Int, m: Int) = at(3600, 2026, 11, d, h, m)
        assertTrue(isQuietIn("22:00", "07:00", false, at(26, 23, 30)))
        assertTrue(isQuietIn("22:00", "07:00", false, at(26, 6, 59)))
        assertFalse(isQuietIn("22:00", "07:00", false, at(26, 7, 0)))
        assertFalse(isQuietIn("22:00", "07:00", false, at(26, 12, 0)))
        assertTrue(isQuietIn("12:00", "13:00", false, at(26, 12, 30)))
        assertTrue(isQuietIn("22:00", "07:00", true, at(28, 12, 0)))
        assertFalse(isQuietIn("22:00", "07:00", false, at(28, 12, 0)))
        assertFalse(isQuietIn("09:00", "09:00", false, at(26, 9, 0)))
    }

    @Test
    fun latestPassedSlot() {
        val slots = listOf("09:00", "13:00", "17:00")
        fun at(h: Int, m: Int) = at(3600, 2026, 11, 26, h, m)
        assertEquals(at(13, 0).toEpochSecond(), lastSlotIn(slots, at(14, 30)))
        assertEquals(at(13, 0).toEpochSecond(), lastSlotIn(slots, at(13, 0)))
        // Before the first slot: yesterday's last.
        val y = at(3600, 2026, 11, 25, 17, 0)
        assertEquals(y.toEpochSecond(), lastSlotIn(slots, at(7, 0)))
        assertNull(lastSlotIn(emptyList(), at(7, 0)))
        assertEquals(545, parseSlot("9:05"))
        assertNull(parseSlot("25:00"))
    }

    @Test
    fun nextWeekdayNineOclockInTheirZone() {
        // Thursday 26 Nov 2026 20:00 in Brussels (UTC+1) = 14:00 in New York (UTC-5).
        val now = at(3600, 2026, 11, 26, 20, 0).toEpochSecond()
        assertEquals(at(-5 * 3600, 2026, 11, 27, 9, 0).toEpochSecond(), theirMorning(now, -300))
        // Tokyo (UTC+9): already Friday 04:00 there → Friday 09:00.
        assertEquals(at(9 * 3600, 2026, 11, 27, 9, 0).toEpochSecond(), theirMorning(now, 540))
        // Friday evening → Monday.
        val fri = at(3600, 2026, 11, 27, 20, 0).toEpochSecond()
        assertEquals(at(3600, 2026, 11, 30, 9, 0).toEpochSecond(), theirMorning(fri, 60))
        assertEquals(60, utcOffsetMinutes("2026-11-26T08:13:00+01:00"))
        assertEquals(-330, utcOffsetMinutes("2026-11-26T08:13:00-05:30"))
        assertEquals(0, utcOffsetMinutes("2026-11-26T08:13:00Z"))
    }
}
