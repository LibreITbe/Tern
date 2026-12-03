package dev.tern.core.text

import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class QuickTest {
    /** Thursday 26 November 2026, 10:15. */
    private val now = LocalDateTime.of(2026, 11, 26, 10, 15)
    private fun at(d: Int, m: Int, h: Int, min: Int) = LocalDateTime.of(2026, m, d, h, min)
    private fun q(s: String) = parseQuickEvent(s, now)

    @Test
    fun english() {
        var e = q("Lunch with Carol friday 12:30")
        assertEquals(listOf<Any?>("Lunch with Carol", at(27, 11, 12, 30), at(27, 11, 13, 30), false), listOf(e.title, e.start, e.end, e.allDay))
        e = q("Dentist tomorrow at 3 for 30 min")
        assertEquals(listOf<Any?>("Dentist", at(27, 11, 15, 0), at(27, 11, 15, 30)), listOf(e.title, e.start, e.end))
        e = q("Team offsite 3 dec")
        assertEquals(listOf<Any?>("Team offsite", true, at(3, 12, 0, 0)), listOf(e.title, e.allDay, e.start))
        e = q("Review 2pm-3:30pm")
        assertEquals(listOf<Any?>("Review", at(26, 11, 14, 0), at(26, 11, 15, 30)), listOf(e.title, e.start, e.end))
        e = q("Call with New York office monday from 9 to 11")
        assertEquals(listOf<Any?>("Call with New York office", at(30, 11, 9, 0), at(30, 11, 11, 0)), listOf(e.title, e.start, e.end))
        e = q("Drinks friday 18:00 @ Café de Kas")
        assertEquals(listOf<Any?>("Drinks", "Café de Kas"), listOf(e.title, e.location))
        e = q("Workshop on 15/1 at Room Kestrel")
        assertEquals(listOf<Any?>("Workshop", true, "Room Kestrel"), listOf(e.title, e.allDay, e.location))
        assertEquals(LocalDate.of(2027, 1, 15), q("Workshop on 15/1").start.toLocalDate())
    }

    @Test
    fun dutch() {
        var e = q("Lunch met Carol vrijdag 12u30")
        assertEquals(listOf<Any?>("Lunch met Carol", at(27, 11, 12, 30)), listOf(e.title, e.start))
        e = q("Tandarts morgen om 9 voor 45 min")
        assertEquals(listOf<Any?>("Tandarts", at(27, 11, 9, 0), at(27, 11, 9, 45)), listOf(e.title, e.start, e.end))
        e = q("Vergadering 4 december van 14u tot 16u")
        assertEquals(listOf<Any?>("Vergadering", at(4, 12, 14, 0), at(4, 12, 16, 0)), listOf(e.title, e.start, e.end))
        e = q("Etentje zaterdag 19:00 bij Lisa")
        assertEquals(listOf<Any?>("Etentje", "Lisa", at(28, 11, 19, 0)), listOf(e.title, e.location, e.start))
        e = q("Sport overmorgen 2 uur")
        assertEquals(listOf<Any?>("Sport", at(28, 11, 9, 0), at(28, 11, 11, 0)), listOf(e.title, e.start, e.end))
    }

    @Test
    fun defaults() {
        val e = q("Think about the plan")
        assertEquals(listOf<Any?>("Think about the plan", at(26, 11, 11, 0), at(26, 11, 12, 0)), listOf(e.title, e.start, e.end))
        // Today's weekday with a time already passed: next week.
        assertEquals(at(3, 12, 9, 0), q("Standup thursday 9:00").start)
        assertEquals(at(26, 11, 11, 0), q("Standup thursday 11:00").start)
        // An end before the start crosses midnight.
        assertEquals(at(27, 11, 2, 0), q("Night shift today 22:00-02:00").end)
        assertEquals(
            "2026-11-26T22:00:00" to "2026-11-27T02:00:00",
            q("Night shift today 22:00-02:00").times(),
        )
    }
}
