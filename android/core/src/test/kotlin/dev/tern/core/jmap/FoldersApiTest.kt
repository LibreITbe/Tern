package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FoldersApiTest {
    @Test
    fun createRenameAndRefusals() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Mailbox/set", {"accountId":"a","created":{"n":{"id":"m9"}}}, "c0"]]""")
            assertEquals("m9", m.client.createMailbox(null, "Projects"))
            val create = m.args("Mailbox/set")
            assertEquals("a", create.s("accountId"))
            val n = create.o("create")!!.o("n")!!
            assertEquals(JsonPrimitive("Projects"), n["name"])
            assertEquals(JsonNull, n["parentId"])

            m.reply("""[["Mailbox/set", {"accountId":"a","notDestroyed":{"m9":{"type":"mailboxHasEmail"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.destroyMailboxes(listOf("m9"), false) }
            assertEquals("mailboxHasEmail", e.type)
            assertEquals("the folder isn't empty", e.description)
            val destroy = m.args("Mailbox/set")
            assertEquals(JsonPrimitive(false), destroy["onDestroyRemoveEmails"])

            m.reply("""[["Mailbox/set", {"accountId":"a","notUpdated":{"m9":{"type":"invalidProperties","description":"bad"}}}, "c0"]]""")
            val r = assertFailsWith<JmapException.Rejected> { m.client.renameMailbox("m9", "x") }
            assertEquals("could not change the folder: invalidProperties: bad", r.description)
        }
    }

    @Test
    fun markAllAsReadPagesUntilNothingIsLeft() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Email/query", {"accountId":"a","ids":["e1","e2"]}, "c0"]]""")
            m.reply("""[["Email/set", {"accountId":"a","updated":{"e1":null,"e2":null}}, "c0"]]""")
            m.reply("""[["Email/query", {"accountId":"a","ids":[]}, "c0"]]""")
            assertEquals(2, m.client.markMailboxRead("inbox"))
            val q = m.args("Email/query")
            assertEquals("\$seen", q.o("filter")!!.s("notKeyword"))
            assertEquals(500L, q.l("limit"))
            val set = m.args("Email/set").o("update")!!
            assertEquals(JsonPrimitive(true), set.o("e1")!!["keywords/\$seen"])
        }
    }

    @Test
    fun markAllAsReadStopsWhenEverythingIsRefused() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Email/query", {"accountId":"a","ids":["e1"]}, "c0"]]""")
            m.reply("""[["Email/set", {"accountId":"a","notUpdated":{"e1":{"type":"forbidden"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.markMailboxRead("inbox") }
            assertEquals("could not mark the mail as read: forbidden", e.description)
        }
    }
}

class IdentitiesApiTest {
    @Test
    fun identitiesReadReplyToAndBcc() {
        val v = TernJson.parseToJsonElement(
            """{"id": "d", "name": "Alias", "email": "a@x", "replyTo": [{"name": null, "email": "r@x"}],
               "bcc": null, "textSignature": "", "htmlSignature": "", "mayDelete": true}""",
        ).obj()!!
        val i = parseIdentity(v)!!
        assertEquals(listOf(dev.tern.core.model.Address(null, "r@x")), i.replyTo)
        assertEquals(emptyList(), i.bcc)
        assertEquals(true, i.mayDelete)
        assertEquals(JsonNull, identityAddressJson(emptyList()))
    }

    @Test
    fun createAndRefusal() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Identity/set", {"accountId":"a","created":{"i":{"id":"id7"}}}, "c0"]]""")
            val id = m.client.saveIdentity(
                IdentityEdit(name = " Alice ", email = " alice+x@tern.test ", bcc = listOf(dev.tern.core.model.Address("Archive", "arch@tern.test"))),
            )
            assertEquals("id7", id)
            val i = m.args("Identity/set").o("create")!!.o("i")!!
            assertEquals("Alice", i.s("name"))
            assertEquals("alice+x@tern.test", i.s("email"))
            assertEquals(JsonNull, i["replyTo"])
            assertEquals("arch@tern.test", i.a("bcc")!![0].obj()!!.s("email"))

            m.reply(
                """[["Identity/set", {"accountId":"a","notCreated":{"i":{"type":"invalidProperties",
                "description":"E-mail address not configured for this account."}}}, "c0"]]""",
            )
            val e = assertFailsWith<JmapException.Rejected> { m.client.saveIdentity(IdentityEdit(name = "x", email = "other@else.example")) }
            assertEquals("the identity couldn't be created: E-mail address not configured for this account.", e.description)
        }
    }

    @Test
    fun deleting() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Identity/set", {"accountId":"a","destroyed":["id7"]}, "c0"]]""")
            m.client.deleteIdentity("id7")
            m.take() // session
            val body = TernJson.parseToJsonElement(m.take().body!!.utf8()).obj()!!
            assertEquals(
                listOf("urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail", "urn:ietf:params:jmap:submission"),
                body.a("using")!!.map { it.str() },
            )
            assertEquals("id7", body.a("methodCalls")!![0].arr()!![1].obj()!!.a("destroy")!![0].str())
        }
    }
}
