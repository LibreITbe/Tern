package dev.tern.core.text

import kotlin.test.Test
import kotlin.test.assertEquals

class CatchupTest {
    private val me = "me@x.be"

    private fun m(at: Long, from: String, to: List<String>, text: String) =
        DigestMessage("$at", at, null, from, to.map { null to it }, from == me, text)

    private fun c(msgs: List<DigestMessage>, cat: String) =
        classify(msgs, setOf(me), 100, cat)?.let { it.bucket to it.reason }

    @Test
    fun sortsConversations() {
        // Old mail only: nothing to catch up on.
        assertEquals(null, c(listOf(m(50, "eva@n", listOf(me), "Hi?")), "people"))
        assertEquals(Bucket.FYI to "newsletters", c(listOf(m(150, "news@n", listOf(me), "Sale!")), "newsletters"))
        // A question to you alone.
        assertEquals(Bucket.NEEDS to "question", c(listOf(m(150, "eva@n", listOf(me), "Can you send the quote?")), "people"))
        // Answered by a colleague.
        assertEquals(
            Bucket.SOLVED to "answeredBy",
            c(
                listOf(
                    m(150, "eva@n", listOf(me, "bob@x.be"), "Where is the quote?"),
                    m(160, "bob@x.be", listOf("eva@n", me), "Attached, Eva."),
                ),
                "people",
            ),
        )
        // The asker sorted it out.
        assertEquals(
            Bucket.SOLVED to "sorted",
            c(
                listOf(
                    m(150, "eva@n", listOf(me), "Do you have the login?"),
                    m(170, "eva@n", listOf(me), "Laat maar, al gevonden!"),
                ),
                "people",
            ),
        )
        // You replied from your phone.
        assertEquals(
            Bucket.SOLVED to "youReplied",
            c(listOf(m(150, "eva@n", listOf(me), "Can you call?"), m(160, me, listOf("eva@n"), "Sure.")), "people"),
        )
        // Cc only.
        assertEquals(Bucket.FYI to "notYou", c(listOf(m(150, "eva@n", listOf("bob@x.be"), "Can you check this?")), "people"))
        // To you alone without a question.
        assertEquals(Bucket.NEEDS to "onlyYou", c(listOf(m(150, "eva@n", listOf(me), "Here is the report.")), "people"))
        // Group mail without a question.
        assertEquals(Bucket.FYI to "group", c(listOf(m(150, "eva@n", listOf(me, "bob@x.be"), "Office closed Friday.")), "people"))
    }
}
