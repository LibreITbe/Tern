package dev.tern.core.text

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NaturalTest {
    /** Monday 30 November 2026. */
    private val today = LocalDate.of(2026, 11, 30)
    private fun n(s: String) = naturalSearch(s, today)

    @Test
    fun peoplePeriodsAndAttachments() {
        assertEquals("from:bob after:2026-11-23 before:2026-11-30 has:attachment pdf", n("from bob last week with pdf"))
        assertEquals("from:bob after:2026-11-23 before:2026-11-30 has:attachment", n("van bob vorige week met bijlage"))
        assertEquals("to:carol@tern.test after:2026-11-29 before:2026-11-30", n("mails to carol@tern.test yesterday"))
        assertEquals("from:lars is:unread", n("unread from Lars"))
        assertEquals("from:eva after:2026-11-01 is:flagged", n("gemarkeerde berichten van eva deze maand"))
    }

    @Test
    fun monthsWeekdaysAndRanges() {
        assertEquals("after:2025-12-01 before:2026-01-01 invoice", n("invoice in december"))
        assertEquals("after:2025-11-01 before:2025-12-01 roadmap", n("in november 2025 roadmap"))
        assertEquals("after:2026-11-27 roadmap", n("roadmap since friday"))
        assertEquals("after:2026-11-03 offerte", n("offerte sinds 3 nov"))
        assertEquals("before:2026-10-01 contract", n("before 2026-10-01 contract"))
        assertEquals("after:2026-11-20 photos", n("photos last 10 days"))
        assertEquals("from:carol after:2026-11-27 before:2026-11-28", n("op vrijdag van carol"))
        assertEquals("after:2025-01-01 before:2026-01-01", n("vorig jaar"))
    }

    @Test
    fun plainWordsAndOperatorsAreLeftAlone() {
        assertNull(n("quarterly report"))
        assertNull(n("from:bob report"))
        assertNull(n("\"from the board\""))
        // "from" followed by a small word isn't a person.
        assertNull(n("a letter from the board"))
        assertNull(n("how to do it"))
        // "with" without an attachment word is just a word.
        assertNull(n("lunch with carol"))
    }
}
