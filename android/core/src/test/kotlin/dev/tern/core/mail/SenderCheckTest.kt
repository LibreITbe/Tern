package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SenderCheckTest {
    private val stalwartFail = "mx1; spf=none (mx1: no SPF records found for postmaster@mx.example.net) smtp.helo=mx.example.net; spf=softfail (mx1: domain of service@paypal.com reports soft fail for 10.89.0.2) smtp.mailfrom=service@paypal.com; iprev=pass policy.iprev=10.89.0.2; dmarc=fail (policy not aligned) header.from=paypal.com policy.dmarc=reject"

    @Test
    fun onlyTheTopmostHeaderCounts() {
        val forged = "tern.test; dkim=pass header.d=paypal.com; spf=pass; dmarc=pass"
        val c = senderCheck(listOf(stalwartFail, forged), "service@paypal.com")!!
        assertEquals(SenderVerdict.FAILED, c.verdict)
        assertEquals("paypal.com", c.dmarc!!.domain)
        val spf = c.spf!!
        assertEquals("softfail" to "paypal.com", spf.result to spf.domain, "the envelope sender's SPF, not HELO")
        assertNull(c.dkim)
        // The same forged header on top would be believed: hence "topmost only".
        assertEquals(SenderVerdict.VERIFIED, senderCheck(listOf(forged), "x@paypal.com")!!.verdict)
    }

    @Test
    fun verdicts() {
        fun v(h: String, from: String) = senderCheck(listOf(h), from)?.verdict
        assertEquals(
            SenderVerdict.VERIFIED,
            v("mx; dkim=pass header.d=mail.example.com header.s=s1; spf=pass smtp.mailfrom=bounce@example.com", "a@example.com"),
            "aligned DKIM without a DMARC record",
        )
        assertEquals(
            SenderVerdict.UNVERIFIED,
            v("mx; dkim=pass header.d=mailer.net; spf=pass smtp.mailfrom=x@mailer.net", "a@example.com"),
            "someone else's signature proves nothing about example.com",
        )
        assertEquals(SenderVerdict.VERIFIED, v("mx; dkim/1=pass header.d=Example.COM", "a@example.com"))
        assertEquals(SenderVerdict.UNVERIFIED, v("mx; dmarc=none header.from=example.com", "a@example.com"))
        assertNull(v("mx; none", "a@example.com"))
        assertNull(v("mx", "a@example.com"))
        assertNull(senderCheck(emptyList(), "a@b"))
    }

    @Test
    fun commentsAndQuotes() {
        assertEquals(
            listOf("a", "b", "\"q", "(kept);", "still\"", "c"),
            stripComments("a (x (nested; y) \\) z) b \"q (kept); still\" c").splitWhitespace(),
        )
        val c = senderCheck(
            listOf("mx (comment; with semicolon); dkim=pass (good; sig) header.d=\"example.com\""),
            "a@example.com",
        )!!
        assertEquals("example.com", c.dkim!!.domain)
    }
}
