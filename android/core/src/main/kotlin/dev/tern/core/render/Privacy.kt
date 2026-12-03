package dev.tern.core.render

/*
 * Tracking pixels and tracking parameters in links (port of tern-render's privacy.rs).
 *
 * A tracking pixel is a tiny remote image whose download tells the sender that (and when,
 * and where) the mail was opened. Tern blocks remote images anyway; these are also never
 * fetched when the user allows images for a message, and the reader names who tried.
 * Links lose their tracking parameters (`utm_…`, `fbclid`, …); links that go *through* a
 * tracker's redirect can't be cleaned.
 */

/** Hosts (registrable domains) that serve open-tracking pixels for mailing services. */
private val TRACKER_DOMAINS = setOf(
    "list-manage.com", "mailchimp.com", "mcusercontent.com", "sendgrid.net", "sendgrid.com",
    "hubspotemail.net", "hubspotlinks.com", "hs-analytics.net", "mailgun.org", "mailgun.net",
    "mandrillapp.com", "sparkpostmail.com", "exacttarget.com", "exct.net", "customeriomail.com",
    "createsend.com", "cmail19.com", "cmail20.com", "mailjet.com", "mjt.lu", "sendinblue.com",
    "brevo.com", "sibforms.com", "klaviyomail.com", "klclick.com", "activehosted.com",
    "emltrk.com", "getnotify.com", "mailtrack.io", "bananatag.com", "yesware.com", "mixmax.com",
    "streak.com", "pardot.com", "eloqua.com", "marketo.com", "mktoresp.com",
    "constantcontact.com", "rs6.net", "aweber.com", "convertkit-mail.com", "ck.page",
    "substack.com", "beehiiv.com", "intercom-mail.com", "pstmrk.it", "mlsend.com",
    "mailerlite.com", "salesforce.com",
)

/** Words in a URL path that open-tracking URLs use (whole words: `openings` isn't one). */
private val TRACKER_WORDS = setOf(
    "open", "opens", "track", "tracking", "trk", "pixel", "beacon", "1x1", "spacer",
)

/** File names of typical tracking images. */
private val TRACKER_FILES = setOf(
    "o.gif", "t.gif", "o.png", "open.gif", "pixel.gif", "pixel.png", "1x1.gif", "spacer.gif",
)

/** If [url] (an image source) looks like a tracking pixel: the domain to name. */
fun tracker(url: String): String? {
    val host = urlHost(url) ?: return null
    val domain = registrableDomain(host)
    if (domain in TRACKER_DOMAINS) return domain
    val lower = url.asciiLower()
    val afterScheme = lower.indexOf("://").let { if (it < 0) lower else lower.substring(it + 3) }
    val slash = afterScheme.indexOf('/')
    val fullPath = if (slash < 0) "" else afterScheme.substring(slash)
    val path = fullPath.split('?', '#').first()
    val file = path.substringAfterLast('/')
    val word = path.split(Regex("[^a-z0-9]")).any { it in TRACKER_WORDS }
    return if (word || file in TRACKER_FILES) domain else null
}

/** Query parameters that only exist to track clicks. */
private fun trackingParam(key: String): Boolean {
    val k = key.asciiLower()
    return k.startsWith("utm_") || k.startsWith("mc_") || k.startsWith("_hs") || k.startsWith("oly_") ||
        k in setOf(
            "fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid", "yclid", "igshid", "mkt_tok",
            "vero_id", "vero_conv", "wickedid", "ttclid", "twclid", "s_cid", "trk", "trkcampaign",
            "sc_cid", "ml_subscriber", "ml_subscriber_hash", "rb_clickid", "spm",
        )
}

/** [href] without tracking parameters (unchanged when it has none). */
fun cleanLink(href: String): String {
    val hashAt = href.indexOf('#')
    val beforeHash = if (hashAt < 0) href else href.substring(0, hashAt)
    val hash = if (hashAt < 0) null else href.substring(hashAt + 1)
    val q = beforeHash.indexOf('?')
    if (q < 0) return href
    val base = beforeHash.substring(0, q)
    val query = beforeHash.substring(q + 1)
    val params = query.split('&').filter { it.isNotEmpty() }
    val kept = params.filter { !trackingParam(it.substringBefore('=')) }
    if (kept.size == params.size) return href
    val out = StringBuilder(base)
    if (kept.isNotEmpty()) out.append('?').append(kept.joinToString("&"))
    if (hash != null) out.append('#').append(hash)
    return out.toString()
}
