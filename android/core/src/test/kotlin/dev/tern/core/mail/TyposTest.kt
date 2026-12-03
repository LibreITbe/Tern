package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TyposTest {
    @Test
    fun slipsOfKnownDomains() {
        assertEquals("jan@gmail.com", fixAddress("jan@gmial.com"))
        assertEquals("jan@gmail.com", fixAddress("jan@gmail.con"))
        assertEquals("jan@hotmail.com", fixAddress("jan@hotmal.com"))
        assertEquals("jan@outlook.com", fixAddress("jan@outlookcom"))
        assertNull(fixAddress("Jan@Telenet.bee"))
        assertEquals("jan@telenet.be", fixAddress("jan@telnet.be"))
        assertEquals("jan@protonmail.com", fixAddress("jan@protonmial.com"))
    }

    @Test
    fun realDomainsStay() {
        for (a in listOf("jan@gmail.com", "jan@northwind.example", "jan@mail.com", "jan@gmx.de", "jan@me.com", "jan@libreit.be")) {
            assertNull(fixAddress(a), a)
        }
        // Too short to guess.
        assertNull(fixAddress("jan@mi.com"))
        // Company domains only get the top-level fix.
        assertEquals("jan@northwind.com", fixAddress("jan@northwind.con"))
        assertNull(fixAddress("not an address"))
        assertNull(fixAddress("jan@hotmail.de"))
        assertNull(fixAddress("jan@hotmail.it"))
    }
}
