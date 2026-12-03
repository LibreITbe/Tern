package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun obj(s: String) = TernJson.parseToJsonElement(s).obj()!!

/** A MockWebServer answering by (method, path); unknown paths get 404. */
private class Routes : AutoCloseable {
    val routes = mutableMapOf<String, MockResponse>()
    var fallback: MockResponse = MockResponse.Builder().code(404).build()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes["${request.method} ${request.url.encodedPath}"] ?: fallback
            }
        }
        start()
    }
    val base: String = server.url("/").toString().trimEnd('/')

    fun on(method: String, path: String, code: Int = 200, body: String = "", location: String? = null) {
        val b = MockResponse.Builder().code(code).body(body)
        if (location != null) b.addHeader("Location", location)
        routes["$method $path"] = b.build()
    }

    /** Stalwart: `/.well-known/jmap` → 307 → the session, which answers without credentials. */
    fun stalwartJmap() {
        on("GET", "/.well-known/jmap", 307, location = "/jmap/session")
        on(
            "GET", "/jmap/session",
            body = """{"capabilities": {"urn:ietf:params:jmap:core": {}, "urn:ietf:params:jmap:mail": {}},
            "accounts": {}, "username": "", "apiUrl": "https://mx.example.com/jmap/"}""",
        )
    }

    override fun close() = server.close()
}

class FeedsTest {
    private val ics = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nEND:VCALENDAR\r\n"

    @Test
    fun fetchesICalendarAndRefusesEverythingElse() = runBlocking {
        Routes().use { s ->
            s.on("GET", "/ok.ics", body = "﻿$ics")
            s.on("GET", "/html", body = "<html>BEGIN:VCALENDAR")
            s.on("GET", "/big.ics", body = ics + "x".repeat(MAX_FEED))
            s.on("GET", "/gone", 404)
            s.on("GET", "/away", 302, location = "http://example.com/x.ics")
            s.on("GET", "/hop", 302, location = "/ok.ics")
            assertContentEquals("﻿$ics".toByteArray(), fetchFeed("${s.base}/ok.ics"))
            assertContentEquals("﻿$ics".toByteArray(), fetchFeed("${s.base}/hop"), "redirects to allowed addresses")
            for (p in listOf("/html", "/big.ics", "/gone", "/away")) {
                assertFailsWith<JmapException.Rejected>(p) { fetchFeed("${s.base}$p") }
            }
            val ua = s.requests.first { it.url.encodedPath == "/ok.ics" }
            assertEquals("Tern calendar", ua.headers["User-Agent"])
            assertNull(ua.headers["Cookie"])
            assertNull(ua.headers["Referer"])
        }
        assertFailsWith<JmapException.Rejected> { fetchFeed("http://example.com/x.ics") }
        assertFailsWith<JmapException.Rejected> { fetchFeed("file:///etc/passwd") }
        assertFailsWith<JmapException.Rejected> { fetchFeed("https://user:pw@example.com/x.ics") }
    }

    @Test
    fun serverErrorsAreForLater() = runBlocking {
        Routes().use { s ->
            s.on("GET", "/busy", 503)
            assertFailsWith<JmapException.Network> { fetchFeed("${s.base}/busy") }
        }
    }
}

class AutodiscoverTest {
    private val stalwartAutoconfig = """<?xml version="1.0" encoding="UTF-8"?>
<clientConfig version="1.1">
	<emailProvider id="example.com">
		<incomingServer type="pop3">
			<hostname>pop.example.com</hostname>
		</incomingServer>
		<incomingServer type="imap">
			<hostname>mx.example.com</hostname>
			<port>993</port>
		</incomingServer>
		<outgoingServer type="smtp">
			<hostname>mx.example.com</hostname>
		</outgoingServer>
	</emailProvider>
	<calendar type="caldav"><serverURL>https://mx.example.com/dav/cal</serverURL></calendar>
</clientConfig>"""

