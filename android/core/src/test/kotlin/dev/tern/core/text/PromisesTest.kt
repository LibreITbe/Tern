package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PromisesTest {
    private val sent = 1_795_000_000L // a Wednesday in 2026

    private fun texts(t: String) = findPromises(t, sent, 5).map { it.text }

    @Test
    fun findsCommitmentsInEnglishAndDutch() {
        assertEquals(listOf("I'll send the quote by Friday."), texts("Hi Eva,\n\nThanks for the call. I'll send the quote by Friday. Talk soon!"))
        assertEquals(listOf("Ik stuur je morgen de offerte door."), texts("Dag Jan,\n\nIk stuur je morgen de offerte door.\n\nGroeten"))
        assertEquals(listOf("We zullen de planning volgende week aanpassen."), texts("We zullen de planning volgende week aanpassen."))
        assertEquals(listOf("Let me check with the team and get back to you."), texts("Let me check with the team and get back to you."))
    }

    @Test
    fun leavesOutQuestionsQuotesAndPlainStatements() {
        assertTrue(texts("Will you send the quote?").isEmpty())
        assertTrue(texts("I'll be out of office until Monday.").isEmpty())
        assertTrue(texts("If you agree, I'll send it.").isEmpty())
        assertTrue(texts("Ik ga op vakantie.").isEmpty())
        assertTrue(texts("Thanks!\n\nOn Monday, Eva wrote:\n> I'll send the quote by Friday.").isEmpty())
        assertTrue(texts("> I will send it tomorrow.").isEmpty())
    }

    @Test
    fun todayIsADueDate() {
        val p = findPromises("I will send the slides today.", sent, 1)
        assertNotNull(p[0].due)
    }

    @Test
    fun readsTheDate() {
        val p = findPromises("I'll send the quote by Friday.", sent, 1)
        val due = assertNotNull(p[0].due, "a date")
        assertTrue(due > sent && due < sent + 8 * 86_400)
    }
}
