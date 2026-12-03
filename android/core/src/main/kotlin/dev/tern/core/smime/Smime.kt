package dev.tern.core.smime

import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1String
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cms.*
import org.bouncycastle.cms.jcajce.*
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.*
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date

/*
 * Port of tern-smime (S/MIME, RFC 8551) on BouncyCastle, pure (no I/O): certificates,
 * importing a certificate with its private key from a .p12/.pfx file, and CMS (RFC 5652)
 * signing, verifying, encrypting and decrypting. The app keeps keys and certificates and
 * supplies trust anchors.
 *
 * Scope: RSA keys. Signatures: RSA PKCS#1 v1.5 with SHA-256 (made), any BC knows (checked).
 * Encryption: AES-256-CBC with RSA PKCS#1 v1.5 key transport (made); AES-128/192/256-CBC and
 * 3DES, PKCS#1 v1.5 and OAEP (read). BER input (indefinite lengths, Outlook) is read natively.
 *
 * The BouncyCastle provider is used as an object, never registered by name (Android ships its
 * own, stripped "BC").
 */

/** Errors of the S/MIME layer. */
sealed class SmimeException(message: String) : Exception(message) {
    /** The .p12 password is wrong (or the file is damaged). */
    class BadPassword : SmimeException("wrong password, or not a certificate file")
    class Malformed(message: String) : SmimeException("unreadable: $message")
    class Unsupported(message: String) : SmimeException("not supported: $message")
    /** None of our certificates is a recipient of the message. */
    class NoKey : SmimeException("not encrypted for this certificate")
    class Failed(message: String) : SmimeException("failed: $message")
}

internal val BC = BouncyCastleProvider()
private val converter = JcaX509CertificateConverter().setProvider(BC)

private fun malformed(e: Throwable) = SmimeException.Malformed(e.message ?: e.javaClass.simpleName)

/** One X.509 certificate, kept as DER with the parsed forms beside it. */
class Certificate private constructor(val der: ByteArray) {
    val holder = X509CertificateHolder(der)
    val x509: X509Certificate = converter.getCertificate(holder)

    /** SHA-256 of the DER, upper-case hex. */
    val fingerprint: String get() = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02X".format(it.toInt() and 0xff) }

    private fun nameText(name: X500Name, oid: org.bouncycastle.asn1.ASN1ObjectIdentifier): String? =
        name.getRDNs(oid).firstOrNull()?.first?.value?.let { (it as? ASN1String)?.string ?: it.toString() }?.trim()?.takeIf { it.isNotEmpty() }

    /** The addresses the certificate is for (subjectAltName, else the subject's emailAddress), lower-cased. */
    fun emails(): List<String> {
        val out = mutableListOf<String>()
        holder.getExtension(Extension.subjectAlternativeName)?.let { ext ->
            runCatching { GeneralNames.getInstance(ext.parsedValue) }.getOrNull()?.names?.forEach { n ->
                if (n.tagNo == GeneralName.rfc822Name) out += (n.name as ASN1String).string.lowercase()
            }
        }
        if (out.isEmpty()) nameText(holder.subject, BCStyle.EmailAddress)?.let { out += it.lowercase() }
        return out.distinct()
    }

    /** The subject's common name (else its first address). */
    fun subjectName(): String = nameText(holder.subject, BCStyle.CN) ?: emails().firstOrNull() ?: ""

    /** Who issued it: the issuer's organization, else its common name. */
    fun issuerName(): String = nameText(holder.issuer, BCStyle.O) ?: nameText(holder.issuer, BCStyle.CN) ?: ""

    /** Validity as unix seconds (not before, not after). */
    fun validity(): Pair<Long, Long> = holder.notBefore.time / 1000 to holder.notAfter.time / 1000

    val isCa: Boolean get() = holder.getExtension(Extension.basicConstraints)
        ?.let { runCatching { BasicConstraints.getInstance(it.parsedValue).isCA }.getOrNull() } ?: false

    /** Meant for mail: no extended key usage, or one listing email protection (or any). */
    fun forEmail(): Boolean {
        val ext = holder.getExtension(Extension.extendedKeyUsage) ?: return true
        val eku = runCatching { ExtendedKeyUsage.getInstance(ext.parsedValue) }.getOrNull() ?: return false
        return eku.hasKeyPurposeId(KeyPurposeId.id_kp_emailProtection) || eku.hasKeyPurposeId(KeyPurposeId.anyExtendedKeyUsage)
    }

