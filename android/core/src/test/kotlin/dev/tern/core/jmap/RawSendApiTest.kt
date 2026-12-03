package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RawSendApiTest {
    private val boxes = """[["Mailbox/get", {"accountId":"a","state":"m1","list":[
        {"id":"dr","name":"Drafts","role":"drafts"},{"id":"se","name":"Sent","role":"sent"}]}, "c0"]]"""

    @Test
    fun importsSubmitsAndMovesToSent() = runBlocking {
        MockJmapExtras("\"urn:ietf:params:jmap:submission\": {}").use { m ->
            m.client.connect()
            m.reply(boxes)
            m.reply(boxes)
            m.json("""{"accountId":"a","blobId":"B1","type":"message/rfc822","size":5}""")
            m.reply(
                """[["Email/import", {"accountId":"a","created":{"msg":{"id":"E1","threadId":"T1","blobId":"B2"}}}, "c0"],
                ["EmailSubmission/set", {"accountId":"a","created":{"send":{"id":"S1"}}}, "c1"],
                ["Email/set", {"accountId":"a","updated":{"E1":null}}, "c1"],
                ["Email/set", {"accountId":"a","destroyed":["old"]}, "c2"]]""",
            )
            val s = m.client.sendRaw("hello".toByteArray(), "alice@tern.test", listOf("bob@tern.test", "carol@tern.test"), "id1", "old", Hold.For(10))
            assertEquals(Submitted("E1", "T1", "S1"), s)
            val reqs = List(5) { m.take() }
            val upload = reqs.first { it.url.encodedPath.startsWith("/upload/") }
            assertEquals("message/rfc822", upload.headers["Content-Type"]?.substringBefore(';'))
            val api = TernJson.parseToJsonElement(reqs.last().body!!.utf8()).obj()!!["methodCalls"]!!.jsonArray
            val imp = m.args("Email/import", 0, api).o("emails")!!.o("msg")!!
            assertEquals("B1", imp.s("blobId"))
            assertEquals(JsonPrimitive(true), imp.o("mailboxIds")!!["dr"])
            val sub = m.args("EmailSubmission/set", 1, api)
            val env = sub.o("create")!!.o("send")!!.o("envelope")!!
            assertEquals("10", env.o("mailFrom")!!.o("parameters")!!.s("HOLDFOR"))
            assertEquals(2, env["rcptTo"]!!.jsonArray.size)
            val upd = sub.o("onSuccessUpdateEmail")!!.o("#send")!!
            assertEquals(JsonNull, upd["mailboxIds/dr"])
            assertEquals(JsonPrimitive(true), upd["mailboxIds/se"])
            assertEquals(listOf("old"), JRaw.strings(m.args("Email/set", 2, api)["destroy"]))
        }
    }

    @Test
    fun refusedImportsAreReported() = runBlocking {
        MockJmapExtras("\"urn:ietf:params:jmap:submission\": {}").use { m ->
            m.client.connect()
            m.reply(boxes)
            m.reply(boxes)
            m.json("""{"accountId":"a","blobId":"B1","type":"message/rfc822","size":5}""")
            m.reply(
                """[["Email/import", {"accountId":"a","notCreated":{"msg":{"type":"invalidEmail","description":"bad"}}}, "c0"],
                ["error", {"type":"invalidResultReference"}, "c1"]]""",
            )
            val e = assertFailsWith<JmapException.Rejected> {
                m.client.sendRaw("x".toByteArray(), "alice@tern.test", listOf("b@tern.test"), "id1", null, Hold.Now)
            }
            assertEquals("bad", e.description)
        }
    }
}
