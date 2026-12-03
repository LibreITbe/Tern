package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpamTest {
    @Test
    fun readsStalwartsHeaders() {
        val info = spamInfo(
            "Yes",
            "spam, score=11.00",
            "ARC_NA (0.00), RCVD_COUNT_ZERO (0.10), HELO_IPREV_MISMATCH (1.00), BAYES_SPAM (5.10), DMARC_NA (0.00)",
        )!!
        assertTrue(info.spam)
        assertEquals("11.00", info.score)
        assertEquals(
            listOf(
                SpamRule("BAYES_SPAM", "5.10"),
                SpamRule("HELO_IPREV_MISMATCH", "1.00"),
                SpamRule("RCVD_COUNT_ZERO", "0.10"),
            ),
            info.rules,
        )
        val ham = spamInfo("No", "ham, score=-1.50", null)!!
        assertFalse(ham.spam)
        assertEquals("-1.50", ham.score)
        assertNull(spamInfo(null, null, "X (1.0)"))
    }
}