    private val opened = mutableListOf<Routes>()

    @AfterTest
    fun closeAll() = opened.forEach { it.close() }

    /** Mock servers standing in for named hosts; unknown hosts point at a closed port. */
    private fun hosts(vararg names: String): Pair<Map<String, Routes>, (String) -> String> {
        val servers = names.associateWith { Routes().also(opened::add) }
        val base = { host: String -> servers[host]?.base ?: "http://127.0.0.1:9" }
        return servers to base
    }

    private fun finder(base: (String) -> String) = ServerFinder(okhttp3.OkHttpClient(), base)

    @Test
    fun domainsFromAddresses() {
        assertEquals("example.com", emailDomain(" Alice@Example.COM "))
        assertEquals("mail.example.org", emailDomain("a@b@mail.example.org"))
        assertEquals("xn--bcher-kva.example", emailDomain("bücher@bücher.example"))
        for (bad in listOf("alice", "@example.com", "a@localhost", "a@host", "a@127.0.0.1", "a@[::1]", "a@x.local", "a@ex ample.com", "a@example.com/x")) {
            assertNull(emailDomain(bad), bad)
        }
    }

    @Test
    fun autoconfigPrefersTheImapHost() {
        assertEquals(listOf("mx.example.com", "pop.example.com"), autoconfigHosts(stalwartAutoconfig, "example.com"))
        val placeholder = "<incomingServer type=\"imap\"><hostname>mail.%EMAILDOMAIN%</hostname></incomingServer>"
        assertEquals(listOf("mail.example.org"), autoconfigHosts(placeholder, "example.org"))
        // Stalwart in a container names its own (single-label) host: not usable.
        val container = "<incomingServer type=\"imap\"><hostname>324c8c23c4f1</hostname></incomingServer>"
        assertTrue(autoconfigHosts(container, "example.org").isEmpty())
    }

    @Test
    fun autodiscoverServers() {
        val doc = "<Protocol><Type>IMAP</Type><Server>mx.example.com</Server></Protocol>" +
            "<Protocol><Type>SMTP</Type><Server>mx.example.com</Server></Protocol>" +
            "<Protocol><Type>POP3</Type><Server>10.0.0.1</Server></Protocol>"
        assertEquals(listOf("mx.example.com"), autodiscoverHosts(doc))
    }

    @Test
    fun paccDocuments() {
        // As Stalwart v1.2 serves it (mail.libreit.be, 2026-11-29).
        val doc = """{"protocols":{"jmap":{"url":"https://mail.example.com/jmap/session"},
            "imap":{"host":"mail.example.com"}},
            "authentication":{"oauth-public":{"issuer":"https://mail.example.com"},"password":true},
            "info":{"provider":{"name":"Stalwart"}}}"""
        assertEquals(Pacc("mail.example.com", SignIn(password = true, oauth = true)), parsePacc(doc))
        val port = """{"protocols":{"jmap":{"url":"https://jmap.example.com:8443/jmap/session"}},
            "authentication":{"oauth-public":{"issuer":"https://jmap.example.com:8443"}}}"""
        assertEquals(Pacc("jmap.example.com:8443", SignIn(password = false, oauth = true)), parsePacc(port))
        // Plain http, an IP or a container's own name: no server, methods still read.
        for (url in listOf("http://mail.example.com/jmap/session", "https://10.0.0.1/jmap/session", "https://324c8c23c4f1/jmap/session")) {
            val d = """{"protocols":{"jmap":{"url":"$url"}},"authentication":{"password":true}}"""
            assertNull(parsePacc(d)!!.jmap, url)
        }
        assertNull(parsePacc("<html>"))
    }

    @Test
    fun queryValuesAreEncoded() = assertEquals("a%2Bb%40x.org", urlEncode("a+b@x.org"))

