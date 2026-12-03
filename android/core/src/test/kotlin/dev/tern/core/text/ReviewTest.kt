package dev.tern.core.text

import dev.tern.core.mail.parseSearch
import dev.tern.core.misc.matchesParties
import dev.tern.core.misc.resolveSettingSpaces
import dev.tern.core.model.Address
import dev.tern.core.settings.Space
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReviewTest {
    private val day = 86_400L

    @Test
    fun pulseCountsWeeksAndTurns() {
        // Same case as spaces.rs `pulse_counts_weeks_and_turns`.
        val now = 400 * day
        val weeks = listOf(now - 14 * day, now - 7 * day)
        val items = listOf(
            PulseItem("t1", now - 6 * day, false),
            PulseItem("t1", now - 6 * day + 7200, true),
            PulseItem("t1", now - 5 * day + 7200, false),
            PulseItem("t2", now - 120 * day, false),
            PulseItem("t2", now - 117 * day, true),
        )
        val p = pulse(items, weeks, now)
        assertEquals(2 to 1, p.weeks[1].received to p.weeks[1].sent)
        assertEquals(1 to 1, p.conversationsNow to p.conversationsBefore)
        assertEquals(120, p.youReply)
        assertEquals(1440, p.theyReply)
        assertEquals(3 * 1440, p.youReplyBefore)
        assertEquals(now - 5 * day + 7200, p.last)
    }

    @Test
    fun weekSummaryAgainstUsual() {
        val from = 1000 * day
        val until = from + 7 * day
        val items = listOf(
            // This week: a question from a person, answered after an hour; a newsletter.
            WeekItem("a", from + day, false, "people"),
            WeekItem("a", from + day + 3600, true, "people"),
            WeekItem("n", from + 2 * day, false, "newsletters"),
            // The twelve weeks before: 24 sent, one answer after two hours.
            WeekItem("b", from - 10 * day, false, "people"),
            WeekItem("b", from - 10 * day + 7200, true, "people"),
        ) + (1..23).map { WeekItem("s$it", from - it * day, true, "people") }
        val w = weekSummary(items, from, until)
        assertEquals(2, w.received)
        assertEquals(1, w.receivedPeople)
        assertEquals(1, w.sent)
        assertEquals(60, w.replyMinutes)
        assertEquals(120, w.usualReplyMinutes)
        assertEquals(2, w.usualSent)
    }

    @Test
    fun flockCountsLinksAndDrifting() {
        // Same case as flock.rs `counts_links_and_drifting`.
        fun a(e: String) = Address(null, e)
        fun mail(t: String, at: Long, from: String, to: List<String>, cat: String, mine: Boolean) =
            FlockMail("acc", t, at, listOf(a(from)), to.map(::a), cat, mine)
        val own = setOf("me@x.be")
        val mails = listOf(
            mail("t1", 150, "eva@n.example", listOf("me@x.be", "sara@n.example"), "people", false),
            mail("t1", 160, "me@x.be", listOf("eva@n.example", "sara@n.example"), "people", true),
            mail("t2", 170, "eva@n.example", listOf("me@x.be"), "people", false),
            mail("t3", 180, "news@shop.example", listOf("me@x.be"), "newsletters", false),
            mail("t4", 190, "noreply@bank.example", listOf("me@x.be"), "people", false),
            mail("t5", 10, "bob@old.example", listOf("me@x.be"), "people", false),
            mail("t6", 20, "bob@old.example", listOf("me@x.be"), "people", false),
            mail("t7", 30, "me@x.be", listOf("bob@old.example"), "people", true),
        )
        val f = computeFlock(mails, own, 100, 10)
        assertEquals(listOf("eva@n.example", "sara@n.example", "bob@old.example"), f.people.map { it.email })
        val eva = f.people[0]
        assertEquals(listOf(2, 2, 1), listOf(eva.conversations, eva.received, eva.sent))
        assertEquals(170L, eva.last)
        assertEquals(0 to 3, f.people[2].conversations to f.people[2].previous)
        assertEquals(listOf(FlockLink("eva@n.example", "sara@n.example", 1)), f.links)

        // Layout: deterministic, inside the square, drifting at the edge.
        val l1 = flockLayout(f.people, { null }, emptyList(), 200, 100)
        val l2 = flockLayout(f.people, { null }, emptyList(), 200, 100)
        assertEquals(l1, l2)
        assertTrue(l1.nodes.all { it.x in 0f..1f && it.y in 0f..1f })
        val bob = l1.nodes.first { it.person.email == "bob@old.example" }
        val evaNode = l1.nodes.first { it.person.email == "eva@n.example" }
        fun dist(n: FlockNode) = kotlin.math.hypot((n.x - 0.5f).toDouble(), (n.y - 0.5f).toDouble())
        assertTrue(bob.drifting && dist(bob) > dist(evaNode))
    }

    @Test
    fun meetingNotes() {
        val people = listOf(NoteAttendee("Eva Smit", "eva@n.example", false), NoteAttendee("", "me@x.be", true))
        val p = parseNotes("Budget agreed\n- Venue booked\n[ ] Send the quote @Eva\n[x] Book the room\n[ ] Ask @Piet\n[ ]", people)
        assertEquals(listOf("Budget agreed", "Venue booked"), p.notes)
        assertEquals(3, p.actions.size)
        assertEquals("Send the quote", p.actions[0].text)
        assertEquals("eva@n.example", p.actions[0].owner?.email)
        assertTrue(p.actions[1].done)
        assertNull(p.actions[1].owner)
        assertEquals("Piet", p.actions[2].ownerName)
        assertEquals("Ask", p.actions[2].text)
        val html = summaryHtml(p, SummaryWords("Hi <all>", "Notes", "Action items", "Me", "done", "Bye"))
        assertTrue(html.startsWith("<p>Hi &lt;all&gt;</p>"))
        assertTrue(html.contains("<li><b>Eva Smit</b>: Send the quote</li>"))
        assertTrue(html.contains("<li><b>Me</b>: Book the room (done)</li>"))
        assertEquals("event:e1@2026-01-01T10:00:00", meetingNoteKey("e1", "2026-01-01T10:00:00"))
        assertEquals("event:e1", meetingNoteKey("e1", null))
    }

    @Test
    fun documentsGroupVersions() {
        assertEquals("offerte.pdf", documentKey("Offerte v2 (1).PDF"))
        assertEquals("offerte.pdf", documentKey("offerte_final.pdf"))
        assertEquals("contract.docx", documentKey("Contract 2026-03-01 signed.docx"))
        data class A(val name: String?, val size: Long, val at: Long)
        val groups = groupDocuments(
            listOf(A("Offerte v1.pdf", 10, 1), A("Offerte v2.pdf", 12, 5), A("offerte v2.pdf", 12, 6), A("Plan.png", 3, 3), A(null, 1, 9)),
            { it.name }, { it.size }, { it.at },
        )
        assertEquals(listOf("offerte.pdf", "plan.png"), groups.map { it.key })
        // "Offerte v2.pdf" and "offerte v2.pdf" differ in name: both are versions.
        assertEquals(listOf(6L, 5L, 1L), groups[0].versions.map { it.at })
    }

    @Test
    fun spaceSearch() {
        val spaces = listOf(Space(id = "s1", name = "Acme", domains = listOf("acme.example"), addresses = listOf("jo@gmail.com")))
        val q = parseSearch("space:\"acme\" budget").resolveSettingSpaces(spaces)
        assertEquals(listOf("acme.example", "jo@gmail.com"), q.anyParty)
        assertTrue(q.matchesParties(listOf(Address(null, "Eva@Acme.example"))))
        assertFalse(q.matchesParties(listOf(Address(null, "eva@other.example"))))
        val unknown = parseSearch("space:Nope").resolveSettingSpaces(spaces)
        assertFalse(unknown.matchesParties(listOf(Address(null, "eva@acme.example"))))
    }
}
