package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AgreementsTest {
    private fun texts(t: String) = findAgreements(t, 5).map { it.text }

    @Test
    fun findsAgreementsInEnglishAndDutch() {
        assertEquals(listOf("As agreed, the price is €4,200 for the whole project."), texts("Hi Eva,\n\nAs agreed, the price is €4,200 for the whole project. Thanks!"))
        assertEquals(listOf("We decided to move the launch to March 3."), texts("We decided to move the launch to March 3."))
        assertEquals(
            listOf("Zoals afgesproken leveren we de eerste versie op 12 januari."),
            texts("Dag Jan,\n\nZoals afgesproken leveren we de eerste versie op 12 januari.\n\nGroeten"),
        )
        assertEquals(listOf("Wij gaan akkoord met de offerte van 3 december."), texts("Wij gaan akkoord met de offerte van 3 december."))
        assertEquals(listOf("The budget has been approved by the board."), texts("Hello Frank, the budget has been approved by the board."))
    }

    @Test
    fun leavesOutQuestionsConditionsNegationsAndQuotes() {
        assertTrue(texts("Have we agreed on the price?").isEmpty())
        assertTrue(texts("If you agree, we start Monday.").isEmpty())
        assertTrue(texts("We have not agreed on the date yet.").isEmpty())
        assertTrue(texts("Kun je bevestigen dat het akkoord is voor vrijdag?").isEmpty())
        assertTrue(texts("Can you confirm the order is approved").isEmpty())
        assertTrue(texts("Thanks!\n\n> As agreed, the price is €4,200.").isEmpty())
        assertTrue(texts("The weather is nice and the train was late.").isEmpty())
        assertTrue(texts("They disagreed on almost every detail.").isEmpty())
    }

    @Test
    fun stopsAtTheOlderMessage() {
        assertTrue(texts("Fine by me.\n\nOn Mon, 1 Dec 2026, Eva wrote:\nAs agreed, the price is €4,200.").isEmpty())
    }
}
