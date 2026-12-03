package dev.tern.core.misc

import dev.tern.core.misc.AttachmentKind.ARCHIVE
import dev.tern.core.misc.AttachmentKind.DOCUMENT
import dev.tern.core.misc.AttachmentKind.IMAGE
import dev.tern.core.misc.AttachmentKind.OTHER
import dev.tern.core.misc.AttachmentKind.PDF
import dev.tern.core.misc.AttachmentKind.SPREADSHEET
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentsTest {
    @Test
    fun classifiesByTypeThenExtension() {
        val cases = listOf(
            Triple("image/png", "x.png", IMAGE),
            Triple("application/pdf", "report", PDF),
            Triple("text/csv", "data.csv", SPREADSHEET),
            Triple("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "a.xlsx", SPREADSHEET),
            Triple("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "a.docx", DOCUMENT),
            Triple("application/vnd.oasis.opendocument.spreadsheet", "a", SPREADSHEET),
            Triple("application/zip", "a.zip", ARCHIVE),
            Triple("application/octet-stream", "Scan.PDF", PDF),
            Triple("application/octet-stream", "photos.tar.gz", ARCHIVE),
            Triple("application/octet-stream", "budget.xlsx", SPREADSHEET),
            Triple("application/octet-stream", "notes.odt", DOCUMENT),
            Triple("application/octet-stream", "setup.exe", OTHER),
            Triple("application/octet-stream", "noext", OTHER),
            Triple("IMAGE/JPEG; name=a.jpg", "a", IMAGE),
            Triple("text/calendar", "invite.ics", OTHER),
        )
        for ((mime, name, kind) in cases) {
            assertEquals(kind, classifyAttachment(mime, name), "$mime $name")
        }
        assertEquals(OTHER, classifyAttachment("application/octet-stream", null))
    }

    @Test
    fun kindsRoundTrip() {
        for (k in listOf(IMAGE, PDF, DOCUMENT, SPREADSHEET, ARCHIVE, OTHER)) {
            assertEquals(k, AttachmentKind.parse(k.asStr()))
        }
        assertNull(AttachmentKind.parse("all"))
    }

    @Test
    fun skipsInlineLogosButKeepsRealFiles() {
        // Logo referenced by the HTML.
        assertTrue(isInlineDecoration("image/png", 4_000, "logo@x", null))
        assertTrue(isInlineDecoration("image/png", 300_000, "pic@x", "inline"))
        // Small "attachment" image with a cid: still a logo.
        assertTrue(isInlineDecoration("image/gif", 900, "a@b", "attachment"))
        // A photo attached with a cid (some clients add one to everything).
        assertFalse(isInlineDecoration("image/jpeg", 300_000, "p@x", "attachment"))
        // No cid: a real attachment, whatever its size.
        assertFalse(isInlineDecoration("image/png", 1_000, null, null))
        assertFalse(isInlineDecoration("image/png", 1_000, "  ", null))
        // Documents with a cid are still files.
        assertFalse(isInlineDecoration("application/pdf", 1_000, "d@x", null))
        // Read-receipt reports.
        assertTrue(isInlineDecoration("message/disposition-notification", 300, null, null))
    }

    @Test
    fun filterFromSearchBox() {
        val f = AttachmentFilter.fromSearch("""Invoice from:Carol subject:"Q3 plan" is:unread""")
        assertEquals(listOf("invoice"), f.text)
        assertEquals(listOf("carol"), f.from)
        assertEquals(listOf("q3 plan"), f.subject)
        assertNull(f.kind)
    }
}
