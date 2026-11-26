//! Tracking pixels and tracking parameters in links.
//!
//! A tracking pixel is a tiny remote image whose download tells the sender that
//! (and when, and where) the mail was opened. Tern blocks remote images anyway;
//! these are also never fetched when the user allows images for a message, and
//! the reader names who tried. Links lose their tracking parameters (`utm_…`,
//! `fbclid`, …); links that go *through* a tracker's redirect can't be cleaned.

use crate::links::{registrable_domain, url_host};

/// Hosts (registrable domains) that serve open-tracking pixels for mailing services.
const TRACKER_DOMAINS: &[&str] = &[
    "list-manage.com",
    "mailchimp.com",
    "mcusercontent.com",
    "sendgrid.net",
    "sendgrid.com",
    "hubspotemail.net",
    "hubspotlinks.com",
    "hs-analytics.net",
    "mailgun.org",
    "mailgun.net",
    "mandrillapp.com",
    "sparkpostmail.com",
    "exacttarget.com",
    "exct.net",
    "customeriomail.com",
    "createsend.com",
    "cmail19.com",
    "cmail20.com",
    "mailjet.com",
    "mjt.lu",
    "sendinblue.com",
    "brevo.com",
    "sibforms.com",
    "klaviyomail.com",
    "klclick.com",
    "activehosted.com",
    "emltrk.com",
    "getnotify.com",
    "mailtrack.io",
    "bananatag.com",
    "yesware.com",
    "mixmax.com",
    "streak.com",
    "pardot.com",
    "eloqua.com",
    "marketo.com",
    "mktoresp.com",
    "constantcontact.com",
    "rs6.net",
    "aweber.com",
    "convertkit-mail.com",
    "ck.page",
    "substack.com",
    "beehiiv.com",
    "intercom-mail.com",
    "pstmrk.it",
    "mlsend.com",
    "mailerlite.com",
    "salesforce.com",
];

/// Words in a URL path that open-tracking URLs use (whole words: `openings` isn't one).
const TRACKER_WORDS: &[&str] = &[
    "open", "opens", "track", "tracking", "trk", "pixel", "beacon", "1x1", "spacer",
];
/// File names of typical tracking images.
const TRACKER_FILES: &[&str] = &[
    "o.gif",
    "t.gif",
    "o.png",
    "open.gif",
    "pixel.gif",
    "pixel.png",
    "1x1.gif",
    "spacer.gif",
];

/// If `url` (an image source) looks like a tracking pixel: the domain to name.
pub fn tracker(url: &str) -> Option<String> {
    let host = url_host(url)?;
    let domain = registrable_domain(&host);
    if TRACKER_DOMAINS.contains(&domain.as_str()) {
        return Some(domain);
    }
    let lower = url.to_ascii_lowercase();
    let path = lower.split_once("://").map_or(lower.as_str(), |(_, r)| r);
    let path = path.find('/').map_or("", |i| &path[i..]);
    let path = path.split(['?', '#']).next().unwrap_or(path);
    let file = path.rsplit('/').next().unwrap_or("");
    let word = path
        .split(|c: char| !c.is_ascii_alphanumeric())
        .any(|w| TRACKER_WORDS.contains(&w));
    (word || TRACKER_FILES.contains(&file)).then_some(domain)
}

/// Query parameters that only exist to track clicks.
fn tracking_param(key: &str) -> bool {
    let k = key.to_ascii_lowercase();
    k.starts_with("utm_")
        || k.starts_with("mc_")
        || k.starts_with("_hs")
        || k.starts_with("oly_")
        || matches!(
            k.as_str(),
            "fbclid"
                | "gclid"
                | "dclid"
                | "gbraid"
                | "wbraid"
                | "msclkid"
                | "yclid"
                | "igshid"
                | "mkt_tok"
                | "vero_id"
                | "vero_conv"
                | "wickedid"
                | "ttclid"
                | "twclid"
                | "s_cid"
                | "trk"
                | "trkcampaign"
                | "sc_cid"
                | "ml_subscriber"
                | "ml_subscriber_hash"
                | "rb_clickid"
                | "spm"
        )
}

/// `href` without tracking parameters (unchanged when it has none).
pub fn clean_link(href: &str) -> String {
    let (before_hash, hash) = match href.split_once('#') {
        Some((a, b)) => (a, Some(b)),
        None => (href, None),
    };
    let Some((base, query)) = before_hash.split_once('?') else {
        return href.to_owned();
    };
    let kept: Vec<&str> = query
        .split('&')
        .filter(|p| !p.is_empty())
        .filter(|p| !tracking_param(p.split('=').next().unwrap_or(p)))
        .collect();
    if kept.len() == query.split('&').filter(|p| !p.is_empty()).count() {
        return href.to_owned();
    }
    let mut out = base.to_owned();
    if !kept.is_empty() {
        out.push('?');
        out.push_str(&kept.join("&"));
    }
    if let Some(h) = hash {
        out.push('#');
        out.push_str(h);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognises_tracking_pixels() {
        assert_eq!(
            tracker("https://shop.us1.list-manage.com/track/open.php?u=1").as_deref(),
            Some("list-manage.com")
        );
        assert_eq!(
            tracker("https://u123.ct.sendgrid.net/wf/open?upn=x").as_deref(),
            Some("sendgrid.net")
        );
        assert_eq!(
            tracker("https://mail.example.com/o.gif?id=9").as_deref(),
            Some("example.com")
        );
        assert_eq!(tracker("https://news.example.org/images/logo.png"), None);
        assert_eq!(
            tracker("https://example.org/openings/banner.jpg"),
            None,
            "whole words only"
        );
        assert_eq!(
            tracker("https://example.org/e/open/abc.gif").as_deref(),
            Some("example.org")
        );
    }

    #[test]
    fn cleans_tracking_parameters() {
        assert_eq!(
            clean_link("https://x.org/a?utm_source=news&id=5&utm_medium=mail#top"),
            "https://x.org/a?id=5#top"
        );
        assert_eq!(clean_link("https://x.org/a?fbclid=abc"), "https://x.org/a");
        assert_eq!(clean_link("https://x.org/a?id=5"), "https://x.org/a?id=5");
        assert_eq!(
            clean_link("https://x.org/a?mc_eid=1&mc_cid=2&q=tern"),
            "https://x.org/a?q=tern"
        );
        assert_eq!(
            clean_link("mailto:a@b.org?subject=hi"),
            "mailto:a@b.org?subject=hi"
        );
    }
}
