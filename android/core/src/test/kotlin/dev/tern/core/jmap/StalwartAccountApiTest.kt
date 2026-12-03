package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun obj(s: String) = TernJson.parseToJsonElement(s).obj()!!

class SenderListsApiTest {
    @Test
    fun stalwartForms() {
        assertEquals("ann@example.org", stalwartAddress(" Ann@Example.org "))
        assertEquals("@spam.example", stalwartAddress("@spam.example"))
        assertEquals("@spam.example", stalwartAddress("spam.example"))
        assertNull(stalwartAddress("not an address"))
    }

    @Test
    fun addingSkipsPresentEntriesAndReportsRefusals() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["x:BlockedSender/get", {"accountId":"a","list":[{"id":"b1","address":"@spam.example"}]}, "c0"]]""")
            m.reply(
                """[["x:BlockedSender/set", {"accountId":"a","created":{"s2":{"id":"b2"}},
                "notCreated":{"s3":{"type":"invalidProperties","description":"Invalid address"}}}, "c0"]]""",
            )
            val refused = m.client.addSenders(SenderList.BLOCKED, listOf("spam.example", "nope", "x@y.example", "z@q.example"))
            assertEquals(listOf("nope: not an address or domain", "z@q.example: Invalid address"), refused)
            m.calls()
            val create = m.args("x:BlockedSender/set").o("create")!!
            assertEquals(setOf("s2", "s3"), create.keys)
            assertEquals("x@y.example", create.o("s2")!!.s("address"))

            m.reply("""[["x:SafeSender/set", {"accountId":"a","notDestroyed":{"g":{"type":"notFound"}}}, "c0"]]""")
            m.client.removeSender(SenderList.SAFE, "g")
        }
    }
}

class MaskedEmailApiTest {
    @Test
    fun prefixes() {
        assertEquals("mywebshop", maskedPrefix("My Webshop!"))
        assertEquals("bcherei24", maskedPrefix("Bücherei 24"))
        assertNull(maskedPrefix("€€€"))
        assertEquals(16, maskedPrefix("a very long description indeed")!!.length)
    }

    @Test
    fun asStalwartReturnsIt() {
        val m = parseMaskedEmail(
            obj(
                """{"enable": true, "url": null, "email": "shop.a5hbe4htgmn64my7f196zury@tern.test", "description": "Webshop",
                "forDomain": "https://shop.example", "createdAt": "2026-11-29T11:07:03Z", "createdBy": null, "expiresAt": null, "id": "jq9qr9arleaa"}""",
            ),
        )!!
        assertTrue(m.enabled)
        assertEquals("https://shop.example", m.forDomain)
        assertNull(m.expiresAt)
    }

    @Test
    fun creatingAsksForTheNewAddressByBackReference() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["x:MaskedEmail/set", {"accountId":"a","created":{"m":{"id":"k1"}}}, "c0"],
                ["x:MaskedEmail/get", {"accountId":"a","list":[{"id":"k1","email":"Shop.ABC@tern.test","description":"Shop","enable":true}]}, "c1"]]""",
            )
            val made = m.client.createMaskedEmail(" Shop ", " ", null)
            assertEquals("shop.abc@tern.test", made.email)
            val cs = m.calls()
            val create = m.args("x:MaskedEmail/set", 0, cs).o("create")!!.o("m")!!
            assertEquals("Shop", create.s("description"))
            assertEquals("shop", create.s("emailPrefix"))
            assertFalse(create.containsKey("forDomain"))
            assertEquals("/created/m/id", m.args("x:MaskedEmail/get", 1, cs).o("#ids")!!.s("path"))

            m.reply("""[["x:MaskedEmail/set", {"accountId":"a","notUpdated":{"k1":{"type":"forbidden","description":"no"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.setMaskedEnabled("k1", false) }
            assertEquals("no", e.description)
            assertEquals(JsonPrimitive(false), m.args("x:MaskedEmail/set").o("update")!!.o("k1")!!["enable"])
        }
    }
}

class AppPasswordsApiTest {
    @Test
    fun parsesStalwartAppPasswords() {
        val v = obj(
            """{"description": "phone", "secret": "****", "createdAt": "2026-11-26T18:12:05Z",
            "expiresAt": null, "permissions": {"@type": "Inherit"}, "allowedIps": {}, "id": "b"}""",
        )
        assertEquals(AppPassword("b", "phone", "2026-11-26T18:12:05Z", null), parseAppPassword(v))
    }

    @Test
    fun creatingReturnsTheSecretOnce() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["x:AppPassword/set", {"accountId":"a","created":{"p":{"id":"ap1","secret":"s3cr3t"}}}, "c0"]]""")
            val p = m.client.createAppPassword("Phone")
            assertEquals("ap1", p.id)
            assertEquals("s3cr3t", String(p.secret))
            assertFalse(p.toString().contains("s3cr3t"))
            assertEquals("Phone", m.args("x:AppPassword/set").o("create")!!.o("p")!!.s("description"))
            m.reply(
                """[["x:AppPassword/get", {"accountId":"a","list":[
                {"id":"o","description":"old","createdAt":"2026-01-01T00:00:00Z"},
                {"id":"n","description":"new","createdAt":"2026-11-01T00:00:00Z"}]}, "c0"]]""",
            )
            assertEquals(listOf("n", "o"), m.client.appPasswords().map { it.id })
        }
    }
}

