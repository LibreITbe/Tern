package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ContactsApiTest {
    private fun obj(s: String) = TernJson.parseToJsonElement(s).obj()!!

    @Test
    fun changesFoldAndFetch() = runBlocking {
        MockJmapExtras(capabilities = "\"urn:ietf:params:jmap:contacts\": {}").use { m ->
            m.client.connect()
            assertTrue(m.client.supportsContacts())
            m.reply("""[["ContactCard/changes", {"accountId":"a","oldState":"1","newState":"2","hasMoreChanges":true,"created":["x"],"updated":[],"destroyed":["y"]}, "c0"]]""")
            m.reply("""[["ContactCard/changes", {"accountId":"a","oldState":"2","newState":"3","hasMoreChanges":false,"created":[],"updated":["y"],"destroyed":["x"]}, "c0"]]""")
            m.reply("""[["ContactCard/get", {"accountId":"a","state":"3","list":[{"id":"y","uid":"u"}]}, "c0"]]""")
            val ch = m.client.cardChanges("1")
            assertEquals("3", ch.newState)
            assertEquals(listOf("y"), ch.changed.map { it.s("id") })
            assertEquals(listOf("x"), ch.destroyed)
            m.calls(); m.calls()
            assertEquals(listOf("y"), m.args("ContactCard/get").a("ids")?.map { it.str() })

            m.reply("""[["error", {"type":"cannotCalculateChanges"}, "c0"]]""")
            assertFailsWith<CannotCalculateChanges> { m.client.cardChanges("old") }
            m.calls()
        }
    }

    @Test
    fun setReportsCreatedAndFailed() = runBlocking {
        MockJmapExtras(capabilities = "\"urn:ietf:params:jmap:contacts\": {}").use { m ->
            m.client.connect()
            m.reply(
                """[["ContactCard/set", {"accountId":"a","created":{"n0":{"id":"c9"}},
                "notUpdated":{"c1":{"type":"invalidPatch","description":"bad"}},
                "notDestroyed":{"c2":{"type":"notFound"}}}, "c0"]]""",
            )
            val r = m.client.setCards(CardSet(listOf("n0" to obj("""{"name":{"full":"A"}}""")), listOf("c1" to obj("{}")), listOf("c2")))
            assertEquals("c9", r.created["n0"]!!.s("id"))
            assertEquals("A", r.created["n0"]!!.o("name")!!.s("full"))
            assertEquals(mapOf("c1" to "invalidPatch: bad"), r.failed)
            val args = m.args("ContactCard/set")
            assertEquals(listOf("c2"), args.a("destroy")?.map { it.str() })
        }
    }
}