    @Test
    fun findsTheServerThroughAutoconfig() = runBlocking {
        val (servers, base) = hosts("autoconfig.example.com", "mx.example.com", "mail.example.com")
        servers.getValue("autoconfig.example.com").on("GET", "/mail/config-v1.1.xml", body = stalwartAutoconfig)
        servers.getValue("mx.example.com").stalwartJmap()
        // A guess that also works comes later in the order.
        servers.getValue("mail.example.com").stalwartJmap()
        val found = finder(base).run("alice@example.com", "example.com")!!
        assertEquals(Via.AUTOCONFIG, found.via)
        assertEquals(base("mx.example.com"), found.server)
        // The address went along as Thunderbird sends it.
        val asked = servers.getValue("autoconfig.example.com").requests[0]
        assertEquals("emailaddress=alice%40example.com", asked.url.encodedQuery)
    }

    @Test
    fun paccComesFirstAndKeepsThePort() = runBlocking {
        val (servers, base) = hosts("ua-auto-config.example.com", "jmap.example.com:8443", "mail.example.com")
        servers.getValue("ua-auto-config.example.com").on(
            "GET", "/.well-known/user-agent-configuration.json",
            body = """{"protocols":{"jmap":{"url":"https://jmap.example.com:8443/jmap/session"}},
                   "authentication":{"oauth-public":{"issuer":"https://jmap.example.com:8443"}}}""",
        )
        servers.getValue("jmap.example.com:8443").stalwartJmap()
        servers.getValue("mail.example.com").stalwartJmap()
        val found = finder(base).run("a@example.com", "example.com")!!
        assertEquals(Via.PACC, found.via)
        assertEquals(base("jmap.example.com:8443"), found.server)
        assertEquals(SignIn(password = false, oauth = true), found.signIn)
    }

    @Test
    fun theDomainItselfComesFirst() = runBlocking {
        val (servers, base) = hosts("example.com", "mail.example.com")
        servers.getValue("example.com").on("GET", "/.well-known/jmap", 401)
        servers.getValue("mail.example.com").stalwartJmap()
        assertEquals(Via.DOMAIN, finder(base).run("a@example.com", "example.com")!!.via)
    }

    @Test
    fun autodiscoverAndGuesses() = runBlocking {
        val (servers, base) = hosts("autodiscover.example.com", "mx.example.com", "jmap.example.com")
        servers.getValue("autodiscover.example.com").on(
            "POST", "/autodiscover/autodiscover.xml",
            body = "<Autodiscover><Response><Account><Protocol><Server>mx.example.com</Server></Protocol></Account></Response></Autodiscover>",
        )
        servers.getValue("mx.example.com").stalwartJmap()
        assertEquals(Via.AUTODISCOVER, finder(base).run("a@example.com", "example.com")!!.via)
        val posted = servers.getValue("autodiscover.example.com").requests.single()
        assertTrue(posted.headers["Content-Type"]!!.startsWith("text/xml"))
        assertTrue(posted.bodySize > 0, "the autodiscover request carries the address")

        // Without configuration documents: the jmap.<domain> guess.
        val (s2, base2) = hosts("jmap.example.com")
        s2.getValue("jmap.example.com").stalwartJmap()
        assertEquals(Via.GUESS, finder(base2).run("a@example.com", "example.com")!!.via)
    }

    @Test
    fun webServersThatAreNotJmapAreSkipped() = runBlocking {
        val (servers, base) = hosts("example.com", "mail.example.com", "elsewhere.example.net")
        // A website: 200 HTML, and a redirect to another host.
        servers.getValue("example.com").fallback = MockResponse.Builder().code(200).body("<html>hello</html>").build()
        val other = base("elsewhere.example.net")
        servers.getValue("mail.example.com").fallback =
            MockResponse.Builder().code(302).addHeader("Location", "$other/.well-known/jmap").build()
        servers.getValue("elsewhere.example.net").stalwartJmap()
        assertNull(finder(base).run("a@example.com", "example.com"))
    }
}

