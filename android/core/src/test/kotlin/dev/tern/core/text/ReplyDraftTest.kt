package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals

class ReplyDraftTest {
    private val q = findAsksIn("Friday", "Hi Alice,\n\nCould you send me the slides before Friday? Please also book the room.\n\nThanks, Carol", 8)

    @Test fun findsTheAsks() {
        assertEquals(listOf(AskKind.QUESTION, AskKind.REQUEST), q.map { it.kind })
        assertEquals(listOf(AnswerKind.YES, AnswerKind.NO, AnswerKind.CHECK), answerChoices(q[0].kind))
        assertEquals(listOf(AnswerKind.WILL_DO, AnswerKind.DONE, AnswerKind.CANT), answerChoices(q[1].kind))
    }

    @Test fun english() {
        val d = replyDraft(listOf(q[0] to AnswerKind.YES, q[1] to AnswerKind.DONE), "Carol de Boer", dutch = false)
        assertEquals("Hi Carol,", d.greeting)
        assertEquals(listOf(q[0].text to "Yes, that works.", q[1].text to "Done."), d.items)
        assertEquals("Best regards,", d.signOff)
    }

    @Test fun dutchAndNoName() {
        val d = replyDraft(listOf(q[0] to AnswerKind.CHECK), "carol@example.com", dutch = true)
        assertEquals("Hoi,", d.greeting)
        assertEquals("Ik kijk het na en laat het je weten.", d.items.single().second)
        assertEquals("Groeten,", d.signOff)
    }

    @Test fun quotedNames() = assertEquals("Hi Jan,", replyDraft(emptyList(), "\"Jan Peeters\"", false).greeting)

    @Test fun familyQuestion() {
        val asks = findAsksIn("Sunday dinner?", "Hoi Alice,\n\nAre you coming on Sunday? Dad is making lasagne.\n\nXx Ruben", 6)
        assertEquals(true, asks.isNotEmpty(), asks.toString())
    }
}
