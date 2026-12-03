package dev.tern.core.render

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Port of tern-render's compose/tests.rs. */
class ComposeTest {
    private val pngB64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="

    private fun pngUrl() = "data:image/png;base64,$pngB64"

    private fun count(hay: String, needle: String) = hay.split(needle).size - 1

    @Test
    fun composerKeepsFormattingTablesAndFonts() {
        val html = """<p><b>bold</b> <i>it</i> <u>u</u> <s>s</s></p>
        <ul><li>one</li></ul><ol start="3"><li>three</li></ol>
        <blockquote>q</blockquote><h2>Title</h2>
        <table border="1"><tbody><tr><td colspan="2">cell</td></tr></tbody></table>
        <font face="Georgia" color="#c00">red</font>
        <span style="color: red; font-family: Georgia; font-size: 18px">styled</span>
        <a href="https://example.com">link</a>"""
        val out = sanitizeCompose(html)
        for (kept in listOf(
            "<b>bold</b>", "<i>it</i>", "<u>u</u>", "<s>s</s>", "<ul>", "<ol start=\"3\">", "<blockquote>",
            "<h2>", "<table border=\"1\">", "<td colspan=\"2\">", "<font face=\"Georgia\" color=\"#c00\">",
            "color:red", "font-family:Georgia", "font-size:18px", "href=\"https://example.com\"",
        )) {
            assertTrue(out.contains(kept), "missing $kept in $out")
        }
        assertTrue(out.contains("style=\"color:red;font-family:Georgia;font-size:18px\""), out)
    }

    @Test
    fun composerStripsActiveAndRemoteContent() {
        val html = """<script>alert(1)</script><img src="x" onerror="alert(1)">
        <img src="https://tracker.example/p.gif"><a href="javascript:alert(1)">j</a>
        <iframe src="https://e.example"></iframe><form><input></form>
        <span style="position:fixed;top:0;background:url(https://t.example/x)">s</span>
        <style>body{}</style><img src="data:image/svg+xml;base64,PHN2Zz4=">"""
        val out = sanitizeCompose(html)
        for (gone in listOf(
            "<script", "onerror", "tracker.example", "javascript:", "<iframe", "<form", "<input",
            "position", "url(", "<style", "svg",
        )) {
            assertFalse(out.lowercase().contains(gone), "found $gone in $out")
        }
    }

    @Test
    fun composerKeepsDataAndCidImagesOnly() {
        val out = sanitizeCompose("""<img src="${pngUrl()}" alt="a"><img src="cid:logo@x"><img src="http://x/y.png">""")
        assertTrue(out.contains(pngUrl()))
        assertTrue(out.contains("src=\"cid:logo@x\""))
        assertEquals(2, count(out, "src="), out)
    }

    @Test
    fun pastedHtmlKeepsStructureButNotBakedInStyles() {
        // What WebKitGTK hands us for foreign clipboard HTML in the dark theme.
        val pasted = """<p style="color:rgb(255, 255, 255);font-size:medium">Pasted <i>italic</i> <b>bold</b></p>
        <ul><li style="color:#fff">x</li></ul><font color="white" face="Arial">f</font>
        <a style="color:rgb(255,255,255)" href="https://e.example">l</a><table><tr><td style="color:#fff">c</td></tr></table>"""
        val out = sanitizePaste(pasted)
        assertFalse(out.contains("style=") || out.contains("color"), out)
        for (kept in listOf("<i>italic</i>", "<b>bold</b>", "<li>x</li>", "<font>f</font>", "href=\"https://e.example\"", "<td>c</td>")) {
            assertTrue(out.contains(kept), "missing $kept in $out")
        }
    }

    @Test
    fun imagesWithoutAnAcceptedSourceAreRemovedEntirely() {
        val out = sanitizeCompose(
            """<p>a<img src="https://t.example/x" style="color:red" alt="x">b<img alt="y" src="cid:k@x"></p>""",
        )
        assertEquals("""<p>ab<img alt="y" src="cid:k@x"></p>""", out)
    }

    @Test
    fun oversizedOrBrokenDataImagesAreDropped() {
        val huge = Base64.getEncoder().encodeToString(ByteArray(MAX_INLINE_IMAGE + 1))
        val out = sanitizeCompose("""<img src="data:image/png;base64,$huge"><img src="data:image/png;base64,!!!">""")
        assertFalse(out.contains("src="), out.take(200))
    }

