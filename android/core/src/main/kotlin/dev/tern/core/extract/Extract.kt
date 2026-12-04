package dev.tern.core.extract

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/**
 * Text out of attachments, for searching inside them on the device (port of the
 * `tern-extract` crate): Word / Excel / PowerPoint (OOXML), OpenDocument and plain
 * text. Pure (bytes in, text out); never throws on bad input. Office files are zip
 * archives of XML: read with `java.util.zip` and the platform's SAX parser. PDFs are
 * not read here (the desktop reads them in a helper process; Android doesn't).
 */
object Extract {
    /** At most this many characters of text per attachment are kept. */
    const val MAX_TEXT = 300_000
    /** Attachments bigger than this aren't read. */
    const val MAX_BYTES = 25L * 1024 * 1024
    /** Zip bombs: an entry at most 64 MB unpacked, all entries of one file at most 128 MB. */
    private const val MAX_ENTRY = 64L * 1024 * 1024
    private const val MAX_TOTAL = 128L * 1024 * 1024

    enum class Kind { PDF, WORD, EXCEL, POWERPOINT, OPENDOCUMENT, TEXT }

    /** The kind of an attachment from its name (first) or MIME type; null: not readable. */
    fun kindOf(name: String?, mime: String): Kind? {
        val ext = name?.takeIf { '.' in it }?.substringAfterLast('.')?.trim()?.lowercase()
        when (ext) {
            "pdf" -> return Kind.PDF
            "docx", "docm", "dotx" -> return Kind.WORD
            "xlsx", "xlsm" -> return Kind.EXCEL
            "pptx", "pptm" -> return Kind.POWERPOINT
            "odt", "ods", "odp", "ott" -> return Kind.OPENDOCUMENT
            "txt", "csv", "md", "log", "tsv" -> return Kind.TEXT
        }
        val m = mime.trim().lowercase()
        return when {
            m == "application/pdf" -> Kind.PDF
            m == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> Kind.WORD
            m == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> Kind.EXCEL
            m == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> Kind.POWERPOINT
            m.startsWith("application/vnd.oasis.opendocument.") -> Kind.OPENDOCUMENT
            m == "text/plain" || m == "text/csv" || m == "text/markdown" -> Kind.TEXT
            else -> null
        }
    }

