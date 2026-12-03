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

class LaterApiTest {
    @Test
    fun keywordTimes() {
        assertEquals(1_800_000_000L, snoozeUntil("\$Snoozed-1800000000"))
        assertNull(snoozeUntil("\$snoozed-"))
        assertEquals(5L, followUpDue("\$followup-5"))
        assertNull(followUpDue("\$followup"))
        assertEquals(1_795_651_200L, JRaw.parseUtc("2026-11-26T00:00:00Z"))
        assertEquals(0L, JRaw.parseUtc("garbage"))
    }

    @Test
    fun dueMailMovesOn() = runBlocking {
        MockJmapExtras("\"urn:ietf:params:jmap:submission\": {}").use { m ->
            m.reply(
                """[["Mailbox/get", {"accountId":"a","list":[
                {"id":"in","name":"Inbox","role":"inbox","totalEmails":3},
                {"id":"sent","name":"Sent","role":"sent","totalEmails":1},
                {"id":"sch","name":"Scheduled","role":"scheduled","totalEmails":2},
                {"id":"snz","name":"Snoozed","role":"snoozed","totalEmails":2}]}, "c0"]]""",
            )
            m.reply("""[["Email/query", {"accountId":"a","ids":["s1","s2","s3"]}, "c0"]]""")
            m.reply(
                """[["EmailSubmission/query", {"accountId":"a","ids":["x1","x2"]}, "c0"],
                ["EmailSubmission/get", {"accountId":"a","list":[
                  {"id":"x1","emailId":"s1","undoStatus":"final"},{"id":"x2","emailId":"s2","undoStatus":"pending"}]}, "c1"]]""",
            )
            m.reply("""[["Mailbox/get", {"accountId":"a","list":[{"id":"sent","name":"Sent","role":"sent"}]}, "c0"]]""")
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["z1","z2"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[
                  {"id":"z1","keywords":{"${'$'}snoozed-100":true,"${'$'}snoozed-50":true}},
                  {"id":"z2","keywords":{"${'$'}snoozed-999999":true}}]}, "c1"]]""",
            )
            m.reply("""[["Mailbox/get", {"accountId":"a","list":[{"id":"in","name":"Inbox","role":"inbox"}]}, "c0"]]""")
            m.reply("""[["Email/set", {"accountId":"a","updated":{"s1":null,"z1":null}}, "c0"]]""")
            assertEquals(2, m.client.moveDueMail(now = 200))
            repeat(6) { m.calls() }
            val update = m.args("Email/set").o("update")!!
            assertEquals(setOf("s1", "z1"), update.keys)
            assertEquals(JsonPrimitive(true), update.o("s1")!!.o("mailboxIds")!!["sent"])
            val z1 = update.o("z1")!!
            assertEquals(JsonPrimitive(true), z1.o("mailboxIds")!!["in"])
            assertEquals(JsonNull, z1["keywords/\$snoozed-100"])
            assertEquals(JsonNull, z1["keywords/\$snoozed-50"])
            assertEquals(JsonNull, z1["keywords/\$seen"])
        }
    }

    @Test
    fun cancellingWhatAlreadyLeftFails() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["EmailSubmission/set", {"accountId":"a","notUpdated":{"x1":{"type":"cannotUnsend"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.cancelSend("e1", "x1") }
            assertEquals("it has already been sent", e.description)
            assertEquals("canceled", m.args("EmailSubmission/set").o("update")!!.o("x1")!!.s("undoStatus"))
        }
    }

    @Test
    fun followUpsComeBackToTheInbox() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["Email/get", {"accountId":"a","list":[{"id":"e1","keywords":{"${'$'}seen":true,"${'$'}followup-100":true}}]}, "c0"]]""")
            m.reply("""[["Mailbox/get", {"accountId":"a","list":[{"id":"in","name":"Inbox","role":"inbox"}]}, "c0"]]""")
            m.reply("""[["Email/set", {"accountId":"a","updated":{"e1":null}}, "c0"]]""")
            assertTrue(m.client.finishFollowUp("e1", now = 150, backToInbox = true))
            m.calls()
            m.calls()
            val patch = m.args("Email/set").o("update")!!.o("e1")!!
            assertEquals(JsonNull, patch["keywords/\$followup-100"])
            assertEquals(JsonPrimitive(true), patch["mailboxIds/in"])
            assertEquals(JsonPrimitive(true), patch["keywords/\$followup"])
            // Not due yet.
            m.reply("""[["Email/get", {"accountId":"a","list":[{"id":"e1","keywords":{"${'$'}followup-500":true}}]}, "c0"]]""")
            assertFalse(m.client.finishFollowUp("e1", now = 150, backToInbox = true))
        }
    }

    @Test
    fun maxDelayedSendComesFromTheSession() = runBlocking {
        MockJmapExtras(accountCapabilities = "\"urn:ietf:params:jmap:submission\": {\"maxDelayedSend\": 2592000, \"submissionExtensions\": {\"FUTURERELEASE\": []}}").use { m ->
            m.session()
            assertEquals(2_592_000L, m.client.maxDelayedSend())
        }
    }
}

