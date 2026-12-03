package dev.tern.core.render

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Hostile input for the reader and the composer, beyond the ported Rust tests. The reader's
 * output is checked by re-parsing it with jsoup (as a browser would) and walking the result.
 */
class AdversarialTest {
    private fun body(html: String): String = bodyOf(render(listOf(BodyChunk.Html(html))))

    private val readerTags = DEFAULT_TAGS + setOf("style", "font", "center", "big", "small", "u", "s", "strike", "html", "head", "body")

    /** Parse [html] like a browser and check that nothing active survived. */
    private fun assertInert(html: String, allowedTags: Set<String> = readerTags) {
        val doc = org.jsoup.Jsoup.parse(html)
        for (el in doc.getAllElements()) {
            val name = el.normalName()
            if (name == "#root") continue
            assertTrue(name in allowedTags, "unexpected <$name> in $html")
            assertEquals(org.jsoup.parser.Parser.NamespaceHtml, el.tag().namespace(), html)
            for (a in el.attributes()) {
                val key = a.key.lowercase()
                assertFalse(key.startsWith("on"), "handler $key in $html")
                assertFalse(key in setOf("srcset", "background", "action", "formaction", "poster", "data", "ping", "xlink:href"), "$key in $html")
                val v = a.value.lowercase().filter { it > ' ' }
                if (key == "href") {
                    assertTrue(v.startsWith("http:") || v.startsWith("https:") || v.startsWith("mailto:") || v.startsWith("tel:"), "href $v in $html")
                }
                if (key == "src") {
                    assertTrue(v.startsWith("data:image/") && !v.startsWith("data:image/svg") || v.startsWith("cid:"), "src $v in $html")
                }
                if (key == "style") {
                    assertFalse(v.contains("url(") || v.contains("expression(") || v.contains("@import") || v.contains("\\"), "style $v in $html")
                }
            }
        }
    }

    @Test
    fun javascriptLinksInEveryDisguise() {
        for (href in listOf(
            "javascript:alert(1)", " javascript:alert(1)", "\tjavascript:alert(1)", "java\tscript:alert(1)",
            "java\nscript:alert(1)", "&#106;avascript:alert(1)", "&#x6A;avascript:alert(1)",
            "javascript&colon;alert(1)", "jav&#x09;ascript:alert(1)", "JAVASCRIPT:alert(1)",
            "\u0001javascript:alert(1)", "vbscript:msgbox(1)", "data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==",
            "data:text/html,<script>alert(1)</script>", "livescript:x", "file:///etc/passwd", "//evil.example/x",
            "\\\\evil.example\\x", "/relative", "#frag", "?q=1", "x-javascript:alert(1)",
        )) {
            val b = body("<a href=\"$href\">x</a>")
            assertFalse(b.contains("href"), "$href → $b")
            assertInert(b)
        }
    }

    @Test
    fun eventHandlersAreAlwaysDropped() {
        val b = body(
            "<p onclick=x() ONMOUSEOVER=y() onfocus=z autofocus tabindex=1>a</p>" +
                "<img src=\"data:image/png;base64,AA==\" onload=x() onerror=y()>" +
                "<a href=\"https://ok.example\" onclick=\"x()\">l</a><div style=\"color:red\" onwheel=x>d</div>",
        )
        assertFalse(b.lowercase().contains(" on"), b)
        assertFalse(b.contains("autofocus") || b.contains("tabindex"), b)
        assertInert(b)
    }

    @Test
    fun activeElementsAreRemoved() {
        val b = body(
            "<script src=\"https://evil.example/x.js\"></script><script>alert(1)</script>" +
                "<iframe src=\"https://evil.example\" srcdoc=\"<script>alert(1)</script>\"></iframe>" +
                "<frameset><frame src=x></frameset><object data=\"https://evil.example/x.swf\"><param name=a value=b></object>" +
                "<embed src=\"https://evil.example/x.swf\"><applet code=x></applet>" +
                "<form action=\"https://evil.example/steal\" method=post><input type=password name=p>" +
                "<button formaction=\"https://evil.example\">go</button><textarea>t</textarea><select><option>o</select></form>" +
                "<meta http-equiv=\"refresh\" content=\"0;url=https://evil.example\"><base href=\"https://evil.example/\">" +
                "<link rel=stylesheet href=\"https://evil.example/x.css\"><video poster=\"https://evil.example/p.png\" src=x></video>" +
                "<audio src=x></audio><source src=x><track src=x><portal src=x></portal><template><img src=x onerror=alert(1)></template>" +
                "<noscript><p>n</p></noscript><dialog open>d</dialog><details open ontoggle=alert(1)><summary>s</summary></details>",
        )
        val lower = b.lowercase()
        for (bad in listOf(
            "<script", "<iframe", "srcdoc", "<frame", "<object", "<param", "<embed", "<applet", "<form", "<input",
            "<button", "formaction", "<textarea", "<select", "<option", "<meta", "<base", "<link", "<video", "<audio",
            "<source", "<track", "<portal", "<template", "<dialog", "ontoggle", "evil.example", "alert(1)",
        )) {
            assertFalse(lower.contains(bad), "found $bad in $b")
        }
        assertInert(b)
    }

