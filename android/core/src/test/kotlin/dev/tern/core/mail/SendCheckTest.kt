package dev.tern.core.mail

import dev.tern.core.model.Address
import dev.tern.core.text.Ask
import dev.tern.core.text.AskKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SendCheckTest {
    private val carol = Address("Carol Smit", "carol@example.com")

    @Test
    fun ownTextLeavesOutQuotesSignatureAndForward() {
        val html = "<p>Hello</p><blockquote><p>old attachment</p></blockquote><div class=\"tern-signature\">sig attached</div>" +
            "<p>---------- Forwarded message ----------<br>From: x</p>"
        val t = ownText(html)
        assertTrue(t.contains("Hello"))
        assertFalse(t.contains("attachment"))
        assertFalse(t.contains("sig"))
        assertFalse(t.contains("From: x"))
    }

    @Test
    fun attachmentMentionedWithoutFile() {
        assertEquals(listOf<SendWarning>(SendWarning.Attachment), checkBeforeSend("<p>See the attached file.</p>", "", 0, listOf(carol)))
        assertTrue(checkBeforeSend("<p>See the attached file.</p>", "", 1, listOf(carol)).isEmpty())
        assertEquals(listOf<SendWarning>(SendWarning.Attachment), checkBeforeSend("<p>Zie bijlage</p>", "", 0, listOf(carol)))
        // Quoted text doesn't count.
        assertTrue(checkBeforeSend("<p>Ok</p><blockquote>attached</blockquote>", "", 0, listOf(carol)).isEmpty())
    }

    @Test
    fun greetingName() {
        assertTrue(checkBeforeSend("<p>Hi Carol,</p><p>thanks</p>", "", 0, listOf(carol)).isEmpty())
        assertEquals(listOf<SendWarning>(SendWarning.Name("Bob")), checkBeforeSend("<p>Hi Bob,</p>", "", 0, listOf(carol)))
        // Lower case after the greeting greets nobody; groups are fine.
        assertTrue(checkBeforeSend("<p>Hoi, hoe gaat het</p>", "", 0, listOf(carol)).isEmpty())
        assertTrue(checkBeforeSend("<p>Hi all,</p>", "", 0, listOf(carol)).isEmpty())
        // The address's local part counts.
        assertTrue(checkBeforeSend("<p>Dear Carol</p>", "", 0, listOf(Address(null, "carol.smit@x.be"))).isEmpty())
        assertTrue(checkBeforeSend("<p>Beste Zoë</p>", "", 0, listOf(Address("Zoe Peeters", "z@x.be"))).isEmpty())
    }

    @Test
    fun outsidersOnlyForInternalConversations() {
        val own = listOf("me@acme.be")
        val inside = listOf(Address(null, "ann@acme.be"))
        assertEquals(listOf("eve@other.com"), outsiders(listOf(Address(null, "ann@acme.be"), Address(null, "Eve@other.com")), inside, own))
        assertTrue(outsiders(listOf(Address(null, "eve@other.com")), inside + Address(null, "x@other.com"), own).isEmpty())
        assertTrue(outsiders(listOf(Address(null, "eve@other.com")), listOf(Address(null, "a@gmail.com")), listOf("me@gmail.com")).isEmpty())
    }

    @Test
    fun coachCoverage() {
        val ask = Ask(AskKind.QUESTION, "Can you send the budget for March?", listOf("budget", "march"))
        assertTrue(covered(ask, readReply("<p>The budgets are attached.</p>"), false))
        assertFalse(covered(ask, readReply("<p>Thanks!</p>"), false))
        assertTrue(covered(ask, readReply("<p>Hi Ann,</p><p>Yes, will do.</p>"), true))
        assertFalse(covered(ask, readReply("<p>Yes, will do.</p>"), false))
        val inline = "<blockquote><p>Can you send the budget for March?</p></blockquote><p>Tomorrow.</p>"
        assertTrue(covered(Ask(AskKind.QUESTION, "Can you send the budget for March?", listOf("zzz")), readReply(inline), false))
    }

    @Test
    fun shortcutNames() {
        assertEquals("thanks-again", shortcutName(" Thanks  again! "))
        assertEquals("één", shortcutName("Één"))
    }
}
