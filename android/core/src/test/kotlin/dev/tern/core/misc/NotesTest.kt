package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotesTest {
    @Test
    fun newestEditWinsAndDeletionsTravel() {
        val here = NotesFile()
        here.set("t1", " Called back ", "Offer", "e1", 100)
        here.set("t2", "Old", "Other", "e2", 100)
        val there = NotesFile()
        there.set("t1", "Called back; offer Monday", "Offer", "e1", 200)
        there.set("t2", "", "", "", 300) // deleted there
        there.set("t3", "New there", "Third", "e3", 50)
        assertTrue(here.merge(there))
        assertEquals("Called back; offer Monday", here.entries["t1"]!!.text)
        assertEquals("", here.entries["t2"]!!.text)
        assertEquals("New there", here.entries["t3"]!!.text)
        assertFalse(here.merge(there), "nothing new the second time")
        // An older remote edit loses.
        val stale = NotesFile()
        stale.set("t1", "stale", "", "", 150)
        assertFalse(here.merge(stale))

        val bytes = here.toBytes()
        assertEquals(here.copy(), NotesFile.parse(bytes))
        assertNull(NotesFile.parse("{\"format\": 9}".toByteArray()))

        here.prune(300 + TOMBSTONE_MS)
        assertFalse(here.entries.containsKey("t2"), "old tombstone forgotten")
        assertTrue(here.entries.containsKey("t1"))
    }

    @Test
    fun editsAlwaysMoveForward() {
        val f = NotesFile()
        f.set("t", "a", "", "", 500)
        // A clock that went back still makes the edit newer.
        f.set("t", "b", "", "", 400)
        assertEquals(501, f.entries["t"]!!.updated)
        val long = "x".repeat(MAX_NOTE + 10)
        f.set("t", long, "", "", 600)
        assertEquals(MAX_NOTE, f.entries["t"]!!.text.length)
    }

    @Test
    fun aFileNeedsEveryField() {
        // Like serde: app, format and notes are required.
        assertNull(NotesFile.parse("{\"format\": 1}".toByteArray()))
        val ok = NotesFile.parse("{\"app\":\"Tern\",\"format\":1,\"notes\":{\"b\":{\"text\":\"x\"},\"a\":{}}}".toByteArray())!!
        assertEquals(listOf("a", "b"), ok.entries.keys.toList())
    }
}
