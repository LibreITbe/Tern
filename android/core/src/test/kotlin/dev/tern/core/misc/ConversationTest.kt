package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConversationTest {
    private fun m(id: String, vararg refs: String) = ThreadMsg(id, "<$id>", refs.map { "<$it>" })

    @Test
    fun backAndForthStaysStraight() {
        val t = conversationTree(listOf(m("a"), m("b", "a"), m("c", "a", "b")))
        assertEquals(mapOf("a" to 0, "b" to 0, "c" to 0), t.depth)
        assertTrue(t.parent.isEmpty())
        assertEquals(mapOf("b" to "a", "c" to "b"), t.parentOf)
    }

    @Test
    fun aSecondAnswerBranches() {
        // a ← b, a ← c (c went back to a): both answers of a are indented.
        val list = listOf(m("a"), m("b", "a"), m("c", "a"))
        val t = conversationTree(list)
        assertEquals(1, t.depth["b"])
        assertEquals(1, t.depth["c"])
        assertEquals(setOf("c"), t.forks)
        val c = connectors(t, list.map { it.id }.reversed())
        // Newest first: c, b, a. c's connector passes b on its way to a.
        assertEquals(setOf("b", "c"), c.elbows)
        assertEquals(listOf(0), c.passing["b"])
    }

    @Test
    fun depthIsCapped() {
        val list = mutableListOf(m("m0"))
        // Each reply answers the previous one but with another message in between.
        for (i in 1..12) list += if (i % 2 == 1) m("x$i") else m("m$i", "m${i - 2}")
        val t = conversationTree(list)
        assertTrue(t.depth.values.all { it <= MAX_THREAD_DEPTH })
    }

    @Test
    fun unknownReferencesAreIgnored() {
        val t = conversationTree(listOf(m("a", "zzz"), ThreadMsg("b", null, listOf("<a>", "<b>"))))
        assertEquals(mapOf("b" to "a"), t.parentOf)
    }

    @Test
    fun documentVersions() {
        assertEquals("offerte.pdf", documentKey("Offerte v2 (1).PDF"))
        assertEquals("offerte.pdf", documentKey("offerte_final.pdf"))
        assertEquals("contract.docx", documentKey("Contract 2026-11-03 signed.docx"))
        assertEquals("draft.txt", documentKey("draft.txt"))
    }
}