    @Test
    fun svgAndMathmlCannotSmuggleAnything() {
        for (html in listOf(
            "<svg><script>alert(1)</script></svg>",
            "<svg onload=alert(1)><a xlink:href=\"javascript:alert(1)\"><text>t</text></a></svg>",
            "<svg><foreignObject><iframe src=\"javascript:alert(1)\"></iframe></foreignObject></svg>",
            "<svg><style><img src=x onerror=alert(1)></style></svg>",
            "<svg><animate attributeName=href values=\"javascript:alert(1)\"/><a><text>x</text></a></svg>",
            "<svg><use href=\"data:image/svg+xml,<svg id='x' xmlns='http://www.w3.org/2000/svg'><image href='1' onerror='alert(1)'/></svg>#x\"/></svg>",
            "<math><mtext><table><mglyph><style><img src=x onerror=alert(1)></style></mglyph></table></mtext></math>",
            "<math href=\"javascript:alert(1)\">CLICKME</math>",
            "<svg><iframe><a title=\"</iframe><img src onerror=alert(1)>\">test</a></iframe></svg>",
            "<math><annotation-xml encoding=\"text/html\"><style><img src=x onerror=alert(1)></style></annotation-xml></math>",
        )) {
            val b = body(html)
            assertFalse(b.contains("javascript"), "$html → $b")
            assertFalse(b.contains("onerror=") || b.contains("onload="), "$html → $b")
            assertFalse(b.contains("<svg") || b.contains("<math"), "$html → $b")
            assertInert(b)
        }
    }

    @Test
    fun svgImagesInAnyFormAreRefused() {
        for (src in listOf(
            "data:image/svg+xml;base64,PHN2Zz4=", "DATA:IMAGE/SVG+XML,<svg onload=alert(1)>",
            "data:image/svg+xml;utf8,<svg/>", " data:image/svg+xml,<svg/>",
        )) {
            val b = body("<img src=\"$src\">")
            assertFalse(b.contains("src="), "$src → $b")
        }
        val images = mapOf("a" to InlineImage("IMAGE/SVG+XML", "<svg/>".toByteArray()), "b" to InlineImage("text/html", "<script>".toByteArray()))
        val r = render(listOf(BodyChunk.Html("<img src=\"cid:a\"><img src=\"cid:b\">"), BodyChunk.Image("a"), BodyChunk.Image("b")), images)
        assertFalse(bodyOf(r).contains("data:"), bodyOf(r))
        assertTrue(r.usedCids.isEmpty())
    }

    @Test
    fun remoteImagesInAttributesOtherThanSrcNeverSurvive() {
        val b = body(
            "<img srcset=\"https://t.example/a.png 1x\" src=\"https://t.example/b.png\">" +
                "<picture><source srcset=\"https://t.example/c.png\"><img src=\"http://t.example/d.png\"></picture>" +
                "<table background=\"https://t.example/e.png\"><tr><td background=\"https://t.example/f.png\">x</td></tr></table>" +
                "<body background=\"https://t.example/g.png\"><input type=image src=\"https://t.example/h.png\">" +
                "<img lowsrc=\"https://t.example/i.png\" dynsrc=\"https://t.example/j.png\" longdesc=\"https://t.example/k\">",
        )
        assertFalse(b.contains("t.example"), b)
        assertInert(b)
    }

    @Test
    fun remoteImagesAreCountedEvenWithOddCase() {
        val r = render(listOf(BodyChunk.Html("<img src=\"HTTPS://img.example/a.png\"><img src=\" http://img.example/b.png \">")))
        assertEquals(2, r.remoteBlocked)
        assertFalse(bodyOf(r).contains("img.example"))
    }

