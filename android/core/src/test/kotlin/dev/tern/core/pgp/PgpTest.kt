package dev.tern.core.pgp

import dev.tern.core.model.Address
import kotlin.test.*

/** Port of tern_pgp `tests.rs` (fixtures from GnuPG 2.4 and Stalwart v1.2 in /pgp). */
class PgpTest {
    private fun res(name: String) = javaClass.getResourceAsStream("/pgp/$name")!!.use { it.readBytes() }
    private fun text(name: String) = String(res(name), Charsets.UTF_8)

    private fun addr(email: String) = Address(null, email)

    @Test
    fun generatedKeysDescribeThemselvesAndRoundTrip() {
        val key = SecretKey.generate("Alice Example", "alice@example.org", KeyKind.CURVE25519)
        val info = key.info()
        assertEquals(listOf("Alice Example <alice@example.org>"), info.userIds)
        assertEquals(listOf("alice@example.org"), info.emails)
        assertEquals("Ed25519", info.algorithm)
        assertTrue(info.canEncrypt && info.canSign && !info.revoked)
        assertEquals(40, info.fingerprint.length)
        assertFalse(key.isProtected)

        val again = SecretKey.parse(key.toBytes())
        assertEquals(key.fingerprint, again.fingerprint)
        val armored = key.armored()
        assertTrue(armored.contains("PRIVATE KEY BLOCK"))
        assertEquals(key.fingerprint, SecretKey.parse(armored.toByteArray()).fingerprint)

        val exported = key.public().armored()
        assertTrue(exported.contains("PUBLIC KEY BLOCK"))
        val imported = parsePublicKeys(exported.toByteArray())
        assertEquals(key.fingerprint, imported[0].fingerprint)
        assertTrue(imported[0].usableForEncryption())
        assertFailsWith<PgpException> { parsePublicKeys(armored.toByteArray()) }
        assertFailsWith<PgpException> { parsePublicKeys("hello".toByteArray()) }
    }

    @Test
    fun passphrasesProtectGeneratedKeys() {
        val key = SecretKey.generate("", "bob@example.org", KeyKind.CURVE25519, "s3cret")
        assertEquals(listOf("<bob@example.org>"), key.info().userIds)
        assertTrue(key.isProtected)
        assertFailsWith<PgpException.BadPassphrase> { key.checkPassphrase("wrong") }
        key.checkPassphrase("s3cret")
        assertFailsWith<PgpException.BadPassphrase> { SecretKey.parse(key.toBytes(), "nope") }
        // Stored and read back (still protected).
        assertTrue(SecretKey.fromStorage(key.toStorage()).isProtected)

        val sig = Pgp.signDetached(key, "s3cret", "data\r\n".toByteArray())
        assertFails { Pgp.signDetached(key, "wrong", "data\r\n".toByteArray()) }
        assertIs<SigCheck.Good>(Pgp.verifyDetached(sig.toByteArray(), "data\r\n".toByteArray(), listOf(key.public())))
    }

    @Test
    fun rsaKeysWorkToo() {
        val key = SecretKey.generate("R", "r@example.org", KeyKind.RSA4096)
        assertEquals("RSA 4096", key.info().algorithm)
        val msg = Pgp.encrypt("hi".toByteArray(), listOf(key.public()), key to null)
        val out = Pgp.decrypt(msg.toByteArray(), listOf(key to null), listOf(key.public()))
        assertContentEquals("hi".toByteArray(), out.data)
        assertIs<SigCheck.Good>(out.signature)
    }

