package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CalendarApiTest {
    private val caps = "\"urn:ietf:params:jmap:calendars\": {}"

    @Test
    fun changesMergeAndFetch() = runBlocking {
        MockJmapExtras(caps).use { m ->
            m.client.connect()
            m.take()
            m.reply("""[["CalendarEvent/changes", {"accountId":"a","oldState":"1","newState":"2","created":["e1"],"updated":["e2"],"destroyed":["e3"],"hasMoreChanges":true}, "c0"]]""")
            m.reply("""[["CalendarEvent/changes", {"accountId":"a","oldState":"2","newState":"3","created":[],"updated":[],"destroyed":["e2"],"hasMoreChanges":false}, "c0"]]""")
            m.reply("""[["CalendarEvent/get", {"accountId":"a","state":"3","list":[{"id":"e1","title":"x"}]}, "c0"]]""")
            val ch = m.client.eventChanges("1")
            assertEquals("3", ch.newState)
            assertEquals(listOf("e1"), ch.changed.map { it.s("id") })
            assertEquals(listOf("e3", "e2"), ch.destroyed)
            assertEquals("1", m.args("CalendarEvent/changes").s("sinceState"))
            m.args("CalendarEvent/changes")
            assertEquals(listOf("e1"), JRaw.strings(m.args("CalendarEvent/get")["ids"]))
        }
    }

    @Test
    fun lostStateAndSetErrors() = runBlocking {
        MockJmapExtras(caps).use { m ->
            m.reply("""[["error", {"type":"cannotCalculateChanges"}, "c0"]]""")
            assertFailsWith<CannotCalculateChanges> { m.client.eventChanges("old") }
            m.reply("""[["CalendarEvent/set", {"accountId":"a","notUpdated":{"e1":{"type":"forbidden","description":"no"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.updateEvent("e1", jsonOf("title" to "y"), true) }
            assertEquals("forbidden", e.type)
            m.calls()
            val set = m.args("CalendarEvent/set")
            assertEquals(JsonPrimitive(true), set["sendSchedulingMessages"])
        }
    }

    @Test
    fun batchReportsTakenUids() = runBlocking {
        MockJmapExtras(caps).use { m ->
            m.reply("""[["CalendarEvent/set", {"accountId":"a","created":{"i0":{"id":"n"}},"notCreated":{"i1":{"type":"invalidProperties","description":"An event with UID x already exists"}}}, "c0"]]""")
            val b = m.client.applyEvents(listOf(jsonOf("title" to "a"), jsonOf("title" to "b")), emptyList(), emptyList())
            assertEquals(1, b.created)
            assertEquals(listOf(1), b.uidTaken)
        }
    }
}