    @Test
    fun cssThatCouldFetchOrRunIsStrippedFromStyleAttributes() {
        val r = render(
            listOf(
                BodyChunk.Html(
                    "<div style=\"color:red;background-image:url('https://t.example/a.png')\">a</div>" +
                        "<div style=\"background:URL(https://t.example/b.png)\">b</div>" +
                        "<div style=\"width:expression(alert(1))\">c</div>" +
                        "<div style=\"@import 'https://t.example/c.css'\">d</div>" +
                        "<div style=\"behavior:url(x.htc)\">e</div>" +
                        "<div style=\"background:image-set('https://t.example/d.png' 1x)\">f</div>" +
                        "<div style=\"background:u&#114;l(https://t.example/e.png)\">g</div>" +
                        "<div style=\"background:\\75 rl(https://t.example/f.png)\">h</div>" +
                        "<div style=\"-moz-binding:url(https://t.example/x.xml#x)\">i</div>",
                ),
            ),
        )
        val b = bodyOf(r)
        val lower = b.lowercase()
        for (bad in listOf("url(", "expression(", "@import", "behavior", "image-set", "t.example", "\\")) {
            assertFalse(lower.contains(bad), "found $bad in $b")
        }
        assertTrue(b.contains("color:red"), b)
        assertTrue(r.remoteBlocked >= 6, "counted ${r.remoteBlocked}")
        assertInert(b)
    }

    @Test
    fun styleBlocksStayInsideTheirElement() {
        // A <style> block is kept, but it can never end early or open markup.
        val b = body(
            "<style>@import url(https://t.example/x.css); p{background:url(https://t.example/y.png)} </style >" +
                "<p>x</p><style><!-- </style><script>alert(1)</script> --></style>" +
                "<style>a{}</STYLE><img src=x onerror=alert(1)></style>",
        )
        assertFalse(b.contains("<script"), b)
        assertFalse(b.contains("onerror"), b)
        val doc = org.jsoup.Jsoup.parse(b)
        for (style in doc.select("style")) assertTrue(style.children().isEmpty())
        assertInert(b)
        // The document's CSP is what stops url()/@import in style blocks.
        assertTrue(render(listOf(BodyChunk.Html("<style>x{}</style>"))).document.contains("default-src 'none'"))
    }

    @Test
    fun mailCannotOverrideTheDocumentHead() {
        val r = render(
            listOf(
                BodyChunk.Html(
                    "<html><head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src *\">" +
                        "<base href=\"https://evil.example/\"></head><body><p>x</p></body></html>",
                ),
            ),
        )
        assertEquals(1, r.document.split("<base").size - 1)
        assertEquals(1, r.document.split("Content-Security-Policy").size - 1)
        assertFalse(r.document.contains("evil.example"))
    }

    @Test
    fun attributeValuesCannotBreakOutOfTheirQuotes() {
        val b = body("<p title='a\"><script>alert(1)</script>' class=\"x\" lang=\"&quot;><img src=x onerror=alert(1)>\">t</p>")
        assertFalse(b.contains("<script") || b.contains("<img"), b)
        assertInert(b)
        val doc = org.jsoup.Jsoup.parse(b)
        assertEquals("a\"><script>alert(1)</script>", doc.selectFirst("p")!!.attr("title"))
    }

    @Test
    fun commentsAndConditionalCommentsAreDropped() {
        val b = body("<!--[if IE]><script>alert(1)</script><![endif]--><p>a<!-- x --></p><!--><img src=x onerror=alert(1)>-->")
        assertFalse(b.contains("<!--"), b)
        assertFalse(b.contains("<script"), b)
        assertInert(b)
    }

    @Test
    fun deeplyNestedInputDoesNotOverflow() {
        val deep = "<div>".repeat(20_000) + "x" + "</div>".repeat(20_000)
        val b = body(deep)
        assertTrue(b.contains("x"))
        val text = htmlToText("<blockquote>".repeat(5_000) + "q")
        assertTrue(text.contains("q"))
        assertEquals("", filterStyleAttribute("color:" + "a(".repeat(10_000), setOf("color")))
        assertTrue(sanitizeCompose("<b>".repeat(20_000) + "y").contains("y"))
    }

    @Test
    fun composerRefusesTheSameHostileInput() {
        val out = sanitizeCompose(
            "<a href=\"java&#x09;script:alert(1)\">a</a><a href=\"data:text/html,x\">b</a><a href=\"/rel\">c</a>" +
                "<a href=\"tel:+321\">d</a><img src=\"data:image/svg+xml;base64,PHN2Zz4=\"><img src=\"//t.example/x.png\">" +
                "<p style=\"color:red;behavior:url(x)\">p</p>" +
                "<p style=\"color:blue;font:12px 'Segoe UI'\">r</p><svg><a href=\"https://x\">s</a></svg>" +
                "<base href=\"https://evil.example/\"><meta http-equiv=refresh content=0><td bgcolor=\"red;background:url(x)\">t</td>",
        )
        val lower = out.lowercase()
        for (bad in listOf("javascript", "data:text", "/rel", "svg", "t.example", "behavior", "url(", "<base", "<meta", "<svg", "evil")) {
            assertFalse(lower.contains(bad), "found $bad in $out")
        }
        assertTrue(out.contains("href=\"tel:+321\""), out)
        assertTrue(out.contains("<p>p</p>"), "a style with url( is dropped whole: $out")
        assertTrue(out.contains("style=\"color:blue;font:12px &quot;Segoe UI&quot;\""), out)
        assertInert(out, COMPOSE_CHECK_TAGS)
    }

