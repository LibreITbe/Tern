package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AsksTest {
    private fun texts(t: String) = findAsks(t, 10).map { it.kind to it.text }

    @Test
    fun questionsAndRequests() {
        val mail = "Hi Alice,\n\nHow are you? Can we move the review to Thursday? " +
            "Please send me the budget for Q3. The venue is booked.\n\n" +
            "Let me know if you have any questions.\n\nThanks,\nCarol"
        assertEquals(
            listOf(
                AskKind.QUESTION to "Can we move the review to Thursday?",
                AskKind.REQUEST to "Please send me the budget for Q3.",
            ),
            texts(mail),
        )
    }

    @Test
    fun leadInWithAColon() {
        val mail = "Hi Alice,\n\nA few things before I book everything:\n\nCan you send me the agenda by Wednesday? " +
            "Please confirm the room for 12 people at the Utrecht office. Can we meet at 14:00?"
        val found = findAsks(mail, 8)
        assertEquals("Can you send me the agenda by Wednesday?", found[0].text)
        assertFalse(found[1].keywords.contains("confirm"))
        assertTrue(found[1].keywords.contains("room"))
        assertEquals("Can we meet at 14:00?", found[2].text)
    }

    @Test
    fun dutch() {
        val mail = "Hoi Alice,\n\nHoe gaat het? Kun je de offerte voor Northwind nakijken. " +
            "Wanneer komt de nieuwe versie uit?\nAls je nog vragen hebt, bel me.\n\nGroet,\nEva"
        val found = texts(mail)
        assertEquals(2, found.size)
        assertEquals(AskKind.REQUEST, found[0].first)
        assertTrue(found[0].second.startsWith("Kun je de offerte"))
        assertEquals(AskKind.QUESTION, found[1].first)
    }

    @Test
    fun quotesAndOlderMailAreLeftOut() {
        assertTrue(texts("Sounds good.\n\nOn Mon, 3 Nov 2026, Bob wrote:\n> Can you call me?\n").isEmpty())
        assertTrue(texts("Fine by me.\n> Could you send the logo?\n").isEmpty())
    }

    @Test
    fun tellingWords() {
        var a = findAsks("Please send me the budget for Q3.", 1)[0]
        assertEquals(listOf("q3", "budget"), a.keywords)
        a = findAsks("Can we move the review with Northwind to Thursday?", 1)[0]
        assertEquals(listOf("northwind", "thursday"), a.keywords.take(2))
        assertTrue(a.keywords.contains("review"))
        assertTrue(!a.keywords.contains("move") || a.keywords.size <= 5)
    }

    @Test
    fun subjectCounts() {
        var found = findAsksIn(
            "Re: Can you review my PR before 3pm?",
            "It's the one fixing the paging cursor. Should be quick.",
            5,
        )
        assertEquals(1, found.size)
        assertEquals("Can you review my PR before 3pm?", found[0].text)
        assertTrue(findAsksIn("Launch checklist for Monday", "Hi Alice, all set.", 5).isEmpty())
        // The subject and the text asking the same thing: once.
        found = findAsksIn(
            "Please confirm you received the NDA",
            "Hi Alice,\n\nplease confirm you got the NDA. Signed copy attached.\n\nGrace",
            5,
        )
        assertEquals(1, found.size, "$found")
        found = findAsks("Hi Alice,\n\nplease confirm you got the NDA.", 5)
        assertEquals("Please confirm you got the NDA.", found[0].text)
    }

    @Test
    fun wordsInsideWordsAreNoRequest() {
        // "pleased" isn't "please"; "scan you" isn't "can you".
        assertTrue(texts("I'm pleased with the result.").isEmpty())
        assertTrue(texts("We will scan your documents today.").isEmpty())
    }

    @Test
    fun subjectEchoQuotesTheMessage() {
        var asks = asksToAnswer("Workshop on Thursday?", "Hi Alice, could we move the workshop to Thursday at 10:00? Frank can join then too.", 6)
        assertEquals(1, asks.size)
        assertTrue(asks[0].text.startsWith("Could we move"), asks.toString())
        asks = asksToAnswer("Sunday dinner?", "Hi! Are you joining us on Sunday? Can you bring dessert?", 6)
        assertEquals(2, asks.size)
        assertTrue(asks[0].text.startsWith("Are you joining"), asks.toString())
        asks = asksToAnswer("Budget approved?", "Can you send me the slides?", 6)
        assertEquals(2, asks.size)
        asks = asksToAnswer("Re: Can you review my PR before 3pm?", "It's the one fixing the paging cursor.", 6)
        assertEquals(1, asks.size)
        assertTrue(asks[0].text.startsWith("Can you review"), asks.toString())
    }
}
