package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InvoicesTest {
    private fun pdf(name: String): Pair<String, String?> = "application/pdf" to name

    @Test
    fun recognisesInvoices() {
        assertTrue(isInvoice("Uw factuur van november", listOf(pdf("document.pdf"))))
        assertTrue(isInvoice("Your order", listOf(pdf("Invoice-2026-001.pdf"))))
        assertTrue(isInvoice("Documents", listOf(pdf("Factuur2026001.pdf"))))
        assertTrue(isInvoice("Docs", listOf(pdf("INV12345.pdf"))))
        assertTrue(isInvoice("Creditnota 12", listOf("application/octet-stream" to "cn.PDF")))
        assertTrue(isInvoice("Your Credit Note", listOf(pdf("x.pdf"))))
        // No PDF, or no invoice word, or a word that only contains one.
        assertFalse(isInvoice("Factuur", listOf("image/png" to "factuur.png")))
        assertFalse(isInvoice("Meeting notes", listOf(pdf("notes.pdf"))))
        assertFalse(isInvoice("Invoiced items overview", listOf(pdf("overview.pdf"))))
        assertFalse(isInvoice("Inventory list", listOf(pdf("inventory.pdf"))))
    }

    @Test
    fun namesAndSettings() {
        assertEquals("2026-11-27 factuur 12_2026.pdf", invoiceFileName("2026-11-27", "factuur 12/2026.pdf", "Shop"))
        assertEquals("2026-11-27 Coolblue.pdf", invoiceFileName("2026-11-27", null, "Coolblue"))
        assertEquals("2026-11-27 scan.pdf", invoiceFileName("2026-11-27", "scan", "X"))
        val c = InvoiceCollector(
            enabled = true,
            folder = " Boek/houding ",
            forwardTo = "Boekhouder <invoices@billit.example>",
        ).normalized()
        assertEquals("Boekhouding", c.folder)
        assertEquals("invoices@billit.example", c.forwardTo)
        val bad = InvoiceCollector(enabled = true, folder = ".hidden", forwardTo = "not an address").normalized()
        assertEquals("Invoices" to "", bad.folder to bad.forwardTo)
    }
}
