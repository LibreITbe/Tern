package dev.tern.core.calendar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelTest {
    private fun server() = jo(
        """{
        "id": "ev1", "uid": "u1", "@type": "Event", "calendarIds": {"cal": true},
        "title": "Planning", "description": "Agenda", "start": "2026-12-03T14:00:00",
        "timeZone": "Europe/Amsterdam", "duration": "PT30M",
        "locations": {"loc": {"@type": "Location", "name": "Room 2", "coordinates": "geo:1,2"}},
        "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "weekly", "byDay": [{"@type": "NDay", "day": "th"}]}],
        "alerts": {"a1": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": "-PT15M"}}},
        "organizerCalendarAddress": "mailto:alice@tern.test",
        "participants": {
            "o": {"@type": "Participant", "name": "Alice", "calendarAddress": "mailto:alice@tern.test",
                  "roles": {"owner": true, "attendee": true}, "participationStatus": "accepted"},
            "p": {"@type": "Participant", "name": "Bob", "calendarAddress": "mailto:bob@tern.test",
                  "roles": {"attendee": true}, "participationStatus": "needs-action", "expectReply": true,
                  "x-other-app": "kept"}
        },
        "categories": {"work": true}
    }""",
    )

    private val customRule = j("""[{"frequency": "monthly", "byDay": [{"day": "fr", "nthOfPeriod": -1}]}]""")

    @Test
    fun eventsFromJson() {
        val e = eventFromJson(server())
        assertEquals(Triple("Planning", "Room 2", 1800L), Triple(e.title, e.location, e.durationSecs))
        assertEquals(listOf("cal"), e.calendarIds)
        assertEquals(listOf("th"), e.recurrence!!.byDay)
        assertFalse(e.recurrenceCustom)
        assertEquals(listOf(Alert("a1", 15)), e.alerts)
        assertEquals("alice@tern.test", e.organizer)
        assertEquals(2, e.participants.size)
        assertEquals(Role.OWNER, e.participants[0].role, "organizer first")
        assertEquals(ParticipationStatus.NEEDS_ACTION, e.participants[1].status)
        assertTrue(e.busy)

        val custom = server().set("recurrenceRules", customRule)
        assertTrue(eventFromJson(custom).recurrenceCustom)
    }

    @Test
    fun unchangedEventsMakeEmptyPatches() {
        assertTrue(eventPatch(server(), eventFromJson(server())).isEmpty())
    }

    @Test
    fun patchesCarryOnlyChangesAndKeepOtherData() {
        val e0 = eventFromJson(server())
        val e = e0.copy(
            title = "Planning (moved)",
            start = "2026-12-03T15:00:00",
            location = "Room 5",
            alerts = listOf(Alert(null, 60)),
            participants = e0.participants.mapIndexed { i, p -> if (i == 1) p.copy(role = Role.OPTIONAL) else p },
        )
        val p = eventPatch(server(), e)
        assertEquals(
            listOf("alerts", "locations", "participants", "start", "title", "useDefaultAlerts"),
            p.keys.sorted(),
        )
        assertEquals(str("Room 5"), p["locations"]["loc"]["name"], "same key")
        assertEquals(str("-PT1H"), p["alerts"]["a1"]["trigger"]["offset"])
        assertEquals(str("kept"), p["participants"]["p"]["x-other-app"])
        assertEquals(j("""{"attendee": true, "optional": true}"""), p["participants"]["p"]["roles"])
        assertNull(p["recurrenceRules"])

        // A custom rule is never rewritten, even if the simple view differs.
        val custom = server().set("recurrenceRules", customRule)
        val c = eventFromJson(custom).copy(recurrence = null)
        assertNull(eventPatch(custom, c)["recurrenceRules"])

        // Stop repeating; all day.
        val once = eventFromJson(server()).copy(recurrence = null, allDay = true)
        val p2 = eventPatch(server(), once)
        assertEquals(NULL, p2["recurrenceRules"])
        assertEquals(TRUE, p2["showWithoutTime"])
        assertEquals(NULL, p2["timeZone"], "all-day events float")
    }

    @Test
    fun newEventsWithAndWithoutAttendees() {
        var e = Event(
            title = " Review ",
            start = "2026-12-05T09:00:00",
            timeZone = "Europe/Amsterdam",
            durationSecs = 3600,
            busy = true,
            recurrence = Recurrence("weekly", 2, null, "2027-01-31", listOf("sa")),
            alerts = listOf(Alert(null, 10)),
        )
        val v = cardForNewEvent(e, "cal", "alice@tern.test")
        assertEquals(str("Review"), v["title"])
        assertEquals(j("""{"cal": true}"""), v["calendarIds"])
        assertEquals(
            j(
                """{"@type": "RecurrenceRule", "frequency": "weekly", "interval": 2,
                "until": "2027-01-31T23:59:59", "byDay": [{"@type": "NDay", "day": "sa"}]}""",
            ),
            v["recurrenceRules"].asArr()!![0],
        )
        assertNull(v["participants"], "no attendees: no scheduling")
        // Round trip.
        val back = eventFromJson(v)
        assertEquals(e.recurrence, back.recurrence)
        assertEquals(10L, back.alerts[0].minutesBefore)

        e = e.copy(participants = listOf(Participant(null, "Bob", "bob@tern.test", Role.REQUIRED, ParticipationStatus.NEEDS_ACTION)))
        val v2 = cardForNewEvent(e, "cal", "alice@tern.test")
        assertEquals(j("""{"imip": "mailto:alice@tern.test"}"""), v2["replyTo"])
        val ps = v2["participants"].asObj()!!
        assertEquals(2, ps.size)
        assertEquals(TRUE, ps["p1"]["roles"]["owner"])
        assertEquals(str("mailto:bob@tern.test"), ps["p2"]["calendarAddress"])
        assertEquals(TRUE, ps["p2"]["expectReply"])
    }

    @Test
    fun rsvp() {
        val p = rsvpPatch(server(), listOf("BOB@tern.test"), ParticipationStatus.ACCEPTED)!!
        assertEquals(1, p.size)
        assertEquals(str("accepted"), p["participants/p/participationStatus"])
        assertNull(rsvpPatch(server(), listOf("carol@x"), ParticipationStatus.DECLINED))
    }

    @Test
    fun calendars() {
        val c = calendarFromJson(
            j("""{"id": "b", "name": "Work", "color": "#ff0000", "isDefault": true, "myRights": {"mayWriteAll": false}}"""),
        )
        assertEquals("Work", c.name)
        assertEquals("#ff0000", c.color)
        assertFalse(c.mayWrite)
        assertTrue(c.isVisible)
        assertNull(c.subscription)
        // A subscription is read-only, whatever the rights.
        val feed = calendarFromJson(
            j(
                """{"id": "f", "name": "Holidays", "description": "Subscribed calendar: https://example.com/h.ics",
                "myRights": {"mayWriteAll": true}}""",
            ),
        )
        assertEquals("https://example.com/h.ics", feed.subscription)
        assertFalse(feed.mayWrite)
    }

    @Test
    fun videoCalls() {
        // Added to an event without virtual locations: the whole map.
        var e = eventFromJson(server())
        assertEquals("", e.videoCall)
        e = e.copy(videoCall = "https://meet.jit.si/TernBlueFox")
        var p = eventPatch(server(), e)
        assertEquals(1, p.size)
        assertEquals(str("https://meet.jit.si/TernBlueFox"), p["virtualLocations"]["v1"]["uri"])
        assertEquals(TRUE, p["virtualLocations"]["v1"]["features"]["video"])

        // Changed or removed: only that entry, a phone dial-in stays.
        var s = server().set(
            "virtualLocations",
            j(
                """{
                "tel": {"@type": "VirtualLocation", "uri": "tel:+3212345"},
                "vid": {"@type": "VirtualLocation", "uri": "https://meet.jit.si/Old", "features": {"video": true}}
            }""",
            ),
        )
        e = eventFromJson(s)
        assertEquals("https://meet.jit.si/Old", e.videoCall)
        assertTrue(eventPatch(s, e).isEmpty())
        e = e.copy(videoCall = "https://meet.libreit.be/New")
        p = eventPatch(s, e)
        assertEquals(str("https://meet.libreit.be/New"), p["virtualLocations/vid"]["uri"])
        e = e.copy(videoCall = "")
        assertEquals(NULL, eventPatch(s, e)["virtualLocations/vid"])

        // Only a dial-in: a new entry beside it.
        s = s.set("virtualLocations", j("""{"tel": {"@type": "VirtualLocation", "uri": "tel:+3212345"}}"""))
        e = eventFromJson(s).copy(videoCall = "https://meet.jit.si/X")
        assertEquals(str("https://meet.jit.si/X"), eventPatch(s, e)["virtualLocations/tern-video"]["uri"])

        // Not https: never written.
        e = eventFromJson(server()).copy(videoCall = "javascript:alert(1)")
        assertTrue(eventPatch(server(), e).isEmpty())
        var card = cardForNewEvent(e, "cal", null)
        assertNull(card["virtualLocations"])
        e = e.copy(videoCall = "https://meet.jit.si/Y")
        card = cardForNewEvent(e, "cal", null)
        assertEquals(str("https://meet.jit.si/Y"), card["virtualLocations"]["v1"]["uri"])
    }
}
