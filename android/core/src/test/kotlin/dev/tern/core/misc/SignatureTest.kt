package dev.tern.core.misc

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SignatureTest {
    @Test
    fun readsCommonSignatures() {
        val text = "Hi Alice,\n\nSee you Thursday.\n\nKind regards,\nMatija Terzic\nZaakvoerder | LibreIT\nT +32 3 369 61 69\nM +32 470 12 34 56\nwww.libreit.be\n"
        var d = signatureDetails(text, "Matija Terzic", "matija@libreit.be")
        assertEquals("Zaakvoerder", d.title)
        assertEquals("LibreIT", d.organization)
        assertEquals(
            listOf(
                SignaturePhone("+32 3 369 61 69", PhoneLabel.WORK),
                SignaturePhone("+32 470 12 34 56", PhoneLabel.MOBILE),
            ),
            d.phones,
        )

        val nl = "Hoi,\n\nPrima!\n\nMet vriendelijke groet,\n\nEva Smit\nProjectleider\nNorthwind BV\nGSM: 0470/12.34.56\nFax: 03 123 45 67"
        d = signatureDetails(nl, "Eva Smit", "eva@northwind.example")
        assertEquals("Projectleider", d.title)
        assertEquals("Northwind BV", d.organization)
        assertEquals(listOf(SignaturePhone("0470/12.34.56", PhoneLabel.MOBILE)), d.phones)

        val dashes = "Thanks\n-- \nBob\nSales at Acme\n+1 (555) 010-2030"
        d = signatureDetails(dashes, "Bob Jones", "bob@acme.example")
        assertEquals("Sales", d.title)
        assertEquals("Acme", d.organization)
        assertEquals("+1 (555) 010-2030", d.phones[0].number)
    }

    @Test
    fun ignoresQuotesAndPlainText() {
        val text = "Sure, call me.\n\nOn Thu, Bob wrote:\n> Bob\n> CEO\n> +32 470 12 34 56"
        assertTrue(signatureDetails(text, "Bob", "bob@x.example").isEmpty())
        val none = "Order 12345678 shipped on 2026-11-20.\nTracking 0012345678901."
        assertTrue(signatureDetails(none, "Shop", "shop@x.example").isEmpty())
        // Numbers in running text before the signature don't count.
        val text2 = "My old number 0470 11 22 33 is gone.\n\nGroeten,\nAnn"
        assertTrue(signatureDetails(text2, "Ann", "ann@x.example").isEmpty())
    }

    @Test
    fun phonesSerializeAsPairs() {
        val d = SignatureDetails(listOf(SignaturePhone("+32 1", PhoneLabel.MOBILE)), "T", null)
        val s = Json { encodeDefaults = true }.encodeToString(SignatureDetails.serializer(), d)
        assertEquals("""{"phones":[["+32 1","mobile"]],"title":"T","organization":null}""", s)
        assertEquals(d, Json.decodeFromString(SignatureDetails.serializer(), s))
    }
}
