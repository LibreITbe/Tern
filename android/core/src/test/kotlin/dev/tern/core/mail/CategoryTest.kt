package dev.tern.core.mail

import dev.tern.core.model.ListHeaders
import dev.tern.core.model.MailCategory
import dev.tern.core.model.Unsubscribe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CategoryTest {
    private val h = ListHeaders()

    @Test
    fun plainMailIsPeople() {
        assertEquals(MailCategory.PEOPLE, classify(h, "anna@example.org"))
        assertEquals(MailCategory.PEOPLE, classify(h, null))
        assertEquals(MailCategory.PEOPLE, classify(h.copy(autoSubmitted = "No"), "anna@example.org"))
    }

    @Test
    fun listHeadersMakeNewsletters() {
        for (headers in listOf(
            h.copy(listUnsubscribe = listOf("https://x.example/u")),
            h.copy(listId = "<news.example.com>"),
            h.copy(precedence = " Bulk "),
            h.copy(precedence = "list"),
        )) {
            assertEquals(MailCategory.NEWSLETTERS, classify(headers, "news@shop.example"), "$headers")
        }
    }

    @Test
    fun automatedMailIsNotifications() {
        for (headers in listOf(
            h.copy(autoSubmitted = "auto-generated"),
            h.copy(precedence = "junk"),
            h.copy(xAutoResponseSuppress = "All"),
            h.copy(feedbackId = "1:2:3:ses"),
        )) {
            assertEquals(MailCategory.NOTIFICATIONS, classify(headers, "billing@shop.example"), "$headers")
        }
        // Auto-Submitted wins over list headers; so does a robot sender.
        assertEquals(MailCategory.NOTIFICATIONS, classify(h.copy(listId = "x", autoSubmitted = "auto-replied"), null))
        val github = h.copy(listId = "<repo.github.com>", listUnsubscribe = listOf("mailto:u@reply.github.com"))
        assertEquals(MailCategory.NOTIFICATIONS, classify(github, "notifications@github.com"))
    }

    @Test
    fun robotSenders() {
        for (a in listOf(
            "noreply@x.com",
            "No-Reply@x.com",
            "no_reply@x.com",
            "donotreply@x.com",
            "notifications@github.com",
            "MAILER-DAEMON@mx.example",
            "noreply+abc@x.com",
            "no-reply-billing@x.com",
        )) {
            assertTrue(isAutomatedSender(a), a)
        }
        for (a in listOf("anna@x.com", "noreplying@x.com", "notifyme@x.com", "nobody", "")) {
            assertFalse(isAutomatedSender(a), a)
        }
        assertEquals(MailCategory.NOTIFICATIONS, classify(h, "noreply@bank.example"))
    }

    @Test
    fun categoryStringsRoundTrip() {
        for (c in MailCategory.entries) assertEquals(c, MailCategory.of(c.key))
        assertEquals(MailCategory.PEOPLE, MailCategory.of("bogus"))
    }

    private fun info(urls: List<String>, post: String?): Unsubscribe? =
        unsubscribeInfo(h.copy(listUnsubscribe = urls, listUnsubscribePost = post))

    @Test
    fun unsubscribeInfoKeepsWebAndMailLinksOnly() {
        assertNull(info(emptyList(), null))
        assertNull(info(listOf("javascript:alert(1)", "ftp://x/y"), null))
        val u = info(
            listOf("<https://x.example/u?a=1>", "file:///etc/passwd", "mailto:u@x.example"),
            "List-Unsubscribe=One-Click",
        )!!
        assertEquals(listOf("https://x.example/u?a=1", "mailto:u@x.example"), u.urls)
        assertTrue(u.oneClick)
        assertFalse(info(listOf("https://x.example/u"), "something else")!!.oneClick)
    }

    @Test
    fun oneClickNeedsHttps() {
        var u = info(listOf("mailto:u@x.example", "https://x.example/u"), "List-Unsubscribe=One-Click")!!
        assertEquals(UnsubscribeMethod.OneClick("https://x.example/u"), unsubscribeMethod(u))
        // http with the one-click header: not posted; mail wins, else the page.
        u = info(listOf("http://x.example/u", "mailto:u@x.example"), "List-Unsubscribe=One-Click")!!
        assertIs<UnsubscribeMethod.Mailto>(unsubscribeMethod(u))
        u = info(listOf("http://x.example/u"), "List-Unsubscribe=One-Click")!!
        assertEquals(UnsubscribeMethod.OpenPage("http://x.example/u"), unsubscribeMethod(u))
    }

    @Test
    fun mailtoTakesSubjectAndBody() {
        var u = info(listOf("mailto:leave%2Dme@lists.example?subject=Remove%20me&body=bye"), null)!!
        assertEquals(UnsubscribeMethod.Mailto("leave-me@lists.example", "Remove me", "bye"), unsubscribeMethod(u))
        u = info(listOf("mailto:u@x.example", "https://x.example/page"), null)!!
        assertEquals(UnsubscribeMethod.Mailto("u@x.example", "unsubscribe", "unsubscribe"), unsubscribeMethod(u))
        // A broken address falls through to the page.
        u = info(listOf("mailto:not-an-address", "https://x.example/page"), null)!!
        assertEquals(UnsubscribeMethod.OpenPage("https://x.example/page"), unsubscribeMethod(u))
    }

    @Test
    fun urlsAreNormalisedLikeUrlCrate() {
        // Not in the Rust tests: checks of the small URL parser standing in for `url::Url`.
        assertEquals("https://x.example/", WebUrl.parse("HTTPS://X.Example")!!.toString())
        assertEquals("http://x.example:8080/a?b#c", WebUrl.parse("http://x.example:8080/a?b#c")!!.toString())
        assertEquals("https://x.example/", WebUrl.parse("https://x.example:443")!!.toString())
        assertNull(WebUrl.parse("https://"))
        assertNull(WebUrl.parse("x.example/u"))
        assertNull(WebUrl.parse("https://exa mple/"))
    }
}
