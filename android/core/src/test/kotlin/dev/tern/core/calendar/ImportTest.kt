package dev.tern.core.calendar

import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportTest {
    /** What Stalwart's CalendarEvent/parse returns for a recurring event. */
    private fun parsed() = j(
        """{
        "@type": "Event", "uid": "standup@test", "title": "Standup",
        "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam", "duration": "PT15M",
        "updated": "2026-01-01T00:00:00Z", "version": "2.0",
        "recurrenceRule": {"frequency": "daily", "count": 10},
        "iCalendar": {"name": "vevent"},
        "id": null, "baseEventId": null, "calendarIds": null, "isDraft": null, "isOrigin": null
    }""",
    )

    @Test
    fun parsedEventsAreMadeReadyToCreate() {
        val v = normalizeParsed(parsed())
        assertEquals(
            j(
                """{
            "@type": "Event", "uid": "standup@test", "title": "Standup",
            "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam", "duration": "PT15M",
            "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "daily", "count": 10}]
        }""",
            ),
            v,
        )
        // No UID: one made from the content, the same every time.
        val a = normalizeParsed(j("""{"title": "x", "start": "2026-01-01T00:00:00"}"""))
        val b = normalizeParsed(j("""{"title": "x", "start": "2026-01-01T00:00:00"}"""))
        assertTrue(a["uid"].asString().startsWith("tern-"))
        assertEquals(a["uid"], b["uid"])
    }

    private fun kotlinx.serialization.json.JsonElement?.asString() = (this as kotlinx.serialization.json.JsonPrimitive).content

    @Test
    fun replacingAnEventSetsAndRemovesContentOnly() {
        val server = j(
            """{
            "id": "e1", "uid": "standup@test", "calendarIds": {"c": true}, "@type": "Event",
            "title": "Old", "start": "2026-12-01T09:00:00", "timeZone": "Europe/Amsterdam",
            "duration": "PT15M", "recurrenceRule": {"frequency": "daily", "count": 10},
            "description": "gone", "created": "x", "updated": "y", "isOrigin": true,
            "useDefaultAlerts": false
        }""",
        )
        val new = normalizeParsed(parsed())
        val p = replacePatch(server, new)
        assertEquals(str("Standup"), p["title"])
        assertEquals(NULL, p["description"])
        assertEquals(NULL, p["recurrenceRule"])
        assertTrue(p["recurrenceRules"] is JsonArray)
        assertTrue("start" !in p && "calendarIds" !in p)
        assertTrue("useDefaultAlerts" !in p && "updated" !in p)
        // Same content (server additions ignored): nothing to do.
        val same = new.set("id", str("e1")).set("updated", str("2026-11-26T11:49:21Z"))
            .set("calendarIds", j("""{"c": true}""")).set("isOrigin", j("false"))
        assertTrue(replacePatch(same, new).isEmpty())
    }

    private fun ev(id: String, uid: String, cal: String, title: String) = j(
        """{"id": "$id", "uid": "$uid", "calendarIds": {"$cal": true}, "@type": "Event", "title": "$title",
           "start": "2026-12-01T09:00:00", "duration": "PT1H"}""",
    )

    private fun new(uid: String, title: String) = j(
        """{"uid": "$uid", "@type": "Event", "title": "$title", "start": "2026-12-01T09:00:00", "duration": "PT1H"}""",
    )

    @Test
    fun importUpdatesByUidAnywhereAndCreatesTheRest() {
        val existing = listOf(ev("1", "a", "home", "A"), ev("2", "b", "work", "B"))
        val parsed = listOf(new("a", "A"), new("b", "B2"), new("c", "C"), new("c", "C again"))
        val plan = planImport(existing, parsed, "home", PlanMode.IMPORT)
        assertEquals(1, plan.unchanged)
        assertEquals(1, plan.update.size)
        assertEquals("2", plan.update[0].first, "updated where it is")
        assertEquals(1, plan.create.size)
        assertEquals(j("""{"home": true}"""), plan.create[0]["calendarIds"])
        assertEquals(1, plan.skipped)
        assertTrue(plan.destroy.isEmpty())
    }

    @Test
    fun feedRefreshReplacesChangedDeletesVanishedAndSkipsForeignUids() {
        val existing = listOf(
            ev("1", "a", "feed", "A"),
            ev("2", "b", "feed", "B"),
            ev("3", "gone", "feed", "Gone"),
            ev("4", "mine", "home", "Mine"),
        )
        val parsed = listOf(new("a", "A"), new("b", "B changed"), new("n", "New"), new("mine", "Mine"))
        val plan = planImport(existing, parsed, "feed", PlanMode.FEED)
        assertEquals(1, plan.unchanged)
        assertEquals(1, plan.update.size)
        assertEquals("2", plan.update[0].first)
        assertEquals(1, plan.create.size)
        assertEquals(str("n"), plan.create[0]["uid"])
        assertEquals(1, plan.skipped, "the UID belongs to another calendar")
        assertEquals(listOf("3"), plan.destroy)
    }

    @Test
    fun feedUrls() {
        assertEquals("https://example.com/cal.ics", feedUrl(" webcal://example.com/cal.ics ").getOrThrow())
        assertEquals("https://Example.com/a?b=c", feedUrl("WEBCALS://Example.com/a?b=c").getOrThrow())
        assertEquals("https://x.org", feedUrl("https://x.org").getOrThrow())
        assertEquals("http://127.0.0.1:8080/f.ics", feedUrl("http://127.0.0.1:8080/f.ics").getOrThrow())
        assertTrue(feedUrl("http://example.com/f.ics").isFailure)
        assertTrue(feedUrl("ftp://example.com/f.ics").isFailure)
        assertTrue(feedUrl("https://user:pw@example.com/").isFailure)
        assertTrue(feedUrl("https:///nohost").isFailure)
        assertTrue(feedUrl("https://a b").isFailure)
        assertTrue(feedUrl("").isFailure)
        assertFalse(feedUrl("https://x.org").isFailure)
    }

    @Test
    fun subscriptionDescriptions() {
        val d = feedDescription("https://example.com/h.ics")
        assertEquals("Subscribed calendar: https://example.com/h.ics", d)
        assertEquals("https://example.com/h.ics", subscriptionUrl(d))
        assertNull(subscriptionUrl("My calendar"))
        assertNull(subscriptionUrl(null))
        assertNull(subscriptionUrl("Subscribed calendar: ftp://x"))
    }
}
