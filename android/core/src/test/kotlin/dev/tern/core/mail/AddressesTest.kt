package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `tern_core::compose` address tests (helpers ported for mailto / category / bounce). */
class AddressesTest {
    @Test
    fun parsesCommonForms() {
        val a = parseAddresses("Alice <a@x.org>, \"Doe, John\" <j@d.org>; b@y.org,  ").getOrThrow()
        assertEquals(
            listOf("Alice" to "a@x.org", "Doe, John" to "j@d.org", null to "b@y.org"),
            a.map { it.name to it.email },
        )
        assertTrue(parseAddresses("").getOrThrow().isEmpty())
    }

    @Test
    fun rejectsInvalidAddresses() {
        for (bad in listOf("alice", "a@b", "a@@b.org", "a b@c.org", "<>", "@x.org", "a@.org", "Al <a@x.org")) {
            assertTrue(parseAddresses(bad).isFailure, bad)
        }
    }

    @Test
    fun subjectPrefixesAreNotDoubled() {
        assertEquals("Re: Lunch?", prefixedSubject("Re", "Lunch?"))
        assertEquals("RE: Lunch?", prefixedSubject("Re", "RE: Lunch?"))
        assertEquals("Fw: Plan", prefixedSubject("Fwd", "Fw: Plan"))
        assertEquals("Fwd: Plan", prefixedSubject("Fwd", "Plan"))
    }

    @Test
    fun cleanDomains() {
        // Not in the Rust tests shown here: the spaces helper ported alongside.
        assertEquals("libreit.be", cleanDomain("@LibreIT.be "))
        assertEquals("libreit.be", cleanDomain("https://www.libreit.be/"))
        assertNull(cleanDomain("localhost"))
        assertTrue(Space(domains = listOf("acme.com")).matches("Jan@Sales.Acme.com"))
    }
}
