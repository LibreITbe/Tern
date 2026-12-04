package dev.tern.core.extract

import dev.tern.core.extract.Extract.Kind
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtractTest {
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, body) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(body.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun kinds() {
        assertEquals(Kind.PDF, Extract.kindOf("Contract.PDF", "application/octet-stream"))
        assertEquals(Kind.OPENDOCUMENT, Extract.kindOf(null, "application/vnd.oasis.opendocument.text"))
        assertNull(Extract.kindOf("photo.jpg", "image/jpeg"))
        assertEquals(Kind.TEXT, Extract.kindOf("notes", "text/plain"))
        assertEquals(Kind.WORD, Extract.kindOf("offer.docx", "application/octet-stream"))
    }

    @Test
    fun tidyText() {
        assertEquals("a b\n\nc d", Extract.tidy("\n\n a   b \n\n\n\nc\t d\n"))
    }

    @Test
    fun wordDocument() {
        val doc = zip(
            "word/document.xml" to """<?xml version="1.0"?><w:document xmlns:w="w"><w:body>
               <w:p><w:r><w:t>The notice period</w:t></w:r><w:r><w:t xml:space="preserve"> is three months.</w:t></w:r></w:p>
               <w:p><w:r><w:t>Fees &amp; costs: &#8364;1.200</w:t></w:r></w:p></w:body></w:document>""",
        )
        assertEquals("The notice period is three months.\nFees & costs: €1.200", Extract.extract(Kind.WORD, doc))
    }

    @Test
    fun excelSheet() {
        val doc = zip(
            "xl/sharedStrings.xml" to """<sst><si><t>IBAN</t></si><si><t>BE71 0961 2345 6769</t></si></sst>""",
            "xl/worksheets/sheet1.xml" to """<worksheet><sheetData><row><c t="s"><v>0</v></c><c><v>1250.5</v></c></row></sheetData></worksheet>""",
        )
        val text = Extract.extract(Kind.EXCEL, doc)!!
        assertTrue("IBAN\nBE71 0961 2345 6769" in text, text)
        assertTrue("1250.5" in text, text)
    }

    @Test
    fun slidesInOrder() {
        val doc = zip(
            "ppt/slides/slide10.xml" to """<p:sld><a:p><a:r><a:t>Ten</a:t></a:r></a:p></p:sld>""",
            "ppt/slides/slide2.xml" to """<p:sld><a:p><a:r><a:t>Two</a:t></a:r></a:p></p:sld>""",
        )
        assertEquals("Two\n\nTen", Extract.extract(Kind.POWERPOINT, doc))
    }

    @Test
    fun openDocumentText() {
        val doc = zip(
            "mimetype" to "application/vnd.oasis.opendocument.text",
            "content.xml" to """<office:document-content><office:body><office:text><text:h>Contract</text:h><text:p>Opzegtermijn<text:s/>drie maanden.</text:p></office:text></office:body></office:document-content>""",
        )
        assertEquals("Contract\nOpzegtermijn drie maanden.", Extract.extract(Kind.OPENDOCUMENT, doc))
    }

    @Test
    fun plainText() {
        assertEquals("Hello world\nline two", Extract.extract(Kind.TEXT, "  Hello   world \r\nline two\n\n".toByteArray()))
        assertNull(Extract.extract(Kind.TEXT, "   \n ".toByteArray()))
        assertNull(Extract.extract(Kind.PDF, "%PDF-1.4".toByteArray()))
    }

    @Test
    fun garbageIsNoText() {
        for (kind in listOf(Kind.WORD, Kind.EXCEL, Kind.POWERPOINT, Kind.OPENDOCUMENT)) {
            assertNull(Extract.extract(kind, "PK\u0003\u0004 not really a zip".toByteArray()))
            assertNull(Extract.extract(kind, ByteArray(0)))
        }
    }

    @Test
    fun doctypesAreRefused() {
        val doc = zip(
            "word/document.xml" to """<?xml version="1.0"?><!DOCTYPE lol [<!ENTITY a "aaaaaaaaaa">]><w:document><w:p><w:t>&a;&a;</w:t></w:p></w:document>""",
        )
        assertNull(Extract.extract(Kind.WORD, doc))
    }

    @Test
    fun hugeEntriesAreRefused() {
        // 70 MB of zeros compresses to a small file but unpacks past the cap.
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("word/document.xml"))
            val chunk = ByteArray(1024 * 1024)
            repeat(70) { z.write(chunk) }
            z.closeEntry()
        }
        assertNull(Extract.extract(Kind.WORD, out.toByteArray()))
    }
}