    @Test
    fun encryptDecryptAndSignatures() {
        val alice = SecretKey.generate("A", "a@example.org", KeyKind.CURVE25519)
        val bob = SecretKey.generate("B", "b@example.org", KeyKind.CURVE25519, "pw")
        val (aPub, bPub) = alice.public() to bob.public()

        val armored = Pgp.encrypt("héllo".toByteArray(), listOf(bPub, aPub), alice to null)
        assertTrue(armored.startsWith("-----BEGIN PGP MESSAGE-----"))
        val ids = Pgp.recipients(armored.toByteArray())
        assertEquals(2, ids.size)
        assertTrue(Pgp.isRecipient(bob, ids) && Pgp.isRecipient(alice, ids))

        val out = Pgp.decrypt(armored.toByteArray(), listOf(bob to "pw"), listOf(aPub))
        assertContentEquals("héllo".toByteArray(), out.data)
        assertEquals(SigCheck.Good(alice.fingerprint), out.signature)
        val unknown = Pgp.decrypt(armored.toByteArray(), listOf(bob to "pw"), emptyList())
        assertTrue(unknown.signature is SigCheck.UnknownKey && (unknown.signature as SigCheck.UnknownKey).issuer != null)
        assertContentEquals("héllo".toByteArray(), Pgp.decrypt(armored.toByteArray(), listOf(alice to null), listOf(aPub)).data)
        val carol = SecretKey.generate("C", "c@example.org", KeyKind.CURVE25519)
        assertFailsWith<PgpException.NoKey> { Pgp.decrypt(armored.toByteArray(), listOf(carol to null), emptyList()) }
        assertFalse(Pgp.isRecipient(carol, ids))

        val data = "line one\r\nline two\r\n".toByteArray()
        val sig = Pgp.signDetached(alice, null, data)
        assertEquals(SigCheck.Good(alice.fingerprint), Pgp.verifyDetached(sig.toByteArray(), data, listOf(bPub, aPub)))
        assertIs<SigCheck.Bad>(Pgp.verifyDetached(sig.toByteArray(), "line one\r\nline 2\r\n".toByteArray(), listOf(aPub)))
        assertIs<SigCheck.UnknownKey>(Pgp.verifyDetached(sig.toByteArray(), "x".toByteArray(), listOf(bPub)))
    }

    @Test
    fun gnupgKeysMessagesAndSignatures() {
        val sec = SecretKey.parse(res("gnu.sec.asc"), "test-pass")
        assertTrue(sec.isProtected)
        assertFailsWith<PgpException.BadPassphrase> { SecretKey.parse(res("gnu.sec.asc"), "bad") }
        val public = parsePublicKeys(res("gnu.pub.asc"))[0]
        assertEquals(sec.fingerprint, public.fingerprint)
        assertEquals(listOf("gnu@example.org"), public.info().emails)

        val out = Pgp.decrypt(res("gnu.msg.asc"), listOf(sec to "test-pass"), listOf(public))
        val content = Mime.readContent(out.data)
        assertEquals(listOf<Piece>(Piece.Text("Hallo vanuit GnuPG €\r\n")), content.body)
        assertIs<SigCheck.Good>(out.signature)

        assertIs<SigCheck.Good>(Pgp.verifyDetached(res("d.sig"), res("detached.txt"), listOf(public)))
        val (t, check) = Pgp.verifyCleartext(text("clear.asc"), listOf(public))!!
        assertTrue(t.contains("Clear text here") && t.contains("- dashed line"))
        assertIs<SigCheck.Good>(check)
        val tampered = text("clear.asc").replace("Clear text", "Clean text")
        assertIs<SigCheck.Bad>(Pgp.verifyCleartext(tampered, listOf(public))!!.second)
    }

    @Test
    fun stalwartEncryptionAtRestIsReadable() {
        val key = SecretKey.parse(res("b.sec.asc"))
        val top = Entity.parse(res("atrest.eml"))
        val payload = Mime.encryptedPayload(top) ?: fail("multipart/encrypted")
        val out = Pgp.decrypt(payload, listOf(key to null), emptyList())
        val content = Mime.readContent(out.data)
        assertNotNull(content.signed)
        val first = content.body[0]
        assertTrue(first is Piece.Text && first.text.startsWith("Hello  \r\ntrailing space line"), "$first")
    }

    private fun envelope() = Envelope(
        from = Address("Ålice Ex", "alice@example.org"),
        to = listOf(addr("bob@example.org"), addr("carol@example.org")),
        subject = "Grüße, a test",
        messageId = "m1@example.org",
        inReplyTo = listOf("p@example.org"),
        references = listOf("p@example.org"),
        date = 1_795_694_400,
        extra = listOf("X-Test" to "yes"),
    )

