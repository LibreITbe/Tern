package dev.tern.core.misc

import kotlinx.serialization.Serializable

/*
 * Port of `tern_core::health::cert`: the few fields of an X.509 certificate the health page
 * shows (issuer, subject, validity), read with a minimal DER walk. Nothing here verifies
 * anything: the TLS handshake already did.
 */

/** Warn this many days before the certificate expires. */
const val EXPIRY_WARNING_DAYS: Long = 21

@Serializable
data class CertInfo(
    /** Organisation and common name of the issuer, e.g. "Let's Encrypt (R11)". */
    val issuer: String,
    /** Common name of the certificate itself. */
    val subject: String,
    /** Unix seconds. */
    val notBefore: Long,
    val notAfter: Long,
)

/** A view into a byte array (DER parsing without copies). */
private class Der(val data: ByteArray, val from: Int, val to: Int) {
    val size get() = to - from
    operator fun get(i: Int): Int = data[from + i].toInt() and 0xff
    fun bytes(): ByteArray = data.copyOfRange(from, to)
}

private data class Element(val tag: Int, val content: Der, val rest: Der)

/** One DER element: (tag, contents, rest of the input). */
private fun element(input: Der): Element? {
    if (input.size < 2) return null
    val tag = input[0]
    val first = input[1]
    var pos = 2
    val len: Long
    if (first < 0x80) {
        len = first.toLong()
    } else {
        val n = first and 0x7f
        // indefinite or absurd lengths don't occur in DER
        if (n == 0 || n > 4 || input.size - pos < n) return null
        var acc = 0L
        for (i in 0 until n) acc = (acc shl 8) or input[pos + i].toLong()
        len = acc
        pos += n
    }
    if (input.size - pos < len) return null
    val start = input.from + pos
    val end = start + len.toInt()
    return Element(tag, Der(input.data, start, end), Der(input.data, end, input.to))
}

private const val SEQUENCE = 0x30
private const val SET = 0x31
private const val OID = 0x06
private val OID_CN = byteArrayOf(0x55, 0x04, 0x03)
private val OID_O = byteArrayOf(0x55, 0x04, 0x0a)

/** Parse a DER certificate (the leaf a TLS server presented). */
fun parseCertificate(der: ByteArray): CertInfo? {
    val cert = element(Der(der, 0, der.size)) ?: return null
    if (cert.tag != SEQUENCE) return null
    val tbs = element(cert.content) ?: return null
    if (tbs.tag != SEQUENCE) return null
    var rest = tbs.content
    // Optional [0] version.
    val version = element(rest) ?: return null
    if (version.tag == 0xa0) rest = version.rest
    rest = element(rest)?.rest ?: return null // serial
    rest = element(rest)?.rest ?: return null // algorithm
    val issuer = element(rest) ?: return null
    if (issuer.tag != SEQUENCE) return null
    val validity = element(issuer.rest) ?: return null
    if (validity.tag != SEQUENCE) return null
    val subject = element(validity.rest) ?: return null
    if (subject.tag != SEQUENCE) return null
    val from = element(validity.content) ?: return null
    val until = element(from.rest) ?: return null
    val issuerO = namePart(issuer.content, OID_O)
    val issuerCn = namePart(issuer.content, OID_CN)
    val issuerText = when {
        issuerO != null && issuerCn != null && issuerO != issuerCn -> "$issuerO ($issuerCn)"
        issuerO != null -> issuerO
        issuerCn != null -> issuerCn
        else -> ""
    }
    return CertInfo(
        issuer = issuerText,
        subject = namePart(subject.content, OID_CN) ?: "",
        notBefore = certTime(from.tag, from.content.bytes()) ?: return null,
        notAfter = certTime(until.tag, until.content.bytes()) ?: return null,
    )
}

/** The first value of an attribute (`oid`) in a Name (SEQUENCE OF SET OF SEQUENCE { OID, value }). */
private fun namePart(name0: Der, oid: ByteArray): String? {
    var name = name0
    while (true) {
        val set = element(name) ?: return null
        name = set.rest
        if (set.tag != SET) continue
        var attrs = set.content
        while (true) {
            val attr = element(attrs) ?: break
            attrs = attr.rest
            val id = element(attr.content) ?: continue
            if (id.tag != OID) continue
            if (!id.content.bytes().contentEquals(oid)) continue
            val value = element(id.rest) ?: return null
            val b = value.content.bytes()
            return if (value.tag == 0x1e) {
                // BMPString: UTF-16BE.
                val chars = CharArray(b.size / 2) { i ->
                    (((b[2 * i].toInt() and 0xff) shl 8) or (b[2 * i + 1].toInt() and 0xff)).toChar()
                }
                String(chars)
            } else {
                String(b, Charsets.UTF_8)
            }
        }
    }
}

/** UTCTime (0x17, YYMMDDHHMMSSZ) or GeneralizedTime (0x18, YYYYMMDDHHMMSSZ) as Unix seconds. */
internal fun certTime(tag: Int, v: ByteArray): Long? {
    val str = runCatching {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(v)).toString()
    }.getOrNull() ?: return null
    if (!str.endsWith('Z')) return null
    val s = str.dropLast(1)
    fun num(x: String): Long? = if (x.isNotEmpty() && x.all { it in '0'..'9' }) x.toLongOrNull() else null
    val year: Long
    val rest: String
    when (tag) {
        0x17 -> {
            if (s.length < 2) return null
            val yy = num(s.substring(0, 2)) ?: return null
            year = if (yy >= 50) 1900 + yy else 2000 + yy
            rest = s.substring(2)
        }
        0x18 -> {
            if (s.length < 4) return null
            year = num(s.substring(0, 4)) ?: return null
            rest = s.substring(4)
        }
        else -> return null
    }
    if (rest.length < 10 || !rest.all { it in '0'..'9' }) return null
    fun n(i: Int) = rest.substring(i, i + 2).toLong()
    val mo = n(0)
    val d = n(2)
    val h = n(4)
    val mi = n(6)
    val sec = n(8)
    if (mo !in 1..12 || d !in 1..31) return null
    return daysFromCivil(year, mo, d) * 86_400 + h * 3600 + mi * 60 + sec
}

/** Whole days from `now` until `notAfter` (negative: expired). */
fun daysLeft(cert: CertInfo, now: Long): Long = Math.floorDiv(cert.notAfter - now, 86_400L)

/** Judge a certificate's validity period. */
fun checkCertificate(cert: CertInfo, now: Long): Finding {
    val days = daysLeft(cert, now)
    return when {
        cert.notAfter <= now -> Finding(Level.PROBLEM, "certExpired")
        cert.notBefore > now -> Finding(Level.PROBLEM, "certNotYetValid")
        days < EXPIRY_WARNING_DAYS -> Finding(Level.WARNING, "certExpiresSoon").with(days.toString())
        else -> Finding(Level.OK, "certValid").with(days.toString())
    }
}
