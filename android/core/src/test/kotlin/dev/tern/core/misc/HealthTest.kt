package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HealthTest {
    @Test
    fun civilDays() {
        assertEquals(0L, daysFromCivil(1970, 1, 1))
        assertEquals(11_017L, daysFromCivil(2000, 3, 1))
        assertEquals(1_793_491_200L, daysFromCivil(2026, 11, 1) * 86_400)
        assertEquals(-1L, daysFromCivil(1969, 12, 31))
    }
}

class HealthCertTest {
    // Made with openssl: issuer "O=Tern Test CA, CN=Tern R1", subject "CN=mail.example.org",
    // valid from 2026-11-01T00:00:00Z until 2027-01-30T12:00:00Z (UTCTime) /
    // 2051-06-15T08:30:00Z (GeneralizedTime).
    private fun res(name: String): ByteArray =
        javaClass.getResourceAsStream("/health/$name")!!.use { it.readBytes() }

    private val utc = res("utctime.der")
    private val generalized = res("generalized.der")

    @Test
    fun readsIssuerSubjectAndValidity() {
        val c = parseCertificate(utc)!!
        assertEquals("Tern Test CA (Tern R1)", c.issuer)
        assertEquals("mail.example.org", c.subject)
        assertEquals(1_793_491_200L, c.notBefore)
        assertEquals(1_801_310_400L, c.notAfter)
        val g = parseCertificate(generalized)!!
        assertEquals(2_570_430_600L, g.notAfter, "GeneralizedTime after 2049")
    }

    @Test
    fun garbageIsRefused() {
        assertNull(parseCertificate(ByteArray(0)))
        assertNull(parseCertificate(byteArrayOf(0x30, 0x05) + "abc".toByteArray()), "length past the end")
        assertNull(parseCertificate(utc.copyOfRange(0, utc.size / 3)), "truncated")
        assertNull(parseCertificate(byteArrayOf(0x04, 0x01) + "x".toByteArray()), "not a sequence")
    }

    @Test
    fun times() {
        assertEquals(0L, certTime(0x17, "700101000000Z".toByteArray()))
        assertEquals(2_524_607_999L, certTime(0x17, "491231235959Z".toByteArray()))
        assertEquals(86_400L, certTime(0x18, "19700102000000Z".toByteArray()))
        assertNull(certTime(0x17, "701301000000Z".toByteArray()), "month 13")
        assertNull(certTime(0x17, "7001010000Z".toByteArray()), "no seconds is not DER")
        assertNull(certTime(0x05, "700101000000Z".toByteArray()))
    }

    @Test
    fun expiryLevels() {
        val c = parseCertificate(utc)!!
        val day = 86_400L
        val ok = checkCertificate(c, c.notAfter - 60 * day)
        assertEquals(Level.OK to "60", ok.level to ok.detail)
        val soon = checkCertificate(c, c.notAfter - 5 * day - 10)
        assertEquals(Triple(Level.WARNING, "certExpiresSoon", "5"), Triple(soon.level, soon.code, soon.detail))
        assertEquals("certExpired", checkCertificate(c, c.notAfter + 1).code)
        assertEquals("certNotYetValid", checkCertificate(c, c.notBefore - 1).code)
        assertTrue(Level.OK < Level.PROBLEM)
    }
}