    /** Key usage bits allow (signing, encrypting); no extension allows both. */
    fun usage(): Pair<Boolean, Boolean> {
        val ext = holder.getExtension(Extension.keyUsage) ?: return true to true
        val ku = runCatching { KeyUsage.getInstance(ext.parsedValue) }.getOrNull() ?: return true to true
        return (ku.hasUsages(KeyUsage.digitalSignature) || ku.hasUsages(KeyUsage.nonRepudiation)) to ku.hasUsages(KeyUsage.keyEncipherment)
    }

    internal fun rsaPublicKey(): RSAPublicKey =
        x509.publicKey as? RSAPublicKey ?: throw SmimeException.Unsupported("only RSA certificates are supported")

    /** PEM text (for export). */
    fun toPem(): String = "-----BEGIN CERTIFICATE-----\n" +
        Base64.getEncoder().encodeToString(der).chunked(64).joinToString("\n") + "\n-----END CERTIFICATE-----\n"

    override fun equals(other: Any?) = other is Certificate && other.der.contentEquals(der)
    override fun hashCode() = der.contentHashCode()
    override fun toString() = "Certificate(${subjectName()}, $fingerprint)"

    companion object {
        fun fromDer(der: ByteArray): Certificate = try { Certificate(der.copyOf()) } catch (e: Exception) { throw malformed(e) }
    }
}

/** Certificates from a file: DER, or one or more PEM blocks. */
fun parseCertificates(data: ByteArray): List<Certificate> {
    val text = String(data, Charsets.ISO_8859_1)
    if (text.contains("-----BEGIN CERTIFICATE-----")) {
        return text.split("-----BEGIN CERTIFICATE-----").drop(1).map { block ->
            val body = block.substringBefore("-----END CERTIFICATE-----").filterNot { it.isWhitespace() }
            val der = runCatching { Base64.getDecoder().decode(body) }.getOrElse { throw malformed(it) }
            Certificate.fromDer(der)
        }
    }
    return listOf(Certificate.fromDer(data))
}

/** An own certificate with its private key and the chain that came with it. */
class Identity(
    val certificate: Certificate,
    /** Intermediate (and root) certificates, sent along with signatures. */
    val chain: List<Certificate>,
    internal val key: PrivateKey,
) {
    /** The private key as PKCS#8 DER (for the secret store). */
    fun keyPkcs8(): ByteArray = key.encoded

    override fun toString() = "Identity($certificate, chain ${chain.size})"

    companion object {
        /** From the stored parts: certificate DER, chain DERs, PKCS#8 key DER. */
        fun fromParts(cert: ByteArray, chain: List<ByteArray>, pkcs8: ByteArray): Identity {
            val certificate = Certificate.fromDer(cert)
            val key = try { KeyFactory.getInstance("RSA", BC).generatePrivate(PKCS8EncodedKeySpec(pkcs8)) } catch (e: Exception) { throw malformed(e) }
            val id = Identity(certificate, chain.map(Certificate::fromDer), key)
            if (!matches(key, certificate)) throw SmimeException.Malformed("the private key doesn't belong to the certificate")
            return id
        }

        internal fun matches(key: PrivateKey, cert: Certificate): Boolean {
            val pub = runCatching { cert.rsaPublicKey() }.getOrNull() ?: return false
            val k = key as? RSAPrivateCrtKey ?: return false
            return k.modulus == pub.modulus && k.publicExponent == pub.publicExponent
        }
    }
}

/**
 * Import a .p12 / .pfx file: the first certificate that has a private key, and the rest of
 * its chain (the certificate matching the key first, whatever the file's order).
 */
fun importP12(data: ByteArray, password: String): Identity {
    val store = try {
        KeyStore.getInstance("PKCS12", BC).apply { load(ByteArrayInputStream(data), password.toCharArray()) }
    } catch (e: Exception) {
        val m = (e.message ?: "").lowercase() + " " + (e.cause?.message ?: "").lowercase()
        throw if (m.contains("mac") || m.contains("password") || m.contains("decrypt") || m.contains("pad") || e is java.io.IOException && e.cause is javax.crypto.BadPaddingException)
            SmimeException.BadPassword() else SmimeException.Malformed(e.message ?: "not a certificate file")
    }
    val alias = store.aliases().toList().firstOrNull { store.isKeyEntry(it) }
        ?: throw SmimeException.Malformed("the file holds no private key")
    val key = try { store.getKey(alias, password.toCharArray()) as? PrivateKey } catch (e: Exception) { throw SmimeException.BadPassword() }
        ?: throw SmimeException.Malformed("the file holds no private key")
    if (key.algorithm != "RSA") throw SmimeException.Unsupported("only RSA keys are supported")
    val certs = (store.getCertificateChain(alias) ?: emptyArray()).map { Certificate.fromDer(it.encoded) }.toMutableList()
    if (certs.isEmpty()) throw SmimeException.Malformed("the file holds no certificate")
    val at = certs.indexOfFirst { Identity.matches(key, it) }
    if (at < 0) throw SmimeException.Malformed("no certificate in the file matches its key")
    val certificate = certs.removeAt(at)
    return Identity(certificate, certs, key)
}

