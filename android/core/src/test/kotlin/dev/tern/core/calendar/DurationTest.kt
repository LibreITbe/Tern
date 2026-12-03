package dev.tern.core.calendar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DurationTest {
    @Test
    fun durations() {
        assertEquals(5400L, parseDuration("PT1H30M"))
        assertEquals(86_400L, parseDuration("P1D"))
        assertEquals(14 * 86_400L, parseDuration("P2W"))
        assertEquals(129_600L, parseDuration("P1DT12H"))
        assertEquals(-900L, parseDuration("-PT15M"))
        assertEquals(0L, parseDuration("PT0S"))
        for (bad in listOf("", "P", "PT", "1H", "PT1X", "PT1H5")) assertNull(parseDuration(bad), bad)
        assertEquals("PT1H30M", formatDuration(5400))
        assertEquals("P1D", formatDuration(86_400))
        assertEquals("P1W", formatDuration(604_800))
        assertEquals("P1DT12H", formatDuration(129_600))
        assertEquals("-PT15M", formatDuration(-900))
        assertEquals("PT0S", formatDuration(0))
        for (s in listOf(60L, 3601L, 90_061L, 2 * 86_400L)) assertEquals(s, parseDuration(formatDuration(s)))
    }
}
