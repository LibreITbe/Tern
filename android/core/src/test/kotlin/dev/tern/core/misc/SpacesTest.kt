package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpacesTest {
    @Test
    fun domainsAreCleaned() {
        assertEquals("libreit.be", cleanDomain(" @LibreIT.be "))
        assertEquals("example.co.uk", cleanDomain("https://www.example.co.uk/contact"))
        assertEquals("acme.com", cleanDomain("info@acme.com"))
        assertNull(cleanDomain("localhost"))
        assertNull(cleanDomain("bad domain.com"))
        assertNull(cleanDomain("a..b"))
    }

    @Test
    fun matchingTakesDomainsSubdomainsAndAddresses() {
        val s = Space(id = "x", name = "Acme", domains = listOf("acme.com"), addresses = listOf("jan.peeters@gmail.com"))
        assertTrue(s.matches("Bob@ACME.com"))
        assertTrue(s.matches("ops@mail.acme.com"))
        assertTrue(s.matches("jan.peeters@gmail.com"))
        assertFalse(s.matches("someone@gmail.com"))
        assertFalse(s.matches("x@notacme.com"))
        assertFalse(s.matches("x@acme.com.evil.org"))
    }

    @Test
    fun normalizingDropsWhatIdentifiesNothing() {
        val s = Space(
            id = "1",
            name = "  Acme  ",
            color = "red",
            domains = listOf("@Acme.com", "acme.com", "nope"),
            addresses = listOf("X@Y.be", "@bad"),
            folder = SpaceFolder(),
        ).normalized()!!
        assertEquals("Acme" to "", s.name to s.color)
        assertEquals(listOf("acme.com"), s.domains)
        assertEquals(listOf("x@y.be"), s.addresses)
        assertNull(s.folder)
        val empty = Space(id = "2", name = "Nothing")
        assertNull(empty.normalized())
        val twice = normalizeSpaces(
            listOf(
                Space(id = "a", name = "A", domains = listOf("a.be")),
                Space(id = "a", name = "B", domains = listOf("b.be")),
            ),
        )
        assertEquals(1, twice.size)
    }
}
