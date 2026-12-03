package dev.tern.core.smime

import java.security.cert.X509Certificate
import kotlin.test.*

/** Port of tern-smime `tests.rs` against OpenSSL 3 fixtures (/smime, a throwaway test CA). */
class SmimeTest {
    private fun res(name: String) = javaClass.getResourceAsStream("/smime/$name")!!.use { it.readBytes() }
    private fun cert(name: String) = parseCertificates(res(name))[0]
    private fun alice() = importP12(res("alice.p12"), "test-pw")
    private fun roots(): List<X509Certificate> = listOf(cert("ca.pem").x509)

    /** 2030-01-01: inside the fixtures' 20 years. */
    private val now = 1_893_456_000L

    @Test
    fun certificateDetails() {
        val a = cert("alice.pem")
        assertEquals(listOf("alice@tern.test"), a.emails())
        assertEquals("Alice Test", a.subjectName())
        assertEquals("Tern Test CA", a.issuerName())
        assertTrue(a.forEmail())
        assertEquals(true to true, a.usage())
        assertFalse(a.isCa)
        assertTrue(cert("ca.pem").isCa)
        assertEquals(64, a.fingerprint.length)
        assertEquals(a, parseCertificates(a.toPem().toByteArray())[0])
    }

    @Test
    fun p12ImportModernAndLegacy() {
        val id = alice()
        assertEquals(cert("alice.pem"), id.certificate)
        assertEquals(listOf(cert("ca.pem")), id.chain)
        assertEquals(cert("alice.pem"), importP12(res("alice-legacy.p12"), "test-pw").certificate)
        assertFailsWith<SmimeException.BadPassword> { importP12(res("alice.p12"), "wrong") }
        val back = Identity.fromParts(id.certificate.der, listOf(cert("ca.pem").der), id.keyPkcs8())
        assertEquals(id.certificate, back.certificate)
        // The unencrypted PKCS#8 fixture is the same key.
        Identity.fromParts(id.certificate.der, emptyList(), res("alice.pk8"))
        assertFails { Identity.fromParts(cert("bob.pem").der, emptyList(), id.keyPkcs8()) }
    }

    @Test
    fun readsOpensslSignatures() {
        val entity = res("entity.txt")
        val v = Smime.verify(res("signed-detached.p7s"), entity)
        assertTrue(v.good)
        assertEquals(cert("bob.pem"), v.signer)
        assertEquals(2, v.certificates.size)
        assertEquals(Trust.Trusted, Smime.checkChain(v.signer!!, v.certificates, roots(), now))
        val changed = entity.copyOf().also { it[45] = (it[45].toInt() xor 1).toByte() }
        assertFalse(Smime.verify(res("signed-detached.p7s"), changed).good)

        val opaque = Smime.verify(res("signed-opaque.p7m"), null)
        assertTrue(opaque.good)
        assertContentEquals(entity, opaque.content)
    }

    @Test
    fun chainNeedsAKnownRootAndAValidTime() {
        val bob = cert("bob.pem")
        assertIs<Trust.Unknown>(Smime.checkChain(bob, emptyList(), emptyList(), now))
        assertEquals(Trust.Expired, Smime.checkChain(bob, emptyList(), roots(), 4_102_444_800L * 2))
        assertEquals(Trust.Trusted, Smime.checkChain(bob, emptyList(), roots(), now))
        // A root that isn't its issuer: unknown.
        assertIs<Trust.Unknown>(Smime.checkChain(bob, emptyList(), listOf(bob.x509), now))
    }

    @Test
    fun readsOpensslEncryption() {
        val id = alice()
        val entity = res("entity.txt")
        for (name in listOf("enc-aes.p7m", "enc-3des.p7m", "enc-oaep.p7m", "enc-ber.p7m")) {
            assertContentEquals(entity, Smime.decrypt(res(name), id), name)
        }
        assertFailsWith<SmimeException.NoKey> { Smime.decrypt(res("enc-bob.p7m"), id) }
    }

    @Test
    fun ownSignatureAndEncryptionRoundTrip() {
        val id = alice()
        val entity = res("entity.txt")
        val sig = Smime.sign(entity, id)
        val v = Smime.verify(sig, entity)
        assertTrue(v.good)
        assertEquals(id.certificate, v.signer)
        assertEquals(Trust.Trusted, Smime.checkChain(id.certificate, v.certificates, roots(), now))
        assertFalse(Smime.verify(sig, "other".toByteArray()).good)

        val enc = Smime.encrypt(entity, listOf(cert("bob.pem"), id.certificate))
        assertContentEquals(entity, Smime.decrypt(enc, id))
    }

    @Test
    fun smimeContentTypes() {
        assertEquals(SmimeMime.Kind.SIGNATURE, SmimeMime.kind("application/pkcs7-signature", null, null))
        assertEquals(SmimeMime.Kind.ENVELOPED, SmimeMime.kind("application/x-pkcs7-mime", "enveloped-data", null))
        assertEquals(SmimeMime.Kind.OPAQUE_SIGNED, SmimeMime.kind("application/pkcs7-mime", "signed-data", null))
        assertEquals(SmimeMime.Kind.ENVELOPED, SmimeMime.kind("application/octet-stream", null, "smime.p7m"))
        assertNull(SmimeMime.kind("application/pkcs7-mime", "certs-only", null))
        assertNull(SmimeMime.kind("text/plain", null, null))
    }

    @Test
    fun signedEntityIsReadBack() {
        val id = alice()
        val entity = "Content-Type: text/plain; charset=utf-8\r\n\r\nHello from Tern.\r\n".toByteArray()
        val msg = SmimeMime.signedEntity(entity, Smime.sign(entity, id))
        val top = dev.tern.core.pgp.Entity.parse(msg)
        val parts = top.children()
        assertContentEquals(entity, dev.tern.core.pgp.Mime.crlf(parts[0].raw))
        assertTrue(Smime.verify(parts[1].decoded(), entity).good)
    }
}
