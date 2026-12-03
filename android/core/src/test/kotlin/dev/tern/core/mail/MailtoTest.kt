package dev.tern.core.mail

import dev.tern.core.model.Address
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MailtoTest {
    private fun emails(list: List<Address>) = list.map { it.email }

    @Test
    fun sharedTextAndFiles() {
        // A page shared from the browser: subject + link, no recipients.
        var m = fromShared(Shared(subject = "Read\r\nthis", text = "https://example.org/a%20b\r\nNice"))
        assertEquals("Read this", m.subject)
        // Not percent-decoded: shared text is plain text.
        assertEquals("https://example.org/a%20b\nNice", m.body)
        assertTrue(m.to.isEmpty())

        // A mail link with extras (Gmail-style SENDTO): the link wins, extras add.
        m = fromShared(
            Shared(
                mailto = "mailto:a@x.org?subject=Hi",
                to = listOf("B <b@y.org>", "not an address", "a@x.org"),
                cc = listOf("c@z.org"),
                subject = "ignored",
                text = "Body",
            ),
        )
        assertEquals(listOf("a@x.org", "b@y.org"), emails(m.to))
        assertEquals(listOf("c@z.org"), emails(m.cc))
        assertEquals("Hi", m.subject)
        assertEquals("Body", m.body)

        // Direction overrides become spaces, as in links.
        m = fromShared(Shared(subject = "Pay‮gpj.exe"))
        assertEquals("Pay gpj.exe", m.subject)
    }

    @Test
    fun simpleAddress() {
        val m = parseMailto("mailto:alice@example.org")!!
        assertEquals(listOf("alice@example.org"), emails(m.to))
        assertTrue(m.cc.isEmpty() && m.bcc.isEmpty())
        assertEquals("", m.subject)
        assertEquals("", m.body)
    }

    @Test
    fun schemeIsCaseInsensitiveAndEmptyLinkIsABlankMessage() {
        val m = parseMailto("MAILTO:Bob@Example.org")!!
        assertEquals(listOf("Bob@Example.org"), emails(m.to))
        assertEquals(Mailto(), parseMailto("mailto:"))
        assertNull(parseMailto("https://example.org"))
        assertNull(parseMailto("mail"))
        assertNull(parseMailto(""))
    }

    @Test
    fun allFieldsAndPercentDecoding() {
        val m = parseMailto(
            "mailto:a@x.org,b@y.org?cc=c@z.org&bcc=d@z.org&subject=Hello%20there%21" +
                "&body=Line%201%0D%0ALine%202%0D%0A%0D%0A%C3%A9t%C3%A9",
        )!!
        assertEquals(listOf("a@x.org", "b@y.org"), emails(m.to))
        assertEquals(listOf("c@z.org"), emails(m.cc))
        assertEquals(listOf("d@z.org"), emails(m.bcc))
        assertEquals("Hello there!", m.subject)
        assertEquals("Line 1\nLine 2\n\nété", m.body)
    }

    @Test
    fun hfieldNamesAreCaseInsensitiveAndToAdds() {
        val m = parseMailto("mailto:a@x.org?TO=b@y.org%2Cc@y.org&Subject=S&CC=d@y.org")!!
        assertEquals(listOf("a@x.org", "b@y.org", "c@y.org"), emails(m.to))
        assertEquals(listOf("d@y.org"), emails(m.cc))
        assertEquals("S", m.subject)
    }

    @Test
    fun onlyToInQuery() {
        assertEquals(listOf("a@x.org"), emails(parseMailto("mailto:?to=a@x.org&subject=x")!!.to))
    }

    @Test
    fun plusIsNotASpace() {
        val m = parseMailto("mailto:me+tag@x.org?subject=1+1%3D2")!!
        assertEquals(listOf("me+tag@x.org"), emails(m.to))
        assertEquals("1+1=2", m.subject)
    }

    @Test
    fun encodedAtSignAndDisplayNames() {
        val m = parseMailto("mailto:alice%40example.org,%22Doe%2C%20John%22%20%3Cj@d.org%3E")!!
        assertEquals(listOf("alice@example.org", "j@d.org"), emails(m.to))
        assertEquals("Doe, John", m.to[1].name)
    }

    @Test
    fun duplicatesAndInvalidAddressesAreDropped() {
        val m = parseMailto("mailto:a@x.org,A@X.org,not-an-address,,@x.org,b@?to=a@x.org")!!
        assertEquals(listOf("a@x.org"), emails(m.to))
    }

    @Test
    fun unsafeAndUnknownHfieldsAreIgnored() {
        val m = parseMailto(
            "mailto:a@x.org?attach=/etc/passwd&attachment=file:///home/me/.ssh/id_rsa" +
                "&from=boss@x.org&in-reply-to=%3Cid@x%3E&x-mailer=evil&subject=ok",
        )!!
        assertEquals(listOf("a@x.org"), emails(m.to))
        assertEquals("ok", m.subject)
        assertEquals("", m.body)
    }

    @Test
    fun headerInjectionIsNeutralised() {
        val m = parseMailto("mailto:a@x.org%0D%0ABcc:%20spy@evil.org?subject=Hi%0D%0ABcc:%20spy@evil.org")!!
        // The address with an injected line is not one valid address.
        assertTrue(m.bcc.isEmpty())
        assertTrue(!m.subject.contains('\n') && !m.subject.contains('\r'))
        assertEquals("Hi Bcc: spy@evil.org", m.subject)
        assertTrue(m.to.all { !it.email.contains('\r') && !it.email.contains('\n') })
    }

    @Test
    fun controlAndBidiCharactersAreRemoved() {
        var m = parseMailto("mailto:a@x.org?subject=Pay%E2%80%AEnow%00%07&body=a%00b%09c%1Bd")!!
        assertEquals("Pay now", m.subject)
        assertEquals("ab\tcd", m.body)
        m = parseMailto("mailto:%E2%80%AEa@x.org")!!
        assertEquals(listOf("a@x.org"), emails(m.to))
    }

    @Test
    fun markupStaysText() {
        // The body is plain text; the app escapes it before it becomes HTML.
        assertEquals("<script>alert(1)</script>", parseMailto("mailto:a@x.org?body=%3Cscript%3Ealert(1)%3C/script%3E")!!.body)
        assertTrue(parseMailto("mailto:%3Cscript%3E@x.org")!!.to.isEmpty())
    }

    @Test
    fun brokenPercentEscapesAndBadUtf8DoNotThrow() {
        val m = parseMailto("mailto:a@x.org?subject=%&body=%G1%zz%C3%28%")!!
        assertEquals("%", m.subject)
        assertEquals("%G1%zz�(%", m.body)
        assertNotNull(parseMailto("mailto:%%%%?&&&==&="))
        assertNotNull(parseMailto("mailto:é@ü.org?subject=日本"))
    }

    @Test
    fun sizesAreCapped() {
        assertNull(parseMailto("mailto:a@x.org?body=" + "a".repeat(MAX_MAILTO_LEN)))
        val many = (0 until 300).map { "u$it@x.org" }
        assertEquals(MAX_RECIPIENTS, parseMailto("mailto:" + many.joinToString(","))!!.to.size)
        val s = parseMailto("mailto:?subject=" + "s".repeat(2000))!!
        assertEquals(MAX_SUBJECT, s.subject.codePointCount(0, s.subject.length))
        val b = parseMailto("mailto:?body=" + "b".repeat(40_000))!!
        assertEquals(MAX_BODY, b.body.codePointCount(0, b.body.length))
    }

    @Test
    fun firstSubjectAndBodyWinAndFragmentsAreDropped() {
        var m = parseMailto("mailto:a@x.org?subject=one&subject=two&body=b1&body=b2#frag")!!
        assertEquals("one", m.subject)
        assertEquals("b1", m.body)
        m = parseMailto("mailto://a@x.org")!!
        assertEquals(listOf("a@x.org"), emails(m.to))
    }

    @Test
    fun foundAmongArguments() {
        val m = mailtoFromArgs(listOf("/usr/bin/tern", "--flag", "mailto:a@x.org"))!!
        assertEquals(listOf("a@x.org"), emails(m.to))
        assertNull(mailtoFromArgs(listOf("tern", "https://x.org", "a@x.org")))
        assertNull(mailtoFromArgs(emptyList()))
    }

    @Test
    fun dottedIDoesNotPassForMailto() {
        // Not in the Rust tests: the scheme match is ASCII-only (Kotlin's ignoreCase isn't).
        assertFalse(parseMailto("maılto:a@x.org") != null)
    }
}
