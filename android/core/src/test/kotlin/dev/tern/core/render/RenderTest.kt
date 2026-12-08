package dev.tern.core.render

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Port of tern-render's tests.rs. */
class RenderTest {
    private fun html(s: String): Rendered = render(listOf(BodyChunk.Html(s)))

    private fun png() = InlineImage("image/png", byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))

    private fun count(hay: String, needle: String) = hay.windowed(needle.length).count { it == needle }

    @Test
    fun theTitleTagIsNotShown() {
        // Newsletters carry their subject in <title>: its text showed above the body.
        val b = bodyOf(html("<html><head><title>Big news this week</title><style>p{color:red}</style></head><body><p>Hello</p></body></html>"))
        assertFalse(b.contains("Big news"), b)
        assertTrue(b.contains("<p>Hello</p>"), b)
        assertTrue(b.contains("p{color:red}"), b)
    }

    // --- scripts and active content ---------------------------------------------------

    @Test
    fun removesScriptsHandlersAndActiveElements() {
        val r = html(
            "<script>alert(1)</script>" +
                "<img src=x onerror=alert(1)>" +
                "<body onload=alert(1)><p onclick=\"x()\">hi</p>" +
                "<iframe src=\"https://evil.example\"></iframe>" +
                "<object data=\"x.swf\"></object><embed src=\"x\">" +
                "<form action=\"https://evil.example\"><input name=p></form>" +
                "<meta http-equiv=\"refresh\" content=\"0;url=https://evil.example\">" +
                "<svg><script>alert(1)</script></svg>" +
                "<math><mtext><style><img src=x onerror=alert(1)></style></mtext></math>",
        )
        val b = bodyOf(r).lowercase()
        for (bad in listOf(
            "<script", "onerror", "onload", "onclick", "<iframe", "<object", "<embed", "<form",
            "<input", "<meta", "alert(1)<", "evil.example",
        )) {
            assertFalse(b.contains(bad), "found $bad in $b")
        }
        assertTrue(b.contains("<p>hi</p>"), b)
    }

    @Test
    fun javascriptAndDataLinksAreRemoved() {
        val r = html(
            "<a href=\"javascript:alert(1)\">a</a>" +
                "<a href=\"JaVaScRiPt:alert(1)\">b</a>" +
                "<a href=\"data:text/html,<script>alert(1)</script>\">c</a>" +
                "<a href=\"/relative\">d</a>" +
                "<a href=\"vbscript:x\">e</a>",
        )
        val b = bodyOf(r)
        assertFalse(b.contains("href"), b)
    }

    @Test
    fun safeLinksOpenInNewWindowWithoutReferrer() {
        val r = html("<a href=\"https://example.com/x?a=1&amp;b=2\">x</a> <a href=\"mailto:a@b.c\">m</a>")
        val b = bodyOf(r)
        assertTrue(b.contains("href=\"https://example.com/x?a=1&amp;b=2\""), b)
        assertTrue(b.contains("href=\"mailto:a@b.c\""), b)
        assertEquals(2, count(b, "target=\"_blank\""), b)
        assertEquals(2, count(b, "rel=\"noopener noreferrer\""), b)
    }

    // --- remote content ---------------------------------------------------------------

    @Test
    fun remoteImagesAreRemovedAndCounted() {
        val r = html(
            "<img src=\"https://tracker.example/pixel.gif\" width=1 height=1>" +
                "<img src=\"http://example.com/logo.png\" alt=\"logo\">" +
                "<img src=\"//example.com/protocol-relative.png\">",
        )
        val b = bodyOf(r)
        assertFalse(b.contains("example.com"), b)
        assertFalse(b.contains("src="), b)
        // The pixel is a tracker (named, never loaded), the logo an ordinary remote image.
        assertEquals(1, r.remoteBlocked)
        assertEquals(listOf("tracker.example"), r.trackers)
    }

    @Test
    fun linksLoseTrackingParameters() {
        val r = html("<a href=\"https://shop.example/sale?utm_source=mail&amp;id=7&amp;fbclid=x\">Sale</a>")
        val b = bodyOf(r)
        assertTrue(b.contains("https://shop.example/sale?id=7"), b)
        assertFalse(b.contains("utm_") || b.contains("fbclid"), b)
    }

    @Test
    fun cssUrlsInStyleAttributesAreStripped() {
        val r = html(
            "<div style=\"color:red; background:url(https://tracker.example/a.png); margin:0\">x</div>" +
                "<span style=\"background-image:u\\72l(https://t.example/b)\">y</span>",
        )
        val b = bodyOf(r)
        assertFalse(b.contains("url("), b)
        assertFalse(b.contains("tracker.example"), b)
        assertFalse(b.contains("t.example"), b)
        assertTrue(b.contains("color:red"), b)
        assertTrue(b.contains("margin:0"), b)
        assertEquals(2, r.remoteBlocked)
    }

    @Test
    fun backgroundAndSrcsetAttributesAreDropped() {
        val r = html(
            "<table background=\"https://t.example/bg.png\"><tr><td>x</td></tr></table>" +
                "<img srcset=\"https://t.example/a.png 2x\" alt=a>",
        )
        assertFalse(bodyOf(r).contains("t.example"), bodyOf(r))
    }

    @Test
    fun styleBlocksAreKeptForLayout() {
        // Newsletters rely on <style>; CSP blocks any url() inside it.
        val r = html("<style>.x{color:red}</style><p class=\"x\">hi</p>")
        val b = bodyOf(r)
        assertTrue(b.contains("<style>.x{color:red}</style>"), b)
        assertTrue(b.contains("class=\"x\""), b)
    }

    // --- inline images ----------------------------------------------------------------

    @Test
    fun cidImagesBecomeDataUris() {
        val chunks = listOf(BodyChunk.Html("<img src=\"cid:logo@example\"><img src=\"cid:%3Cmissing%3E\">"))
        assertEquals(setOf("logo@example", "<missing>"), referencedCids(chunks))

        val r = render(chunks, mapOf("logo@example" to png()))
        val b = bodyOf(r)
        assertTrue(b.contains("src=\"data:image/png;base64,iVBORw==\""), b)
        assertEquals(2, count(b, "<img"), "missing cid keeps the img, without src: $b")
        assertEquals(1, count(b, "src="), b)
        assertEquals(setOf("logo@example"), r.usedCids)
        assertEquals(0, r.remoteBlocked)
    }

    @Test
    fun svgImagesAreNeverEmbedded() {
        val images = mapOf("x" to InlineImage("image/svg+xml", "<svg onload=alert(1)>".toByteArray()))
        var r = render(listOf(BodyChunk.Html("<img src=\"cid:x\">")), images)
        assertFalse(bodyOf(r).contains("data:"), bodyOf(r))

        r = html("<img src=\"data:image/svg+xml;base64,PHN2Zz4=\">")
        assertFalse(bodyOf(r).contains("data:"), bodyOf(r))
    }

    @Test
    fun inlineDataRasterImagesAreKept() {
        val r = html("<img src=\"data:image/png;base64,iVBORw==\">")
        assertTrue(bodyOf(r).contains("src=\"data:image/png;base64,iVBORw==\""))
    }

    @Test
    fun bodySequenceImagesAreEmbedded() {
        val r = render(
            listOf(BodyChunk.Text("see photo"), BodyChunk.Image("part-3")),
            mapOf("part-3" to png()),
        )
        assertTrue(bodyOf(r).contains("<img alt=\"\" src=\"data:image/png;base64,"))
    }

    @Test
    fun lookupFunctionsWorkLikeMaps() {
        val asked = mutableListOf<String>()
        val r = render(
            listOf(BodyChunk.Html("<img src=\"cid:a\"><img src=\"cid:a\"><img src=\"https://x.example/1.png\">")),
            { asked += it; if (it == "a") png() else null },
            { null },
        )
        assertEquals(listOf("a"), asked, "looked up once")
        assertEquals(setOf("a"), r.usedCids)
        assertEquals(1, r.remoteBlocked)
    }

    // --- plain text -------------------------------------------------------------------

    @Test
    fun plainTextIsEscapedAndLinkified() {
        val out = textToHtml("Hi <b>&\n> quoted\nSee https://example.com/a?b=1&c=2. Or (http://x.org/p).")
        assertTrue(out.contains("Hi &lt;b&gt;&amp;\n&gt; quoted"), out)
        assertTrue(
            out.contains(
                "<a href=\"https://example.com/a?b=1&amp;c=2\" target=\"_blank\" rel=\"noopener noreferrer\">https://example.com/a?b=1&amp;c=2</a>.",
            ),
            out,
        )
        assertTrue(out.contains("(<a href=\"http://x.org/p\""), out)
        assertTrue(out.contains("</a>)."), out)
    }

    @Test
    fun plainTextCannotInjectMarkupThroughUrls() {
        val out = textToHtml("https://x.org/\"><script>alert(1)</script>")
        assertFalse(out.contains("<script"), out)
        assertFalse(out.contains("\"><"), out)
    }

    @Test
    fun bareSchemeIsNotALink() {
        assertEquals("http:// nothing", textToHtml("http:// nothing"))
    }

    // --- document ---------------------------------------------------------------------

    @Test
    fun documentCarriesStrictCspAndBaseTarget() {
        val r = html("<p>x</p>")
        assertTrue(r.document.startsWith("<!DOCTYPE html>"))
        assertTrue(r.document.contains("<meta http-equiv=\"Content-Security-Policy\" content=\"$MAIL_CSP\">"))
        assertTrue(r.document.contains("<base target=\"_blank\">"))
    }

    @Test
    fun mailCannotCloseOurWrapperEarly() {
        val r = html("</div></body></html><script>alert(1)</script><meta http-equiv=refresh>")
        assertFalse(r.document.contains("<script"))
        assertEquals(2, count(r.document, "<meta"), "only our two meta tags")
    }

    // --- allowed remote content -------------------------------------------------------

    @Test
    fun remoteImageUrlsAreListedDeduplicatedAndCapped() {
        val html = StringBuilder(
            "<img src=\"https://a.example/1.png\"><img src=\"https://a.example/1.png\">" +
                "<img src=\"cid:x\"><img src=\"data:image/png;base64,AA==\"><img src=\"http://b.example/2.gif\">",
        )
        val urls = referencedRemoteImages(listOf(BodyChunk.Html(html.toString())))
        assertEquals(listOf("https://a.example/1.png", "http://b.example/2.gif"), urls)

        for (i in 0 until 100) html.append("<img src=\"https://c.example/$i.png\">")
        assertEquals(MAX_REMOTE_IMAGES, referencedRemoteImages(listOf(BodyChunk.Html(html.toString()))).size)
    }

    @Test
    fun fetchedRemoteImagesAreEmbeddedOthersStayBlocked() {
        val remote = mapOf(
            "https://a.example/1.png" to png(),
            "https://a.example/evil.svg" to InlineImage("image/svg+xml", "<svg/>".toByteArray()),
        )
        val r = render(
            listOf(
                BodyChunk.Html(
                    "<img src=\"https://a.example/1.png\"><img src=\"https://a.example/evil.svg\"><img src=\"https://t.example/p.gif\">",
                ),
            ),
            emptyMap(),
            remote,
        )
        val b = bodyOf(r)
        assertEquals(1, count(b, "src=\"data:image/png;base64,"), b)
        assertFalse(b.contains("example"), b)
        assertEquals(2, r.remoteBlocked, "svg and unfetched image stay blocked")
    }

    @Test
    fun knowsWhetherAMessageBringsItsOwnColours() {
        assertFalse(html("<p>Hi <b>there</b></p><blockquote>quoted</blockquote>").ownColors)
        assertTrue(html("<p style=\"color:#333\">grey</p>").ownColors)
        assertTrue(html("<table bgcolor=\"#000\"><tr><td>x</td></tr></table>").ownColors)
        assertTrue(html("<font color=\"red\">x</font>").ownColors)
        assertTrue(html("<style>.x{background:#fff}</style><p class=x>x</p>").ownColors)
        assertFalse(html("<style>p{margin:0}</style><p>The background story</p>").ownColors)
        assertFalse(render(listOf(BodyChunk.Text("hello"))).ownColors)
    }

    // --- phishing hints ---------------------------------------------------------------

    private fun warnings(body: String): Pair<Int, String> = html(body).let { it.linkWarnings to it.document }

    @Test
    fun linkTextNamingAnotherSiteIsMarked() {
        for (body in listOf(
            """<a href="https://evil.example/login">paypal.com/login</a>""",
            """<a href="https://evil.example/">https://bank.example</a>""",
            """<a href="http://evil.example">www.bank.example</a>""",
            // Userinfo trick: the real host is after the @.
            """<a href="https://bank.example@evil.example/">https://bank.example/</a>""",
            // Same text, other country's registry.
            """<a href="https://shop.example.co.uk/">example.com</a>""",
            """<a href="https://evil.example/"><b>bank.</b><i>example</i></a>""",
        )) {
            val (n, doc) = warnings(body)
            assertEquals(1, n, body)
            assertTrue(doc.contains("tern-link-warning"), doc)
            assertTrue(doc.contains("evil.example</span>") || doc.contains("shop.example.co.uk</span>"), doc)
        }
    }

    @Test
    fun honestLinksAreNotMarked() {
        for (body in listOf(
            // Same site, subdomains, tracking redirects on the same domain.
            """<a href="https://www.bank.example/login">bank.example</a>""",
            """<a href="https://login.bank.example/">https://www.bank.example/account</a>""",
            """<a href="https://click.news.bank.example/t?u=https%3A%2F%2Fother.example">bank.example/offers</a>""",
            """<a href="https://mail.example.co.uk/">www.example.co.uk</a>""",
            // Ordinary words and file names are not addresses.
            """<a href="https://evil.example/">Click here</a>""",
            """<a href="https://files.example/x">report.pdf</a>""",
            """<a href="https://evil.example/">e.g.</a>""",
            """<a href="https://evil.example/">version 1.5</a>""",
            // Addresses.
            """<a href="mailto:help@bank.example">help@bank.example</a>""",
            """<a href="mailto:x@evil.example">bank.example</a>""",
            """<a href="https://evil.example/">support@bank.example</a>""",
            """<a href="https://bank.example/"><img src="cid:x" alt="paypal.com"></a>""",
        )) {
            val (n, doc) = warnings(body)
            assertEquals(0, n, "$body: $doc")
        }
        assertEquals(0, render(listOf(BodyChunk.Text("See https://bank.example/x"))).linkWarnings)
    }

    @Test
    fun ipAndLookalikeHostsAreMarked() {
        for ((body, shown) in listOf(
            """<a href="http://192.168.10.5/login">Sign in</a>""" to "192.168.10.5",
            """<a href="http://[2001:db8::1]/">here</a>""" to "[2001:db8::1]",
            """<a href="https://xn--pypal-4ve.com/">paypal</a>""" to "xn--pypal-4ve.com",
            """<a href="https://p&#1072;ypal.com/">PayPal</a>""" to "pаypal.com",
        )) {
            val (n, doc) = warnings(body)
            assertEquals(1, n, body)
            assertTrue(doc.contains("$shown</span>"), doc)
        }
        // Plain-text links too.
        assertEquals(1, render(listOf(BodyChunk.Text("Log in at http://10.0.0.1/bank now"))).linkWarnings)
    }

    @Test
    fun linkMarkersCannotBeForgedIntoMarkup() {
        // The host comes from an attribute: it is escaped in the marker.
        val (doc, n) = markLinks("""<a href="https://a&quot;&gt;&lt;b&gt;x.example/">bank.example</a>""")
        assertEquals(1, n)
        assertFalse(doc.contains("<b>x"), doc)
        // Style blocks aren't scanned as markup.
        val (n2, _) = warnings("""<style>a[title="<a href='http://1.2.3.4/'>"]{}</style><p>hi</p>""")
        assertEquals(0, n2)
    }

    @Test
    fun registrableDomains() {
        assertEquals("google.com", registrableDomain("mail.google.com"))
        assertEquals("example.co.uk", registrableDomain("a.b.example.co.uk"))
        assertEquals("example.com.au", registrableDomain("example.com.au"))
        assertEquals("localhost", registrableDomain("localhost"))
    }

    @Test
    fun riskyAttachmentNames() {
        for (name in listOf(
            "setup.exe", "Setup.EXE", "x.msi", "run.bat", "a.cmd", "s.scr", "a.js", "a.jse", "a.vbs",
            "a.vbe", "a.wsf", "a.ps1", "a.jar", "a.hta", "a.lnk", "disk.iso", "disk.img",
            "budget.xlsm", "letter.docm", "deck.pptm", "tool.com",
        )) {
            assertEquals(RiskyAttachment.RUNS_CODE, riskyAttachment(name, "application/octet-stream"), name)
        }
        assertEquals(RiskyAttachment.DISGUISED, riskyAttachment("invoice.pdf.exe", "application/pdf"))
        assertEquals(RiskyAttachment.DISGUISED, riskyAttachment("photo.jpg .scr", "image/jpeg"))
        // Right-to-left override: shows as "invoiceexe.pdf".
        assertEquals(RiskyAttachment.RUNS_CODE, riskyAttachment("invoice‮fdp.exe", "application/pdf"))
        assertEquals(RiskyAttachment.RUNS_CODE, riskyAttachment("run.exe. ", ""), "trailing dots and spaces")
        assertEquals(RiskyAttachment.RUNS_CODE, riskyAttachment("data", "application/vnd.ms-excel.sheet.macroEnabled.12"))
        assertEquals(RiskyAttachment.RUNS_CODE, riskyAttachment(null, "application/x-msdownload; name=x"))
        for (name in listOf("invoice.pdf", "photo.jpg", "report.docx", "archive.zip", "exe", "notes.txt", "my.exe.pdf")) {
            assertEquals(null, riskyAttachment(name, "application/pdf"), name)
        }
    }
}

/** The sanitized body, without our wrapper (which contains its own <style>/<meta>). */
internal fun bodyOf(r: Rendered): String {
    val start = r.document.indexOf("<body>") + "<body>".length
    val end = r.document.lastIndexOf("</body>")
    return r.document.substring(start, end)
}