    /** The text of a non-PDF attachment (PDF: null). */
    fun extract(kind: Kind, bytes: ByteArray): String? {
        val text = try {
            when (kind) {
                Kind.PDF -> return null
                Kind.TEXT -> String(bytes, Charsets.UTF_8)
                Kind.WORD -> word(bytes)
                Kind.EXCEL -> excel(bytes)
                Kind.POWERPOINT -> powerpoint(bytes)
                Kind.OPENDOCUMENT -> openDocument(bytes)
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        } ?: return null
        return tidy(text).ifEmpty { null }
    }

    /** Spaces collapsed, at most one empty line in a row, capped at [MAX_TEXT]. */
    fun tidy(text: String): String {
        val out = StringBuilder()
        var blank = 0
        for (raw in text.lineSequence()) {
            val line = raw.split(WS).filter { it.isNotEmpty() }.joinToString(" ")
            if (line.isEmpty()) {
                blank++
                if (blank > 1 || out.isEmpty()) continue
            } else blank = 0
            out.append(line).append('\n')
            if (out.length > MAX_TEXT * 4) break
        }
        val t = out.toString().trimEnd()
        return if (t.length > MAX_TEXT) t.substring(0, MAX_TEXT) else t
    }

    private val WS = Regex("\\s+")

    // --- zip ---

    /** The archive's entries (name → bytes) that [want] picks; null: not a zip. */
    private fun unzip(bytes: ByteArray, want: (String) -> Boolean): Map<String, ByteArray>? {
        if (bytes.size < 4 || bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte()) return null
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var any = false
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                any = true
                if (e.isDirectory || !want(e.name)) continue
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var size = 0L
                while (true) {
                    val n = zip.read(chunk)
                    if (n < 0) break
                    size += n
                    total += n
                    if (size > MAX_ENTRY || total > MAX_TOTAL) return null
                    buf.write(chunk, 0, n)
                }
                out[e.name] = buf.toByteArray()
            }
        }
        return if (any) out else null
    }

    /** Parts whose name starts with [prefix] and ends in `.xml`, in natural order (slide2 before slide10). */
    private fun parts(entries: Map<String, ByteArray>, prefix: String): List<ByteArray> =
        entries.keys.filter { it.startsWith(prefix) && it.endsWith(".xml") }
            .sortedWith(compareBy({ n -> n.filter { it.isDigit() }.take(9).toIntOrNull() ?: 0 }, { it }))
            .map { entries.getValue(it) }

    // --- XML ---

    private class Enough : RuntimeException(null, null, false, false)

    /**
     * Text inside elements whose local name is in [text] (all text when empty); a new
     * line after elements in [breaks], a space after those in [spaces].
     */
    private fun xmlText(xml: ByteArray, text: Set<String>, breaks: Set<String>, spaces: Set<String>): String {
        val out = StringBuilder()
        // No DTDs: no entity expansion (billion laughs) and nothing fetched.
        val head = String(xml, 0, minOf(xml.size, 4096), Charsets.ISO_8859_1)
        if (head.contains("<!DOCTYPE", ignoreCase = true)) return ""
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isValidating = false
        for (f in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
        )) runCatching { factory.setFeature(f.first, f.second) }
        fun local(q: String) = q.substringAfterLast(':')
        var depth = 0
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                if (local(qName) in text) depth++
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                val name = local(qName)
                if (name in text && depth > 0) depth--
                if (name in breaks) out.append('\n') else if (name in spaces) out.append(' ')
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (text.isEmpty() || depth > 0) {
                    out.appendRange(ch, start, start + length)
                    if (out.length > MAX_TEXT * 4) throw Enough()
                }
            }

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource = InputSource(ByteArrayInputStream(ByteArray(0)))
        }
        try {
            factory.newSAXParser().parse(ByteArrayInputStream(xml), handler)
        } catch (e: Enough) {
            // Long enough.
        } catch (e: Exception) {
            // Broken XML: keep what was read.
        }
        return out.toString()
    }

    private val T = setOf("t")

    private fun word(bytes: ByteArray): String? {
        val parts = setOf("word/document.xml", "word/footnotes.xml", "word/endnotes.xml")
        val zip = unzip(bytes) { it in parts } ?: return null
        val body = zip["word/document.xml"] ?: return null
        val text = StringBuilder(xmlText(body, T, setOf("p", "br", "tr"), setOf("tab", "tc")))
        for (p in listOf("word/footnotes.xml", "word/endnotes.xml")) {
            val x = zip[p] ?: continue
            text.append('\n').append(xmlText(x, T, setOf("p"), setOf("tab")))
        }
        return text.toString()
    }

    private fun excel(bytes: ByteArray): String? {
        val zip = unzip(bytes) { it == "xl/sharedStrings.xml" || it.startsWith("xl/worksheets/sheet") } ?: return null
        val text = StringBuilder()
        // Text cells live in the shared strings; inline strings in the sheets.
        zip["xl/sharedStrings.xml"]?.let { text.append(xmlText(it, T, setOf("si"), emptySet())) }
        for (x in parts(zip, "xl/worksheets/sheet")) text.append(xmlText(x, setOf("t", "v"), setOf("row"), setOf("c")))
        return text.toString()
    }

    private fun powerpoint(bytes: ByteArray): String? {
        val zip = unzip(bytes) { it.startsWith("ppt/slides/slide") || it.startsWith("ppt/notesSlides/notesSlide") } ?: return null
        val text = StringBuilder()
        for (x in parts(zip, "ppt/slides/slide") + parts(zip, "ppt/notesSlides/notesSlide")) {
            text.append(xmlText(x, T, setOf("p"), emptySet())).append('\n')
        }
        return text.toString()
    }

    private fun openDocument(bytes: ByteArray): String? {
        val zip = unzip(bytes) { it == "content.xml" } ?: return null
        val content = zip["content.xml"] ?: return null
        return xmlText(content, emptySet(), setOf("p", "h", "table-row", "line-break"), setOf("s", "tab", "table-cell"))
    }
}
