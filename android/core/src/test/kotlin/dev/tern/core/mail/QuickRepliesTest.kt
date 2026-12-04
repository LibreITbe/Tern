package dev.tern.core.mail

import dev.tern.core.model.MailCategory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuickRepliesTest {
    private fun q(subject: String, preview: String = "", category: MailCategory = MailCategory.PEOPLE, from: String = "carol@example.com", code: String? = null, dutch: Boolean = false) =
        quickReplies(subject, preview, category, from, code, dutch)

    @Test fun questionInEnglish() = assertEquals("Yes, that works.", q("Re: Friday", "Could you send the report before Friday?").first())
    @Test fun questionInDutch() = assertEquals("Ja, dat is goed.", q("Vrijdag", "Kun je het rapport voor vrijdag sturen?").first())
    @Test fun thanks() = assertEquals("You're welcome!", q("Thanks!", "Thanks for the help with the report.").first())
    @Test fun meeting() = assertEquals("Works for me.", q("Lunch", "Shall we have lunch tomorrow at noon.").first())
    @Test fun plain() = assertEquals("Thanks!", q("Report", "Here is the report for this week.").first())
    @Test fun appLanguageWhenUnclear() = assertEquals("Bedankt!", q("Q3", "", dutch = true).first())
    @Test fun noneForAutomated() = assertTrue(q("Your order", "Shipped?", from = "noreply@shop.example").isEmpty())
    @Test fun noneForNewsletters() = assertTrue(q("News", "Read more?", category = MailCategory.NEWSLETTERS).isEmpty())
    @Test fun noneForCodes() = assertTrue(q("Your code", "123456", code = "123456").isEmpty())
    @Test fun noneWithoutText() = assertTrue(q("", "").isEmpty())
}
