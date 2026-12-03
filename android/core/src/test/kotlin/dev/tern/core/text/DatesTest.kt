package dev.tern.core.text

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatesTest {
    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        NlpScan.localToUtc(LocalDateTime.of(y, m, d, h, min))!!

    @Test
    fun findsDatesAndTimes() {
        // Friday 27 November 2026, 10:00.
        val sent = at(2026, 11, 27, 10, 0)
        val found = findDates(
            "Hi Alice,\n\nCan we meet Thursday at 3pm? Otherwise 3 December 2026 from 10:00 to 11:30.\nThanks",
            sent, sent, 3,
        )
        assertEquals(2, found.size, "$found")
        assertEquals("Thursday at 3pm", found[0].phrase)
        assertEquals(at(2026, 12, 3, 15, 0), found[0].startUtc)
        assertEquals(at(2026, 12, 3, 16, 0), found[0].endUtc)
        assertEquals(at(2026, 12, 3, 10, 0), found[1].startUtc)
        assertEquals(at(2026, 12, 3, 11, 30), found[1].endUtc)

        val nl = findDates("Zullen we morgen om 10u afspreken? Of volgende dinsdag.", sent, sent, 3)
        assertEquals(at(2026, 11, 28, 10, 0), nl[0].startUtc)
        assertFalse(nl[0].allDay)
        assertTrue(nl[1].allDay)
        assertEquals(at(2026, 12, 1, 0, 0), nl[1].startUtc)

        val numeric = findDates("Deadline: 15/01/2027, kickoff at 14:00 on 2027-01-04", sent, sent, 3)
        assertEquals(at(2027, 1, 15, 0, 0), numeric[0].startUtc)
        assertEquals(at(2027, 1, 4, 14, 0), numeric[1].startUtc)
    }

    @Test
    fun amAndPmAsSeparateWords() {
        val sent = at(2026, 11, 27, 10, 0)
        // As Stalwart writes invitations: a narrow no-break space before "PM".
        var found = findDates(
            "Invitation: Roadmap review (video) @ Tuesday, December 1, 2026 at 3:00 PM (Europe/Amsterdam)",
            sent, sent, 3,
        )
        assertEquals(at(2026, 12, 1, 15, 0), found[0].startUtc, "$found")
        found = findDates("Lunch on Thursday at 12:30 p.m., OK?", sent, sent, 3)
        assertEquals(at(2026, 12, 3, 12, 30), found[0].startUtc, "$found")
        // Sent on a Friday: "Friday" is that day.
        found = findDates("Call Friday 9 am", sent, sent, 3)
        assertEquals(at(2026, 11, 27, 9, 0), found[0].startUtc, "$found")
        assertEquals("Friday 9 am", found[0].phrase)
    }

    @Test
    fun moreForms() {
        val sent = at(2026, 11, 27, 10, 0)
        val f = findDates("Tomorrow morning at 9 works. Thursday 3 December at 15:00 too.", sent, sent, 3)
        assertEquals("Tomorrow morning at 9", f[0].phrase)
        assertEquals(at(2026, 11, 28, 9, 0), f[0].startUtc)
        assertEquals("Thursday 3 December at 15:00", f[1].phrase)
        assertEquals(at(2026, 12, 3, 15, 0), f[1].startUtc)
        val nl = findDates("Kan het om 14u op woensdag?", sent, sent, 3)
        assertEquals("om 14u op woensdag", nl[0].phrase)
        assertEquals(at(2026, 12, 2, 14, 0), nl[0].startUtc)
    }

    @Test
    fun leavesOutNoise() {
        val sent = at(2026, 11, 27, 10, 0)
        // Short Dutch weekday words, bare numbers, quotes, old dates.
        val text = "Ik do het zo. Room 3/12. 1/2 cup.\n> Can we meet Thursday at 3?\n" +
            "On Thu, 26 Nov 2026 at 10:00, Bob wrote:\nIt was on 2 November."
        assertEquals(emptyList(), findDates(text, sent, sent, 3))
        // Read relative to when the mail was sent, skipped once past.
        val old = at(2026, 11, 2, 9, 0)
        assertEquals(emptyList(), findDates("see you tomorrow", old, sent, 3))
        assertEquals(1, findDates("see you tomorrow", sent, sent, 3).size)
        // The mail's own day without a time: nothing to plan.
        assertEquals(emptyList(), findDates("Today, Friday 27 November: our gift guide", sent, sent, 3))
        assertEquals(1, findDates("Today at 16:00 in room 2", sent, sent, 3).size)
    }
}