    @Test
    fun inlineImagesBecomeCidPartsOnceEach() {
        val html = """<p>a<img src="${pngUrl()}">b<img src="${pngUrl()}"><img src="cid:keep@x"></p>"""
        val (out, parts) = extractInlineImages(html, "d42")
        assertEquals(1, parts.size, "identical images share a part")
        assertEquals("img1.d42@tern", parts[0].cid)
        assertEquals("image/png", parts[0].mimeType)
        assertTrue(parts[0].data.take(4) == listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))
        assertEquals(2, count(out, "src=\"cid:img1.d42@tern\""), out)
        assertTrue(out.contains("src=\"cid:keep@x\""))
        assertFalse(out.contains("data:"))
    }

    @Test
    fun quotesDropOriginalCidImagesAndEscapeText() {
        val q = quoteBody(
            listOf(
                BodyChunk.Html("<p>Hi <img src=\"cid:sig@x\"><script>x()</script></p>"),
                BodyChunk.Text("a < b\nhttps://e.example"),
            ),
        )
        assertTrue(q.contains("<p>Hi </p>"), q)
        assertFalse(q.contains("cid:") || q.contains("script"), q)
        assertTrue(q.contains("a &lt; b"), q)
        assertTrue(q.contains("white-space: pre-wrap"), q)
    }

    @Test
    fun plainTextAlternativeKeepsStructure() {
        val html = """<h2>Plan</h2><p>Hello   <b>Alice</b>,<br>see <a href="https://e.example/doc">the doc</a>.</p>
        <ul><li>one</li><li>two</li></ul><ol start="5"><li>five</li><li>six</li></ol>
        <blockquote><p>quoted</p><p>more</p></blockquote>
        <table><tr><td>a</td><td>b</td></tr></table>
        <p><a href="https://same.example">https://same.example</a> <a href="mailto:x@y.org">mail me</a></p>
        <pre>  keep   spacing</pre>"""
        val text = htmlToText(html)
        val expected = "Plan\n\nHello Alice,\nsee the doc <https://e.example/doc>.\n\n- one\n- two\n\n5. five\n6. six\n\n> quoted\n>\n> more\n\na b\n\nhttps://same.example mail me\n\n  keep   spacing"
        assertEquals(expected, text)
    }

    @Test
    fun onlyTheSignatureMarkerClassSurvives() {
        val out = sanitizeCompose("""<div class="tern-signature evil">sig</div><p class="tern-signature">x</p>""")
        assertEquals("""<div class="tern-signature">sig</div><p>x</p>""", out)
    }

    @Test
    fun anImportedHtmlDocumentKeepsOnlyItsBody() {
        val file = """<!DOCTYPE html><html><head><meta charset="utf-8"><title>My signature</title>
<style>p { color: red }</style><script>alert(1)</script></head>
<body><p style="color: #333">Jane Doe</p><img src="https://track.example/logo.png"><a href="javascript:x()">x</a></body></html>"""
        assertEquals(
            """<p style="color:#333">Jane Doe</p><a rel="noopener noreferrer">x</a>""",
            sanitizeCompose(file).trim(),
        )
    }

    @Test
    fun designedSignatureCardsKeepTheirLook() {
        val html = """<table cellpadding="0" cellspacing="0"><tr><td bgcolor="#070B14" style="background:#070B14;border-radius:14px;padding:20px 22px"><b style="font:12px/1.8 Consolas,monospace;color:#F8FAFC">Ann Example</b><img src="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==" style="display:block;border-radius:50%"><a href="tel:+3212345678" style="text-decoration:none">call</a><span style="padding-left:24px;white-space:nowrap">x</span></td></tr></table>"""
        val out = sanitizeCompose(html)
        for (kept in listOf(
            """bgcolor="#070B14"""", "background:#070B14", "border-radius:14px", "font:12px / 1.8 Consolas , monospace",
            "display:block", """href="tel:+3212345678"""", "padding-left:24px", "white-space:nowrap",
        )) {
            assertTrue(out.contains(kept), "$kept missing in $out")
        }
    }

    @Test
    fun stylesAndColoursStillCannotLoadAnything() {
        val out = sanitizeCompose(
            """<td bgcolor="url(https://x.test/a)" style="background:url(https://x.test/b)">t</td><a href="javascript:alert(1)">j</a>""",
        )
        assertFalse(out.contains("x.test"), out)
        assertFalse(out.contains("javascript"), out)
    }

    @Test
    fun signaturesKeepWebImagesWrittenMailOnlyItsOwn() {
        val sig = """<p>Ann</p><img src="https://example.com/logo.png" width="120"><img src="http://example.com/x.png">"""
        val clean = sanitizeSignature(sig)
        assertTrue(clean.contains("""src="https://example.com/logo.png""""), clean)
        assertFalse(clean.contains("http://example.com/x.png"), "plain http stays out: $clean")
        val own = remoteImageUrls(clean)
        assertEquals(listOf("https://example.com/logo.png"), own)

        val mail = """<p>Hi</p><div class="tern-signature">$clean</div><blockquote><img src="https://tracker.test/p.gif"></blockquote>"""
        val out = sanitizeComposeKeeping(mail, own)
        assertTrue(out.contains("https://example.com/logo.png"), out)
        assertFalse(out.contains("tracker.test"), "other web images are dropped: $out")
        assertFalse(sanitizeCompose(mail).contains("example.com/logo.png"))
        assertEquals(out, cleanHtml(mail, own))
        assertEquals(clean, cleanHtml(sig, emptyList(), signature = true))
    }

    @Test
    fun vettedWebImagesSurviveInlineExtraction() {
        val (html, parts) = extractInlineImages("""<img src="https://example.com/logo.png"><img src="cid:x@y">""", "d")
        assertTrue(html.contains("https://example.com/logo.png"), html)
        assertTrue(parts.isEmpty())
    }

    @Test
    fun decodesOnlySafePaddedRasterDataUrls() {
        assertEquals("image/png", decodeDataImage(pngUrl())?.mimeType)
        assertEquals(null, decodeDataImage("data:image/svg+xml;base64,PHN2Zz4="))
        assertEquals(null, decodeDataImage("data:image/png,raw"))
        assertEquals(null, decodeDataImage("data:image/png;base64,iVBORw"), "unpadded")
        assertEquals(null, decodeDataImage("DATA:image/png;base64,$pngB64"), "prefix is case-sensitive, as in Rust")
    }
}
