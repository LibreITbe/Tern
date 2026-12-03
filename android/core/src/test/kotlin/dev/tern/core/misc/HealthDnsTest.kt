package dev.tern.core.misc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HealthDnsTest {
    // Recorded answers (shape as Cloudflare / Google send them).
    private val cloudflareTxt = """{"Status":0,"TC":false,"RD":true,"RA":true,"AD":false,"CD":false,
        "Question":[{"name":"example.org","type":16}],
        "Answer":[{"name":"example.org","type":16,"TTL":300,"data":"\"v=spf1 mx -all\""},
                  {"name":"example.org","type":16,"TTL":300,"data":"\"google-site-verification=abc\""}]}""".toByteArray()
    private val splitTxt = """{"Status":0,"Answer":[{"name":"s._domainkey.example.org","type":16,"TTL":60,
        "data":"\"v=DKIM1; k=rsa; p=MIIBIjAN\" \"BgkqhkiG9w0B\""}]}""".toByteArray()
    private val googleTxt = """{"Status":0,"TC":false,"Answer":[{"name":"_dmarc.example.org.","type":16,"TTL":3600,
        "data":"v=DMARC1; p=reject; rua=mailto:dmarc@example.org"}]}""".toByteArray()
    private val nxdomain = """{"Status":3,"TC":false,"Question":[{"name":"nope.example.org","type":16}],
        "Authority":[{"name":"example.org","type":6,"TTL":1800,"data":"ns1.example.org. hostmaster.example.org. 1 2 3 4 5"}]}""".toByteArray()
    private val mx = """{"Status":0,"Answer":[{"name":"example.org","type":15,"TTL":300,"data":"10 Mail.Example.org."},
        {"name":"example.org","type":15,"TTL":300,"data":"20 backup.example.net."}]}""".toByteArray()
    private val cnameThenTxt = """{"Status":0,"Answer":[{"name":"_dmarc.example.org","type":5,"TTL":300,"data":"dmarc.provider.net."},
        {"name":"dmarc.provider.net","type":16,"TTL":300,"data":"\"v=DMARC1; p=none\""}]}""".toByteArray()

    @Test
    fun parsesTxtAnswers() {
        assertEquals(
            listOf("v=spf1 mx -all", "google-site-verification=abc"),
            parseDoh(cloudflareTxt, RecordType.TXT).getOrThrow(),
        )
        assertEquals(
            listOf("v=DKIM1; k=rsa; p=MIIBIjANBgkqhkiG9w0B"),
            parseDoh(splitTxt, RecordType.TXT).getOrThrow(),
            "split strings are joined without a space",
        )
        assertEquals(
            listOf("v=DMARC1; p=reject; rua=mailto:dmarc@example.org"),
            parseDoh(googleTxt, RecordType.TXT).getOrThrow(),
        )
        assertEquals(listOf("v=DMARC1; p=none"), parseDoh(cnameThenTxt, RecordType.TXT).getOrThrow())
        assertTrue(parseDoh(nxdomain, RecordType.TXT).getOrThrow().isEmpty())
    }

    @Test
    fun parsesHostsAndFailures() {
        assertEquals(
            listOf("10 mail.example.org", "20 backup.example.net"),
            parseDoh(mx, RecordType.MX).getOrThrow(),
        )
        assertTrue(parseDoh("""{"Status":2}""".toByteArray(), RecordType.MX).exceptionOrNull()!!.message!!.contains("SERVFAIL"))
        assertTrue(parseDoh("<html>".toByteArray(), RecordType.MX).isFailure)
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // Recorded RFC 8484 answer (Quad9) for gmail.com MX, shortened to two records; names
    // use compression pointers.
    private fun wireMx(): ByteArray {
        val m = java.io.ByteArrayOutputStream()
        m.write(b(0, 0, 0x81, 0x80, 0, 1, 0, 2, 0, 0, 0, 0))
        m.write("\u0005gmail\u0003com\u0000\u0000\u000f\u0000\u0001".toByteArray(Charsets.ISO_8859_1))
        // answer 1: name -> offset 12, MX, IN, TTL, rdlength, pref 5, "gmail-smtp-in.l.google" + ptr to "com"
        m.write(b(0xc0, 12, 0, 15, 0, 1, 0, 0, 0x0e, 0x10))
        val rdata = b(0, 5) + "\u000dgmail-smtp-in\u0001l\u0006google".toByteArray(Charsets.ISO_8859_1) + b(0xc0, 18)
        m.write(b(rdata.size shr 8, rdata.size and 0xff))
        val first = m.size() + 2 // where "gmail-smtp-in" starts
        m.write(rdata)
        // answer 2: pref 10, "alt1" + ptr to "gmail-smtp-in.l.google.com"
        m.write(b(0xc0, 12, 0, 15, 0, 1, 0, 0, 0x0e, 0x10, 0, 9, 0, 10))
        m.write("\u0004alt1".toByteArray(Charsets.ISO_8859_1))
        m.write(b(0xc0, first))
        return m.toByteArray()
    }

    @Test
    fun wireFormat() {
        assertEquals(
            listOf("5 gmail-smtp-in.l.google.com", "10 alt1.gmail-smtp-in.l.google.com"),
            parseWire(wireMx(), RecordType.MX).getOrThrow(),
        )
        // TXT split into two strings, NXDOMAIN, SERVFAIL, truncated.
        val txt = b(0, 0, 0x81, 0x80, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 16, 0, 1, 0, 0, 0, 60, 0, 9) +
            "\u0003v=s\u0004pf1 ".toByteArray(Charsets.ISO_8859_1)
        assertEquals(listOf("v=spf1 "), parseWire(txt, RecordType.TXT).getOrThrow())
        assertTrue(parseWire(b(0, 0, 0x81, 0x83, 0, 0, 0, 0, 0, 0, 0, 0), RecordType.TXT).getOrThrow().isEmpty())
        assertTrue(parseWire(b(0, 0, 0x81, 0x82, 0, 0, 0, 0, 0, 0, 0, 0), RecordType.TXT).isFailure)
        assertTrue(parseWire(txt.copyOfRange(0, 20), RecordType.TXT).isFailure)
        // A pointer loop is refused.
        val looped = b(0, 0, 0x81, 0x80, 0, 0, 0, 1, 0, 0, 0, 0, 0xc0, 12)
        assertTrue(parseWire(looped, RecordType.TXT).isFailure)
    }

    @Test
    fun wireQueries() {
        // dig-style query for example.org A, ID 0, RD.
        assertEquals("AAABAAABAAAAAAAAB2V4YW1wbGUDb3JnAAABAAE", wireQuery("example.org", RecordType.A))
        assertEquals("-_8", base64url(b(0xfb, 0xff)))
    }

    @Test
    fun txtEscapes() {
        assertEquals("""a"bc\d""", txtData(""""a\"b" "c\\d""""))
        assertEquals("semi;colon", txtData(""""semi\059colon""""))
        assertEquals("bare text", txtData("bare text"))
    }

    @Test
    fun names() {
        assertTrue(validName("example.org"))
        assertTrue(validName("v1-rsa-20261126._domainkey.tern.test."))
        assertTrue(!validName("bad name.org"))
        assertTrue(!validName("a..b"))
        assertTrue(!validName("x.org&type=A"))
        assertTrue(!validName(""))
    }
}

class HealthMailAuthTest {
    @Test
    fun spf() {
        fun c(vararg r: String) = checkSpf(r.toList())
        assertEquals(Level.OK, c("v=spf1 mx -all").level)
        assertEquals("spfStrict", c("v=spf1 mx -all").code)
        assertEquals("spfSoft", c("other", "V=SPF1 include:x.net ~ALL").code)
        assertEquals("spfNeutral", c("v=spf1 mx ?all").code)
        assertEquals(Level.WARNING, c("v=spf1 mx").level)
        assertEquals("spfPassAll", c("v=spf1 +all").code)
        assertEquals("spfRedirect", c("v=spf1 redirect=_spf.example.net").code)
        assertEquals("spfMissing", c().code)
        assertEquals("spfMissing", c("v=spf10 nonsense").code, "not v=spf1")
        assertEquals("spfMultiple", c("v=spf1 -all", "v=spf1 mx -all").code)
        assertEquals("v=spf1 mx -all", c("v=spf1 mx -all").detail)
    }

    @Test
    fun dmarc() {
        fun c(r: String) = checkDmarc(listOf(r)).code
        assertEquals("dmarcGood", c("v=DMARC1; p=reject; rua=mailto:d@example.org"))
        assertEquals("dmarcGood", c("v=DMARC1;p=quarantine;rua=mailto:d@example.org;pct=100"))
        assertEquals("dmarcMonitorOnly", c("v=DMARC1; p=none; rua=mailto:d@example.org"))
        assertEquals("dmarcNoReports", c("v=DMARC1; p=reject"))
        assertEquals("dmarcPartial", c("v=DMARC1; p=reject; rua=mailto:x@y; pct=20"))
        assertEquals("dmarcMonitorOnly", c("v=DMARC1"))
        assertEquals("dmarcMissing", checkDmarc(emptyList()).code)
        assertEquals("dmarcMultiple", checkDmarc(listOf("v=DMARC1; p=none", "v=DMARC1; p=reject")).code)
        assertEquals(Level.OK, checkDmarc(listOf("v=DMARC1; p=reject; rua=mailto:a@b")).level)
    }

    @Test
    fun dkim() {
        val key = "v=DKIM1; k=rsa; p=MIIBIjAN"
        fun found(s: String, vararg r: String) = s to r.toList()
        val ok = checkDkim(listOf(found("a", key), found("b")), false)
        assertEquals("dkimFound" to "a", ok.code to ok.detail)
        val partial = checkDkim(listOf(found("a", key), found("b")), true)
        assertEquals("dkimSomeMissing" to "b", partial.code to partial.detail)
        assertEquals("dkimRevoked", checkDkim(listOf(found("a", "v=DKIM1; p=")), true).code)
        assertEquals(Level.PROBLEM, checkDkim(listOf(found("a")), true).level)
        assertEquals("dkimNotFound", checkDkim(listOf(found("a")), false).code)
        assertEquals("dkimNoSelector", checkDkim(emptyList(), false).code)
        // A record without v= still counts (v is optional in DKIM keys).
        assertEquals("dkimFound", checkDkim(listOf(found("a", "k=ed25519; p=abc")), true).code)
    }

    @Test
    fun mx() {
        assertEquals("mxOk", checkMx(listOf("10 mail.example.org")).code)
        assertEquals("mxMissing", checkMx(emptyList()).code)
        assertEquals("mxNull", checkMx(listOf("0 ")).code)
        assertEquals("mxNull", checkMx(listOf("0")).code)
    }

    @Test
    fun selectorsFromSignatures() {
        val headers = listOf(
            "v=1; a=rsa-sha256; c=relaxed/relaxed; d=example.org;\r\n\ts=v1-rsa-20261126; h=From:To; bh=x; b=y",
            "v=1; a=ed25519-sha256; d=Example.org; s=v1-ed25519-20261126; b=z",
            "v=1; d=other.net; s=foreign; b=z",
            "v=1; d=example.org; s=v1-rsa-20261126; b=again",
            "v=1; d=example.org; s=bad selector!; b=z",
        )
        assertEquals(listOf("v1-rsa-20261126", "v1-ed25519-20261126"), dkimSelectors(headers, "example.org"))
    }
}

class HealthZoneTest {
    // Stalwart v1.2's dnsZoneFile for the test domain (shortened RSA key).
    private val zone = "v1-ed25519-20261126._domainkey.tern.test. IN TXT \"v=DKIM1; k=ed25519; h=sha256; p=sjma65miimjypoZ0rXUZY7Mxt2OjjbvIcoNlqxhn5dY=\"\n" +
        "v1-rsa-20261126._domainkey.tern.test. IN TXT (\n    \"v=DKIM1; k=rsa; h=sha256; p=MIIBIjANBgkq\"\n    \"hkiG9w0BAQEF\"\n)\n" +
        "tern.test. IN TXT \"v=spf1 mx -all\"\n" +
        "tern.test. IN MX 10 754db126c761.\n" +
        "_dmarc.tern.test. IN TXT \"v=DMARC1; p=reject; rua=mailto:postmaster@tern.test\"\n" +
        "_jmap._tcp.tern.test. IN SRV 0 1 443 754db126c761.\n" +
        "mta-sts.tern.test. IN CNAME 754db126c761.\n" +
        "_mta-sts.tern.test. IN TXT \"v=STSv1; id=138449342089700316\"\n" +
        "_smtp._tls.tern.test. IN TXT \"v=TLSRPTv1; rua=mailto:postmaster@tern.test\"\n" +
        "autoconfig.tern.test. IN CNAME 754db126c761.\n"

    @Test
    fun parsesStalwartsZoneFile() {
        val z = parseZone(zone)
        assertEquals(10, z.size)
        assertEquals("v1-rsa-20261126._domainkey.tern.test", z[1].name)
        assertEquals(RecordType.TXT, z[1].rtype)
        assertEquals("v=DKIM1; k=rsa; h=sha256; p=MIIBIjANBgkqhkiG9w0BAQEF", z[1].value)
        assertEquals("10 754db126c761", z[3].value)
        assertEquals("0 1 443 754db126c761", z[5].value)
        assertEquals(
            listOf("dkim", "dkim", "spf", "mx", "dmarc", "srv", "mtaSts", "mtaSts", "tlsRpt", "autoconfig"),
            z.map { purpose(it) },
        )
        assertEquals(Level.PROBLEM, importance(z[0]))
        assertEquals(Level.WARNING, importance(z[5]))
    }

    @Test
    fun ttlClassCommentsAndJunk() {
        val z = parseZone(
            "a.example. 3600 IN TXT \"x; y\" ; comment\nb.example. IN NS ns.example.\n; only a comment\nc.example. MX 5 Mail.Example.",
        )
        assertEquals(2, z.size, "NS is skipped")
        assertEquals("x; y", z[0].value, "semicolons inside quotes stay")
        assertEquals("5 mail.example", z[1].value)
    }

    private fun rec(rtype: RecordType, value: String) = ZoneRecord("example.org", rtype, value)

    @Test
    fun comparesWithLiveDns() {
        val spf = rec(RecordType.TXT, "v=spf1 mx -all")
        assertEquals(Match.SAME, compare(spf, listOf("google-site=1", "v=spf1 MX -all")))
        assertEquals(Match.DIFFERENT, compare(spf, listOf("v=spf1 mx ~all")))
        assertEquals(Match.MISSING, compare(spf, listOf("google-site=1")))
        assertEquals(Match.MISSING, compare(spf, emptyList()))

        val dkim = rec(RecordType.TXT, "v=DKIM1; k=rsa; h=sha256; p=MIIB AQAB")
        assertEquals(Match.SAME, compare(dkim, listOf("v=DKIM1;h=sha256;k=rsa;p=MIIBAQAB")))
        assertEquals(Match.DIFFERENT, compare(dkim, listOf("v=DKIM1; k=rsa; h=sha256; p=OTHER")))

        val mx = rec(RecordType.MX, "10 mail.example.org")
        assertEquals(Match.SAME, compare(mx, listOf("20 mail.example.org")), "priority is free")
        assertEquals(Match.DIFFERENT, compare(mx, listOf("10 other.example.org")))

        val srv = rec(RecordType.SRV, "0 1 443 mail.example.org")
        assertEquals(Match.SAME, compare(srv, listOf("10 5 443 mail.example.org")))
        assertEquals(Match.DIFFERENT, compare(srv, listOf("0 1 8443 mail.example.org")))

        val cname = rec(RecordType.CNAME, "mail.example.org")
        assertEquals(Match.SAME, compare(cname, listOf("mail.example.org")))
        assertEquals(Match.DIFFERENT, compare(cname, listOf("elsewhere.net")))
    }
}
