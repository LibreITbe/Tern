package dev.tern.core.mail

import java.io.ByteArrayInputStream
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import java.util.zip.GZIPInputStream

/*
 * Port of `tern_smime::vmc`: BIMI brand logos. The DNS records, the domain's DMARC policy,
 * and the Verified Mark Certificate (VMC, or Common Mark Certificate) proving a logo belongs
 * to the domain. The logo shown is the one inside the certificate (RFC 3709 logotype, a
 * gzipped SVG `data:` URI); the record's `l=` URL is never fetched. Certificates are checked
 * against Tern's own copy of the mark verifying authorities' roots (resources `vmc_roots/`,
 * the same files as the desktop's), never a root the domain sends along. No revocation check.
 */

/** id-kp-BrandIndicatorforMessageIdentification. */
private const val EKU_BIMI = "1.3.6.1.5.5.7.3.31"
private const val MAX_SVG = 512 * 1024
private val SVG_PREFIX = "data:image/svg+xml;base64,".toByteArray()
private val ROOT_FILES = listOf(
    "digicert-verified-mark-root-ca.pem",
    "globalsign-verified-mark-root-r42.pem",
    "godaddy-vmcr1.pem",
    "ssl.com-vmc-root-2024-rsa.pem",
    "ssl.com-vmc-root-2024-ecc.pem",
    "sectigo-public-bimi-root-r49.pem",
)

/** A `v=BIMI1` record: `l=` (logo URL, unused) and `a=` (certificate URL), https only. */
data class BimiRecord(val logo: String?, val authority: String?)

private fun tags(record: String): List<Pair<String, String>> = record.split(';').mapNotNull { p ->
    val i = p.indexOf('=')
    if (i < 0) null else p.substring(0, i).trim().lowercase() to p.substring(i + 1).trim()
}

private fun https(v: String?): String? = v?.takeIf { it.length > 8 && it.substring(0, 8).equals("https://", true) }

/** The BIMI record among a name's TXT records (exactly one `v=BIMI1`; several = none). */
fun bimiRecord(txts: List<String>): BimiRecord? {
    val found = txts.filter { it.trimStart().take(7).equals("v=BIMI1", true) }
    if (found.size != 1) return null
    val t = tags(found[0])
    fun get(n: String) = t.firstOrNull { it.first == n }?.second
    if (!get("v").equals("BIMI1", true)) return null
    return BimiRecord(https(get("l")), https(get("a")))
}

/**
 * A DMARC record enforces its policy, as BIMI requires: `p=quarantine|reject`, `pct` absent
 * or 100, and for mail from a subdomain also `sp` (when given) not `none`.
 */
fun dmarcEnforced(txts: List<String>, subdomain: Boolean): Boolean {
    val records = txts.filter { it.trimStart().take(8).equals("v=DMARC1", true) }
    if (records.size != 1) return false
    val t = tags(records[0])
    fun get(n: String) = t.firstOrNull { it.first == n }?.second?.lowercase()
    fun strict(p: String?) = p == "quarantine" || p == "reject"
    if (!strict(get("p"))) return false
    if (get("pct")?.let { it.trim() != "100" } == true) return false
    if (subdomain) get("sp")?.let { return strict(it) }
    return true
}

sealed class VmcResult {
    class Logo(val svg: ByteArray) : VmcResult()
    data class Unreadable(val why: String) : VmcResult()
    data class Untrusted(val why: String) : VmcResult()
    data object Expired : VmcResult()
    data object WrongDomain : VmcResult()
    data object NoLogo : VmcResult()
}

private val roots: Set<TrustAnchor> by lazy {
    val cf = CertificateFactory.getInstance("X.509")
    ROOT_FILES.flatMap { name ->
        val bytes = BimiRoots::class.java.getResourceAsStream("/vmc_roots/$name")?.use { it.readBytes() } ?: return@flatMap emptyList()
        cf.generateCertificates(ByteArrayInputStream(bytes)).filterIsInstance<X509Certificate>()
    }.map { TrustAnchor(it, null) }.toSet()
}

/** Anchor for resource lookups. */
private object BimiRoots

internal fun rootCount(): Int = roots.size

/** dNSName [pattern] (maybe `*.x`) matches [name]. */
private fun dnsMatches(pattern: String, name: String): Boolean {
    val p = pattern.lowercase().trimEnd('.')
    val n = name.lowercase().trimEnd('.')
    if (p == n) return true
    if (p.startsWith("*.")) {
        val rest = p.substring(2)
        val dot = n.indexOf('.')
        return dot > 0 && n.substring(dot + 1) == rest
    }
    return false
}

