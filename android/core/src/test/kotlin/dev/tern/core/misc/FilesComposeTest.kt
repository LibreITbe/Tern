package dev.tern.core.misc

import dev.tern.core.model.Address
import dev.tern.core.model.EmailSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun json(s: String) = Json.parseToJsonElement(s) as JsonObject

class FilesTest {
    @Test
    fun nodesFromStalwartJson() {
        val dir = json("""{"id": "b", "parentId": null, "@type": "Directory", "name": "Documents", "modified": "2026-11-25T20:23:00Z"}""")
        val f = json(
            """{"id": "c", "parentId": "b", "@type": "File", "blobId": "x", "size": 12,
               "name": "notes.txt", "mediaType": "text/plain", "modified": "2026-11-25T20:23:09Z"}""",
        )
        val d = FileNode.fromJson(dir)!!
        assertTrue(d.isFolder && d.parentId == null && d.blobId == null)
        val file = FileNode.fromJson(f)!!
        assertTrue(!file.isFolder)
        assertEquals(Triple("b", 12L, "text/plain"), Triple(file.parentId, file.size, file.mediaType))
        assertEquals(9L, file.modified - d.modified)
        assertEquals(86_401L, parseUtc("1970-01-02T00:00:01Z"))
        assertEquals(0L, parseUtc("nonsense"))
        assertNull(FileNode.fromJson(json("""{"name": "no id"}""")))
    }

    @Test
    fun names() {
        assertEquals("Report.pdf", checkFileName("  Report.pdf ").getOrThrow())
        assertTrue(checkFileName("").isFailure)
        assertTrue(checkFileName("..").isFailure)
        assertTrue(checkFileName("a/b").exceptionOrNull()!!.message!!.contains('/'))
        assertTrue(checkFileName("tab\there").isFailure)
        assertTrue(checkFileName("x".repeat(256)).isFailure)
        assertEquals("report (2).pdf", numberedName("report.pdf", 2))
        assertEquals("Makefile (3)", numberedName("Makefile", 3))
        assertEquals(".bashrc (2)", numberedName(".bashrc", 2))
    }
}

class ComposeTest {
    private fun emails(v: List<Address>) = v.map { it.name to it.email }

    @Test
    fun parsesCommonForms() {
        val a = parseAddresses("""Alice <a@x.org>, "Doe, John" <j@d.org>; b@y.org,  """).getOrThrow()
        assertEquals(
            listOf("Alice" to "a@x.org", "Doe, John" to "j@d.org", null to "b@y.org"),
            emails(a),
        )
        assertTrue(parseAddresses("").getOrThrow().isEmpty())
    }

    @Test
    fun rejectsInvalidAddresses() {
        for (bad in listOf("alice", "a@b", "a@@b.org", "a b@c.org", "<>", "@x.org", "a@.org", "Al <a@x.org")) {
            assertTrue(parseAddresses(bad).isFailure, bad)
        }
    }

    @Test
    fun subjectPrefixesAreNotDoubled() {
        assertEquals("Re: Lunch?", prefixedSubject("Re", "Lunch?"))
        assertEquals("RE: Lunch?", prefixedSubject("Re", "RE: Lunch?"))
        assertEquals("Fw: Plan", prefixedSubject("Fwd", "Fw: Plan"))
        assertEquals("Fwd: Plan", prefixedSubject("Fwd", "Plan"))
    }
}

class OpsTest {
    private fun email(id: String, boxes: List<String>, seen: Boolean) =
        EmailSummary(id = id, threadId = "t", mailboxIds = boxes, seen = seen)

    @Test
    fun aMoveGoesBackPerEmail() {
        val op = EmailOp.Move(listOf("a", "b", "c"), "inbox", MailboxTarget.Role("archive", "Archive"))
        val before = listOf(
            // Only in the inbox.
            email("a", listOf("inbox"), true),
            // Also labelled "work": the label stays as it is.
            email("b", listOf("inbox", "work"), false),
            // Already in the archive too: it stays there, only the inbox comes back.
            email("c", listOf("inbox", "arch"), true),
        )
        assertEquals(
            listOf(
                EmailOp.Move(listOf("a", "b"), "arch", MailboxTarget.Id("inbox")),
                EmailOp.Move(listOf("c"), "inbox", MailboxTarget.Id("inbox")),
            ),
            op.inverse(before, "arch"),
        )
        assertNull(op.inverse(before, null), "target not known yet")
    }

    @Test
    fun keywordsGoBackToTheirPreviousValues() {
        val op = EmailOp.SetKeyword(listOf("a", "b"), "\$seen", true)
        val before = listOf(email("a", listOf("inbox"), false), email("b", listOf("inbox"), true))
        assertEquals(listOf(EmailOp.SetKeyword(listOf("a"), "\$seen", false)), op.inverse(before, null))
        // Keywords the cache doesn't keep (the snooze time) are cleared.
        val snooze = EmailOp.SetKeyword(listOf("a", "b"), "\$snoozed-100", true)
        assertEquals(
            listOf(EmailOp.SetKeyword(listOf("a", "b"), "\$snoozed-100", false)),
            snooze.inverse(before, null),
        )
    }

