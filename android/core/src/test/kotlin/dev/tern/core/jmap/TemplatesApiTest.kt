package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TemplatesApiTest {
    private fun obj(s: String) = TernJson.parseToJsonElement(s).obj()!!

    @Test
    fun bodiesBecomeHtml() {
        assertEquals(
            "<p>Hi</p>",
            templateBodyHtml(obj("""{"htmlBody": [{"partId": "1", "type": "text/html"}], "bodyValues": {"1": {"value": "<p>Hi</p>"}}}""")),
        )
        assertEquals(
            "<p>a &lt;b&gt;<br>c</p><p>d</p>",
            templateBodyHtml(obj("""{"htmlBody": [{"partId": "1", "type": "text/plain"}], "bodyValues": {"1": {"value": "a <b>\nc\n\nd"}}}""")),
        )
        assertEquals(
            "<p>x</p>",
            templateBodyHtml(obj("""{"textBody": [{"partId": "2", "type": "text/plain"}], "bodyValues": {"2": {"value": "x"}}}""")),
        )
    }

    @Test
    fun listingAndSaving() = runBlocking {
        MockJmapExtras().use { m ->
            val boxes = """[["Mailbox/get", {"accountId":"a","list":[{"id":"t1","name":"templates","parentId":null,"role":null}]}, "c0"]]"""
            m.reply(boxes)
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["x","y"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[
                  {"id":"x","subject":" Thanks ","htmlBody":[{"partId":"1","type":"text/html"}],"bodyValues":{"1":{"value":"<p>T</p>"}}},
                  {"id":"y","subject":"ack","textBody":[{"partId":"1","type":"text/plain"}],"bodyValues":{"1":{"value":"ok"}}}]}, "c1"]]""",
            )
            val list = m.client.templates()
            assertEquals(listOf("ack", "Thanks"), list.map { it.name })
            m.calls() // Mailbox/get
            val cs = m.calls()
            assertEquals("t1", m.args("Email/query", 0, cs).o("filter")!!.s("inMailbox"))
            assertEquals(JsonPrimitive(true), m.args("Email/get", 1, cs)["fetchHTMLBodyValues"])

            m.reply(boxes)
            m.reply("""[["Email/set", {"accountId":"a","created":{"t":{"id":"z"}},"destroyed":["x"]}, "c0"]]""")
            val t = m.client.saveTemplate("Thanks", "<p>Thanks!</p>", listOf("x"))
            assertEquals("z", t.id)
            m.calls()
            val set = m.args("Email/set")
            val c = set.o("create")!!.o("t")!!
            assertEquals(JsonPrimitive(true), c.o("mailboxIds")!!["t1"])
            assertEquals(JsonPrimitive(true), c.o("keywords")!!["\$seen"])
            assertEquals("<p>Thanks!</p>", c.o("bodyValues")!!.o("html")!!.s("value"))
            assertEquals("x", set.a("destroy")!![0].str())
        }
    }

    @Test
    fun noFolderMeansNoTemplates() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Mailbox/get", {"accountId":"a","list":[{"id":"i","name":"Inbox","role":"inbox"}]}, "c0"]]""")
            assertEquals(emptyList(), m.client.templates())
            m.reply("""[["Mailbox/get", {"accountId":"a","list":[]}, "c0"]]""")
            m.reply("""[["Mailbox/set", {"accountId":"a","notCreated":{"tpl":{"type":"alreadyExists","existingId":"t5"}}}, "c0"]]""")
            assertEquals("t5", m.client.templatesMailbox(create = true))
            m.reply("""[["Email/set", {"accountId":"a","notDestroyed":{"gone":{"type":"notFound"}}}, "c0"]]""")
            assertNull(m.client.deleteTemplate("gone").let { null })
        }
    }
}