class CleanupApiTest {
    private fun mail(id: String, from: String, at: String, seen: Boolean, list: Boolean) = obj(
        """{"id": "$id", "from": [{"name": "N", "email": "$from"}], "receivedAt": "$at",
        "keywords": ${if (seen) "{\"\$seen\": true}" else "{}"},
        "header:List-Unsubscribe:asURLs": ${if (list) "[\"https://x/u\"]" else "null"}}""",
    )

    @Test
    fun sendersAreCountedNewestFirst() {
        val stats = tallySenders(
            listOf(
                mail("3", "News@Shop.example", "2026-11-26T08:00:00Z", false, true),
                mail("2", "carol@x.example", "2026-11-25T08:00:00Z", true, false),
                mail("1", "news@shop.example", "2026-11-20T08:00:00Z", true, true),
            ),
        )
        assertEquals(2, stats.size)
        assertEquals("news@shop.example", stats[0].email)
        assertEquals(Triple(2, 1, "3"), Triple(stats[0].count, stats[0].unread, stats[0].newestId))
        assertTrue(stats[0].list && !stats[1].list)
        assertEquals(1_795_651_200L + 8 * 3600, stats[0].newestAt)
    }

    @Test
    fun biggestMessages() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["a","b"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[
                  {"id":"a","threadId":"t","subject":"Small","size":10,"mailboxIds":{"in":true},"from":[{"name":" ","email":"x@y"}],"attachments":[]},
                  {"id":"b","threadId":"t2","subject":"Big","size":900,"mailboxIds":{"in":true,"old":false},
                   "attachments":[{"name":"a.zip","type":"application/zip","size":100},{"name":"b.pdf","size":700}]}]}, "c1"]]""",
            )
            val big = m.client.largestEmails(150)
            assertEquals(listOf("b", "a"), big.map { it.id })
            assertEquals(listOf("in"), big[0].mailboxIds)
            assertEquals(listOf(700L, 100L), big[0].attachments.map { it.size })
            assertEquals("application/octet-stream", big[0].attachments[0].mimeType)
            assertNull(big[1].fromName)
            val q = m.args("Email/query")
            assertEquals("size", q.a("sort")!![0].obj()!!.s("property"))
            assertEquals(150L, q.l("limit"))
        }
    }

    @Test
    fun theirTimeZone() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["a","b"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"a","from":[{"email":"other@x"}],"sentAt":"x"},
                  {"id":"b","from":[{"email":"Ann@X.org"}],"sentAt":"2026-11-26T09:00:00-05:00"}]}, "c1"]]""",
            )
            assertEquals("2026-11-26T09:00:00-05:00", m.client.lastSentAt(" ann@x.org"))
        }
    }
}

class AttachmentsApiTest {
    @Test
    fun keepsFilesAndSkipsLogos() {
        val list = listOf(
            obj(
                """{"id": "e2", "threadId": "t2", "mailboxIds": {"inbox": true},
                "from": [{"name": "Carol", "email": "carol@x.org"}], "subject": "Report", "receivedAt": "2026-11-20T10:00:00Z",
                "attachments": [
                  {"partId": "2", "blobId": "b1", "size": 52000, "name": "report.pdf", "type": "application/pdf", "disposition": "attachment", "cid": null},
                  {"partId": "3", "blobId": "b2", "size": 3000, "name": "logo.png", "type": "image/png", "disposition": "inline", "cid": "logo@x"},
                  {"partId": "4", "blobId": "b3", "size": 80000, "name": null, "type": "image/jpeg", "disposition": "attachment", "cid": null}]}""",
            ),
            obj(
                """{"id": "e1", "threadId": "t1", "mailboxIds": {"inbox": true}, "from": [], "subject": "Only a logo",
                "receivedAt": "2026-11-19T10:00:00Z",
                "attachments": [{"partId": "2", "blobId": "b9", "size": 900, "type": "image/gif", "cid": "s@x"}]}""",
            ),
        )
        val (emails, items) = pageFromEmails(listOf("e2", "e1", "gone"), list)
        assertEquals(listOf("e2" to 1_795_168_800L, "e1" to 1_795_082_400L), emails)
        assertEquals(2, items.size)
        assertEquals("report.pdf", items[0].name)
        assertEquals(AttachmentKind.PDF, items[0].kind)
        assertEquals("carol@x.org", items[0].from!!.email)
        assertEquals(listOf("inbox"), items[0].mailboxIds)
        assertEquals(null to AttachmentKind.IMAGE, items[1].name to items[1].kind)
    }

