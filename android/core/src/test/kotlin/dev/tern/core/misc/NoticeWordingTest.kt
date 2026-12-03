package dev.tern.core.misc

import dev.tern.core.jmap.Actor
import dev.tern.core.jmap.EventChange
import dev.tern.core.jmap.EventNotice
import dev.tern.core.jmap.ShareNotice
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.Test

class NoticeWordingTest {
    private val bob = Actor("Bob de Vries", "bob@tern.test", "c")

    private fun share(type: String, name: String, could: Boolean, can: Boolean, by: Actor) =
        ShareNotice("x", "", by, type, name, "d", could, can)

    @Test
    fun shareMessages() {
        assertEquals("Shared with you" to "Bob de Vries shared a mail folder with you.", shareWording(share("Mailbox", "", false, true, bob), null, "en"))
        assertEquals("Bob de Vries deelt “Team” niet meer met je.", shareWording(share("Calendar", "Team", true, false, bob), null, "nl")!!.second)
        val admin = Actor("Recovery admin account", "admin", "d333333")
        val n = share("Mailbox", "", false, true, admin)
        assertEquals("You now have access to a mail folder.", shareWording(n, null, "en")!!.second)
        assertEquals("support@tern.test shared a mail folder with you.", shareWording(n, "support@tern.test", "en")!!.second)
        assertNull(shareWording(share("Mailbox", "", true, true, bob), null, "en"))
    }

    @Test
    fun eventMessages() {
        val n = EventNotice("b", "", bob, EventChange.CREATED, "Planning session", "2026-12-05T11:00:00")
        assertEquals("Bob de Vries added “Planning session” (Dec 5, 11:00).", eventWording(n, "en").second)
        val d = n.copy(change = EventChange.DESTROYED, title = "", start = null)
        assertEquals("Bob de Vries heeft een afspraak verwijderd.", eventWording(d, "nl").second)
        assertEquals("Calendar", eventWording(n, "en").first)
    }
}
