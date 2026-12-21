package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BimiTest {
    private fun res(name: String) = BimiTest::class.java.getResourceAsStream("/vmc/$name")!!.readBytes()
    private val paypal by lazy { res("paypal.pem") }
    private val booking by lazy { res("booking.pem") }
    /** 2026-12-21. */
    private val now = 1_797_811_200L

    @Test fun readsRecords() {
        val r = bimiRecord(listOf("v=spf1 -all", "v=BIMI1; l=https://x.example/l.svg; a=https://x.example/a.pem;"))!!
        assertEquals("https://x.example/a.pem", r.authority)
        assertNull(bimiRecord(listOf("v=BIMI1; l=; a=; lps=x"))!!.authority)
        assertNull(bimiRecord(listOf("v=BIMI1;a=http://x/a.pem"))!!.authority)
        assertNull(bimiRecord(listOf("v=BIMI1; a=https://a/1", "v=BIMI1; a=https://a/2")))
    }

    @Test fun dmarcMustBeEnforced() {
        assertTrue(dmarcEnforced(listOf("v=DMARC1; p=reject; rua=mailto:x@y"), false))
        assertTrue(dmarcEnforced(listOf("v=DMARC1; p=Quarantine; pct=100"), false))
        assertFalse(dmarcEnforced(listOf("v=DMARC1; p=none"), false))
        assertFalse(dmarcEnforced(listOf("v=DMARC1; p=reject; pct=50"), false))
        assertFalse(dmarcEnforced(listOf("v=DMARC1; p=reject; sp=none"), true))
        assertTrue(dmarcEnforced(listOf("v=DMARC1; p=reject"), true))
        assertFalse(dmarcEnforced(emptyList(), false))
    }

    @Test fun everyRootLoads() = assertEquals(6, rootCount())

    @Test fun paypalGivesItsLogo() {
        val r = verifyVmc(paypal, "paypal.com", "paypal.com", now)
        assertIs<VmcResult.Logo>(r)
        assertTrue(looksLikeSvg(r.svg))
        assertIs<VmcResult.Logo>(verifyVmc(paypal, "mail.paypal.com", "paypal.com", now))
    }

    @Test fun otherDomainExpiredAndIncompleteAreRefused() {
        assertEquals(VmcResult.WrongDomain, verifyVmc(paypal, "paypa1.com", "paypa1.com", now))
        assertEquals(VmcResult.Expired, verifyVmc(booking, "booking.com", "booking.com", now))
        assertIs<VmcResult.Logo>(verifyVmc(booking, "booking.com", "booking.com", 1_760_000_000L))
        val leafOnly = String(paypal).substringBefore("-----END CERTIFICATE-----") + "-----END CERTIFICATE-----\n"
        assertIs<VmcResult.Untrusted>(verifyVmc(leafOnly.toByteArray(), "paypal.com", "paypal.com", now))
    }

    @Test fun onlyCheckHeadersAboveTheReturnPathCount() {
        val two = listOf("ar0", "ar1")
        assertEquals(listOf("ar0"), trustedAuthResults(two, listOf("Delivered-To", "Received", "Authentication-Results", "Return-Path", "From", "Authentication-Results")))
        assertEquals(emptyList(), trustedAuthResults(listOf("ar0"), listOf("Return-Path", "Delivered-To", "DKIM-Signature", "Authentication-Results")))
        assertEquals(listOf("ar0"), trustedAuthResults(listOf("ar0"), listOf("Authentication-Results", "From")))
    }

    @Test fun brandDomainNeedsDmarcPassForTheFromDomain() {
        val ok = senderCheck(listOf("mx; dmarc=pass header.from=paypal.com"), "service@paypal.com")!!
        assertEquals("paypal.com", ok.brandDomain())
        assertNull(senderCheck(listOf("mx; dkim=pass header.d=paypal.com"), "service@paypal.com")!!.brandDomain())
        assertNull(senderCheck(listOf("mx; dmarc=fail header.from=paypal.com"), "service@paypal.com")!!.brandDomain())
    }
}