/** What a signature check found. */
class Verified(
    /** The signature matches the content and the signer's certificate. */
    val good: Boolean,
    /** The signer's certificate (when the message carries it). */
    val signer: Certificate?,
    /** Every certificate in the message. */
    val certificates: List<Certificate>,
    /** The signed content of an opaque signed message (`smime-type=signed-data`). */
    val content: ByteArray?,
)

/** Whether a signer's certificate leads to a trusted root. */
sealed class Trust {
    data object Trusted : Trust()
    data object Expired : Trust()
    data class Unknown(val reason: String) : Trust()

    val word: String get() = when (this) { Trusted -> "trusted"; Expired -> "expired"; is Unknown -> "unknown" }
}

object Smime {
    /**
     * A detached signature (CMS SignedData, DER) over [content], the exact bytes of the signed
     * MIME entity (canonical CRLF). SHA-256 with RSA; the chain goes along.
     */
    fun sign(content: ByteArray, id: Identity): ByteArray = try {
        val gen = CMSSignedDataGenerator()
        gen.addSignerInfoGenerator(
            JcaSimpleSignerInfoGeneratorBuilder().setProvider(BC).build("SHA256withRSA", id.key, id.certificate.x509),
        )
        gen.addCertificates(JcaCertStore(listOf(id.certificate.x509) + id.chain.map { it.x509 }))
        gen.generate(CMSProcessableByteArray(content), false).getEncoded("DER")
    } catch (e: Exception) {
        throw SmimeException.Failed(e.message ?: "signing failed")
    }

    /**
     * Check a signature: [signature] is the CMS SignedData (a detached .p7s with [content] =
     * the signed entity's exact bytes, or an opaque .p7m with [content] = null).
     */
    fun verify(signature: ByteArray, content: ByteArray?): Verified {
        val sd = try {
            if (content != null) CMSSignedData(CMSProcessableByteArray(content), signature) else CMSSignedData(signature)
        } catch (e: Exception) {
            throw SmimeException.Malformed(e.message ?: "not a signed message")
        }
        val certificates = sd.certificates.getMatches(null).mapNotNull { runCatching { Certificate.fromDer(it.encoded) }.getOrNull() }
        val opaque = if (content == null) (sd.signedContent?.content as? ByteArray) else null
        if (content == null && opaque == null) throw SmimeException.Malformed("the signed content is missing")
        val info = sd.signerInfos.signers.firstOrNull() ?: throw SmimeException.Malformed("no signer")
        val signer = certificates.firstOrNull { info.sid.match(it.holder) }
        val good = signer != null && runCatching {
            info.verify(JcaSimpleSignerInfoVerifierBuilder().setProvider(BC).build(signer.x509))
        }.getOrDefault(false)
        return Verified(good, signer, certificates, opaque)
    }