class HealthTest {
    private fun der(name: String) = javaClass.getResourceAsStream("/health/$name")!!.readBytes()

    @Test
    fun factsFromAStalwartSession() {
        val session = obj(
            """{"capabilities": {"urn:ietf:params:jmap:core": {}, "urn:ietf:params:jmap:mail": {},
                "urn:ietf:params:jmap:sieve": {"implementation": "Stalwart v1.0.0"},
                "urn:ietf:params:jmap:websocket": {"url": "wss://x/jmap/ws", "supportsPush": true}},
            "accounts": {"b": {"accountCapabilities": {"urn:ietf:params:jmap:mail": {}, "urn:ietf:params:jmap:mail:share": {}, "urn:stalwart:jmap": {}}}}}""",
        )
        val f = sessionFacts(session, "b")
        assertEquals("Stalwart", f.software)
        assertTrue(f.websocketPush)
        assertTrue(f.capabilities.contains("urn:ietf:params:jmap:mail:share"))
        assertEquals(1, f.capabilities.count { it == Cap.MAIL }, "deduplicated")
        val bare = sessionFacts(obj("{}"), "b")
        assertEquals(null to false, bare.software to bare.websocketPush)
    }

    @Test
    fun queueIsCountedPerRecipientWithoutAddresses() {
        // The scheduled message is a recorded v1.2 answer; the failures are made up.
        val query = obj("""{"ids": ["q1", "q2"], "total": 2}""")
        val get = obj(
            """{"list": [
            {"id": "q1", "createdAt": "2026-11-26T11:50:18Z", "recipients": {
                "probe@example.invalid": {"retryCount": 0, "queueName": "remote", "status": {"@type": "Scheduled"}}}},
            {"id": "q2", "createdAt": "2026-11-25T08:00:00Z", "recipients": {
                "a@Slow.example": {"retryCount": 4, "status": {"@type": "TemporaryFailure", "reason": "Connection refused"}},
                "b@gone.example": {"retryCount": 1, "status": {"@type": "PermanentFailure", "code": 550}},
                "c@done.example": {"retryCount": 0, "status": {"@type": "Completed"}}}}]}""",
        )
        val s = summarizeQueue(query, get)
        assertEquals(listOf(2L, 1L, 1L, 1L), listOf(s.messages, s.scheduled, s.temporaryFailures, s.permanentFailures))
        assertEquals(JRaw.parseUtc("2026-11-25T08:00:00Z"), s.oldest)
        assertEquals(2, s.failing.size)
        assertEquals("slow.example", s.failing[0].domain)
        assertEquals("Connection refused", s.failing[0].reason)
        assertEquals("550", s.failing[1].reason)
        val text = TernJson.encodeToJsonElement(s).toString()
        assertFalse(text.contains('@'), "no addresses: $text")
    }

    @Test
    fun domainsCarryTheirZone() {
        val d = adminDomain(
            obj(
                """{"name": "tern.test", "certificateManagement": {"@type": "Manual"}, "dnsManagement": {"@type": "Manual"},
                "dkimManagement": {"@type": "Automatic", "selectorTemplate": "v{version}"},
                "dnsZoneFile": "tern.test. IN TXT \"v=spf1 mx -all\"\ntern.test. IN MX 10 mail.tern.test.\n"}""",
            ),
        )
        assertEquals("Manual", d.certificateManagement)
        assertEquals("Automatic", d.dkimManagement)
        assertEquals(
            listOf(ZoneRecord("tern.test", "TXT", "v=spf1 mx -all"), ZoneRecord("tern.test", "MX", "10 mail.tern.test")),
            d.zone,
        )
        val multi = parseZone("x._domainkey.tern.test. 3600 IN TXT ( \"v=DKIM1; \" ; comment\n  \"p=abc\" )\nweird IN NAPTR x\n")
        assertEquals(listOf(ZoneRecord("x._domainkey.tern.test", "TXT", "v=DKIM1; p=abc")), multi)
    }