    @Test
    fun kindsAndDecoration() {
        assertEquals(AttachmentKind.SPREADSHEET, classifyAttachment("application/octet-stream", "Budget.XLSX"))
        assertEquals(AttachmentKind.DOCUMENT, classifyAttachment("application/vnd.openxmlformats-officedocument.wordprocessingml.document", null))
        assertEquals(AttachmentKind.ARCHIVE, classifyAttachment("application/zip; name=x", null))
        assertEquals(AttachmentKind.OTHER, classifyAttachment("application/octet-stream", "noext"))
        assertTrue(isInlineDecoration("message/delivery-status", 10, null, null))
        assertFalse(isInlineDecoration("image/jpeg", 50_000, "c@x", "attachment"))
        assertTrue(isInlineDecoration("image/jpeg", 5_000, "c@x", "attachment"))
    }

    @Test
    fun utcDates() {
        assertEquals("1970-01-01T00:00:00Z", utcDate(0))
        assertEquals("2026-11-27T12:50:29Z", utcDate(1_795_783_829))
        assertEquals("2000-02-29T00:00:00Z", utcDate(951_782_400))
    }

    @Test
    fun pagesAndCandidates() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["e1"],"total":41}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"e1","threadId":"t","receivedAt":"2026-11-20T10:00:00Z",
                  "attachments":[{"partId":"2","blobId":"b","size":5,"name":"x.pdf","type":"application/pdf"}]}]}, "c1"]]""",
            )
            val page = m.client.attachmentPage(listOf("trash", "junk"), 100, 100)
            assertEquals(41, page.total)
            assertEquals("x.pdf", page.items.single().name)
            var cs = m.calls()
            val q = m.args("Email/query", 0, cs)
            assertEquals(JsonPrimitive(true), q["calculateTotal"])
            assertEquals(listOf("trash", "junk"), JRaw.strings(q.o("filter")!!["inMailboxOtherThan"]))
            assertEquals(7, m.args("Email/get", 1, cs).a("bodyProperties")!!.size)

            m.reply(
                """[["Email/query", {"accountId":"a","ids":["i1"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"i1","subject":"Factuur","receivedAt":"2026-11-27T12:50:29Z",
                  "keywords":{"${'$'}tern-invoice":true},"attachments":[{"blobId":"p","type":"application/pdf","name":"f.pdf","size":9}]}]}, "c1"]]""",
            )
            val inv = m.client.invoiceCandidates(emptyList(), 1_795_783_829, 50).single()
            assertTrue(inv.done)
            assertEquals(InvoiceAttachment("p", "application/pdf", "f.pdf", 9), inv.attachments.single())
            cs = m.calls()
            val filter = m.args("Email/query", 0, cs).o("filter")!!
            assertEquals("2026-11-27T12:50:29Z", filter.s("after"))
            assertFalse(filter.containsKey("inMailboxOtherThan"))

            m.reply(
                """[["Email/query", {"accountId":"a","ids":["o1"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"o1","threadId":"t","subject":"Your order","mailboxIds":{"in":true},
                  "htmlBody":[{"partId":"1","type":"text/html"},{"partId":"2","type":"text/plain"}],
                  "bodyValues":{"1":{"value":"<p>A</p>"},"2":{"value":"B"}}}]}, "c1"]]""",
            )
            val order = m.client.orderCandidates(listOf("trash"), 0, 20).single()
            assertEquals("<p>A</p>", order.html)
            cs = m.calls()
            val conds = m.args("Email/query", 0, cs).o("filter")!!.a("conditions")!!
            assertEquals(3, conds.size)
            assertEquals(ORDER_WORDS.size, conds[0].obj()!!.a("conditions")!!.size)
            assertEquals(JsonPrimitive(400_000), m.args("Email/get", 1, cs)["maxBodyValueBytes"])
        }
    }
}