    @Test
    fun pgpMimeSignedRoundTrip() {
        val alice = SecretKey.generate("A", "alice@example.org", KeyKind.CURVE25519)
        val text = "Hi Bob,\nFrom here on, -- dashes\n.\ntrailing space \nend"
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 1, 2)
        val pdf = ByteArray(256) { it.toByte() }
        val entity = Mime.contentEntity(
            text, "<p>Hi <b>Bob</b></p><img src=\"cid:img1@x\">",
            listOf(Leaf("image/png", cid = "img1@x", data = png)),
            listOf(Leaf("application/pdf", name = "Überblick \"Q3\".pdf", data = pdf)),
            null,
        )
        assertTrue(entity.all { it >= 0 }, "7-bit only")
        val sig = Pgp.signDetached(alice, null, entity)
        val raw = Mime.message(envelope(), Mime.signedEntity(entity, sig))
        val rawText = String(raw, Charsets.UTF_8)
        val head = rawText.substring(0, rawText.indexOf("\r\n\r\n"))
        assertTrue(head.contains("Subject: =?utf-8?B?"))
        assertTrue(head.contains("Date: Thu, 26 Nov 2026 12:00:00 +0000"), head)
        assertTrue(head.contains("Message-ID: <m1@example.org>"))
        assertTrue(head.contains("In-Reply-To: <p@example.org>"))
        assertTrue(head.contains("X-Test: yes"))

        val top = Entity.parse(raw)
        assertEquals("Grüße, a test", Mime.decodeWords(top.header("Subject")!!))
        val (signed, signature) = Mime.signedParts(top)!!
        assertContentEquals(entity, signed, "the signed bytes are found exactly")
        assertIs<SigCheck.Good>(Pgp.verifyDetached(signature, signed, listOf(alice.public())))