class AccountSecurityApiTest {
    @Test
    fun twoFactorStatus() {
        // Stalwart v1.2 with two-step verification off.
        assertEquals(false, twoFactor(obj("""{"secret": "****", "otpAuth": {}}""")))
        assertEquals(true, twoFactor(obj("""{"otpAuth": {"otpUrl": "****"}}""")))
        assertNull(twoFactor(obj("""{"secret": "****"}""")))
    }

    @Test
    fun setResults() {
        securitySetResult(obj("""{"updated": {"singleton": null}}"""), "singleton", "updated")
        securitySetResult(obj("""{"destroyed": ["g1"]}"""), "g1", "destroyed")
        // As Stalwart answers a wrong current password.
        val wrong = obj("""{"notUpdated": {"singleton": {"type": "forbidden", "description": "Current secret is incorrect."}}}""")
        val e = assertFailsWith<JmapException.Rejected> { securitySetResult(wrong, "singleton", "updated") }
        assertEquals("the server refused: forbidden: Current secret is incorrect.", e.message)
    }

    @Test
    fun grantsAndPasskeys() {
        val g = parseGrant(
            obj(
                """{"id": "g", "clientName": "Tern", "clientKind": "dynamic", "clientId": "swc1.abc",
                "createdAt": "2026-11-29T10:00:00Z", "remoteIp": "127.0.0.1"}""",
            ),
        )!!
        assertEquals("Tern" to "dynamic", g.clientName to g.clientKind)
        assertNull(g.lastUsedAt)
        assertEquals("Laptop", parsePasskey(obj("""{"id": "p", "description": "Laptop"}"""))!!.description)
    }

    @Test
    fun overviewAndPasswordChange() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["x:AccountPassword/get", {"accountId":"a","list":[{"id":"singleton","otpAuth":{}}]}, "c0"],
                ["x:OAuthGrant/get", {"accountId":"a","list":[
                  {"id":"g1","clientName":"A","lastUsedAt":"2026-01-01T00:00:00Z"},
                  {"id":"g2","clientName":"B","lastUsedAt":"2026-11-01T00:00:00Z"}]}, "c1"],
                ["x:Passkey/get", {"accountId":"a","list":[]}, "c2"]]""",
            )
            val o = m.client.securityOverview()
            assertEquals(false, o.twoFactor)
            assertEquals(listOf("g2", "g1"), o.grants.map { it.id })
            val cs = m.calls()
            assertEquals("otpAuth", m.args("x:AccountPassword/get", 0, cs).a("properties")!![0].str())

            m.reply("""[["x:AccountPassword/set", {"accountId":"a","notUpdated":{"singleton":{"type":"forbidden","description":"Current secret is incorrect."}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.changePassword("old".toCharArray(), "new-password".toCharArray()) }
            assertEquals("forbidden", e.type)
            val patch = m.args("x:AccountPassword/set").o("update")!!.o("singleton")!!
            assertEquals("old", patch.s("currentSecret"))
            assertEquals("new-password", patch.s("secret"))
        }
    }
}

class ArchivedApiTest {
    @Test
    fun itemsOfEachKind() {
        val mail = parseArchived(
            obj(
                """{"@type": "Email", "id": "a1", "subject": "Invoice 12", "from": "billing@example.com",
                "receivedAt": "2026-11-20T10:00:00Z", "size": 2048, "archivedAt": "2026-11-28T09:00:00Z",
                "archivedUntil": "2026-12-28T09:00:00Z", "status": "archived"}""",
            ),
        )!!
        assertEquals("Email" to "Invoice 12", mail.kind to mail.title)
        assertEquals(2048L, mail.size)
        assertFalse(mail.restoring)
        val file = parseArchived(obj("""{"@type": "FileNode", "id": "f", "name": "plan.pdf", "status": "requestRestore"}"""))!!
        assertEquals("plan.pdf", file.title)
        assertTrue(file.restoring)
        val event = parseArchived(obj("""{"@type": "CalendarEvent", "id": "e", "title": "Standup", "startTime": "2026-12-01T08:00:00Z"}"""))!!
        assertEquals("2026-12-01T08:00:00Z", event.date)
    }

    @Test
    fun communityEditionIsUnavailable() = runBlocking {
        assertTrue(archiveUnavailable(JmapException.Rejected("forbidden", "This feature is only available in the Enterprise edition.")))
        assertFalse(archiveUnavailable(JmapException.Network("down")))
        MockJmapExtras().use { m ->
            // What the Community test server answers.
            m.reply(
                """[["error", {"type":"forbidden","description":"This feature is only available in the Enterprise edition."}, "c0"],
                ["error", {"type":"invalidResultReference"}, "c1"]]""",
            )
            assertEquals(Archive.Unavailable, m.client.archivedItems())
            m.reply(
                """[["x:ArchivedItem/query", {"accountId":"a","ids":["a1","a2"]}, "c0"],
                ["x:ArchivedItem/get", {"accountId":"a","list":[
                  {"id":"a1","archivedAt":"2026-11-01T00:00:00Z"},{"id":"a2","archivedAt":"2026-11-28T00:00:00Z"}]}, "c1"]]""",
            )
            val items = (m.client.archivedItems() as Archive.Items).items
            assertEquals(listOf("a2", "a1"), items.map { it.id })
            m.reply("""[["x:ArchivedItem/set", {"accountId":"a","updated":{"a1":null}}, "c0"]]""")
            m.client.restoreArchived("a1")
            m.calls()
            m.calls()
            assertEquals("requestRestore", m.args("x:ArchivedItem/set").o("update")!!.o("a1")!!.s("status"))
        }
    }
}