    @Test
    fun permanentDeleteCannotBeUndone() {
        val op = EmailOp.Destroy(listOf("a"))
        assertNull(op.inverse(listOf(email("a", listOf("trash"), true)), null))
    }

    @Test
    fun serializesLikeSerde() {
        val op: EmailOp = EmailOp.Move(listOf("a"), "inbox", MailboxTarget.Role("archive", "Archive"))
        val s = Json.encodeToString(EmailOp.serializer(), op)
        assertEquals(
            """{"type":"move","emailIds":["a"],"from":"inbox","to":{"kind":"role","role":"archive","name":"Archive"}}""",
            s,
        )
        assertEquals(op, Json.decodeFromString(EmailOp.serializer(), s))
        assertEquals("snooze 2 messages", EmailOp.SetKeyword(listOf("a", "b"), "\$snoozed-1", true).describe())
    }
}

class ServerUrlTest {
    private fun ok(input: String) = ServerUrl.parse(input).toString()

    @Test
    fun bareHostDefaultsToHttps() {
        assertEquals("https://mail.example.com", ok("mail.example.com"))
        assertEquals("https://mail.example.com:8443", ok("  mail.example.com:8443  "))
    }

    @Test
    fun pathQueryAndFragmentAreDropped() {
        assertEquals("https://mail.example.com", ok("https://mail.example.com/jmap/session?x=1#y"))
    }

    @Test
    fun httpOnlyForLoopback() {
        assertEquals("http://localhost:8080", ok("http://localhost:8080"))
        assertEquals("http://127.0.0.1:8080", ok("http://127.0.0.1:8080"))
        assertEquals("http://[::1]:8080", ok("http://[::1]:8080"))
        assertEquals(ServerUrlError.INSECURE_REMOTE, ServerUrl.errorOf("http://mail.example.com"))
    }

    @Test
    fun rejectsBadInput() {
        assertEquals(ServerUrlError.EMPTY, ServerUrl.errorOf(""))
        assertEquals(ServerUrlError.EMPTY, ServerUrl.errorOf("   "))
        assertEquals(ServerUrlError.UNSUPPORTED_SCHEME, ServerUrl.errorOf("ftp://example.com"))
        assertEquals(ServerUrlError.HAS_CREDENTIALS, ServerUrl.errorOf("https://user:pw@example.com"))
        assertEquals(ServerUrlError.INVALID, ServerUrl.errorOf("https://"))
    }

    @Test
    fun serdeRoundtripValidates() {
        val u = Json.decodeFromString(ServerUrl.serializer(), "\"https://a.example\"")
        assertEquals("\"https://a.example\"", Json.encodeToString(ServerUrl.serializer(), u))
        assertFailsWith<Exception> { Json.decodeFromString(ServerUrl.serializer(), "\"http://a.example\"") }
    }

    @Test
    fun whatwgDetails() {
        assertEquals("https://mail.example.com", ok("HTTPS://Mail.Example.COM:443/"))
        assertEquals("http://127.0.0.1", ok("http://127.1"))
        assertEquals("http://[::1]", ok("http://[0:0:0:0:0:0:0:1]:80"))
        assertEquals("https://xn--bcher-kva.example", ok("bücher.example"))
        assertEquals(ServerUrlError.INVALID, ServerUrl.errorOf("https://exa mple.com"))
        assertEquals(ServerUrlError.INVALID, ServerUrl.errorOf("https://example.com:99999"))
    }
}

class AccountTest {
    @Test
    fun keyIncludesPortButNotScheme() {
        assertEquals(
            "alice@mail.example.com:8443",
            AccountKey.new(ServerUrl.parse("https://mail.example.com:8443"), "alice").asStr(),
        )
        assertEquals(
            "alice@example.com@mail.example.com",
            AccountKey.new(ServerUrl.parse("mail.example.com"), "alice@example.com").asStr(),
        )
    }

    @Test
    fun authMethodSerializesLikeSerde() {
        val basic = Json.encodeToString(AuthMethod.serializer(), AuthMethod.Basic)
        assertEquals("""{"type":"basic"}""", basic)
        val oauth: AuthMethod = AuthMethod.OAuth("i", "a", "t", null, "c", listOf("s"))
        val s = Json.encodeToString(AuthMethod.serializer(), oauth)
        assertTrue(s.startsWith("""{"type":"oAuth","issuer":"i","authorizationEndpoint":"a""""))
        assertEquals(oauth, Json.decodeFromString(AuthMethod.serializer(), s))
        assertEquals("\"k\"", Json.encodeToString(AccountKey.serializer(), AccountKey("k")))
    }
}
