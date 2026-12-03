package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun obj(s: String) = TernJson.parseToJsonElement(s).obj()!!

class SharingApiTest {
    @Test
    fun rightsPerKind() {
        assertEquals(JsonPrimitive(true), Access.ORGANIZE.rights(ShareKind.MAILBOX)["mayAddItems"])
        assertEquals(JsonPrimitive(false), Access.READ.rights(ShareKind.MAILBOX)["mayAddItems"])
        assertEquals(JsonPrimitive(true), Access.ORGANIZE.rights(ShareKind.CALENDAR)["mayWriteAll"])
        assertEquals(Access.ORGANIZE, Access.fromRights(obj("""{"mayWriteAll": true}""")))
        assertEquals(Access.READ, Access.fromRights(obj("""{"mayReadItems": true}""")))
    }

    @Test
    fun lookingPeopleUpCanBeForbidden() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["error", {"type":"forbidden","description":"directory queries disabled"}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.findPrincipal("bob@tern.test") }
            assertTrue(e.description!!.startsWith("Your mail server doesn't allow looking people up"))
            m.reply("""[["Principal/query", {"accountId":"a","ids":["c"]}, "c0"]]""")
            assertEquals("c", m.client.findPrincipal(" bob@tern.test "))
        }
    }

    @Test
    fun sharesAndChanges() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Mailbox/get", {"accountId":"a","list":[{"id":"m1","shareWith":{
                "c":{"mayReadItems":true,"mayAddItems":true},"d":{"mayReadItems":true}}}]}, "c0"]]""",
            )
            m.reply("""[["error", {"type":"forbidden"}, "c0"]]""")
            val shares = m.client.mailboxShares("m1")
            assertEquals(listOf(Share("c", "c", Access.ORGANIZE), Share("d", "d", Access.READ)), shares)

            m.reply("""[["Calendar/set", {"accountId":"a","updated":{"cal1":null}}, "c0"]]""")
            m.client.setShare(ShareKind.CALENDAR, "cal1", "c", null)
            m.calls()
            m.calls()
            val update = m.args("Calendar/set").o("update")!!.o("cal1")!!
            assertEquals(JsonNull, update["shareWith/c"])
        }
    }
}

class NoticesApiTest {
    @Test
    fun shareNotificationsAsStalwartSendsThem() {
        // Stalwart v1.2: a folder of support@ shared with alice (seen 2026-11-29).
        val n = parseShareNotice(
            obj(
                """{"id": "jq9n1jsepyaa", "name": "",
                "changedBy": {"principalId": "d333333", "name": "Recovery admin account", "email": "admin"},
                "created": "2026-11-29T10:44:14Z", "objectAccountId": "d", "objectId": "a", "objectType": "Mailbox",
                "oldRights": {"mayReadItems": false, "mayAddItems": false},
                "newRights": {"mayReadItems": true, "mayAddItems": true}}""",
            ),
        )!!
        assertEquals("Mailbox", n.objectType)
        assertEquals("Recovery admin account", n.by.name)
        assertTrue(!n.couldRead && n.canRead)
        assertEquals("", n.name)
        // Taken away.
        val gone = parseShareNotice(obj("""{"id": "x", "objectType": "Calendar", "oldRights": {"mayReadFreeBusy": true}, "newRights": {}}"""))!!
        assertTrue(gone.couldRead && !gone.canRead)
    }

    @Test
    fun eventNotifications() {
        val n = parseEventNotice(
            obj(
                """{"id": "b", "created": "2026-11-29T10:44:07Z",
                "changedBy": {"name": "bob@tern.test", "email": "bob@tern.test", "principalId": "c"},
                "type": "created", "calendarEventId": "ce",
                "event": {"title": "Planning session", "start": "2026-12-05T11:00:00"}}""",
            ),
        )!!
        assertEquals(EventChange.CREATED, n.change)
        assertEquals("Planning session", n.title)
        assertEquals("2026-12-05T11:00:00", n.start)
        assertEquals("bob@tern.test", n.by.email)
        assertNull(parseEventNotice(obj("""{"id": "c", "type": "other"}""")))
    }

    @Test
    fun askedOnlyWithTheCapability() = runBlocking {
        MockJmapExtras().use { m -> assertEquals(emptyList(), m.client.shareNotices()) }
        MockJmapExtras("\"urn:ietf:params:jmap:calendars\": {}").use { m ->
            m.reply("""[["CalendarEventNotification/get", {"accountId":"a","list":[{"id":"n1","type":"destroyed","event":{"title":" Lunch "}}]}, "c0"]]""")
            val list = m.client.eventNotices()
            assertEquals("Lunch", list.single().title)
            val args = m.args("CalendarEventNotification/get")
            assertEquals("a", args.s("accountId"))
            assertEquals(5, args.a("properties")!!.size)
        }
    }
}

class MdnApiTest {
    @Test
    fun sendingAReceiptMarksTheEmail() = runBlocking {
        MockJmapExtras("\"urn:ietf:params:jmap:mdn\": {}").use { m ->
            m.reply(
                """[["MDN/send", {"accountId":"a","sent":{"r":{}}}, "c0"],
                ["Email/set", {"accountId":"a","updated":{"e1":null}}, "c0"]]""",
            )
            m.client.sendReceipt("e1", "id1", "Hello")
            assertTrue(m.client.supportsMdn())
            val a = m.args("MDN/send")
            val r = a.o("send")!!.o("r")!!
            assertEquals("Read: Hello", r.s("subject"))
            assertEquals("displayed", r.o("disposition")!!.s("type"))
            assertEquals(JsonPrimitive(true), a.o("onSuccessUpdateEmail")!!.o("#r")!!["keywords/\$mdnsent"])

            m.reply("""[["MDN/send", {"accountId":"a","notSent":{"r":{"type":"forbidden","description":"nope"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.sendReceipt("e1", "id1", "Hello") }
            assertEquals("nope", e.description)
        }
    }

    @Test
    fun parsingAReceipt() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["MDN/parse", {"accountId":"a","parsed":{"b1":{"finalRecipient":"rfc822; bob@tern.test",
                "disposition":{"type":"displayed"},"originalMessageId":" <abc@x> ","subject":"Read: Hi"}},"notFound":[]}, "c0"]]""",
            )
            val r = m.client.parseReceipt("b1")!!
            assertEquals(Receipt("bob@tern.test", "displayed", "abc@x", "Read: Hi"), r)
            m.reply("""[["MDN/parse", {"accountId":"a","parsed":{},"notFound":["b2"]}, "c0"]]""")
            assertNull(m.client.parseReceipt("b2"))
            assertFalse(m.client.supportsMdn())
        }
    }
}

class BounceApiTest {
    @Test
    fun theOriginalIsFoundByItsMessageId() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["e1","e2"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"e1","threadId":"t1","messageId":["other@x"]},
                  {"id":"e2","threadId":"t2","messageId":["ABC@tern.test"]}]}, "c1"]]""",
            )
            assertEquals("e2" to "t2", m.client.findByMessageId("Hello", "abc@tern.test"))
            val cs = m.calls()
            assertEquals("Hello", m.args("Email/query", 0, cs).o("filter")!!.s("subject"))
            assertEquals(50L, m.args("Email/query", 0, cs).l("limit"))
        }
    }
}