    /**
     * Check [signer] against [roots] (trust anchors), with [others] as possible intermediates,
     * at [now] (unix seconds): valid then, for email, issued under one of the anchors.
     */
    fun checkChain(signer: Certificate, others: List<Certificate>, roots: List<X509Certificate>, now: Long): Trust {
        val (from, until) = signer.validity()
        if (now < from || now > until) return Trust.Expired
        if (!signer.forEmail()) return Trust.Unknown("not for email")
        if (roots.isEmpty()) return Trust.Unknown("no trust anchors")
        return try {
            val anchors = roots.map { TrustAnchor(it, null) }.toSet()
            val selector = X509CertSelector().apply { certificate = signer.x509 }
            val params = PKIXBuilderParameters(anchors, selector).apply {
                isRevocationEnabled = false
                date = Date(now * 1000)
                val pool = (others.filter { it != signer }.map { it.x509 } + signer.x509)
                addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(pool), BC))
            }
            CertPathBuilder.getInstance("PKIX", BC).build(params)
            Trust.Trusted
        } catch (e: Exception) {
            var c: Throwable? = e
            while (c != null) {
                if (c is CertificateExpiredException || c is CertificateNotYetValidException) return Trust.Expired
                c = c.cause
            }
            Trust.Unknown(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Encrypt [content] (a MIME entity) for [recipients] (include your own certificate): CMS EnvelopedData, DER. */
    fun encrypt(content: ByteArray, recipients: List<Certificate>): ByteArray {
        if (recipients.isEmpty()) throw SmimeException.Failed("no recipients")
        return try {
            val gen = CMSEnvelopedDataGenerator()
            for (c in recipients) {
                c.rsaPublicKey()
                gen.addRecipientInfoGenerator(JceKeyTransRecipientInfoGenerator(c.x509).setProvider(BC))
            }
            gen.generate(
                CMSProcessableByteArray(content),
                JceCMSContentEncryptorBuilder(CMSAlgorithm.AES256_CBC).setProvider(BC).build(),
            ).getEncoded()
        } catch (e: SmimeException) {
            throw e
        } catch (e: Exception) {
            throw SmimeException.Failed(e.message ?: "encrypting failed")
        }
    }

    /** Decrypt a CMS EnvelopedData (DER or BER) with our identity: the inner MIME entity. */
    fun decrypt(message: ByteArray, id: Identity): ByteArray {
        val ed = try { CMSEnvelopedData(message) } catch (e: Exception) { throw SmimeException.Malformed(e.message ?: "not an encrypted message") }
        val ours = ed.recipientInfos.recipients.filter { it.rid.match(id.certificate.holder) }
        if (ours.isEmpty()) throw SmimeException.NoKey()
        var last: Exception? = null
        for (r in ours) {
            try {
                return r.getContent(JceKeyTransEnvelopedRecipient(id.key).setProvider(BC))
            } catch (e: Exception) {
                last = e
            }
        }
        throw SmimeException.Failed(if (last is CMSException) "wrong key or damaged message" else last?.message ?: "wrong key or damaged message")
    }

    /** Base64 (standard), for keeping a key in the secret store. */
    fun toBase64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
    fun fromBase64(text: String): ByteArray = runCatching { Base64.getDecoder().decode(text.trim()) }.getOrElse { throw malformed(it) }
}

/** The MIME around S/MIME (RFC 8551 §3). */
object SmimeMime {
    private val random = java.security.SecureRandom()

    private fun base64Lines(data: ByteArray): String =
        Base64.getEncoder().encodeToString(data).chunked(76).joinToString("") { "$it\r\n" }

    private fun boundary(): String = "----tern-smime-%016x%016x".format(random.nextLong(), random.nextLong())

    /** multipart/signed around [entity] (exactly the bytes signed) with the detached CMS [signature]. */
    fun signedEntity(entity: ByteArray, signature: ByteArray): ByteArray {
        val b = boundary()
        val out = java.io.ByteArrayOutputStream()
        out.write(("Content-Type: multipart/signed; protocol=\"application/pkcs7-signature\";\r\n micalg=sha-256; boundary=\"$b\"\r\n\r\n" +
            "This is a cryptographically signed message in MIME format.\r\n\r\n--$b\r\n").toByteArray())
        out.write(entity)
        out.write(("\r\n--$b\r\nContent-Type: application/pkcs7-signature; name=\"smime.p7s\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "Content-Disposition: attachment; filename=\"smime.p7s\"\r\n" +
            "Content-Description: S/MIME Cryptographic Signature\r\n\r\n").toByteArray())
        out.write(base64Lines(signature).toByteArray())
        out.write("\r\n--$b--\r\n".toByteArray())
        return out.toByteArray()
    }

    /** application/pkcs7-mime holding an encrypted message (CMS EnvelopedData DER). */
    fun encryptedEntity(enveloped: ByteArray): ByteArray =
        ("Content-Type: application/pkcs7-mime; smime-type=enveloped-data;\r\n name=\"smime.p7m\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "Content-Disposition: attachment; filename=\"smime.p7m\"\r\n" +
            "Content-Description: S/MIME Encrypted Message\r\n\r\n").toByteArray() + base64Lines(enveloped).toByteArray()

    enum class Kind {
        /** application/pkcs7-signature (the detached half of multipart/signed). */
        SIGNATURE,
        /** application/pkcs7-mime with enveloped data (or unknown smime-type). */
        ENVELOPED,
        /** application/pkcs7-mime with signed data (opaque signed). */
        OPAQUE_SIGNED,
    }

    /** What an S/MIME content type (and its smime-type and name parameters) is, if it is one. */
    fun kind(contentType: String, smimeType: String?, name: String?): Kind? {
        val n = (name ?: "").lowercase()
        return when (contentType.lowercase()) {
            "application/pkcs7-signature", "application/x-pkcs7-signature" -> Kind.SIGNATURE
            "application/pkcs7-mime", "application/x-pkcs7-mime" -> when (smimeType?.lowercase()) {
                "signed-data" -> Kind.OPAQUE_SIGNED
                "certs-only" -> null
                else -> Kind.ENVELOPED
            }
            // Some programs send it as a plain attachment.
            "application/octet-stream" -> when {
                n.endsWith(".p7m") -> Kind.ENVELOPED
                n.endsWith(".p7s") -> Kind.SIGNATURE
                else -> null
            }
            else -> null
        }
    }
}
