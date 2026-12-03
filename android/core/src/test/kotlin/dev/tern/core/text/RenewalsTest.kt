package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RenewalsTest {
    @Test
    fun dutchContract() {
        val text = "Artikel 4 – Duur\nDe overeenkomst wordt stilzwijgend verlengd tot 31/03/2027, " +
            "tenzij opgezegd met een opzegtermijn van drie maanden."
        val r = parseRenewal(text)!!
        assertEquals("2027-03-31", r.date)
        assertTrue(r.automatic)
        assertEquals(90, r.noticeDays)
        assertEquals("2026-12-31", r.cancelBy)
        assertTrue(r.phrase.contains("stilzwijgend verlengd"), r.phrase)
    }

    @Test
    fun englishSubscription() {
        val text = "Thanks for subscribing to CloudHost Pro.\nYour plan renews automatically on 15 February 2027. " +
            "To cancel, give at least 30 days notice."
        val r = parseRenewal(text)!!
        assertEquals("2027-02-15", r.date)
        assertTrue(r.automatic)
        assertEquals("2027-01-16", r.cancelBy)
    }

    @Test
    fun endWithoutNoticeAndNothing() {
        var r = parseRenewal("Your warranty is valid until 01/06/2028.")!!
        assertEquals(Triple("2028-06-01", false, null as String?), Triple(r.date, r.automatic, r.cancelBy))
        val fr = "Le contrat est reconduit tacitement. Date de fin : 30/09/2027. Préavis de deux mois."
        r = parseRenewal(fr)!!
        assertEquals("2027-07-30", r.cancelBy)
        assertNull(parseRenewal("See you on Friday!"))
    }
}