/**
 * Check a VMC/CMC file (PEM, the domain's certificate first) for mail whose From domain is
 * [domain] (its organisational domain [org] counts too) at [nowSecs], and give its logo.
 */
fun verifyVmc(pem: ByteArray, domain: String, org: String, nowSecs: Long): VmcResult {
    val certs = runCatching {
        CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem)).filterIsInstance<X509Certificate>()
    }.getOrElse { return VmcResult.Unreadable(it.message ?: "unreadable") }
    val leaf = certs.firstOrNull() ?: return VmcResult.Unreadable("no certificate")
    val date = Date(nowSecs * 1000)
    try {
        leaf.checkValidity(date)
    } catch (_: CertificateExpiredException) {
        return VmcResult.Expired
    } catch (_: CertificateNotYetValidException) {
        return VmcResult.Expired
    }
    // The leaf must be for brand indicators (and only intermediates that name purposes must too).
    if (leaf.extendedKeyUsage?.contains(EKU_BIMI) != true) return VmcResult.Untrusted("not a mark certificate")
    val path = try {
        val selector = X509CertSelector().apply { certificate = leaf }
        val params = PKIXBuilderParameters(roots, selector).apply {
            isRevocationEnabled = false
            this.date = date
            // Whatever came along may be an intermediate; a root sent by the domain is never an anchor.
            addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(certs.drop(1))))
        }
        CertPathBuilder.getInstance("PKIX").build(params).certPath
    } catch (e: Exception) {
        return VmcResult.Untrusted(e.message ?: e.javaClass.simpleName)
    }
    for (c in path.certificates.drop(1).filterIsInstance<X509Certificate>()) {
        val eku = c.extendedKeyUsage ?: continue
        if (EKU_BIMI !in eku && "2.5.29.37.0" !in eku) return VmcResult.Untrusted("intermediate not for brand indicators")
    }
    val names = leaf.subjectAlternativeNames.orEmpty().filter { it[0] == 2 }.mapNotNull { it[1] as? String }
    if (names.none { n -> dnsMatches(n, domain) || dnsMatches(n, org) }) return VmcResult.WrongDomain
    return logotypeSvg(leaf.encoded)?.let { VmcResult.Logo(it) } ?: VmcResult.NoLogo
}

/** The SVG in a certificate's logotype extension (an IA5String `data:image/svg+xml;base64,…`). */
fun logotypeSvg(der: ByteArray): ByteArray? {
    val at = indexOf(der, SVG_PREFIX).takeIf { it >= 0 } ?: return null
    fun b(i: Int) = der.getOrNull(i)?.toInt()?.and(0xff)
    // The DER header (tag 0x16, length) sits right before the string and says where it ends.
    val len = when {
        b(at - 2) == 0x16 && (b(at - 1) ?: 0x80) < 0x80 -> b(at - 1)!!
        b(at - 3) == 0x16 && b(at - 2) == 0x81 && (b(at - 1) ?: 0) >= 0x80 -> b(at - 1)!!
        b(at - 4) == 0x16 && b(at - 3) == 0x82 -> (b(at - 2)!! shl 8) or b(at - 1)!!
        else -> return null
    }
    if (at + len > der.size || len < SVG_PREFIX.size) return null
    val text = String(der, at + SVG_PREFIX.size, len - SVG_PREFIX.size, Charsets.US_ASCII).filterNot { it.isWhitespace() }
    val raw = runCatching { Base64.getDecoder().decode(text) }.getOrNull() ?: return null
    val svg = if (raw.size > 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) {
        runCatching {
            GZIPInputStream(ByteArrayInputStream(raw)).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_SVG) return null
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return null
    } else raw
    return svg.takeIf { it.size <= MAX_SVG && looksLikeSvg(it) }
}

private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
    outer@ for (i in 0..hay.size - needle.size) {
        for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
        return i
    }
    return -1
}

/** Starts (after a BOM, whitespace, XML declaration, comments, doctype) with `<svg`. */
fun looksLikeSvg(data: ByteArray): Boolean {
    var s = String(data, Charsets.UTF_8).removePrefix("\uFEFF")
    while (true) {
        s = s.trimStart()
        val skip = listOf("<?" to "?>", "<!--" to "-->", "<!DOCTYPE" to ">").firstNotNullOfOrNull { (open, close) ->
            if (s.startsWith(open)) s.indexOf(close).takeIf { it >= 0 }?.let { it + close.length } else null
        }
        if (skip != null) { s = s.substring(skip); continue }
        return s.startsWith("<svg") || s.startsWith("<svg:svg")
    }
}

/** The organisational domain BIMI falls back to ("mail.example.co.uk" → "example.co.uk"). */
fun organisationalDomain(domain: String): String = dev.tern.core.render.registrableDomain(domain)
