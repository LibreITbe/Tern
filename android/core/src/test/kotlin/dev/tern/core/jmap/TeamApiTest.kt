package dev.tern.core.jmap

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TeamApiTest {
    @Test
    fun dates() {
        assertEquals("Thu, 1 Jan 1970 00:00:00 +0000", rfc5322Date(0))
        assertEquals("Fri, 27 Nov 2026 12:50:29 +0000", rfc5322Date(1_795_783_829))
    }

    @Test
    fun headers() {
        assertEquals("=?UTF-8?Q?Note=3A_caf=C3=A9?=", headerText("Note: café"))
        assertEquals("plainX: y", headerText("plain\r\nX: y"))
    }

    @Test
    fun noteMessage() {
        val m = teamNoteMessage(
            "alice@tern.test", "Called them.\nWaiting.",
            NoteContext("b@x", listOf("a@x"), "Order 12", 1000), 0, "abc",
        )
        assertTrue(m.startsWith("From: alice@tern.test\r\nTo: alice@tern.test\r\nSubject: Note: Order 12\r\n"))
        assertTrue("In-Reply-To: <b@x>\r\n" in m)
        assertTrue("References: <a@x> <b@x>\r\n" in m)
        assertTrue(m.endsWith("\r\n\r\nCalled them.\r\nWaiting.\r\n"))
    }

    @Test
    fun sharedAccountsFromSession() {
        val s = Session.parse(
            TernJson.parseToJsonElement(
                """{"username":"alice","apiUrl":"https://x/api","accounts":{
                  "a":{"name":"alice","isPersonal":true,"accountCapabilities":{"urn:ietf:params:jmap:mail":{}}},
                  "s":{"name":"support@tern.test","isPersonal":false,"isReadOnly":false,"accountCapabilities":{"urn:ietf:params:jmap:mail":{}}},
                  "n":{"name":"nomail","isPersonal":false,"accountCapabilities":{}}},
                  "primaryAccounts":{"urn:ietf:params:jmap:mail":"a"}}""",
            ).obj()!!,
        )
        assertEquals(listOf(SharedAccount("s", "support@tern.test", false)), sharedAccountsOf(s))
        assertEquals("alice@x#s", sharedAccountKey("alice@x", "s"))
    }
}
