package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DigestTest {
    private fun msg(id: String, at: Long, from: String, mine: Boolean, people: List<String>, text: String) =
        DigestMessage(id, at, null, from, people.map { null to it }, mine, text)

    @Test
    fun openQuestionsPromisesAndNewcomers() {
        val own = setOf("me@x.be")
        val t0 = 1_795_000_000L
        val messages = listOf(
            msg("1", t0, "eva@n.example", false, listOf("me@x.be"), "Can you send the quote? I'll check with Frank."),
            msg("2", t0 + 3600, "me@x.be", true, listOf("eva@n.example"), "I will send it tomorrow."),
            msg(
                "3", t0 + 7200, "eva@n.example", false, listOf("me@x.be", "frank@n.example"),
                "Thanks! Could you also add the support hours?\n\n> Can you send the quote?",
            ),
        )
        val d = digest(messages, own, t0)
        // Only the question after your last message is open.
        assertEquals(1, d.questions.size)
        assertEquals("Could you also add the support hours?", d.questions[0].text)
        assertEquals(2, d.promises.size)
        val eva = d.promises.first { !it.mine }
        assertEquals(t0 + 7200, eva.followed)
        val mine = d.promises.first { it.mine }
        assertNull(mine.followed)
        assertEquals(1, d.joined.size)
        assertEquals("frank@n.example", d.joined[0].email)
    }
}