    @Test
    fun readsIssuerSubjectAndValidity() {
        val c = parseCertificate(der("utctime.der"))!!
        assertEquals("Tern Test CA (Tern R1)", c.issuer)
        assertEquals("mail.example.org", c.subject)
        assertEquals(1_793_491_200L, c.notBefore)
        assertEquals(1_801_310_400L, c.notAfter)
        assertEquals(2_570_430_600L, parseCertificate(der("generalized.der"))!!.notAfter, "GeneralizedTime after 2049")
    }

    @Test
    fun garbageIsRefused() {
        val utc = der("utctime.der")
        assertNull(parseCertificate(ByteArray(0)))
        assertNull(parseCertificate(byteArrayOf(0x30, 0x05, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte())), "length past the end")
        assertNull(parseCertificate(utc.copyOf(utc.size / 3)), "truncated")
        assertNull(parseCertificate(byteArrayOf(0x04, 0x01, 'x'.code.toByte())), "not a sequence")
    }

    @Test
    fun times() {
        assertEquals(0L, derTime(0x17, "700101000000Z".toByteArray()))
        assertEquals(2_524_607_999L, derTime(0x17, "491231235959Z".toByteArray()))
        assertEquals(86_400L, derTime(0x18, "19700102000000Z".toByteArray()))
        assertNull(derTime(0x17, "701301000000Z".toByteArray()), "month 13")
        assertNull(derTime(0x17, "7001010000Z".toByteArray()), "no seconds is not DER")
        assertNull(derTime(0x05, "700101000000Z".toByteArray()))
    }

    @Test
    fun plainHttpHasNoCertificate() = runBlocking {
        assertNull(tlsCertificate("http://127.0.0.1:9"))
    }

    @Test
    fun adminViewOnlyForAdministrators() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["error", {"type":"forbidden"}, "c0"], ["error", {"type":"invalidResultReference"}, "c1"]]""")
            assertNull(m.client.adminOverview())
            val cs = m.calls()
            assertEquals(0, m.args("x:Domain/query", 0, cs).size, "no accountId for the management API")
        }
        MockJmapExtras().use { m ->
            m.reply(
                """[["x:Domain/query", {"ids":["d1"]}, "c0"],
                ["x:Domain/get", {"list":[{"id":"d1","name":"tern.test","dnsZoneFile":"tern.test. IN MX 10 mx.tern.test."}]}, "c1"]]""",
            )
            m.reply("""[["error", {"type":"forbidden"}, "c0"], ["error", {"type":"invalidResultReference"}, "c1"]]""")
            m.reply(
                """[["x:DmarcExternalReport/query", {"ids":[],"total":3}, "c0"],
                ["x:TlsExternalReport/query", {"ids":[],"total":1}, "c1"],
                ["x:ArfExternalReport/query", {"ids":[],"total":0}, "c2"]]""",
            )
            m.reply(
                """[["x:Account/query", {"ids":["u1","u2"],"total":2}, "c0"],
                ["x:Account/get", {"list":[{"id":"u1","usedDiskQuota":100},{"id":"u2","usedDiskQuota":50}]}, "c1"]]""",
            )
            val o = m.client.adminOverview()!!
            assertEquals("tern.test", o.domains.single().name)
            assertNull(o.queue, "the queue part was refused")
            assertEquals(ReportCounts(3, 1, 0), o.reports)
            assertEquals(ServerStorage(150, 2, false), o.storage)
        }
    }

    @Test
    fun dkimSignaturesOfRecentMail() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply(
                """[["Email/query", {"accountId":"a","ids":["e1"]}, "c0"],
                ["Email/get", {"accountId":"a","list":[{"id":"e1","header:DKIM-Signature:asText:all":["v=1; d=tern.test; s=v1"]}]}, "c1"]]""",
            )
            assertEquals(listOf("v=1; d=tern.test; s=v1"), m.client.recentDkimSignatures())
        }
    }
}
