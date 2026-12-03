package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BillsTest {
    @Test
    fun dutchInvoice() {
        val text = "Studio Vorm\nFactuur\nFactuurnummer: INV-20431\nFactuurdatum: 01/12/2026\n" +
            "Design: 24 h € 2.400,00\nDevelopment: 36 h € 3.600,00\nSubtotaal € 6.000,00\nBTW 21% € 1.260,00\n" +
            "Totaal € 7.260,00\nTe betalen vóór 31/12/2026 op rekening BE71 0961 2345 6769\n" +
            "met mededeling +++090/9337/55493+++"
        val b = parseBill(text)!!
        assertEquals(726_000L, b.amount)
        assertEquals("EUR", b.currency)
        assertEquals("2026-12-31", b.due)
        assertEquals("BE71 0961 2345 6769", b.iban)
        assertEquals("+++090/9337/55493+++", b.reference)
        assertEquals("INV-20431", b.invoiceNumber)
        assertTrue(b.sure)
    }

    @Test
    fun englishWithPaymentTerm() {
        val text = "INVOICE\nInvoice number: 2026-118\nInvoice date: December 1, 2026\nSubtotal: 1,000.00 EUR\n" +
            "VAT (21%): 210.00 EUR\nAmount due: 1,210.00 EUR\nPayment within 30 days.\n" +
            "IBAN: NL91 ABNA 0417 1643 00"
        val b = parseBill(text)!!
        assertEquals(121_000L, b.amount)
        assertEquals("2026-12-31", b.due)
        assertEquals("NL91 ABNA 0417 1643 00", b.iban)
        assertNull(b.reference)
        assertTrue(b.sure)
    }

    @Test
    fun frenchAndGerman() {
        val fr = "Facture n° de facture F-778\nMontant à payer : 89,90 €\nDate d'échéance : 15/01/2027\nIBAN FR14 2004 1010 0505 0001 3M02 606"
        var b = parseBill(fr)!!
        assertEquals(8_990L to "2027-01-15", b.amount to b.due)
        assertEquals("FR14 2004 1010 0505 0001 3M02 606", b.iban)
        val de = "Rechnung\nRechnungsnummer: R-2026-55\nZu zahlen: 1.499,00 EUR\nZahlbar bis 20. Januar 2027\nIBAN DE89 3704 0044 0532 0130 00"
        b = parseBill(de)!!
        assertEquals(149_900L to "2027-01-20", b.amount to b.due)
        assertEquals("DE89 3704 0044 0532 0130 00", b.iban)
    }

    @Test
    fun wrongNumbersAreIgnored() {
        // A mistyped IBAN (checksum) and reference are not offered.
        val text = "Te betalen: € 50,00\nIBAN BE71 0961 2345 6768\n+++090/9337/55494+++"
        val b = parseBill(text)!!
        assertNull(b.iban)
        assertNull(b.reference)
        assertFalse(b.sure, "no due date")
        assertNull(parseBill("Thanks for your order! We'll ship it soon."))
    }

    @Test
    fun moneyForms() {
        assertEquals(123_456L, cents("1.234,56"))
        assertEquals(123_456L, cents("1 234,56"))
        assertEquals(123_456L, cents("1,234.56"))
        assertEquals(1_250L, cents("12,5"))
        assertEquals(123_400L, cents("1234"))
        assertEquals(4_999L, moneyIn("Totaal: 49,99 EUR")[0].first)
        assertEquals(4_999L, moneyIn("Totaal: € 49,99")[0].first)
        assertTrue(moneyIn("Europe 2026").isEmpty())
    }
}
