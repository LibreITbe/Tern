package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShopTest {
    // The Rust test's string with its `\`-continuations resolved (they also drop the
    // next line's leading spaces).
    private val text = "Bestellingen\n\nBedankt voor je bestelling.\nBesteld\n\nVerzonden\n\n" +
        "Onderweg voor bezorging\n\nBezorgd\n\n\n\nWordt bezorgd tussen 17 december en 22 december\n\n\n\n" +
        "Matija - Kruibeke, OV\n\nBestelnummer\n403-0049404-9427520\n\n\n\nBestelling bekijken of bewerken\n\n" +
        "* Kpop Illit Fotokaarten, 55 stuks, Lomo kaarten collectie voor producten | Wenskaart voor fans met ansichtkaartendoos\n" +
        "Aantal: 1\n  13.99 EUR\n\n\nTotaal\n13.99 EUR\n\n\n\nWordt bezorgd op vrijdag\n\n\n\n" +
        "Matija - Kruibeke, OV\n\nBestelnummer\n403-3194124-2511548\n\n\n\nBestelling bekijken of bewerken\n\n" +
        "* SGILE Ordner met 9 vakken met ritssluiting, 540 kaarten, roze\n  Aantal: 1\n  32.99 EUR\n\n" +
        "* Jesebang Draadloze Oordopjes, 2024 Draadloze Bluetooth Oordopjes 5.3 met HD Microfoon\n  Aantal: 1\n  59.99 EUR\n\n" +
        "Totaal\n92.98 EUR\n\nAmazon.com.be is de handelsnaam van Amazon EU Sarl"

    private val html = """<a href="https://www.amazon.com.be/your-orders/order-details?orderID=403-0049404-9427520&amp;ref_=p_btn_fed_veo">Bestelling bekijken</a>
<a href="https://www.amazon.com.be/your-orders/order-details?orderID=403-3194124-2511548&amp;ref_=x">b</a>
<a href="https://evil.example/order-details?orderID=403-3194124-2511548">c</a>"""

    @Test
    fun amazonOrderConfirmationWithTwoOrders() {
        val o = shopOrders("auto-confirm@amazon.com.be", "Besteld: ‘Jesebang Draadloze...‘ en 2 meer items", text, html)
        assertEquals(2, o.size)
        assertEquals(CardKind.ORDER, o[0].card.kind)
        assertEquals("403-0049404-9427520", o[0].card.reference)
        assertEquals("Wordt bezorgd tussen 17 december en 22 december", o[0].delivery)
        assertEquals("Kpop Illit Fotokaarten…", o[0].card.title)
        assertEquals(0, o[0].card.moreItems)
        assertEquals(
            "https://www.amazon.com.be/your-orders/order-details?orderID=403-0049404-9427520&ref_=p_btn_fed_veo",
            o[0].card.trackingUrl,
        )
        assertEquals("Ordered", o[0].card.status)
        assertEquals("Wordt bezorgd op vrijdag", o[1].delivery)
        assertEquals("SGILE Ordner met 9 vakken met ritssluiting, 540 kaarten, roze", o[1].card.title)
        assertEquals(1, o[1].card.moreItems)
        assertTrue(o[1].card.trackingUrl!!.startsWith("https://www.amazon.com.be/"))
    }

    @Test
    fun onlyAmazonSenders() {
        assertTrue(shopOrders("x@example.com", "Besteld: x", text, html).isEmpty())
        assertTrue(shopOrders("x@amazon.evil.com", "Besteld: x", text, html).isEmpty())
        assertTrue(shopOrders("x@notamazon.com", "Besteld: x", text, html).isEmpty())
        assertEquals("amazon.de", amazonDomain("a@amazon.de"))
        assertEquals("amazon.co.uk", amazonDomain("a@amazon.co.uk"))
        assertEquals("amazon.nl", amazonDomain("ship-confirm@marketplace.amazon.nl"))
    }

    @Test
    fun statusesFromTheSubject() {
        assertEquals("InTransit", subjectStatus("Verzonden: ‘X’"))
        assertEquals("Delivered", subjectStatus("Bezorgd: ‘X’"))
        assertEquals("InTransit", subjectStatus("Shipped: \"X\""))
        assertEquals("OutForDelivery", subjectStatus("Onderweg voor bezorging: X"))
        assertNull(subjectStatus("Hello"))
    }

    @Test
    fun itemNamesWithoutLinks() {
        assertEquals("Oordopjes", itemName("* Oordopjes <https://www.amazon.com.be/dp/X>"))
        assertNull(itemName("<https://www.amazon.com.be/dp/X>"))
    }

    @Test
    fun orderNumbersNeedTheirShape() {
        assertEquals(1, orderNumbers("x 123-1234567-1234567 y").size)
        assertTrue(orderNumbers("1123-1234567-1234567").isEmpty())
        assertTrue(orderNumbers("123-1234567-12345678").isEmpty())
    }
}
