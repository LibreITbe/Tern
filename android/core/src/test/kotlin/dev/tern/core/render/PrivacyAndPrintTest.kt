package dev.tern.core.render

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of the inline tests of privacy.rs and print.rs. */
class PrivacyAndPrintTest {
    @Test
    fun recognisesTrackingPixels() {
        assertEquals("list-manage.com", tracker("https://shop.us1.list-manage.com/track/open.php?u=1"))
        assertEquals("sendgrid.net", tracker("https://u123.ct.sendgrid.net/wf/open?upn=x"))
        assertEquals("example.com", tracker("https://mail.example.com/o.gif?id=9"))
        assertNull(tracker("https://news.example.org/images/logo.png"))
        assertNull(tracker("https://example.org/openings/banner.jpg"), "whole words only")
        assertEquals("example.org", tracker("https://example.org/e/open/abc.gif"))
    }

    @Test
    fun cleansTrackingParameters() {
        assertEquals("https://x.org/a?id=5#top", cleanLink("https://x.org/a?utm_source=news&id=5&utm_medium=mail#top"))
        assertEquals("https://x.org/a", cleanLink("https://x.org/a?fbclid=abc"))
        assertEquals("https://x.org/a?id=5", cleanLink("https://x.org/a?id=5"))
        assertEquals("https://x.org/a?q=tern", cleanLink("https://x.org/a?mc_eid=1&mc_cid=2&q=tern"))
        assertEquals("mailto:a@b.org?subject=hi", cleanLink("mailto:a@b.org?subject=hi"))
    }

    @Test
    fun printDocumentHasHeadersBodiesAndTheCsp() {
        val body = render(
            listOf(BodyChunk.Html("<p onclick=\"x()\">Hi <img src=\"https://t.example/p.gif\"></p><script>alert(1)</script>")),
        )
        val labels = PrintLabels(from = "From", to = "To", cc = "Cc", date = "Date")
        fun msg(subject: String) = PrintMessage(
            subject = subject,
            from = "Alice <alice@example.org>",
            to = "bob@example.org",
            cc = "",
            date = "26 November 2026 10:00",
            document = body.document,
        )
        val doc = printDocument(labels, listOf(msg("Lunch <b>"), msg("Re: Lunch")))
        assertTrue(doc.contains(MAIL_CSP))
        assertTrue(doc.contains("<title>Lunch &lt;b&gt;</title>"))
        assertTrue(doc.contains("Alice &lt;alice@example.org&gt;"))
        assertTrue(doc.contains("<th>Date</th><td>26 November 2026 10:00</td>"))
        assertFalse(doc.contains("<th>Cc</th>"), "empty Cc is left out")
        assertTrue(doc.contains("<td>Re: Lunch</td>"), "a differing subject is shown")
        assertEquals(2, doc.split("<p>Hi ").size - 1)
        assertFalse(doc.contains("script") || doc.contains("onclick") || doc.contains("t.example"))
        assertEquals(2, doc.split("<body>").size)
    }
}
