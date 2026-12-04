package dev.tern.core.misc

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogoTest {
    private fun svg(s: String) = Logo.isSvg(s.toByteArray())

    @Test
    fun sniffsSvgAndRaster() {
        assertTrue(svg("<svg xmlns=\"http://www.w3.org/2000/svg\"/>"))
        assertTrue(Logo.isSvg(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            " \n<?xml version=\"1.0\"?>\n<!-- logo -->\n<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"x.dtd\">\n<svg>".toByteArray()))
        assertFalse(svg("<!DOCTYPE svg [<!ENTITY a \"b\">]><svg>"))
        assertFalse(svg("<!DOCTYPE html><html><body>Sign in</body></html>"))
        assertFalse(svg("<svgfoo>"))
        assertFalse(svg("<!-- never closed <svg>"))
        assertFalse(svg("hello <svg>"))
        assertFalse(svg(""))
        assertEquals("image/png", Logo.logoType(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertEquals("image/svg+xml", Logo.logoType("<svg>".toByteArray()))
        assertNull(Logo.logoType("<html>".toByteArray()))
    }

    @Test
    fun redirectsStayOnTheSameHost() {
        val origin = URI("https://mail.example.com/logo.svg")
        assertTrue(Logo.redirectAllowed(origin, URI("https://mail.example.com/logo.svg/"), 1))
        assertTrue(Logo.redirectAllowed(origin, URI("https://mail.example.com:8443/x"), 3))
        assertFalse(Logo.redirectAllowed(origin, URI("https://mail.example.com/x"), 4))
        assertFalse(Logo.redirectAllowed(origin, URI("https://cdn.example.com/logo.svg"), 1))
        assertFalse(Logo.redirectAllowed(origin, URI("http://mail.example.com/logo.svg"), 1))
        val local = URI("http://127.0.0.1:18080/logo.svg")
        assertTrue(Logo.redirectAllowed(local, URI("https://127.0.0.1/logo.svg"), 1))
        assertFalse(Logo.redirectAllowed(local, URI("http://localhost/logo.svg"), 1))
    }
}
