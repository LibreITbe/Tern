package dev.tern.core.jmap

import dev.tern.core.filters.Filters
import dev.tern.core.filters.Screener
import dev.tern.core.filters.Vacation
import dev.tern.core.filters.sieveScript
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FiltersApiTest {
    private val sieveCaps = "\"urn:ietf:params:jmap:sieve\": {}, \"urn:ietf:params:jmap:vacationresponse\": {}"

    @Test
    fun vacationIsReadAsDays() {
        val v = vacationFrom(
            TernJson.parseToJsonElement(
                """{"id":"singleton","isEnabled":true,"fromDate":"2026-12-20T00:00:00Z","toDate":null,"subject":"Away","textBody":"Back soon"}""",
            ).jsonObject,
        )
        assertEquals(Vacation(true, "2026-12-20", null, "Away", "Back soon"), v)
    }

    @Test
    fun savingWithTheScreenerUploadsAndActivatesTheScript() = runBlocking {
        MockJmapExtras(sieveCaps, "\"urn:ietf:params:jmap:sieve\": {\"maxSizeScript\": 524288}").use { m ->
            // Screener folder exists; no "tern" script yet.
            m.reply("""[["Mailbox/get", {"accountId":"a","list":[{"id":"inbox","name":"Inbox","role":"inbox"},{"id":"scr9","name":"Screener","parentId":null,"role":null}]}, "c0"]]""")
            m.reply("""[["SieveScript/get", {"accountId":"a","list":[{"id":"old","name":"other","blobId":"b0","isActive":true}]}, "c0"]]""")
            m.session()
            m.json("""{"accountId":"a","blobId":"Gsieve","type":"application/sieve","size":10}""")
            m.reply("""[["SieveScript/set", {"accountId":"a","created":{"t":{"id":"s1"}}}, "c0"]]""")
            val saved = m.client.saveFiltersWith(
                Filters(screener = Screener(enabled = true)), listOf("alice@tern.test"), listOf("bob@x.example"),
            )
            assertEquals("scr9", saved.screener.mailboxId)
            assertEquals("Screener", saved.screener.mailboxName)

            m.take() // session
            assertEquals("Mailbox/get", m.calls()[0].jsonArray[0].str())
            assertEquals("SieveScript/get", m.calls()[0].jsonArray[0].str())
            var upload = m.take()
            while (upload.method != "POST") upload = m.take()
            assertEquals("/upload/a/", upload.url.encodedPath)
            val script = upload.body!!.utf8()
            assertTrue(script.startsWith("# tern-filters: {"), script)
            assertTrue(script.contains("\"bob@x.example\""), "known people are in the script")
            val set = m.args("SieveScript/set")
            assertEquals(JsonPrimitive("#t"), set["onSuccessActivateScript"])
            assertEquals("tern", set.o("create")!!.o("t")!!.s("name"))
            assertEquals("Gsieve", set.o("create")!!.o("t")!!.s("blobId"))
        }
    }

    @Test
    fun withoutFiltersTheVacationResponseIsUsed() = runBlocking {
        MockJmapExtras(sieveCaps).use { m ->
            m.reply("""[["SieveScript/get", {"accountId":"a","list":[{"id":"s1","name":"tern","blobId":"b1","isActive":true}]}, "c0"]]""")
            m.session()
            m.json("""{"accountId":"a","blobId":"G2","type":"application/sieve","size":10}""")
            m.reply("""[["SieveScript/set", {"accountId":"a","updated":{"s1":null}}, "c0"]]""")
            m.reply("""[["VacationResponse/set", {"accountId":"a","updated":{"singleton":null}}, "c0"]]""")
            m.client.saveFilters(Filters(vacation = Vacation(enabled = true, fromDate = "2026-12-20", text = " Away ")), emptyList())
            m.calls() // SieveScript/get
            val set = m.args("SieveScript/set")
            assertEquals(JsonPrimitive(true), set["onSuccessDeactivateScript"])
            assertEquals("G2", set.o("update")!!.o("s1")!!.s("blobId"))
            val patch = m.args("VacationResponse/set").o("update")!!.o("singleton")!!
            assertEquals(JsonPrimitive("2026-12-20T00:00:00Z"), patch["fromDate"])
            assertEquals(JsonNull, patch["toDate"])
            assertEquals(JsonPrimitive("Away"), patch["textBody"])
            assertEquals(JsonNull, patch["subject"])
        }
    }

    @Test
    fun loadingReadsOurScriptAndOtherActiveOnes() = runBlocking {
        MockJmapExtras(sieveCaps).use { m ->
            val stored = Filters(extra = "# hi")
            m.reply(
                """[["SieveScript/get", {"accountId":"a","list":[
                {"id":"s1","name":"tern","blobId":"b1","isActive":false},
                {"id":"s2","name":"thunderbird","blobId":"b2","isActive":true}]}, "c0"]]""",
            )
            m.raw(sieveScript(stored, emptyList()))
            m.reply("""[["VacationResponse/get", {"accountId":"a","list":[{"id":"singleton","isEnabled":false,"textBody":"x"}]}, "c0"]]""")
            val state = m.client.loadFilters()
            assertEquals("# hi", state.filters.extra)
            assertEquals("x", state.filters.vacation.text, "inactive script: the server's vacation setting")
            assertEquals("thunderbird", state.otherActive)
            assertTrue(state.filtersSupported && state.vacationSupported)
        }
    }

    @Test
    fun aServerWithoutSieveRefusesRules() = runBlocking {
        MockJmapExtras().use { m ->
            val e = assertFailsWith<JmapException.Rejected> { m.client.saveFilters(Filters(extra = "keep;"), emptyList()) }
            assertEquals("this server doesn't support filters", e.description)
        }
    }

    @Test
    fun emailsFromKeepsExactSendersOnly() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["e1","e2"],"position":0}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"e1","from":[{"email":"Bob@Example.com"}]},
                {"id":"e2","from":[{"email":"bob@example.com.evil"}]}]}, "c1"]]""",
            )
            assertEquals(listOf("e1"), m.client.emailsFrom(" BOB@example.com", "inbox", unreadOnly = true))
            val cs = m.calls()
            val filter = m.args("Email/query", 0, cs).o("filter")!!
            assertEquals("bob@example.com", filter.s("from"))
            assertEquals("inbox", filter.s("inMailbox"))
            assertEquals("\$seen", filter.s("notKeyword"))
            assertEquals("c0", m.args("Email/get", 1, cs).o("#ids")!!.s("resultOf"))
            assertNull(m.server.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS), "one page")
        }
    }
}
