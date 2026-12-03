package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BounceTest {
    // What Stalwart v1.2 sent for an unknown domain.
    private val status = "Reporting-MTA: dns;0bc40d7e6b0f\r\nArrival-Date: Tue, 1 Dec 2026 09:01:42 +0000\r\n\r\n" +
        "Final-Recipient: rfc822;nobody@nonexistent.invalid\r\nAction: failed\r\nStatus: 5.0.0\r\n\r\n"
    private val text = "Your message could not be delivered to the following recipients:\n\n" +
        "<nobody@nonexistent.invalid> (failed to lookup 'nonexistent.invalid': no MX=\n record found.)\n"

    @Test
    fun stalwartUnknownDomain() {
        val r = parseBounce(status, text)
        assertEquals(1, r.size)
        assertEquals("nobody@nonexistent.invalid", r[0].address)
        assertEquals(BounceReason.NO_SUCH_DOMAIN, r[0].reason)
        assertTrue(r[0].detail.contains("no MX record found"), r[0].detail)
    }

    @Test
    fun diagnosticCodes() {
        val status = "Reporting-MTA: dns; mx.example\n\n" +
            "Final-Recipient: rfc822; jan@gmial.com\nAction: failed\nStatus: 5.1.1\n" +
            "Diagnostic-Code: smtp; 550 5.1.1 The email account that you tried to reach\n does not exist.\n\n" +
            "Final-Recipient: rfc822; full@x.example\nAction: failed\nStatus: 5.2.2\n\n" +
            "Final-Recipient: rfc822; slow@y.example\nAction: delayed\nStatus: 4.4.1\n\n" +
            "Final-Recipient: rfc822; ok@z.example\nAction: delivered\nStatus: 2.0.0\n"
        val r = parseBounce(status, "")
        assertEquals(3, r.size)
        assertEquals(BounceReason.NO_SUCH_USER, r[0].reason)
        assertEquals("jan@gmail.com", r[0].suggestion)
        assertTrue(r[0].detail.startsWith("550 5.1.1 The email account"))
        assertEquals(BounceReason.MAILBOX_FULL, r[1].reason)
        assertEquals(BounceReason.DELAYED, r[2].reason)
        assertEquals(BounceReason.REFUSED, bounceReason("failed", "5.7.1", "Message rejected as spam"))
    }

    @Test
    fun returnedMessage() {
        val raw = "From: <alice@tern.test>\r\nSubject: Probe\r\nMessage-ID: <18ed.a7@0bc4\r\n f>\r\n\r\nhello"
        val (id, subject) = returnedHeaders(raw)
        assertEquals("18ed.a7@0bc4f", id)
        assertEquals("Probe", subject)
    }
}
