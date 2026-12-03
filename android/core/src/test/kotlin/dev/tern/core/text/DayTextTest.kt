package dev.tern.core.text

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DayTextTest {
    private fun d(y: Int, m: Int, day: Int) = LocalDate.of(y, m, day)

    @Test
    fun forms() {
        for ((text, want) in listOf(
            "op 15/12/2026." to d(2026, 12, 15),
            "15-12-26" to d(2026, 12, 15),
            "15.12.2026" to d(2026, 12, 15),
            "2026-12-15" to d(2026, 12, 15),
            "15 december 2026" to d(2026, 12, 15),
            "December 15, 2026" to d(2026, 12, 15),
            "le 15 déc. 2026" to d(2026, 12, 15),
            "15. Dezember 2026" to d(2026, 12, 15),
            "1er janvier 2027" to d(2027, 1, 1),
        )) {
            assertEquals(want, firstDay(text)?.first, text)
        }
        assertNull(firstDay("31/02/2026 and 12:30"))
        assertNull(firstDay("version 1.2.3"))
    }

    @Test
    fun afterAKeyword() {
        val text = "Factuurdatum: 01/12/2026\nVervaldatum:\n31/12/2026"
        assertEquals(d(2026, 12, 31), dayAfter(text, listOf("vervaldatum"), 40))
        assertNull(dayAfter(text, listOf("due date"), 40))
    }
}