        val content = Mime.readContent(raw)
        assertNotNull(content.signed)
        assertEquals(1, content.body.size)
        assertTrue((content.body[0] as Piece.Html).html.contains("<b>Bob</b>"))
        val image = content.parts.first { it.cid == "img1@x" }
        assertContentEquals(png, image.data)
        val attached = content.parts.first { it.mimeType == "application/pdf" }
        assertEquals("Überblick \"Q3\".pdf", attached.name)
        assertContentEquals(pdf, attached.data)
        // The text alternative survives quoted-printable exactly.
        val alt = Entity.parse(entity)
        val alternative = alt.children()[0].children()[0].children()
        assertEquals(text.replace("\n", "\r\n") + "\r\n", alternative[0].text())
        assertEquals("signature.asc", top.children()[1].fileName())
    }

    @Test
    fun pgpMimeEncryptedRoundTripWithProtectedSubject() {
        val alice = SecretKey.generate("A", "alice@example.org", KeyKind.CURVE25519)
        val bob = SecretKey.generate("B", "bob@example.org", KeyKind.CURVE25519)
        val env = envelope()
        val entity = Mime.contentEntity("plain", "<p>secret</p>", emptyList(), emptyList(), env)
        val armored = Pgp.encrypt(entity, listOf(bob.public(), alice.public()), alice to null)
        val raw = Mime.message(env, Mime.encryptedEntity(armored))
        val text = String(raw, Charsets.UTF_8)
        assertFalse(text.contains("secret"))
        assertTrue(text.contains("Content-Type: multipart/encrypted;\r\n protocol=\"application/pgp-encrypted\""))

        val payload = Mime.encryptedPayload(Entity.parse(raw))!!
        val out = Pgp.decrypt(payload, listOf(bob to null), listOf(alice.public()))
        assertIs<SigCheck.Good>(out.signature)
        val content = Mime.readContent(out.data)
        assertEquals("Grüße, a test", content.subject)
        assertEquals(listOf<Piece>(Piece.Html("<p>secret</p>\r\n")), content.body)
    }

    @Test
    fun mimeReaderHandlesCommonShapes() {
        val raw = ("Content-Type: multipart/mixed; boundary=\"XX\"\n\npreamble\n--XX\nContent-Type: text/plain; charset=iso-8859-1\n" +
            "Content-Transfer-Encoding: quoted-printable\n\nCaf=E9 =\nau lait\n--XX\nContent-Type: application/octet-stream\n" +
            "Content-Disposition: attachment; filename*=utf-8''%C3%A9t%C3%A9.txt\nContent-Transfer-Encoding: base64\n\naGVs\nbG8=\n--XX--\nepilogue\n").toByteArray()
        val c = Mime.readContent(raw)
        assertEquals(listOf<Piece>(Piece.Text("Café au lait")), c.body)
        assertEquals(1, c.parts.size)
        assertEquals("été.txt", c.parts[0].name)
        assertContentEquals("hello".toByteArray(), c.parts[0].data)

        assertEquals(listOf<Piece>(Piece.Text("just text")), Mime.readContent("\r\njust text".toByteArray()).body)
        assertEquals("café noiré x", Mime.decodeWords("=?ISO-8859-1?Q?caf=E9_noir?= =?utf-8?B?w6k=?= x"))
        assertEquals("€5", Mime.decodeCharset(byteArrayOf(0x80.toByte(), '5'.code.toByte()), "windows-1252"))
    }

    @Test
    fun quotedPrintableIsSafeForSigning() {
        val long = "x".repeat(200)
        val qp = Mime.quotedPrintable("From me\n-dash\n.\n$long\nend  ")
        for (line in qp.split("\r\n")) {
            assertTrue(line.length <= 76, line)
            assertFalse(line.startsWith("From ") || line.startsWith("-") || line.startsWith("."))
            assertFalse(line.endsWith(" "))
        }
        assertEquals("From me\r\n-dash\r\n.\r\n$long\r\nend  ", String(Mime.decodeQuotedPrintable(qp.toByteArray())))
    }

    @Test
    fun autocryptHeaders() {
        val key = SecretKey.generate("A", "Alice@Example.org", KeyKind.CURVE25519)
        val value = Autocrypt.header("Alice@Example.org", key.public(), true)
        assertTrue(value.startsWith("addr=alice@example.org; prefer-encrypt=mutual; keydata=\r\n "))
        assertTrue(value.split("\r\n").all { it.length <= 78 })
        val unfolded = value.replace("\r\n", "")
        val parsed = Autocrypt.parse(unfolded)!!
        assertEquals("alice@example.org", parsed.addr)
        assertTrue(parsed.preferEncrypt)
        assertEquals(key.fingerprint, parsed.key.fingerprint)

        assertNull(Autocrypt.parse("$unfolded; future=1"))
        assertNotNull(Autocrypt.parse("$unfolded; _future=1"))
        assertNull(Autocrypt.parse(unfolded.replace("addr=alice@", "addr=mallory@")))
        assertNull(Autocrypt.parse("addr=a@b.c; keydata=AAAA"))
    }

    @Test
    fun userIdAddresses() {
        assertEquals("a@b.org", emailOfUserId("A B <A@B.org>"))
        assertEquals("a@b.org", emailOfUserId("a@b.org"))
        assertNull(emailOfUserId("Just a name"))
    }

    @Test
    fun wkdExampleFromTheDraft() {
        val (advanced, direct) = Wkd.urls("Joe.Doe@Example.ORG")!!
        assertEquals("https://example.org/.well-known/openpgpkey/hu/iy9q119eutrkn8s1mk4r39qejnbu3n5q?l=Joe.Doe", direct)
        assertEquals("https://openpgpkey.example.org/.well-known/openpgpkey/example.org/hu/iy9q119eutrkn8s1mk4r39qejnbu3n5q?l=Joe.Doe", advanced)
        assertNull(Wkd.urls("nobody"))
        assertNull(Wkd.urls("a@localhost"))
        assertNull(Wkd.urls("a@evil.example/../x"))
    }
}