    @Test
    fun composerStyleFilterKeepsFunctionsLikeAmmonia() {
        // Like ammonia, the composer's property filter keeps function values of allowed
        // properties (only url() is refused); IE's expression() runs nowhere today.
        val out = sanitizeCompose("<p style=\"width:expression(alert(1));color:red\">q</p>")
        assertEquals("<p style=\"width:expression(alert(1));color:red\">q</p>", out)
    }

    @Test
    fun pastedHtmlLosesEveryStyleAndHandler() {
        val out = sanitizePaste("<p style=\"color:white\" onclick=x()>a</p><font color=red face=x size=7>f</font><td bgcolor=\"#000\">c</td>")
        assertFalse(out.contains("style") || out.contains("color=") || out.contains("face=") || out.contains("onclick"), out)
    }

    @Test
    fun plainTextAlternativeNeverEmitsMarkupOrScripts() {
        val text = htmlToText("<script>alert(1)</script><style>p{}</style><p>a &lt;b&gt; &amp;&nbsp;c</p><a href=\"javascript:x\">j</a>")
        assertEquals("a <b> & c\nj", text)
    }

    @Test
    fun cssFilterFollowsAmmonia() {
        val props = setOf("color", "font", "margin", "font-family")
        assertEquals("color:red", filterStyleAttribute("color: red", props))
        assertEquals("color:red", filterStyleAttribute("color: red;", props))
        assertEquals("color:red;margin:0", filterStyleAttribute("position:fixed;color:red;top:0;margin:0", props))
        assertEquals("color:rgb(255, 255, 255)", filterStyleAttribute("color:rgb(255,255,255)", props))
        assertEquals("font-family:\"Segoe UI\" , Arial", filterStyleAttribute("font-family:'Segoe UI',Arial", props))
        assertEquals("margin:0", filterStyleAttribute("color red; margin:0", props))
        assertEquals("margin:0", filterStyleAttribute("color:'unterminated\n;margin:0", props))
        assertEquals("margin:0", filterStyleAttribute(";;margin:0;", props))
        assertEquals("", filterStyleAttribute("COLOR:red", props))
        assertEquals("", filterStyleAttribute("color:url(https://t.example/x)", props))
        assertEquals("color:red ! important", filterStyleAttribute("color:red!important", props))
    }

    @Test
    fun urlClassificationMatchesTheUrlParser() {
        assertEquals(UrlKind.Absolute("javascript"), classifyUrl(" java\tscript:alert(1)"))
        assertEquals(UrlKind.Absolute("https"), classifyUrl("HTTPS://example.com"))
        assertEquals(UrlKind.Relative, classifyUrl("//example.com/x"))
        assertEquals(UrlKind.Relative, classifyUrl("/x:y"))
        assertEquals(UrlKind.Invalid, classifyUrl("http://"))
        assertEquals(UrlKind.Invalid, classifyUrl("https://exa mple.com/"))
        assertEquals(UrlKind.Absolute("cid"), classifyUrl("cid:a@b"))
    }

    @Test
    fun cidWithMultibyteCharactersDoesNotCrash() {
        // Rust slices "cid:" by bytes; a multi-byte character there must not break anything.
        val r = render(listOf(BodyChunk.Html("<img src=\"ciaéx\"><img src=\"cid:é\">")))
        assertFalse(bodyOf(r).contains("src="))
    }

    @Test
    fun linkWarningMarkersEscapeHostileHosts() {
        val r = render(listOf(BodyChunk.Html("<a href=\"https://xn--80ak6aa92e.com/&lt;img&gt;\">apple.com</a>")))
        assertEquals(1, r.linkWarnings)
        assertInert(bodyOf(r))
    }

    private companion object {
        val COMPOSE_CHECK_TAGS = setOf(
            "a", "b", "blockquote", "br", "center", "code", "div", "em", "font", "h1", "h2", "h3", "h4", "hr", "i",
            "img", "li", "ol", "p", "pre", "s", "span", "strike", "strong", "sub", "sup", "table", "tbody", "td",
            "tfoot", "th", "thead", "tr", "u", "ul", "html", "head", "body",
        )
    }
}
